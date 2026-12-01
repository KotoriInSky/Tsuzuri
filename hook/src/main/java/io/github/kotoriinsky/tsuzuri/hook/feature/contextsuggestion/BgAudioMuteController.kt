package io.github.kotoriinsky.tsuzuri.hook.feature.contextsuggestion

import android.app.BroadcastOptions
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.Icon
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import io.github.kotoriinsky.tsuzuri.core.Catalog
import io.github.kotoriinsky.tsuzuri.core.ContextSuggestion
import io.github.kotoriinsky.tsuzuri.hook.Feature
import io.github.kotoriinsky.tsuzuri.hook.HookContext
import io.github.kotoriinsky.tsuzuri.hook.InstallReport
import io.github.kotoriinsky.tsuzuri.hook.feature.gesture.SystemUiEnv
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * 多声道同时播放时「临时静音后台播放」的 SystemUI 侧控制器（[Catalog.CONTEXT_BG_MUTE]）：
 *  1. 监听 [AudioManager.AudioPlaybackCallback]，当检测到前台应用与后台第三方应用同时播放媒体/游戏音频，
 *     且持续超过 [ContextSuggestion.BG_MUTE_CONFLICT_DEBOUNCE_MS] 时，通知小爱引擎弹出建议胶囊；
 *  2. 用户点击胶囊后，通过 `AudioPlaybackConfiguration#getPlayerProxy#setVolume(0f)` 按 UID 临时压低后台应用播放流
 *     （不写系统持久化音量表，不中断后台播放进度），并在超级岛展示可一键恢复的状态；
 *  3. 当当前前台应用连续停止播音达 [ContextSuggestion.BG_MUTE_RESTORE_SILENT_MS]、用户切回被静音应用、
 *     息屏/锁屏、点击超级岛「恢复」或模块关闭/卸载时，自动恢复后台应用声音为 `1.0f`。
 */
internal object BgAudioMuteController : Feature(Catalog.require(Catalog.CONTEXT_BG_MUTE)) {

    const val ACTION_CONFLICT = "io.github.kotoriinsky.tsuzuri.action.BG_AUDIO_CONFLICT"
    const val ACTION_CANCEL = "io.github.kotoriinsky.tsuzuri.action.BG_AUDIO_CANCEL"
    const val ACTION_MUTE = "io.github.kotoriinsky.tsuzuri.action.BG_AUDIO_MUTE"

    const val EXTRA_BG_UID = "bg_uid"
    const val EXTRA_BG_PKG = "bg_pkg"
    const val EXTRA_BG_LABEL = "bg_label"
    const val EXTRA_FG_UID = "fg_uid"
    const val EXTRA_FG_PKG = "fg_pkg"

    private const val TAG = "FP-BgAudioMute"
    private const val AI_ENGINE_PKG = "com.xiaomi.aicr"
    private const val CHANNEL = "tsuzuri_bg_mute"
    private const val ISLAND_ID = 0x545305
    private const val ACTION_RESTORE = "io.github.kotoriinsky.tsuzuri.action.BG_AUDIO_RESTORE"
    private const val RESTORE_KEY = "miui.focus.action_bg_mute_restore"
    private const val PIC_MUTE = "bg_mute_icon"
    private const val PIC_RESTORE = "bg_mute_restore"
    private const val PLAYER_STATE_STARTED = 2
    private const val MONITOR_INTERVAL_MS = 500L

    private val main = Handler(Looper.getMainLooper())
    private val uidPkgCache = ConcurrentHashMap<Int, String>()

    @Volatile private var hostContext: Context? = null
    @Volatile private var audioManager: AudioManager? = null
    @Volatile private var hookCtx: HookContext? = null

    private var playbackCallback: AudioManager.AudioPlaybackCallback? = null
    private var muteReceiver: BroadcastReceiver? = null
    private var internalReceiver: BroadcastReceiver? = null

