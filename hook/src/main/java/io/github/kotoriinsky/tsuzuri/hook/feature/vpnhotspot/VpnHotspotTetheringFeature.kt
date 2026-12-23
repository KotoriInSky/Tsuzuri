package io.github.kotoriinsky.tsuzuri.hook.feature.vpnhotspot

import android.content.Context
import android.database.ContentObserver
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.provider.Settings
import android.util.Log
import io.github.kotoriinsky.tsuzuri.core.Catalog
import io.github.kotoriinsky.tsuzuri.core.ScopeTarget
import io.github.kotoriinsky.tsuzuri.core.VpnHotspot
import io.github.kotoriinsky.tsuzuri.hook.Feature
import io.github.kotoriinsky.tsuzuri.hook.HookContext
import io.github.kotoriinsky.tsuzuri.hook.HookRegistry
import io.github.kotoriinsky.tsuzuri.hook.InstallReport
import io.github.kotoriinsky.tsuzuri.hook.compat.LoadedPackageCompat
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap

/**
 * `TetheringNext`（`com.android.networkstack.process`）侧 VPN 热点上游适配。
 *
 * 仅当模块总开关开启且 `Settings.Global` [VpnHotspot.SETTING_ALLOW_VPN_UPSTREAMS] == 1 时生效：
 *  1. `UpstreamNetworkMonitor#getCurrentPreferredUpstream` 优先返回当前活跃 `TRANSPORT_VPN` 上游；
 *  2. 监听 VPN 网络变化与 `Settings.Global` 开关变化，实时触发 `EVENT_DEFAULT_SWITCHED` 重选上游；
 *  3. `TetheringInterfaceUtils#getTetheringInterfaces` 为分流 VPN 兜底返回 `LinkProperties.interfaceName`；
 *  4. `BpfCoordinator#updateUpstreamNetworkState` 与 `OffloadWrapper#updateUpstreamNetworkState`
 *     在 VPN 上游时置 `null`，自动绕过 BPF / 硬件 offload，改走内核软件转发避免 `tun` 封装丢包。
 */
internal object VpnHotspotTetheringFeature : Feature(Catalog.require(Catalog.VPN_HOTSPOT)) {

    private const val TAG = "FP-VpnHotspotTether"
    private const val CLS_UPSTREAM_MONITOR = "com.android.networkstack.tethering.UpstreamNetworkMonitor"
    private const val CLS_UPSTREAM_STATE = "com.android.networkstack.tethering.UpstreamNetworkState"
    private const val CLS_INTERFACE_UTILS = "com.android.networkstack.tethering.TetheringInterfaceUtils"
    private const val CLS_INTERFACE_SET = "com.android.networkstack.tethering.util.InterfaceSet"
    private const val CLS_BPF_COORDINATOR = "com.android.networkstack.tethering.BpfCoordinator"
    private const val CLS_OFFLOAD_WRAPPER =
        "com.android.networkstack.tethering.Tethering\$TetherMainSM\$OffloadWrapper"

    override val installId: String = "${Catalog.VPN_HOTSPOT}.tethering"

    /** 已绑定 ContentObserver 的 UpstreamNetworkMonitor 实例 -> 对应的 observer 与 Context。 */
    private val observedMonitors: MutableMap<Any, Pair<WeakReference<Context>, ContentObserver>> =
        Collections.synchronizedMap(WeakHashMap())

    @Volatile private var lastActiveVpnNetwork: Network? = null
    @Volatile private var hookCtx: HookContext? = null

    override fun supportsProcess(processName: String, isSystemServer: Boolean): Boolean =
        !isSystemServer && VpnHotspot.supportsTetheringProcess(processName)

