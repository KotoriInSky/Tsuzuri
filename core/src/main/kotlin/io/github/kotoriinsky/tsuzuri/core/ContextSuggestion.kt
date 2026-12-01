package io.github.kotoriinsky.tsuzuri.core

/** 原生胶囊中的场景建议标识与准入规则。 */
object ContextSuggestion {
    const val CUE_PREFIX = "tsuzuri.context."
    const val INSTALL = "context_install"
    const val MUSIC = "context_music"
    const val SCREEN_ON = "context_screen_on"
    const val BG_MUTE = "context_bg_mute"

    /** 多应用同时播音持续超过此时长再弹出建议，过滤瞬时提示音 / 切换衔接。 */
    const val BG_MUTE_CONFLICT_DEBOUNCE_MS = 600L

    /** 前台应用停止播音连续达到此时长后，自动恢复被临时静音的后台应用。 */
    const val BG_MUTE_RESTORE_SILENT_MS = 2500L

    /** 活跃媒体/游戏播放流摘要（供纯逻辑挑选与单测使用）。 */
    data class ActiveAudioStream(
        val uid: Int,
        val packageName: String,
        val usage: Int,
    )

    /** 仅关注媒体（USAGE_MEDIA=1）与游戏（USAGE_GAME=14）播放流，排除铃声、通知、导航语音与系统音效。 */
    fun isMediaOrGameUsage(usage: Int): Boolean = usage == 1 || usage == 14

    fun bgMuteTitle(applicationName: String): String = "暂停$applicationName"

    /**
     * 多声道同播冲突判定：前台应用正在播媒体/游戏，且存在另一个第三方后台应用也在播媒体/游戏时，
     * 返回应建议临时静音的后台播放流；否则返回 null。
     */
    fun pickBackgroundAudioToMute(
        activeStreams: List<ActiveAudioStream>,
        foregroundUid: Int,
        alreadyMutedUid: Int? = null,
    ): ActiveAudioStream? {
        if (foregroundUid < 10_000) return null
        val mediaStreams = activeStreams.filter { isMediaOrGameUsage(it.usage) }
        if (mediaStreams.none { it.uid == foregroundUid }) return null
        return mediaStreams.firstOrNull {
            it.uid >= 10_000 &&
                it.uid != foregroundUid &&
                it.uid != alreadyMutedUid &&
                it.packageName.isNotBlank()
        }
    }

    /**
     * 临时静音自动恢复判定：
     *  1. 息屏或锁屏；
     *  2. 用户切回被静音的应用本身；
     *  3. 前台应用停止播音连续达到 [BG_MUTE_RESTORE_SILENT_MS]。
     */
    fun shouldAutoRestoreBgMute(
        fgPlaying: Boolean,
        fgSilentForMs: Long,
        foregroundPkg: String?,
        mutedPkg: String,
        interactive: Boolean,
        locked: Boolean,
    ): Boolean {
        if (!interactive || locked) return true
        if (mutedPkg.isNotBlank() && foregroundPkg == mutedPkg) return true
        if (!fgPlaying && fgSilentForMs >= BG_MUTE_RESTORE_SILENT_MS) return true
        return false
    }

    fun ownsCue(id: String) = id.startsWith(CUE_PREFIX)

    /** 连接耳机时认作「听」的应用：音乐、本地播放器、播客与有声书。顺序即会话命中时的优先级。 */
    val LISTEN_APPS = listOf(
        "com.netease.cloudmusic", "com.tencent.qqmusic", "com.miui.player", "com.luna.music",
        "com.kugou.android", "cn.kuwo.player", "cmccwm.mobilemusic",
        "com.spotify.music", "com.apple.android.music", "com.google.android.apps.youtube.music",
        "com.amazon.mp3", "com.aspiro.tidal", "deezer.android.app", "com.soundcloud.android", "com.qobuz.music",
        "com.salt.music", "com.hiby.music", "com.maxmpz.audioplayer", "in.krosbits.musicolet",
        "com.neutroncode.mp", "com.fiio.music", "com.foobar2000.foobar2000",
        "com.ximalaya.ting.android", "app.podcast.cosmos", "fm.qingting.qtradio", "com.yuezhan.lrts",
        "com.miui.fm", "com.shinyv.cnr", "au.com.shiftyjelly.pocketcasts",
    )

    /** 先认正在播放/暂停的白名单会话，否则沿用小爱按使用排行给出的音乐类候选；都不可启动就不建议。 */
    fun pickListenApp(sessions: List<String>, predicted: String, launchable: (String) -> Boolean): String? =
        sessions.firstOrNull { it in LISTEN_APPS && launchable(it) }
            ?: predicted.takeIf { it.isNotBlank() && launchable(it) }

    fun shouldSuggestInstall(replacing: Boolean, launchable: Boolean) = !replacing && launchable

    const val LISTEN_PICKER_TITLE = "选择收听应用"

    /** 长按胶囊拉起「打开方式」时的标记；IntentResolver 只对带它的请求过滤并屏蔽偏好写入。 */
    const val EXTRA_LISTEN_PICK = "io.github.kotoriinsky.tsuzuri.extra.LISTEN_PICK"

    fun openTitle(applicationName: String) = "打开$applicationName"

    fun isDimTouch(group: Int, event: Int, summary: Int) = group == 0 && event == 2 && summary and 2 != 0

    fun keepScreenOn(source: String, foreground: String?, interactive: Boolean, locked: Boolean) =
        source.isNotBlank() && source == foreground && interactive && !locked

    fun acceptScreenOnStop(senderUid: Int, systemUiUid: Int, active: Boolean) =
        active && systemUiUid >= 0 && senderUid == systemUiUid
}