    /** 待防抖确认的冲突候选（fgUid -> bgUid）。 */
    private var pendingConflictKey: Pair<Int, Int>? = null
    private var pendingConflictTask: Runnable? = null

    /** 当前这轮冲突已经弹过建议的组合，避免重复打扰；冲突结束时清除。 */
    private var lastSuggestedPair: Pair<Int, Int>? = null

    /** 当前已临时静音的后台状态。 */
    @Volatile private var mutedBgUid: Int = -1
    @Volatile private var mutedBgPkg: String? = null
    @Volatile private var mutedBgLabel: String? = null
    @Volatile private var activeFgUid: Int = -1
    @Volatile private var fgSilentSinceMs: Long = 0L

    override val installId: String get() = "${spec.key}:sysui"

    override fun supportsProcess(processName: String, isSystemServer: Boolean): Boolean =
        !isSystemServer && processName == "com.android.systemui"

    override fun install(ctx: HookContext): InstallReport {
        if (playbackCallback != null) return InstallReport(1)
        val host = SystemUiEnv.context() ?: return InstallReport(0, notes = listOf("系统界面尚未就绪"))
        val am = host.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return InstallReport(0, notes = listOf("AudioManager 不可用"))
        val engineUid = runCatching { host.packageManager.getApplicationInfo(AI_ENGINE_PKG, 0).uid }.getOrNull()
            ?: return InstallReport(0, notes = listOf("小爱引擎不可用"))

        hostContext = host
        audioManager = am
        hookCtx = ctx

        val cb = object : AudioManager.AudioPlaybackCallback() {
            override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
                val snapshot = configs?.toList().orEmpty()
                main.post { onPlaybackUpdated(snapshot) }
            }
        }
        runCatching {
            am.registerAudioPlaybackCallback(cb, main)
            playbackCallback = cb
        }.getOrElse {
            return InstallReport(0, notes = listOf("注册 AudioPlaybackCallback 失败：${it.javaClass.simpleName}"))
        }

