package io.github.kotoriinsky.tsuzuri.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class OtpIslandTest {

    @Test
    fun extractsChineseSmsOtpWithSignature() {
        val match = OtpIsland.extract(
            packageName = "com.android.mms",
            title = "106900001234",
            text = "【支付宝】您的验证码是 482910，5分钟内有效，请勿泄露给他人。",
            appLabel = "短信",
        )
        assertNotNull(match)
        assertEquals("482910", match.code)
        assertEquals("支付宝", match.sender)
    }

    @Test
    fun extractsEnglishEmailAndHyphenatedOtp() {
        val github = OtpIsland.extract(
            packageName = "com.google.android.gm",
            title = "GitHub",
            text = "Your GitHub verification code is 123-456. It expires in 10 minutes.",
            appLabel = "Gmail",
        )
        assertNotNull(github)
        assertEquals("123456", github.code)
        assertEquals("GitHub", github.sender)

        val alnum = OtpIsland.extract(
            packageName = "com.tencent.androidqqmail",
            title = "Steam",
            text = "Your login code: A7B9K2",
            appLabel = "QQ邮箱",
        )
        assertNotNull(alnum)
        assertEquals("A7B9K2", alnum.code)
    }

    @Test
    fun ignoresNoiseNumbersAndNonOtpNotifications() {
        // 普通消费短信不应误报
        assertNull(
            OtpIsland.extract(
                packageName = "com.android.mms",
                title = "95555",
                text = "【招商银行】您尾号8848的储蓄卡于2026-12-01 21:15支出人民币128.50元。",
            ),
        )
        // 含手机号/金额的验证码短信仍应提取真正的验证码
        val match = OtpIsland.extract(
            packageName = "com.android.mms",
            title = "10691234",
            text = "【微信支付】手机号13800138000正在支付¥1999元，动态码：739204，5分钟内有效。",
        )
        assertNotNull(match)
        assertEquals("739204", match.code)
        assertEquals("微信支付", match.sender)
    }

    @Test
    fun skipsOngoingGroupSummaryAndExistingFocus() {
        assertNull(
            OtpIsland.extract(
                packageName = "com.android.mms",
                title = "短信",
                text = "验证码 123456",
                isOngoing = true,
            ),
        )
        assertNull(
            OtpIsland.extract(
                packageName = "com.android.mms",
                title = "短信",
                text = "验证码 123456",
                isGroupSummary = true,
            ),
        )
        assertNull(
            OtpIsland.extract(
                packageName = "com.android.mms",
                title = "短信",
                text = "验证码 123456",
                hasExistingFocus = true,
            ),
        )
    }
}
