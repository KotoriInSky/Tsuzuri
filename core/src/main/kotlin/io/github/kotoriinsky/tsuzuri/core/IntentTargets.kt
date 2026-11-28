package io.github.kotoriinsky.tsuzuri.core

/**
 * 老式快捷方式创建器（`ACTION_CREATE_SHORTCUT`）回传的带参数 Intent 条目。
 *
 * ## 存储格式
 *
 * ```
 * intent:<hostPkg>|<label>|intent:#Intent;...;end
 * ```
 *
 * - 前缀 `intent:` 与 `link:`、`activity:`、`action:`、纯包名、`包名/id` 互斥，
 *   因为合法包名与其它前缀均不以 `intent:` 开头；
 * - `<hostPkg>` 与 `<label>` 可选，均通过清洗去掉 `|` 与换行；
 * - `<intentUri>` 为 `Intent.toUri(Intent.URI_INTENT_SCHEME)` 产物（以 `intent:` 开头、`#Intent;` 起段、`;end` 结尾）；
 * - 图标直接沿用 `<hostPkg>`（或从 `component=`/`package=` 提取的包名），无缝复用现有应用图标、图标包与单项覆盖。
 *
 * ## 安全边界
 *
 * 与 [LinkTargets] 分离：用户手填链接仍走 [LinkTargets] 严格禁止显式组件；
 * 本类型只承接 `ACTION_CREATE_SHORTCUT` 回调产生的条目，但启动前仍强制校验长度、
 * 禁止换行/控制字符、禁止 `file:` / `javascript:` / `data:` / `blob:` 等非应用 scheme，
 * 且启动层必须剥离 `FLAG_GRANT_*_URI_PERMISSION`。
 */
object IntentTargets {

    const val PREFIX = "intent:"

    /** 与 [LinkTargets.MAX_LENGTH] 一致，防止异常回调撑爆配置。 */
    const val MAX_LENGTH = 1024

    private const val MAX_LABEL_LENGTH = 48

    private val UNSAFE_SCHEMES = setOf("file", "data", "javascript", "blob")

    enum class Rejection {
        EMPTY,
        BAD_FORMAT,
        TOO_LONG,
        CONTROL_CHAR,
        UNSAFE_SCHEME,
    }

    data class Parsed(
        val hostPackage: String,
        val label: String?,
        val intentUri: String,
    )

    /** 判定是否属于本格式（`intent:` 前缀且包含 `#Intent;` ... `;end`）。 */
    fun isIntent(raw: String): Boolean {
        val s = raw.trim()
        if (!s.startsWith(PREFIX, ignoreCase = true)) return false
        val body = extractIntentUri(s) ?: return false
        return body.contains("#Intent;", ignoreCase = true) && body.endsWith(";end", ignoreCase = true)
    }

    /** 构造持久化条目；非法 [intentUri] 返回 `null`。 */
    fun stored(hostPackage: String?, label: String?, intentUri: String): String? {
        val uri = intentUri.trim()
        if (checkUri(uri) != null) return null
        val cleanPkg = hostPackage?.trim()?.takeIf { isValidPackageName(it) }.orEmpty()
        val cleanLabel = sanitizeField(label).take(MAX_LABEL_LENGTH)
        val encoded = if (cleanPkg.isEmpty() && cleanLabel.isEmpty()) {
            uri
        } else {
            "$PREFIX$cleanPkg|$cleanLabel|$uri"
        }
        return if (encoded.length <= MAX_LENGTH) encoded else null
    }

    fun parse(raw: String): Parsed? {
        val s = raw.trim()
        if (!s.startsWith(PREFIX, ignoreCase = true)) return null
        val marker = s.indexOf("|intent:", startIndex = PREFIX.length, ignoreCase = true)
        if (marker < 0) {
            if (checkUri(s) != null) return null
            return Parsed(
                hostPackage = extractPackageFromUri(s).orEmpty(),
                label = null,
                intentUri = s,
            )
        }
        val uri = s.substring(marker + 1)
        if (checkUri(uri) != null) return null
        val meta = s.substring(PREFIX.length, marker)
        val sep = meta.indexOf('|')
        val host = if (sep >= 0) meta.substring(0, sep).trim() else ""
        val label = (if (sep >= 0) meta.substring(sep + 1) else meta).trim().ifEmpty { null }
        val resolvedPkg = host.takeIf { isValidPackageName(it) } ?: extractPackageFromUri(uri).orEmpty()
        return Parsed(
            hostPackage = resolvedPkg,
            label = label,
            intentUri = uri,
        )
    }

