package io.github.kotoriinsky.tsuzuri.capture.engine

import java.net.URLDecoder

/** 从文字里认出应用读得到的本地文件路径。 */
object LocalPaths {
    private const val FILE = "file://"
    private val ROOTS = listOf("/data/", "/storage/", "/sdcard/", "/mnt/")
    private val NOT_IMAGE = setOf(
        "so", "apk", "apex", "dex", "jar", "odex", "vdex", "oat", "art", "prof",
        "db", "db-shm", "db-wal", "db-journal", "dat", "pak", "mmkv", "crc", "ttf", "otf", "ttc",
    )

    /** [text] 整段就是一个本地路径或 `file://` 地址时返回路径。 */
    fun of(text: String): String? {
        if (text.length !in 7..2048) return null
        val path = if (text.startsWith(FILE)) runCatching { URLDecoder.decode(text.substring(FILE.length).replace("+", "%2B"), "UTF-8") }.getOrNull() else text
        return path?.takeIf(::readable)
    }

    fun readable(path: String) = ROOTS.any(path::startsWith) && '\n' !in path

    /** 存的是数据，不是程序、字体或数据库；已打开和已映射的文件里大半是后几类。 */
    fun isData(path: String) = readable(path) && path.substringAfterLast('.').lowercase() !in NOT_IMAGE

    /** `/proc/self/maps` 里从头映射进来的数据文件。图片库常把文件映射进内存后就关掉，已打开的文件里看不到。 */
    fun mapped(lines: Sequence<String>): List<String> = lines.mapNotNull { line ->
        // 地址 权限 偏移 设备 索引节点 路径
        val at = line.indexOf('/')
        if (at < 0) return@mapNotNull null
        val columns = line.substring(0, at).trim().split(' ')
        if (columns.size < 5 || 'x' in columns[1] || columns[2].any { it != '0' }) return@mapNotNull null
        line.substring(at).takeIf { isData(it) && !it.endsWith(" (deleted)") }
    }.distinct().toList()
}
