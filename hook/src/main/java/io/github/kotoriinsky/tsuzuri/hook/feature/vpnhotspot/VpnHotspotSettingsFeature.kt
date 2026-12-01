package io.github.kotoriinsky.tsuzuri.hook.feature.vpnhotspot

import android.content.Context
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import io.github.kotoriinsky.tsuzuri.core.Catalog
import io.github.kotoriinsky.tsuzuri.core.ScopeTarget
import io.github.kotoriinsky.tsuzuri.core.VpnHotspot
import io.github.kotoriinsky.tsuzuri.hook.Feature
import io.github.kotoriinsky.tsuzuri.hook.HookContext
import io.github.kotoriinsky.tsuzuri.hook.HookRegistry
import io.github.kotoriinsky.tsuzuri.hook.InstallReport
import java.lang.ref.WeakReference
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.WeakHashMap

/**
 * 系统「设置 → 个人热点」（`MiuiTetherSettings`）注入「允许客户端使用 VPN」开关。
 *
 * 读写 `Settings.Global` 的 [VpnHotspot.SETTING_ALLOW_VPN_UPSTREAMS]（默认 0 关闭），
 * 不持久化进 Settings 私有 SharedPreferences，卸载或关闭模块开关后界面自动还原。
 */
internal object VpnHotspotSettingsFeature : Feature(Catalog.require(Catalog.VPN_HOTSPOT)) {

    private const val TAG = "FP-VpnHotspotSettings"
    private const val CLS_MIUI_TETHER_SETTINGS = "com.android.settings.MiuiTetherSettings"
    private const val CLS_CHECKBOX_PREF = "androidx.preference.CheckBoxPreference"
    private const val CLS_PREF_CHANGE_LISTENER = "androidx.preference.Preference\$OnPreferenceChangeListener"
    private const val KEY_COMMON_CATEGORY = "miui_tether_common_category"
    private const val KEY_ENABLE_WIFI_AP = "enable_wifi_ap"

    override val installId: String = "${Catalog.VPN_HOTSPOT}.settings"

