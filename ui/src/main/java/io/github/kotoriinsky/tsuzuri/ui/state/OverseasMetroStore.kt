package io.github.kotoriinsky.tsuzuri.ui.state

import android.content.Context
import android.content.Intent
import io.github.kotoriinsky.tsuzuri.core.OverseasMetroIndex
import io.github.kotoriinsky.tsuzuri.core.TransitIsland
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

/**
 * 海外地铁离线站点数据的本地缓存与多镜像手动更新器。
 *
 * 落盘路径 `filesDir/transit/overseas_metro.json` 属于可重新下载的只读离线索引缓存，
 * 不进入用户配置备份包；更新校验通过后经 [TransitIsland.ACTION_OVERSEAS_RELOAD]
 * 通知 `system_server` 立刻热重载，无需重启设备。
 */
internal object OverseasMetroStore {

    private const val ASSET_PATH = "transit/overseas_metro.json"
    private const val DIR_NAME = "transit"
    private const val FILE_NAME = "overseas_metro.json"
    private const val MIN_VALID_CITIES = 9
    private const val MIN_VALID_STATIONS = 100
    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 15_000

    data class LocalInfo(
        val cities: Int,
        val stations: Int,
        val updatedLocally: Boolean,
    )

    sealed class UpdateResult {
        data class Success(val cities: Int, val stations: Int, val mirrorHost: String) : UpdateResult()
        data class Failure(val reason: String) : UpdateResult()
    }

    fun localFile(context: Context): File = File(File(context.filesDir, DIR_NAME), FILE_NAME)

    private val VERSION_REGEX = Regex(""""version"\s*:\s*(\d+)""")

    /** 取 JSON 开头的 `version` 字段（数据文件把它放在最前面）；读不到当 0。 */
    private fun versionOfHead(head: String): Int =
        VERSION_REGEX.find(head)?.groupValues?.get(1)?.toIntOrNull() ?: 0

    private fun bundledVersion(context: Context): Int = runCatching {
        context.assets.open(ASSET_PATH).bufferedReader(Charsets.UTF_8).use { r ->
            val buf = CharArray(256)
            versionOfHead(String(buf, 0, r.read(buf).coerceAtLeast(0)))
        }
    }.getOrDefault(0)

    private fun fileVersion(file: File): Int = runCatching {
        file.bufferedReader(Charsets.UTF_8).use { r ->
            val buf = CharArray(256)
            versionOfHead(String(buf, 0, r.read(buf).coerceAtLeast(0)))
        }
    }.getOrDefault(0)

    /**
     * 当前该用的下载缓存；没有、或**比 APK 自带的旧**时返回 null。
     *
     * 自带数据随版本修过（例如把归错到深圳的香港轻铁站挪回香港），而早先下载的缓存
     * 会一直盖住它 —— 修了等于没修。缓存本来就是可重新下载的只读索引、不进备份，
     * 过期就直接删掉。
     */
    fun currentLocalFile(context: Context): File? {
        val file = localFile(context)
        if (!file.isFile || file.length() <= 1024L) return null
        if (fileVersion(file) < bundledVersion(context)) {
            runCatching { file.delete() }
            return null
        }
        return file
    }

    fun readInfo(context: Context): LocalInfo {
        val file = currentLocalFile(context)
        val raw = runCatching {
            if (file != null) {
                file.readText(Charsets.UTF_8) to true
            } else {
                context.assets.open(ASSET_PATH).bufferedReader(Charsets.UTF_8).use { it.readText() } to false
            }
        }.getOrNull() ?: return LocalInfo(0, 0, false)
        val idx = OverseasMetroIndex.parseJson(raw.first)
        return LocalInfo(idx.cities.size, idx.stationCount, raw.second)
    }

    fun updateFromMirrors(context: Context): UpdateResult {
        var lastError = "无法连接更新源"
        for (urlStr in TransitIsland.OVERSEAS_MIRROR_URLS) {
            val host = runCatching { URL(urlStr).host }.getOrDefault(urlStr)
            val downloaded = runCatching { fetchText(urlStr) }
                .onFailure { lastError = "${host}: ${it.message ?: it.javaClass.simpleName}" }
                .getOrNull() ?: continue

            val parsed = runCatching { OverseasMetroIndex.parseJson(downloaded) }.getOrNull()
            if (parsed == null || parsed.cities.size < MIN_VALID_CITIES || parsed.stationCount < MIN_VALID_STATIONS) {
                lastError = "数据校验失败"
                continue
            }
            // 镜像上的比 APK 自带的还旧：不覆盖（否则又把修过的数据盖回去）
            if (versionOfHead(downloaded.take(256)) < bundledVersion(context)) {
                return UpdateResult.Failure("已是最新")
            }

            val dst = localFile(context)
            dst.parentFile?.mkdirs()
            val tmp = File(dst.parentFile, "$FILE_NAME.tmp")
            val wrote = runCatching {
                tmp.writeText(downloaded, Charsets.UTF_8)
                if (dst.exists()) dst.delete()
                if (!tmp.renameTo(dst)) {
                    dst.writeText(downloaded, Charsets.UTF_8)
                    tmp.delete()
                }
                true
            }.getOrDefault(false)
            if (!wrote) {
                return UpdateResult.Failure("写入本地文件失败")
            }

            // 通知 system_server 立刻热重载新索引
            runCatching {
                context.sendBroadcast(
                    Intent(TransitIsland.ACTION_OVERSEAS_RELOAD).setPackage("android"),
                )
            }
            return UpdateResult.Success(parsed.cities.size, parsed.stationCount, host)
        }
        return UpdateResult.Failure(lastError)
    }

    private fun fetchText(urlStr: String): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty("Accept-Encoding", "gzip")
            setRequestProperty("User-Agent", "TsuzuriTransit/1.0")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code")
            }
            val rawStream = conn.inputStream
            val stream = if ("gzip".equals(conn.contentEncoding, ignoreCase = true)) {
                GZIPInputStream(rawStream)
            } else {
                rawStream
            }
            return stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }
}
