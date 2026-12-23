package com.tanuki.device

import org.junit.Assert.*
import org.junit.Test

class PhoneControlPolicyTest {
    @Test fun rejectsSensitiveApplicationsAndText() {
        val p = PhoneControlPolicy
        assertFalse(p.targetAllowed("com.tanuki", "Tanuki", "com.tanuki"))
        assertFalse(p.targetAllowed("com.android.settings", "系统设置", "com.tanuki"))
        assertFalse(p.targetAllowed("com.sample.bank", "示例银行", "com.tanuki"))
        assertTrue(p.targetAllowed("com.sample.clock", "时钟", "com.tanuki"))
        listOf("验证码", "支付密码", "sign in", "Confirm order", "Authorization token", "登录", "付款", "支 付", "密\u200b码", "ＰＡＳＳＷＯＲＤ")
            .forEach { assertFalse(it, p.allowedPage(it)) }
        listOf("删除记录", "Share", "发送", "\u202e发送", "", "同意条款")
            .forEach { assertFalse(it, p.clickable(it)) }
        assertTrue(p.clickable("下一页"))
    }

    @Test fun deniesWrongWindowLockedExpiredOrBackwardsClock() {
        val p = PhoneControlPolicy
        assertTrue(p.active(10, 15, true, "clock", "clock"))
        assertFalse(p.active(10, 15, true, "other", "clock"))
        assertFalse(p.active(10, 15, false, "clock", "clock"))
        assertFalse(p.active(10, 10 + p.GRANT_MS, true, "clock", "clock"))
        assertFalse(p.active(10, 9, true, "clock", "clock"))
    }

    @Test fun acceptsOnlyScreenOrOneNodeId() {
        assertNull(PhoneControlPolicy.parse("screen"))
        assertEquals("12345678abcdabcd", PhoneControlPolicy.parse("click 12345678abcdabcd"))
        for (bad in listOf("click 14 5", "screen\nclick", "shell", "input", "click 12345678abcdabcd extra", "open")) {
            assertTrue(runCatching { PhoneControlPolicy.parse(bad) }.isFailure)
        }
    }
}
