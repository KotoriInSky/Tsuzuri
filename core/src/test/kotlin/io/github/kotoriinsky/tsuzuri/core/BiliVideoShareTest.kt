package io.github.kotoriinsky.tsuzuri.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class BiliVideoShareTest {

    @Test
    fun `多 P 地址带 p 参数也取稿件接口`() {
        assertEquals(
            "https://api.bilibili.com/x/web-interface/view?bvid=BV1Wv411h7kN",
            BiliVideoShare.apiUrl("https://www.bilibili.com/video/BV1Wv411h7kN/?p=3&share_source=copy"),
        )
        assertEquals(
            "https://api.bilibili.com/x/web-interface/view?bvid=BV1GJ411x7h7",
            BiliVideoShare.apiUrl("https://m.bilibili.com/video/BV1GJ411x7h7"),
        )
    }

    @Test
    fun `av 号`() {
        assertEquals(
            "https://api.bilibili.com/x/web-interface/view?aid=170001",
            BiliVideoShare.apiUrl("https://www.bilibili.com/video/av170001"),
        )
    }

    @Test
    fun `非视频页与外站不处理`() {
        assertNull(BiliVideoShare.apiUrl("https://www.bilibili.com/opus/998440765151510535"))
        assertNull(BiliVideoShare.apiUrl("https://b23.tv/abcdefg"))
        assertNull(BiliVideoShare.apiUrl("https://evil.com/video/BV1GJ411x7h7"))
    }

    @Test
    fun `网页兜底取 JSON-LD 的稿件标题而不是分 P 标题`() {
        // 真机页面形态（2026-12-19，BV1Wv411h7kN?p=3）的节选
        val html = """<title>第一节 2021 - (上) - 机器学习基本概念简介_哔哩哔哩_bilibili</title>""" +
            """<script type="application/ld+json">{"@context":"https://schema.org","@type":"BreadcrumbList",""" +
            """"itemListElement":[{"@type":"ListItem","position":2,"name":"人工智能"}]}</script>""" +
            """<script type="application/ld+json">{"@context":"https://schema.org","@type":"VideoObject",""" +
            """"@id":"https://www.bilibili.com/video/BV1Wv411h7kN?p=3#video",""" +
            """"name":"(强推)李宏毅2021\u002F2022春机器学习课程","description":"2022课程"}</script>"""
        assertEquals("(强推)李宏毅2021/2022春机器学习课程", BiliVideoShare.titleFromHtml(html))
    }

    @Test
    fun `网页兜底名字里的转义引号要还原`() {
        val html = """{"@type":"VideoObject","name":"他说\"好\"了"}"""
        assertEquals("他说\"好\"了", BiliVideoShare.titleFromHtml(html))
    }

    @Test
    fun `没有 VideoObject 时不兜底`() {
        assertNull(BiliVideoShare.titleFromHtml("""<title>分P标题</title>{"@type":"ListItem","name":"人工智能"}"""))
    }

    @Test
    fun `封面升 https 且只认 hdslb`() {
        assertEquals("https://i2.hdslb.com/bfs/archive/a.jpg", BiliVideoShare.coverUrl("http://i2.hdslb.com/bfs/archive/a.jpg"))
        assertNull(BiliVideoShare.coverUrl("http://evil.com/a.jpg"))
        assertNull(BiliVideoShare.coverUrl(""))
    }
}