    fun check(raw: String): Rejection? {
        val s = raw.trim()
        if (s.isEmpty()) return Rejection.EMPTY
        if (s.length > MAX_LENGTH) return Rejection.TOO_LONG
        if (s.any { it.code < 0x20 || it.code == 0x7F }) return Rejection.CONTROL_CHAR
        val uri = extractIntentUri(s) ?: return Rejection.BAD_FORMAT
        return checkUri(uri)
    }

    fun intentUriOf(raw: String): String? = parse(raw)?.intentUri

    fun packageOf(raw: String): String? = parse(raw)?.hostPackage?.takeIf { it.isNotEmpty() }

    fun labelOf(raw: String): String? = parse(raw)?.label

    /** 无自定义标签时的兜底标题：组件简名 → action 末段 → 包名 → 固定中文。 */
    fun fallbackLabel(raw: String): String {
        val parsed = parse(raw)
        if (parsed?.label != null) return parsed.label
        val uri = parsed?.intentUri ?: raw
        extractParam(uri, "component")?.let { comp ->
            val cls = comp.substringAfter('/', comp)
            if (cls.isNotBlank()) return ActivityTargets.fallbackLabel(cls)
        }
        extractParam(uri, "action")?.let { act ->
            val tail = act.substringAfterLast('.')
            if (tail.isNotBlank()) return tail
        }
        return parsed?.hostPackage?.takeIf { it.isNotEmpty() } ?: "快捷方式"
    }

    private fun extractIntentUri(s: String): String? {
        val marker = s.indexOf("|intent:", startIndex = PREFIX.length, ignoreCase = true)
        return if (marker >= 0) s.substring(marker + 1) else s.takeIf { it.startsWith(PREFIX, ignoreCase = true) }
    }

    private fun checkUri(uri: String): Rejection? {
        if (uri.isEmpty()) return Rejection.EMPTY
        if (uri.length > MAX_LENGTH) return Rejection.TOO_LONG
        if (uri.any { it.code < 0x20 || it.code == 0x7F }) return Rejection.CONTROL_CHAR
        if (!uri.startsWith(PREFIX, ignoreCase = true) ||
            !uri.contains("#Intent;", ignoreCase = true) ||
            !uri.endsWith(";end", ignoreCase = true)
        ) {
            return Rejection.BAD_FORMAT
        }
        val scheme = extractParam(uri, "scheme")?.lowercase()
        if (scheme != null && scheme in UNSAFE_SCHEMES) return Rejection.UNSAFE_SCHEME
        return null
    }

    private fun extractPackageFromUri(uri: String): String? {
        extractParam(uri, "component")?.substringBefore('/')?.takeIf { isValidPackageName(it) }?.let { return it }
        extractParam(uri, "package")?.takeIf { isValidPackageName(it) }?.let { return it }
        return null
    }

    private fun extractParam(uri: String, key: String): String? {
        val hash = uri.indexOf("#Intent;", ignoreCase = true)
        if (hash < 0) return null
        val seg = uri.substring(hash + "#Intent;".length)
        for (part in seg.split(';')) {
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            if (part.substring(0, eq).equals(key, ignoreCase = true)) {
                return part.substring(eq + 1).takeIf { it.isNotBlank() }
            }
        }
        return null
    }

    private fun sanitizeField(raw: String?): String =
        raw.orEmpty()
            .replace('|', ' ')
            .replace('\n', ' ')
            .replace('\r', ' ')
            .trim()

    private fun isValidPackageName(pkg: String): Boolean =
        pkg.length in 3..128 &&
            pkg.contains('.') &&
            pkg.all { it.isLetterOrDigit() || it == '.' || it == '_' }
}