    override fun install(ctx: HookContext): InstallReport {
        hookCtx = ctx
        val cl = tetheringClassLoader(ctx.classLoader)
            ?: return InstallReport(0, missing = listOf(CLS_UPSTREAM_MONITOR))
        val monitorCls = Class.forName(CLS_UPSTREAM_MONITOR, false, cl)
        val stateCls = runCatching { Class.forName(CLS_UPSTREAM_STATE, false, cl) }.getOrNull()
            ?: return InstallReport(0, missing = listOf(CLS_UPSTREAM_STATE))

        var hooked = 0
        val missing = mutableListOf<String>()

        // 1. 首选上游选择：开启后优先选活跃 VPN 网络
        val getPreferred = runCatching { monitorCls.getDeclaredMethod("getCurrentPreferredUpstream") }.getOrNull()
        if (getPreferred != null) {
            track(ctx.module.hook(getPreferred).intercept { chain ->
                val monitor = chain.thisObject
                if (monitor != null) {
                    ensureObserverAttached(monitor, ctx)
                    if (isVpnUpstreamEnabled(monitor)) {
                        val vpn = findActiveVpnUpstream(monitor)
                        if (vpn != null) {
                            lastActiveVpnNetwork = readField(vpn, "network") as? Network
                            return@intercept vpn
                        }
                    }
                }
                chain.proceed()
            })
            hooked++
        } else {
            missing.add("UpstreamNetworkMonitor#getCurrentPreferredUpstream")
        }

        // 2. 监听网络能力 / LinkProperties / 断开：VPN 启停时立刻触发上游重选
        val handleNetCap = runCatching {
            monitorCls.getDeclaredMethod("handleNetCap", Network::class.java, NetworkCapabilities::class.java)
        }.getOrNull()
        if (handleNetCap != null) {
            track(ctx.module.hook(handleNetCap).intercept { chain ->
                val result = chain.proceed()
                val monitor = chain.thisObject
                val caps = chain.args.getOrNull(1) as? NetworkCapabilities
                if (monitor != null && caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    ensureObserverAttached(monitor, ctx)
                    if (isVpnUpstreamEnabled(monitor)) {
                        notifyUpstreamSwitched(monitor, ctx, "vpn_caps_changed")
                    }
                }
                result
            })
            hooked++
        } else {
            missing.add("UpstreamNetworkMonitor#handleNetCap")
        }

        val handleLinkProp = runCatching {
            monitorCls.getDeclaredMethod("handleLinkProp", Network::class.java, LinkProperties::class.java)
        }.getOrNull()
        if (handleLinkProp != null) {
            track(ctx.module.hook(handleLinkProp).intercept { chain ->
                val result = chain.proceed()
                val monitor = chain.thisObject
                val network = chain.args.getOrNull(0) as? Network
                if (monitor != null && network != null && isNetworkVpnInMap(monitor, network)) {
                    ensureObserverAttached(monitor, ctx)
                    if (isVpnUpstreamEnabled(monitor)) {
                        notifyUpstreamSwitched(monitor, ctx, "vpn_link_changed")
                    }
                }
                result
            })
            hooked++
        } else {
            missing.add("UpstreamNetworkMonitor#handleLinkProp")
        }

        val handleLost = runCatching {
            monitorCls.getDeclaredMethod("handleLost", Network::class.java)
        }.getOrNull()
        if (handleLost != null) {
            track(ctx.module.hook(handleLost).intercept { chain ->
                val monitor = chain.thisObject
                val network = chain.args.getOrNull(0) as? Network
                val wasVpn = monitor != null && network != null &&
                    (network == lastActiveVpnNetwork || isNetworkVpnInMap(monitor, network))
                val result = chain.proceed()
                if (monitor != null && wasVpn) {
                    if (network == lastActiveVpnNetwork) lastActiveVpnNetwork = null
                    if (isVpnUpstreamEnabled(monitor)) {
                        notifyUpstreamSwitched(monitor, ctx, "vpn_lost")
                    }
                }
                result
            })
            hooked++
        } else {
            missing.add("UpstreamNetworkMonitor#handleLost")
        }

        // 3. 分流 VPN 未下发 0.0.0.0/0 路由时，兜底取 LinkProperties.interfaceName（如 tun0）
        val utilsCls = runCatching { Class.forName(CLS_INTERFACE_UTILS, false, cl) }.getOrNull()
        val getIfaces = utilsCls?.let {
            runCatching { it.getDeclaredMethod("getTetheringInterfaces", stateCls) }.getOrNull()
        }
        val ifaceSetCls = runCatching { Class.forName(CLS_INTERFACE_SET, false, cl) }.getOrNull()
        if (getIfaces != null && ifaceSetCls != null) {
            track(ctx.module.hook(getIfaces).intercept { chain ->
                val result = chain.proceed()
                if (result != null) return@intercept result
                val state = chain.args.getOrNull(0) ?: return@intercept null
                val fallback = VpnHotspot.fallbackVpnInterfaceName(
                    isVpn = isVpnUpstreamState(state),
                    linkInterfaceName = (readField(state, "linkProperties") as? LinkProperties)?.interfaceName,
                ) ?: return@intercept null
                runCatching {
                    ifaceSetCls.getConstructor(String::class.java, String::class.java).newInstance(fallback, null)
                }.onSuccess {
                    ctx.log(Log.INFO, "$TAG: 分流 VPN 兜底使用接口 $fallback")
                }.getOrNull()
            })
            hooked++
        } else {
            missing.add("TetheringInterfaceUtils#getTetheringInterfaces")
        }

        // 4. VPN 上游时跳过 BPF offload（自动清理旧规则，改走内核软件转发）
        hookSkipOffloadForVpn(ctx, cl, CLS_BPF_COORDINATOR, stateCls, "BpfCoordinator", missing)
            .let { if (it) hooked++ }

        // 5. VPN 上游时跳过硬件 offload
        hookSkipOffloadForVpn(ctx, cl, CLS_OFFLOAD_WRAPPER, stateCls, "OffloadWrapper", missing)
            .let { if (it) hooked++ }

        return InstallReport(hooked, missing)
    }

