package com.tanuki.chat

import android.content.Intent
import org.junit.Assert.*
import org.junit.Test

/** 只验证合成启动意图，不实际打开授权页面或访问账号。 */
class AccountBrowserTest {
    @Test fun authorizationStaysInTaskAndHasNoDeviceCode() {
        val provider = "example.browser"
        for (url in listOf(CODEX_DEVICE_URL, "https://platform.deepseek.com/dsh/authorize?authorize_id=synthetic")) {
            val embedded = AccountBrowser.intent(url, provider)
            assertEquals(Intent.ACTION_VIEW, embedded.action)
            assertEquals(provider, embedded.`package`)
            assertNull(embedded.selector)
            assertTrue(embedded.hasExtra(AccountBrowser.SESSION))
            assertNull(embedded.extras?.getBinder(AccountBrowser.SESSION))
            assertEquals(0, embedded.flags and Intent.FLAG_ACTIVITY_NEW_TASK)
            assertEquals(url, embedded.dataString)
            val external = AccountBrowser.intent(url, null)
            assertFalse(external.hasExtra(AccountBrowser.SESSION))
            assertTrue(external.selector?.hasCategory(Intent.CATEGORY_APP_BROWSER) == true)
            assertNull(external.selector?.data)
            assertEquals(0, external.flags and Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        for (bad in listOf("http://auth.openai.com/codex/device", "https://example.org/", "$CODEX_DEVICE_URL?code=synthetic")) {
            assertTrue(runCatching { AccountBrowser.intent(bad, provider) }.isFailure)
        }
    }
}
