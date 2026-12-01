package io.github.kotoriinsky.tsuzuri.core

/**
 * 原生 Android VPN 热点共享（Allow clients to use VPNs）的共享契约与纯逻辑。
 *
 * 架构分工：
 *  - `com.android.settings`（`MiuiTetherSettings`）：在「个人热点」常规分类下注入原生风格开关，
 *    读写 `Settings.Global` 的 [SETTING_ALLOW_VPN_UPSTREAMS]（默认 0 关闭）。
 *  - `com.android.networkstack.tethering`（`com.android.networkstack.process`）：
 *    当模块总开关开启且 [SETTING_ALLOW_VPN_UPSTREAMS] == 1 时，将活跃 `TRANSPORT_VPN`
 *    作为热点首选上游，并在 VPN 上游期间绕过硬件 / BPF offload 以走内核软件转发。
 */
object VpnHotspot {

    /**
     * `Settings.Global` 键名，沿用 LineageOS / CalyxOS 等社区 AOSP 事实标准。
     * `0` = 关闭（默认），`1` = 允许热点客户端使用本机 VPN。
     */
    const val SETTING_ALLOW_VPN_UPSTREAMS = "tether_allow_vpn_upstreams"

    /** 注入到 `MiuiTetherSettings` 中的 Preference key。 */
    const val PREF_KEY_SETTINGS_SWITCH = "tsuzuri_allow_vpn_upstreams"

    /** `TetheringNext` 实际承载进程名（不同于 APK 包名 `com.android.networkstack.tethering`）。 */
    const val TETHERING_PROCESS_NAME = "com.android.networkstack.process"

    /** `UpstreamNetworkMonitor.EVENT_DEFAULT_SWITCHED` 常量值，用于主动触发上游重选。 */
    const val EVENT_DEFAULT_SWITCHED = 4

    /** 判断进程名是否属于 TetheringNext 宿主。 */
    fun supportsTetheringProcess(processName: String): Boolean =
        processName == TETHERING_PROCESS_NAME ||
            processName == ScopeTarget.NETWORK_STACK_TETHERING.packageName

    /** 是否应将活跃 VPN 作为热点上游。模块总开关关闭时一律返回 false，保证关态零干预。 */
    fun shouldUseVpnUpstream(featureEnabled: Boolean, settingValue: Int): Boolean =
        featureEnabled && settingValue == 1

    /**
     * 当 `TetheringInterfaceUtils.getTetheringInterfaces` 按默认路由找不到接口时
     * （例如分流 VPN 未下发 `0.0.0.0/0`），兜底使用 VPN 的 `LinkProperties.interfaceName`。
     */
    fun fallbackVpnInterfaceName(isVpn: Boolean, linkInterfaceName: String?): String? {
        if (!isVpn) return null
        val trimmed = linkInterfaceName?.trim().orEmpty()
        return trimmed.ifEmpty { null }
    }
}