        val muteRecv = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (sentFromUid != engineUid) return
                val bgUid = intent.getIntExtra(EXTRA_BG_UID, -1)
                val bgPkg = intent.getStringExtra(EXTRA_BG_PKG).orEmpty()
                val bgLabel = intent.getStringExtra(EXTRA_BG_LABEL).orEmpty()
                val fgUid = intent.getIntExtra(EXTRA_FG_UID, -1)
                if (bgUid >= 10_000 && bgPkg.isNotBlank() && fgUid >= 10_000) {
                    main.post { activateMute(bgUid, bgPkg, bgLabel.ifBlank { bgPkg }, fgUid) }
                }
            }
        }
        runCatching {
            host.registerReceiver(muteRecv, IntentFilter(ACTION_MUTE), Context.RECEIVER_EXPORTED)
            muteReceiver = muteRecv
        }.getOrElse {
            uninstall()
            return InstallReport(0, notes = listOf("注册静音请求接收器失败：${it.javaClass.simpleName}"))
        }

        val intRecv = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    ACTION_RESTORE -> main.post { restoreMute("用户点击恢复") }
                    Intent.ACTION_SCREEN_OFF -> main.post {
                        cancelPendingSuggestion(dismissCapsule = true)
                        restoreMute("息屏自动恢复")
                    }
                }
            }
        }
        runCatching {
            val filter = IntentFilter().apply {
                addAction(ACTION_RESTORE)
                addAction(Intent.ACTION_SCREEN_OFF)
            }
            host.registerReceiver(intRecv, filter, Context.RECEIVER_NOT_EXPORTED)
            internalReceiver = intRecv
        }.getOrElse {
            uninstall()
            return InstallReport(0, notes = listOf("注册内部恢复接收器失败：${it.javaClass.simpleName}"))
        }

        ctx.log(Log.INFO, "[$TAG] SystemUI 后台音频静音监听已挂载")
        return InstallReport(1, notes = listOf("playbackCallback=1"))
    }

    private fun onPlaybackUpdated(configs: List<AudioPlaybackConfiguration>) {
        val host = hostContext ?: return

        // 1. 已处于临时静音期间：确保该 UID 新建或重连的播放器立即保持静音，并同步前台播音状态
        val curMutedUid = mutedBgUid
        if (curMutedUid >= 10_000) {
            for (apc in configs) {
                if (clientUidOf(apc) == curMutedUid) {
                    setPlaybackVolume(apc, 0f)
                }
            }
            checkRestoreNow(configs)
            return
        }

        // 2. 未处于静音期间：检测是否存在「前台 + 后台」多声道同时播音冲突
        val power = host.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val keyguard = host.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (power?.isInteractive != true || keyguard?.isKeyguardLocked == true) {
            cancelPendingSuggestion(dismissCapsule = true)
            lastSuggestedPair = null
            return
        }

        val fgPkg = SystemUiEnv.foregroundPackage()
        if (fgPkg.isNullOrBlank()) {
            cancelPendingSuggestion(dismissCapsule = false)
            return
        }
        val fgUid = runCatching { host.packageManager.getApplicationInfo(fgPkg, 0).uid }.getOrDefault(-1)
        val streams = extractStartedStreams(host, configs)
        val bgStream = ContextSuggestion.pickBackgroundAudioToMute(streams, fgUid, alreadyMutedUid = null)
        if (bgStream == null) {
            cancelPendingSuggestion(dismissCapsule = true)
            lastSuggestedPair = null
            return
        }

        val pair = fgUid to bgStream.uid
        if (pair == lastSuggestedPair || pair == pendingConflictKey) return

        cancelPendingSuggestion(dismissCapsule = false)
        pendingConflictKey = pair
        val task = Runnable {
            pendingConflictTask = null
            pendingConflictKey = null
            if (mutedBgUid >= 10_000) return@Runnable
            val latest = runCatching { audioManager?.activePlaybackConfigurations }.getOrNull().orEmpty()
            val latestFgPkg = SystemUiEnv.foregroundPackage() ?: return@Runnable
            val latestFgUid = runCatching { host.packageManager.getApplicationInfo(latestFgPkg, 0).uid }.getOrDefault(-1)
            val confirmed = ContextSuggestion.pickBackgroundAudioToMute(
                extractStartedStreams(host, latest),
                latestFgUid,
                alreadyMutedUid = null,
            ) ?: return@Runnable
            if (confirmed.uid != bgStream.uid || latestFgUid != fgUid) return@Runnable

            lastSuggestedPair = pair
            val bgLabel = appLabelOf(host, confirmed.packageName)
            sendConflictBroadcast(host, confirmed.uid, confirmed.packageName, bgLabel, latestFgUid, latestFgPkg)
        }
        pendingConflictTask = task
        main.postDelayed(task, ContextSuggestion.BG_MUTE_CONFLICT_DEBOUNCE_MS)
    }

    private fun activateMute(bgUid: Int, bgPkg: String, bgLabel: String, fgUid: Int) {
        val host = hostContext ?: return
        cancelPendingSuggestion(dismissCapsule = false)
        if (mutedBgUid >= 10_000 && mutedBgUid != bgUid) {
            applyUidVolume(mutedBgUid, 1.0f)
        }
        mutedBgUid = bgUid
        mutedBgPkg = bgPkg
        mutedBgLabel = bgLabel
        activeFgUid = fgUid
        fgSilentSinceMs = 0L

        applyUidVolume(bgUid, 0f)
        showIsland(host, bgLabel)
        main.removeCallbacks(restoreMonitor)
        main.postDelayed(restoreMonitor, MONITOR_INTERVAL_MS)
        hookCtx?.log(Log.INFO, "[$TAG] 已临时静音后台应用：$bgLabel ($bgPkg, uid=$bgUid), fgUid=$fgUid")
    }

    private val restoreMonitor = object : Runnable {
        override fun run() {
            if (mutedBgUid < 10_000) return
            val configs = runCatching { audioManager?.activePlaybackConfigurations }.getOrNull().orEmpty()
            if (!checkRestoreNow(configs)) {
                main.postDelayed(this, MONITOR_INTERVAL_MS)
            }
        }
    }

    /** 检查是否满足自动恢复条件；若已恢复则返回 true。 */
    private fun checkRestoreNow(configs: List<AudioPlaybackConfiguration>): Boolean {
        val host = hostContext ?: return false
        val mPkg = mutedBgPkg ?: return false
        val fgUid = activeFgUid
        if (mutedBgUid < 10_000 || fgUid < 10_000) return false

        val fgPlaying = configs.any { apc ->
            clientUidOf(apc) == fgUid &&
                isPlayerStarted(apc) &&
                ContextSuggestion.isMediaOrGameUsage(usageOf(apc))
        }
        val now = SystemClock.elapsedRealtime()
        if (fgPlaying) {
            fgSilentSinceMs = 0L
        } else if (fgSilentSinceMs == 0L) {
            fgSilentSinceMs = now
        }
        val silentMs = if (fgPlaying) 0L else (now - fgSilentSinceMs).coerceAtLeast(0L)

        val power = host.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val keyguard = host.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val shouldRestore = ContextSuggestion.shouldAutoRestoreBgMute(
            fgPlaying = fgPlaying,
            fgSilentForMs = silentMs,
            foregroundPkg = SystemUiEnv.foregroundPackage(),
            mutedPkg = mPkg,
            interactive = power?.isInteractive == true,
            locked = keyguard?.isKeyguardLocked == true,
        )
        if (shouldRestore) {
            restoreMute("自动恢复(fgPlaying=$fgPlaying silentMs=$silentMs)")
            return true
        }
        return false
    }

    private fun restoreMute(reason: String) {
        main.removeCallbacks(restoreMonitor)
        val uid = mutedBgUid
        val pkg = mutedBgPkg
        mutedBgUid = -1
        mutedBgPkg = null
        mutedBgLabel = null
        activeFgUid = -1
        fgSilentSinceMs = 0L
        lastSuggestedPair = null

        if (uid >= 10_000) {
            applyUidVolume(uid, 1.0f)
            hookCtx?.log(Log.INFO, "[$TAG] 已恢复后台应用声音：$pkg (uid=$uid) reason=$reason")
        }
        hostContext?.let { clearIsland(it) }
    }

    private fun cancelPendingSuggestion(dismissCapsule: Boolean) {
        pendingConflictTask?.let { main.removeCallbacks(it) }
        pendingConflictTask = null
        pendingConflictKey = null
        if (dismissCapsule) {
            val host = hostContext ?: return
            runCatching {
                host.sendBroadcast(
                    Intent(ACTION_CANCEL).setPackage(AI_ENGINE_PKG),
                    null,
                    BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle(),
                )
            }
        }
    }

    private fun sendConflictBroadcast(
        host: Context,
        bgUid: Int,
        bgPkg: String,
        bgLabel: String,
        fgUid: Int,
        fgPkg: String,
    ) {
        runCatching {
            val intent = Intent(ACTION_CONFLICT)
                .setPackage(AI_ENGINE_PKG)
                .putExtra(EXTRA_BG_UID, bgUid)
                .putExtra(EXTRA_BG_PKG, bgPkg)
                .putExtra(EXTRA_BG_LABEL, bgLabel)
                .putExtra(EXTRA_FG_UID, fgUid)
                .putExtra(EXTRA_FG_PKG, fgPkg)
            host.sendBroadcast(
                intent,
                null,
                BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle(),
            )
            hookCtx?.log(Log.INFO, "[$TAG] 发送后台静音建议：bg=$bgLabel($bgPkg) fg=$fgPkg")
        }.onFailure { t ->
            hookCtx?.log(Log.WARN, "[$TAG] 发送后台静音建议失败：${t.javaClass.simpleName}")
        }
    }

    private fun extractStartedStreams(
        context: Context,
        configs: List<AudioPlaybackConfiguration>,
    ): List<ContextSuggestion.ActiveAudioStream> {
        val result = ArrayList<ContextSuggestion.ActiveAudioStream>(configs.size)
        for (apc in configs) {
            if (!isPlayerStarted(apc)) continue
            val usage = usageOf(apc)
            if (!ContextSuggestion.isMediaOrGameUsage(usage)) continue
            val uid = clientUidOf(apc)
            if (uid < 10_000) continue
            val pkg = packageNameForUid(context, uid) ?: continue
            result.add(ContextSuggestion.ActiveAudioStream(uid = uid, packageName = pkg, usage = usage))
        }
        return result
    }

    private fun packageNameForUid(context: Context, uid: Int): String? {
        uidPkgCache[uid]?.let { return it }
        val pkg = runCatching { context.packageManager.getPackagesForUid(uid)?.firstOrNull() }.getOrNull()
        if (!pkg.isNullOrBlank()) {
            if (uidPkgCache.size > 128) uidPkgCache.clear()
            uidPkgCache[uid] = pkg
        }
        return pkg
    }

    private fun appLabelOf(context: Context, pkg: String): String = runCatching {
        val info = context.packageManager.getApplicationInfo(pkg, 0)
        context.packageManager.getApplicationLabel(info).toString().takeIf { it.isNotBlank() } ?: pkg
    }.getOrDefault(pkg)

    private fun applyUidVolume(uid: Int, volume: Float) {
        val configs = runCatching { audioManager?.activePlaybackConfigurations }.getOrNull() ?: return
        for (apc in configs) {
            if (clientUidOf(apc) == uid) {
                setPlaybackVolume(apc, volume)
            }
        }
    }

    private fun clientUidOf(apc: AudioPlaybackConfiguration): Int =
        runCatching { apc.javaClass.getMethod("getClientUid").invoke(apc) as? Int }.getOrNull() ?: -1

    private fun isPlayerStarted(apc: AudioPlaybackConfiguration): Boolean =
        (runCatching { apc.javaClass.getMethod("getPlayerState").invoke(apc) as? Int }.getOrNull() ?: -1) == PLAYER_STATE_STARTED

    private fun usageOf(apc: AudioPlaybackConfiguration): Int =
        runCatching { apc.audioAttributes.usage }.getOrDefault(-1)

    private fun setPlaybackVolume(apc: AudioPlaybackConfiguration, volume: Float) {
        runCatching {
            val proxy = apc.javaClass.getMethod("getPlayerProxy").invoke(apc) ?: return
            proxy.javaClass.getMethod("setVolume", Float::class.javaPrimitiveType).invoke(proxy, volume)
        }.onFailure { t ->
            hookCtx?.log(Log.WARN, "[$TAG] 设置播放流音量失败 volume=$volume：${t.javaClass.simpleName}")
        }
    }

    private fun showIsland(context: Context, appLabel: String) {
        runCatching {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "后台音频静音", NotificationManager.IMPORTANCE_LOW).apply {
                    setSound(null, null)
                    enableVibration(false)
                },
            )
            val icon = Icon.createWithBitmap(drawnMuteIcon())
            val title = "已静音$appLabel"
            val restoreIntent = Intent(ACTION_RESTORE).setPackage(context.packageName)
            val restorePi = PendingIntent.getBroadcast(
                context,
                ISLAND_ID,
                restoreIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )

            val picture = JSONObject().put("type", 1).put("pic", PIC_MUTE).put("picDark", PIC_MUTE)
            val param = JSONObject()
                .put("protocol", 1)
                .put("updatable", true)
                .put("enableFloat", true)
                .put("timeout", Int.MAX_VALUE)
                .put("isShowNotification", false)
                .put("islandFirstFloat", true)
                .put("business", "tsuzuri_bg_mute")
                .put("notifyId", "com.android.systemui.$CHANNEL")
                .put("content", title)
                .put("ticker", title)
                .put("aodTitle", title)
                .put("tickerPic", PIC_MUTE)
                .put("tickerPicDark", PIC_MUTE)
                .put("aodPic", PIC_MUTE)
                .put(
                    "param_island",
                    JSONObject()
                        .put("islandPriority", 1)
                        .put("islandTimeout", Int.MAX_VALUE)
                        .put("islandProperty", 2)
                        .put(
                            "bigIslandArea",
                            JSONObject()
                                .put(
                                    "imageTextInfoLeft",
                                    JSONObject()
                                        .put("type", 1)
                                        .put("picInfo", picture)
                                        .put("textInfo", JSONObject().put("title", "")),
                                )
                                .put("textInfo", JSONObject().put("title", "已静音")),
                        )
                        .put("smallIslandArea", JSONObject().put("picInfo", picture)),
                )
                .put(
                    "iconTextInfo",
                    JSONObject()
                        .put(
                            "animIconInfo",
                            JSONObject().put("type", 0).put("src", PIC_MUTE).put("srcDark", PIC_MUTE),
                        )
                        .put("title", title)
                        .put("content", "停播后自动恢复"),
                )
                .put(
                    "actions",
                    JSONArray().put(
                        JSONObject()
                            .put("type", 2)
                            .put("action", RESTORE_KEY)
                            .put("actionTitle", "恢复")
                            .put("actionIntentType", 2)
                            .put("actionIntent", restoreIntent.toUri(Intent.URI_INTENT_SCHEME)),
                    ),
                )

            val island = Notification.Builder(context, CHANNEL)
                .setSmallIcon(icon)
                .setContentTitle(title)
                .setOngoing(true)
                .setAutoCancel(false)
            island.extras.putBoolean("show_notification", false)
            island.extras.putString("miui.focus.param", JSONObject().put("param_v2", param).toString())
            island.extras.putBundle(
                "miui.focus.pics",
                Bundle().apply {
                    putParcelable(PIC_MUTE, icon)
                    putParcelable(PIC_RESTORE, icon)
                },
            )
            island.extras.putBundle(
                "miui.focus.actions",
                Bundle().apply {
                    putParcelable(RESTORE_KEY, Notification.Action.Builder(icon, "恢复", restorePi).build())
                },
            )
            manager.notify(ISLAND_ID, island.build())
        }.onFailure { t ->
            hookCtx?.log(Log.WARN, "[$TAG] 展示静音状态超级岛失败：${t.javaClass.simpleName}")
        }
    }

    private fun clearIsland(context: Context) {
        runCatching {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.cancel(ISLAND_ID)
        }
    }

    /** 简洁静音喇叭矢量图，用于超级岛图标。 */
    private fun drawnMuteIcon(): Bitmap {
        val bitmap = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(165, 132, 255)
            strokeWidth = 7f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            style = Paint.Style.STROKE
        }
        val body = android.graphics.Path().apply {
            moveTo(22f, 38f)
            lineTo(36f, 38f)
            lineTo(54f, 22f)
            lineTo(54f, 74f)
            lineTo(36f, 58f)
            lineTo(22f, 58f)
            close()
        }
        canvas.drawPath(body, paint)
        canvas.drawLine(64f, 36f, 82f, 60f, paint)
        canvas.drawLine(82f, 36f, 64f, 60f, paint)
        return bitmap
    }

    override fun uninstall() {
        main.removeCallbacksAndMessages(null)
        restoreMute("模块卸载/关闭")
        playbackCallback?.let { cb -> runCatching { audioManager?.unregisterAudioPlaybackCallback(cb) } }
        playbackCallback = null
        val host = hostContext
        muteReceiver?.let { r -> if (host != null) runCatching { host.unregisterReceiver(r) } }
        muteReceiver = null
        internalReceiver?.let { r -> if (host != null) runCatching { host.unregisterReceiver(r) } }
        internalReceiver = null
        uidPkgCache.clear()
        hostContext = null
        audioManager = null
        hookCtx = null
        super.uninstall()
    }
}
