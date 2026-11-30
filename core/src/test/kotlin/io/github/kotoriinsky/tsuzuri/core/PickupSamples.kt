package io.github.kotoriinsky.tsuzuri.core

import io.github.kotoriinsky.tsuzuri.core.PickupIsland.Line

/**
 * 读 `pickup_samples.json`（只在测试资源里，不进 APK）。格式见 docs/107 §9：
 *
 * ```
 * { "page": [ { "id", "note", "topInset"?, "lines": [[文字, top, 高, left, 宽], …], "expect": { … } } ] }
 * ```
 * `expect` 里写了哪项才比哪项：`code`（写 null 表示应当认不出）、`kind`、`status`、`glyph`、`place`、
 * `auto`（[PickupAuto.accept] 收不收）。
 */
object PickupSamples {

    class Page(val id: String, val topInset: Float, val lines: List<Line>, val expect: Map<*, *>)

    private val root: Map<*, *> by lazy {
        val text = checkNotNull(javaClass.getResource("/io/github/kotoriinsky/tsuzuri/core/pickup_samples.json")) {
            "pickup_samples.json 不在测试资源里"
        }.readText()
        checkNotNull(MiniJson.parse(text) as? Map<*, *>) { "pickup_samples.json 不是合法 JSON 对象" }
    }

    val page: List<Page> by lazy {
        (root["page"] as List<*>).map { e ->
            val m = e as Map<*, *>
            Page(
                id = m["id"] as String,
                topInset = (m["topInset"] as? Double)?.toFloat() ?: 0f,
                lines = (m["lines"] as List<*>).map { l ->
                    val a = l as List<*>
                    val top = (a[1] as Double).toFloat()
                    val left = (a[3] as Double).toFloat()
                    Line(a[0] as String, left, top, left + (a[4] as Double).toFloat(), top + (a[2] as Double).toFloat())
                },
                expect = m["expect"] as Map<*, *>,
            )
        }
    }

    fun lines(id: String): List<Line> = page.first { it.id == id }.lines

    /** 跑一条样本，返回不一致的描述；全对返回空表。 */
    fun check(s: Page): List<String> {
        val r = PickupIsland.extract(s.lines, s.topInset)
        val out = ArrayList<String>()
        fun cmp(key: String, actual: Any?) {
            if (!s.expect.containsKey(key)) return
            val want = s.expect[key]
            if (want != actual) out += "${s.id}.$key: 期望 $want，实际 $actual"
        }
        cmp("code", r?.code)
        if (r == null) return out
        cmp("kind", r.kind.id)
        cmp("status", r.status.id)
        cmp("glyph", r.glyph.id)
        cmp("place", r.place)
        cmp("auto", PickupAuto.accept(r))
        return out
    }
}
