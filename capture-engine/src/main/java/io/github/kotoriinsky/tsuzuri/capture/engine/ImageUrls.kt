package io.github.kotoriinsky.tsuzuri.capture.engine

/**
 * 从文字里认出图片网址。
 *
 * 应用对象里的网址什么都有，页面、接口、点击统计都在内。访问后几类可能真的产生动作，
 * 所以看不出是图片的一律不要，宁可漏掉。
 */
object ImageUrls {
    private const val STILL = "png|apng|jpg|jpeg|heic|heif|avif|bmp"
    private val EXTENSION = Regex("\\.(gif|webp|awebp|image|$STILL)(?![a-z0-9])")
    private val ANY_EXTENSION = Regex("\\.[a-z][a-z0-9]{1,5}$")
    private val FORMAT = Regex("(?:^|[&?/=,_])(?:[a-z_]*fmt|format|type|ext)[=/,](gif|webp|$STILL)(?![a-z0-9])")
    private val IMAGE_WORD = Regex("(?:^|[^a-z])(?:img|image|pic|photo|picture|gif|emoji|emoticon|sticker)s?(?:[^a-z]|$)|(?:img|qpic)(?:[^a-z]|$)")

    /** 统计、上报用的地址常伪装成一张小图。 */
    private val NOISE = setOf(
        "click", "clk", "track", "tracker", "tracking", "report", "beacon", "analytics", "stat", "stats", "mmstat",
        "log", "logs", "monitor", "pixel", "collect", "metrics", "impression", "1x1",
    )

    /** [text] 整段就是一个图片网址时返回可以直接访问的地址；省略协议的 `//host/…` 按 https 补全。 */
    fun of(text: String): String? {
        if (text.length !in 10..4096 || text.any { it <= ' ' || it == '"' || it == '<' }) return null
        val url = (if (text.startsWith("//")) "https:$text" else text).substringBefore('#')
        if (!url.startsWith("https://") && !url.startsWith("http://")) return null
        return url.takeIf { kind(it) != null }
    }

    /** 越小越可能是动图，用来排先后。只看扩展名，`x.jpg_.webp` 这种由静图转来的排在最后。 */
    fun rank(url: String): Int = when (kind(url)) {
        "gif" -> 0
        "webp", "awebp", "apng" -> 1
        "", "image", "heic", "heif" -> 2
        else -> 3
    }

    /** 图片格式；像图片但看不出格式的是空串，不像图片的是 null。 */
    private fun kind(url: String): String? {
        val rest = url.substringAfter("://").lowercase()
        val query = rest.substringAfter('?', "")
        val parts = rest.substringBefore('?').split('/')
        val host = parts[0].substringBefore(':')
        if ('.' !in host || '@' in parts[0] || parts.size < 2) return null
        if ((host.split('.') + parts.drop(1).map { it.substringBefore('.') }).any(NOISE::contains)) return null
        val name = parts.last()
        EXTENSION.find(name)?.let { return it.groupValues[1] }
        if (ANY_EXTENSION.containsMatchIn(name)) return null
        FORMAT.find(query)?.let { return it.groupValues[1] }
        return if (IMAGE_WORD.containsMatchIn(host) || parts.drop(1).any(IMAGE_WORD::containsMatchIn)) "" else null
    }
}
