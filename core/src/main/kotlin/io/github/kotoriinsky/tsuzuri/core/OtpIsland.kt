package io.github.kotoriinsky.tsuzuri.core

/**
 * 验证码超级岛（`otp_island`）的纯 Kotlin 提取引擎与共享契约。
 *
 * 从短信、邮件、银行/办公 App 等任意通知中提取中英文一次性验证码，
 * 支持收到即自动复制、上岛展示与复制/清除后自动划掉原通知。
 */
object OtpIsland {

    const val KEY = "otp_island"
    const val PREF_AUTO_COPY = "auto_copy"
    const val PREF_DISMISS_ORIGIN = "dismiss_origin"
    const val PREF_TIMEOUT_SEC = "timeout_sec"

    const val DEFAULT_AUTO_COPY = true
    const val DEFAULT_DISMISS_ORIGIN = true
    const val DEFAULT_TIMEOUT_SEC = 60f
    const val MIN_TIMEOUT_SEC = 15f
    const val MAX_TIMEOUT_SEC = 180f

    /** 忽略的自身与系统进程包名。 */
    private val IGNORED_PACKAGES = setOf(
        "com.android.systemui",
        "io.github.kotoriinsky.tsuzuri",
    )

    /** 中文验证码上下文关键词（强语义，避免普通数字误报）。 */
    private val ZH_TRIGGER = Regex(
        "验证码|动态码|校验码|确认码|安全码|登录码|认证码|授权码|口令码|动态口令|一次性密码|提取码(?!.*快递)",
    )

    /** 英文验证码上下文关键词（词边界忽略大小写）。 */
    private val EN_TRIGGER = Regex(
        "(?i)\\b(?:verification\\s+code|security\\s+code|login\\s+code|sign[-\\s]?in\\s+code|auth(?:entication)?\\s+code|confirm(?:ation)?\\s+code|passcode|one[-\\s]?time(?:\\s+code|\\s+password)?|otp|2fa|pin\\s+code)\\b|(?i)\\bcode\\s*(?:is|:)",
    )