    private val attachedFragments: MutableSet<Any> =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))

    @Volatile private var hookCtx: HookContext? = null

    override fun supportsProcess(processName: String, isSystemServer: Boolean): Boolean =
        !isSystemServer && processName == ScopeTarget.SETTINGS.packageName

    override fun install(ctx: HookContext): InstallReport {
        hookCtx = ctx
        val cls = runCatching { Class.forName(CLS_MIUI_TETHER_SETTINGS, false, ctx.classLoader) }.getOrNull()
            ?: return InstallReport(0, missing = listOf(CLS_MIUI_TETHER_SETTINGS))

        var hooked = 0
        val missing = mutableListOf<String>()

        val onCreate = runCatching { cls.getDeclaredMethod("onCreate", Bundle::class.java) }.getOrNull()
        if (onCreate != null) {
            track(ctx.module.hook(onCreate).intercept { chain ->
                val result = chain.proceed()
                val fragment = chain.thisObject
                if (fragment != null) {
                    runCatching { ensureSwitchInjected(fragment, ctx) }
                        .onFailure { ctx.log(Log.WARN, "$TAG: 注入热点 VPN 开关失败", it) }
                }
                result
            })
            hooked++
        } else {
            missing.add("MiuiTetherSettings#onCreate")
        }

        val onResume = runCatching { cls.getMethod("onResume") }.getOrNull()
        if (onResume != null) {
            track(ctx.module.hook(onResume).intercept { chain ->
                val result = chain.proceed()
                val fragment = chain.thisObject
                if (fragment != null) {
                    runCatching { syncOrRemoveSwitch(fragment, ctx) }
                        .onFailure { ctx.log(Log.WARN, "$TAG: 同步热点 VPN 开关状态失败", it) }
                }
                result
            })
            hooked++
        } else {
            missing.add("MiuiTetherSettings#onResume")
        }

        return InstallReport(hooked, missing)
    }

    override fun uninstall() {
        val snapshot = synchronized(attachedFragments) { attachedFragments.toList() }
        attachedFragments.clear()
        for (fragment in snapshot) {
            runCatching { removeSwitch(fragment) }
        }
        hookCtx = null
        super.uninstall()
    }

    private fun isFeatureActive(): Boolean =
        HookRegistry.prefs().isEnabled(Catalog.VPN_HOTSPOT)

    private fun ensureSwitchInjected(fragment: Any, ctx: HookContext) {
        if (!isFeatureActive()) return
        if (readBooleanField(fragment, "mUnavailable")) return

        val category = findCommonCategory(fragment) ?: run {
            ctx.log(Log.WARN, "$TAG: 未找到 $KEY_COMMON_CATEGORY，跳过注入")
            return
        }
        val existing = invokeFindPreference(fragment, VpnHotspot.PREF_KEY_SETTINGS_SWITCH)
        val context = resolvePrefContext(fragment) ?: return
        val enabled = readGlobalSetting(context)

        if (existing != null) {
            invokeSetChecked(existing, enabled)
            attachedFragments.add(fragment)
            return
        }

        val pref = createCheckBoxPreference(fragment, context, ctx.classLoader) ?: run {
            ctx.log(Log.WARN, "$TAG: 构造 CheckBoxPreference 失败")
            return
        }
        invokeMethod(pref, "setKey", arrayOf(String::class.java), arrayOf(VpnHotspot.PREF_KEY_SETTINGS_SWITCH))
        invokeMethod(pref, "setTitle", arrayOf(CharSequence::class.java), arrayOf("允许客户端使用 VPN"))
        invokeMethod(pref, "setSummary", arrayOf(CharSequence::class.java), arrayOf("热点客户端可使用本机 VPN 流量"))
        invokeMethod(pref, "setPersistent", arrayOf(Boolean::class.javaPrimitiveType!!), arrayOf(false))
        invokeSetChecked(pref, enabled)
        bindChangeListener(pref, context, ctx)

        val added = invokeMethod(
            category,
            "addPreference",
            arrayOf(loadPreferenceBaseClass(ctx.classLoader) ?: pref.javaClass.superclass!!),
            arrayOf(pref),
        )
        attachedFragments.add(fragment)
        ctx.log(Log.INFO, "$TAG: 已注入个人热点 VPN 开关 added=$added checked=$enabled")
    }

    private fun syncOrRemoveSwitch(fragment: Any, ctx: HookContext) {
        if (!isFeatureActive()) {
            removeSwitch(fragment)
            return
        }
        val existing = invokeFindPreference(fragment, VpnHotspot.PREF_KEY_SETTINGS_SWITCH)
        if (existing == null) {
            ensureSwitchInjected(fragment, ctx)
            return
        }
        val context = resolvePrefContext(fragment) ?: return
        invokeSetChecked(existing, readGlobalSetting(context))
    }

    private fun removeSwitch(fragment: Any) {
        val category = findCommonCategory(fragment) ?: return
        val existing = invokeFindPreference(fragment, VpnHotspot.PREF_KEY_SETTINGS_SWITCH) ?: return
        val prefCls = findSuperClassNamed(existing.javaClass, "androidx.preference.Preference") ?: return
        invokeMethod(category, "removePreference", arrayOf(prefCls), arrayOf(existing))
    }

    private fun bindChangeListener(pref: Any, context: Context, ctx: HookContext) {
        val listenerCls = runCatching { Class.forName(CLS_PREF_CHANGE_LISTENER, false, ctx.classLoader) }.getOrNull()
            ?: return
        val ctxRef = WeakReference(context.applicationContext ?: context)
        val proxy = Proxy.newProxyInstance(ctx.classLoader, arrayOf(listenerCls)) { _, method, args ->
            if (method.name == "onPreferenceChange") {
                val checked = (args?.getOrNull(1) as? Boolean) ?: false
                val c = ctxRef.get()
                if (c != null) {
                    val ok = writeGlobalSetting(c, checked)
                    ctx.log(Log.INFO, "$TAG: 热点 VPN 开关变更 checked=$checked written=$ok")
                    ok
                } else {
                    false
                }
            } else {
                null
            }
        }
        invokeMethod(pref, "setOnPreferenceChangeListener", arrayOf(listenerCls), arrayOf(proxy))
    }

    private fun createCheckBoxPreference(fragment: Any, prefContext: Context, cl: ClassLoader): Any? {
        // 优先克隆系统页原生 mEnableWifiAp 的精确子类，确保与 HyperOS 设置滑动开关外观一致
        val sample = readField(fragment, "mEnableWifiAp") ?: invokeFindPreference(fragment, KEY_ENABLE_WIFI_AP)
        val candidates = buildList {
            if (sample != null) add(sample.javaClass)
            runCatching { Class.forName(CLS_CHECKBOX_PREF, false, cl) }.getOrNull()?.let { add(it) }
        }
        for (cls in candidates) {
            val inst = runCatching { cls.getConstructor(Context::class.java).newInstance(prefContext) }.getOrNull()
            if (inst != null) return inst
        }
        return null
    }

    private fun findCommonCategory(fragment: Any): Any? {
        readField(fragment, "mCommonCategory")?.let { return it }
        return invokeFindPreference(fragment, KEY_COMMON_CATEGORY)
    }

    private fun resolvePrefContext(fragment: Any): Context? {
        val fromPrefMgr = runCatching {
            val mgr = fragment.javaClass.getMethod("getPreferenceManager").invoke(fragment)
            mgr?.javaClass?.getMethod("getContext")?.invoke(mgr) as? Context
        }.getOrNull()
        if (fromPrefMgr != null) return fromPrefMgr
        return runCatching { fragment.javaClass.getMethod("getContext").invoke(fragment) as? Context }.getOrNull()
            ?: runCatching { fragment.javaClass.getMethod("getActivity").invoke(fragment) as? Context }.getOrNull()
    }

    private fun invokeFindPreference(fragment: Any, key: String): Any? = runCatching {
        fragment.javaClass.getMethod("findPreference", CharSequence::class.java).invoke(fragment, key)
    }.getOrNull()

    private fun invokeSetChecked(pref: Any, checked: Boolean) {
        invokeMethod(pref, "setChecked", arrayOf(Boolean::class.javaPrimitiveType!!), arrayOf(checked))
    }

    private fun readGlobalSetting(context: Context): Boolean = runCatching {
        Settings.Global.getInt(context.contentResolver, VpnHotspot.SETTING_ALLOW_VPN_UPSTREAMS, 0) == 1
    }.getOrDefault(false)

    private fun writeGlobalSetting(context: Context, enabled: Boolean): Boolean = runCatching {
        Settings.Global.putInt(
            context.contentResolver,
            VpnHotspot.SETTING_ALLOW_VPN_UPSTREAMS,
            if (enabled) 1 else 0,
        )
    }.getOrDefault(false)

    private fun readField(target: Any, name: String): Any? {
        var c: Class<*>? = target.javaClass
        while (c != null) {
            try {
                val f = c.getDeclaredField(name)
                f.isAccessible = true
                return f.get(target)
            } catch (_: NoSuchFieldException) {
                c = c.superclass
            } catch (_: Throwable) {
                return null
            }
        }
        return null
    }

    private fun readBooleanField(target: Any, name: String): Boolean =
        (readField(target, name) as? Boolean) ?: false

    private fun loadPreferenceBaseClass(cl: ClassLoader): Class<*>? =
        runCatching { Class.forName("androidx.preference.Preference", false, cl) }.getOrNull()

    private fun findSuperClassNamed(cls: Class<*>, targetName: String): Class<*>? {
        var c: Class<*>? = cls
        while (c != null) {
            if (c.name == targetName) return c
            c = c.superclass
        }
        return null
    }

    private fun invokeMethod(
        target: Any,
        name: String,
        paramTypes: Array<Class<*>>,
        args: Array<Any?>,
    ): Any? = runCatching {
        target.javaClass.getMethod(name, *paramTypes).invoke(target, *args)
    }.getOrNull()
}