    override fun uninstall() {
        val entries = synchronized(observedMonitors) { observedMonitors.entries.toList() }
        observedMonitors.clear()
        val ctx = hookCtx
        for ((monitor, pair) in entries) {
            val (ctxRef, observer) = pair
            runCatching { ctxRef.get()?.contentResolver?.unregisterContentObserver(observer) }
            if (ctx != null) {
                runCatching { notifyUpstreamSwitched(monitor, ctx, "feature_uninstalled") }
            }
        }
        lastActiveVpnNetwork = null
        hookCtx = null
        super.uninstall()
    }

    /**
     * TetheringNext 自己的 ClassLoader；它还没加载时返回 null，等下一次包回调再试。
     *
     * 本进程由 NetworkStack 与 TetheringNext 共用。进程启动时每个包各回调一次，总会轮到对的那个；
     * 热重载不重放包回调，[given] 只会是 NetworkStack 的，得按包名去找。
     */
    private fun tetheringClassLoader(given: ClassLoader): ClassLoader? =
        sequenceOf({ given }, { LoadedPackageCompat.classLoader(ScopeTarget.NETWORK_STACK_TETHERING.packageName) })
            .mapNotNull { it() }
            .firstOrNull { cl -> runCatching { Class.forName(CLS_UPSTREAM_MONITOR, false, cl) }.isSuccess }

    private fun hookSkipOffloadForVpn(
        ctx: HookContext,
        cl: ClassLoader,
        className: String,
        stateCls: Class<*>,
        label: String,
        missing: MutableList<String>,
    ): Boolean {
        val targetCls = runCatching { Class.forName(className, false, cl) }.getOrNull()
        val method: Method? = targetCls?.let {
            runCatching { it.getDeclaredMethod("updateUpstreamNetworkState", stateCls) }.getOrNull()
        }
        if (method == null) {
            missing.add("$label#updateUpstreamNetworkState")
            return false
        }
        track(ctx.module.hook(method).intercept { chain ->
            val state = chain.args.getOrNull(0)
            if (state != null && isVpnUpstreamState(state)) {
                val nextArgs = chain.args.toMutableList()
                nextArgs[0] = null
                return@intercept chain.proceed(nextArgs.toTypedArray())
            }
            chain.proceed()
        })
        return true
    }

