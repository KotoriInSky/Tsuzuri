package io.github.kotoriinsky.tsuzuri.capture.engine

import kotlin.test.Test
import kotlin.test.assertEquals

class ImageUrlsTest {
    @Test fun `认得出图片网址`() {
        for (yes in listOf(
            "https://cdn.example.com/a/b.gif",
            "http://cdn.example.com/a/b.GIF?sign=1",
            "https://cdn.example.com/i1/O1CN01_!!600-1-tps-216-216.gif_400x400q75.jpg_.webp",
            "https://cdn.example.com/obj~tplv:400:400.image?x-expires=1",
            "https://mmbiz.qpic.cn/sz_mmbiz/abc/640?wx_fmt=gif&from=appmsg",
            "https://p1.example.com/img/abc~noop",
            "https://images.example.com/abc123",
        )) assertEquals(yes, ImageUrls.of(yes))
        assertEquals("https://cdn.example.com/b.gif", ImageUrls.of("//cdn.example.com/b.gif#x"))
    }

    @Test fun `不像图片的和统计用的都不要`() {
        for (no in listOf(
            "", "https://example.com", "https://example.com/", "ftp://example.com/a.gif", "/data/user/0/a.gif", "// 注释 a.gif",
            "https://m.example.com/item.html?pic=a.gif", "https://api.example.com/user/logout", "https://example.com/topic/123",
            "https://video.example.com/a.mp4", "https://img.example.com/app.apk", "https://user@example.com/a.gif",
            "https://log.example.com/a.gif", "https://www.example.com/track/a.gif?u=1", "https://www.example.com/pixel.gif",
            "看这张 https://cdn.example.com/a.gif",
        )) assertEquals(null, ImageUrls.of(no), no)
    }

    @Test fun `更可能是动图的排前面`() {
        val sorted = listOf("a.png", "a.jpg_.webp", "img/abc", "a.webp", "a.gif_.webp").map { "https://cdn.example.com/$it" }.sortedBy(ImageUrls::rank)
        assertEquals(listOf("a.gif_.webp", "a.webp", "img/abc", "a.png", "a.jpg_.webp"), sorted.map { it.substringAfter(".com/") })
    }

    @Test fun `先试没转过码的 GIF，再试原地址`() {
        fun of(name: String) = ImageUrlUpgrader.candidates("https://cdn.example.com/a/$name").map { it.substringAfter("/a/") }
        assertEquals(listOf("x!!6-1-tps.gif", "x!!6-1-tps.gif_400x400q75.jpg_.webp"), of("x!!6-1-tps.gif_400x400q75.jpg_.webp"))
        assertEquals(listOf("x.gif?s=1", "x.gif!thumb?s=1"), of("x.gif!thumb?s=1"))
        for (same in listOf("x.gif", "x.gif?s=1", "x.jpg_400x400.jpg", "x.gifts")) assertEquals(listOf(same), of(same))
    }
}