    /** 干扰片段清洗：URL、邮箱、日期、时间、金额、11 位手机号。 */
    private val NOISE_PATTERNS = listOf(
        Regex("https?://\\S+"),
        Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}"),
        Regex("\\b20\\d{2}[-/.年]\\d{1,2}[-/.月]\\d{1,2}[日号]?"),
        Regex("\\b\\d{1,2}:\\d{2}(?::\\d{2})?\\b"),
        Regex("[¥￥$€£]\\s*\\d+(?:\\.\\d+)?|\\d+(?:\\.\\d+)?\\s*(?:元|块|分钟|小时|秒|天|GB|MB|KB|%)"),
        Regex("(?<!\\d)1[3-9]\\d{9}(?!\\d)"),
    )

    /** 短信/通知头部常见签名：【支付宝】、[GitHub]。 */
    private val SIGNATURE_REGEX = Regex("【([^】]{1,16})】|\\[([^\\]]{1,20})\\]")

    /** 纯数字验证码：4-8 位，或 3+3 分隔（如 123-456 / 123 456）。 */
    private val DIGIT_CODE_REGEX = Regex("(?<![A-Za-z0-9])(?:(\\d{3})[-\\s](\\d{3})|(\\d{4,8}))(?![A-Za-z0-9])")

    /** 紧跟触发词后的 4-8 位字母数字混合码（必须同时含字母和数字）。 */
    private val ALNUM_AFTER_TRIGGER_REGEX = Regex(
        "(?i)(?:验证码|动态码|校验码|确认码|安全码|登录码|认证码|授权码|code|otp|passcode)\\s*(?:为|是|:|：|is)?\\s*[【\\[\"'`]?([A-Za-z0-9]{4,8})[】\\]\"'`]?",
    )

    data class OtpMatch(
        val code: String,
        val sender: String,
        val packageName: String,
    )

    fun extract(
        packageName: String,
        title: String?,
        text: String?,
        subText: String? = null,
        appLabel: String? = null,
        isOngoing: Boolean = false,
        isGroupSummary: Boolean = false,
        hasExistingFocus: Boolean = false,
    ): OtpMatch? {
        if (packageName.isBlank() || packageName in IGNORED_PACKAGES) return null
        if (isOngoing || isGroupSummary || hasExistingFocus) return null

        val rawParts = listOfNotNull(title?.trim(), text?.trim(), subText?.trim()).filter { it.isNotEmpty() }
        if (rawParts.isEmpty()) return null
        val combined = rawParts.joinToString("\n")

        val triggerMatch = ZH_TRIGGER.find(combined) ?: EN_TRIGGER.find(combined) ?: return null

        val sanitized = sanitizeNoise(combined)
        val triggerPos = (ZH_TRIGGER.find(sanitized) ?: EN_TRIGGER.find(sanitized))?.range?.first
            ?: triggerMatch.range.first

        val code = findBestCode(sanitized, triggerPos) ?: return null
        val sender = resolveSender(combined, title, appLabel)
        return OtpMatch(code = code, sender = sender, packageName = packageName)
    }

    private fun sanitizeNoise(input: String): String {
        var out = input
        for (p in NOISE_PATTERNS) {
            out = p.replace(out) { m -> " ".repeat(m.value.length) }
        }
        return out
    }

    private fun findBestCode(sanitized: String, triggerPos: Int): String? {
        // 1. 优先在纯数字候选中选距离触发词最近的（6 位 > 4 位 > 其他，且必须在触发词前后 48 字符内）
        val candidates = DIGIT_CODE_REGEX.findAll(sanitized).mapNotNull { m ->
            val raw = if (m.groupValues[1].isNotEmpty() && m.groupValues[2].isNotEmpty()) {
                m.groupValues[1] + m.groupValues[2]
            } else {
                m.groupValues[3]
            }
            if (raw.length !in 4..8) return@mapNotNull null
            // 排除明显年份（如 2025 / 2026）
            if (raw.length == 4 && (raw.startsWith("19") || raw.startsWith("20"))) return@mapNotNull null
            val dist = kotlin.math.abs(m.range.first - triggerPos)
            if (dist > 64) return@mapNotNull null
            Triple(raw, dist, m.range.first >= triggerPos)
        }.toList()

        if (candidates.isNotEmpty()) {
            // 优先选在触发词之后、距离最近的，同距离偏爱 6 位码
            return candidates.minWith(
                compareBy<Triple<String, Int, Boolean>>(
                    { it.second > 32 },
                    { !it.third },
                    { it.second },
                    { it.first.length != 6 },
                ),
            ).first
        }

        // 2. 兜底：紧跟触发词后的 4-8 位字母数字混合码（必须同时含字母和数字）
        val alnum = ALNUM_AFTER_TRIGGER_REGEX.find(sanitized)?.groupValues?.getOrNull(1)
        if (alnum != null && alnum.any { it.isDigit() } && alnum.any { it.isLetter() }) {
            return alnum
        }
        return null
    }

    private fun resolveSender(combined: String, title: String?, appLabel: String?): String {
        val sig = SIGNATURE_REGEX.find(combined)?.let { m ->
            m.groupValues[1].ifEmpty { m.groupValues[2] }.trim()
        }
        if (!sig.isNullOrBlank()) return sig.take(12)

        val cleanTitle = title?.trim().orEmpty()
        // 过滤纯手机号/短号发件人标题，改用应用名更可读
        if (cleanTitle.isNotEmpty() && !cleanTitle.all { it.isDigit() || it == '+' || it == '-' || it == ' ' }) {
            return cleanTitle.take(12)
        }
        val cleanApp = appLabel?.trim().orEmpty()
        if (cleanApp.isNotEmpty()) return cleanApp.take(12)
        return "验证码"
    }
}