    private fun ensureObserverAttached(monitor: Any, ctx: HookContext) {
        if (observedMonitors.containsKey(monitor)) return
        val context = readField(monitor, "mContext") as? Context ?: return
        val handler = readField(monitor, "mHandler") as? Handler ?: return
        val monitorRef = WeakReference(monitor)
        val observer = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean) {
                val m = monitorRef.get() ?: return
                val enabled = isVpnUpstreamEnabled(m)
                ctx.log(Log.INFO, "$TAG: 监听到热点 VPN 开关变更 enabled=$enabled")
                notifyUpstreamSwitched(m, ctx, "setting_changed")
            }
        }
        val uri = Settings.Global.getUriFor(VpnHotspot.SETTING_ALLOW_VPN_UPSTREAMS)
        val registered = runCatching {
            context.contentResolver.registerContentObserver(uri, false, observer)
            true
        }.getOrDefault(false)
        if (registered) {
            observedMonitors[monitor] = WeakReference(context) to observer
            ctx.log(Log.INFO, "$TAG: 已绑定 UpstreamNetworkMonitor 设置监听")
        }
    }

    private fun notifyUpstreamSwitched(monitor: Any, ctx: HookContext, reason: String) {
        val handler = readField(monitor, "mHandler") as? Handler ?: return
        handler.post {
            runCatching {
                val listener = readField(monitor, "mEventListener") ?: return@runCatching
                val current = monitor.javaClass.getDeclaredMethod("getCurrentPreferredUpstream")
                    .apply { isAccessible = true }
                    .invoke(monitor)
                listener.javaClass.getMethod("onUpstreamEvent", Int::class.javaPrimitiveType, Any::class.java)
                    .invoke(listener, VpnHotspot.EVENT_DEFAULT_SWITCHED, current)
                ctx.log(Log.INFO, "$TAG: 已触发上游重选 reason=$reason vpn=${current != null && isVpnUpstreamState(current)}")
            }.onFailure {
                ctx.log(Log.WARN, "$TAG: 触发上游重选失败 reason=$reason", it)
            }
        }
    }

    private fun isVpnUpstreamEnabled(monitor: Any): Boolean {
        val featureOn = HookRegistry.prefs().isEnabled(Catalog.VPN_HOTSPOT)
        val context = readField(monitor, "mContext") as? Context ?: return false
        val setting = runCatching {
            Settings.Global.getInt(context.contentResolver, VpnHotspot.SETTING_ALLOW_VPN_UPSTREAMS, 0)
        }.getOrDefault(0)
        return VpnHotspot.shouldUseVpnUpstream(featureOn, setting)
    }

    private fun findActiveVpnUpstream(monitor: Any): Any? {
        val map = readField(monitor, "mNetworkMap") as? Map<*, *> ?: return null
        for (state in map.values) {
            if (state == null) continue
            if (!isVpnUpstreamState(state)) continue
            val lp = readField(state, "linkProperties") as? LinkProperties ?: continue
            if (!lp.interfaceName.isNullOrBlank()) return state
        }
        return null
    }

    private fun isNetworkVpnInMap(monitor: Any, network: Network): Boolean {
        val map = readField(monitor, "mNetworkMap") as? Map<*, *> ?: return false
        val state = map[network] ?: return false
        return isVpnUpstreamState(state)
    }

    private fun isVpnUpstreamState(state: Any): Boolean {
        val caps = readField(state, "networkCapabilities") as? NetworkCapabilities ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    }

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
}
