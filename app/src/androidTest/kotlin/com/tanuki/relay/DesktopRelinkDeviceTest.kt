package com.tanuki.relay

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.tanuki.ui.design.TanukiDesignTheme
import java.io.IOException
import java.net.Socket
import java.net.SocketAddress
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** 仅在内存构造配对记录，所有连接均由假套接字直接拒绝。 */
class DesktopRelinkDeviceTest {
    @get:Rule val compose = createComposeRule()

    private fun setup(cancel: Boolean, different: Boolean = false) {
        val desktop = PairCrypto.generate()
        val phone = PairCrypto.generate()
        val entry = DesktopEntry("fixture",desktop.publicKey.encoded(),listOf("10.1.0.9:4001"))
        val row = JSONObject().put("name",entry.name).put("key",entry.key)
            .put("addresses",JSONArray(entry.addresses)).put("revision",UUID.randomUUID().toString())
            .put("client",phone.publicKey.encoded()).put("privateKey",phone.privateKey.encoded())
        val text = JSONObject().put(entry.id,row).toString()
        desktop.privateKey.fill(0)
        phone.privateKey.fill(0)
        val writes = AtomicInteger()
        val closes = AtomicInteger()
        val dials = AtomicInteger()
        val ready = AtomicInteger()
        val storage = object : PairDisk {
            override fun read() = text
            override fun write(text: String) { writes.incrementAndGet() }
        }
        val hosts = DesktopHosts(storage) {
            object : Socket() {
                override fun connect(endpoint: SocketAddress, timeout: Int) {
                    dials.incrementAndGet()
                    throw IOException()
                }
            }
        }
        val dest = "192.168.9.2:5002"
        val key = if (different) phone.publicKey.encoded() else entry.key
        val link = checkNotNull(DesktopLink.parse(
            "dshgo://pair?v=1&k=$key&s=${ByteArray(16).encoded()}&n=fixture&a=$dest"
        ))
        compose.setContent {
            TanukiDesignTheme {
                DesktopConfirm(link,hosts,{ closes.incrementAndGet() },{ ready.incrementAndGet() })
            }
        }
        val action = if (different) "新增另一台电脑" else "验证并更新地址"
        compose.waitUntil(5000) {
            compose.onAllNodesWithText(action).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("配对并选择助手").assertDoesNotExist()
        if (different) compose.onNodeWithText("验证并更新地址").assertDoesNotExist()
        else compose.onNodeWithText(entry.addresses.single()).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(dest).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(action).assertIsNotEnabled()
        compose.onNode(isToggleable()).performScrollTo().assertIsOff().performClick()
        compose.onNodeWithText(action).assertIsEnabled()
        assertEquals(0,dials.get())
        if (cancel) {
            compose.onNodeWithText("取消").performScrollTo().performClick()
            compose.waitForIdle()
            assertEquals(1,closes.get())
            assertEquals(0,dials.get())
        } else {
            compose.onNodeWithText("验证并更新地址").performScrollTo().performClick()
            compose.waitUntil(5000) {
                compose.onAllNodesWithText("返回电脑列表").fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(1,dials.get())
            compose.onNodeWithText("连接电脑").assertDoesNotExist()
        }
        assertEquals(0,ready.get())
        assertEquals(0,writes.get())
    }

    @Test fun differentKeyCannotUpdateEvenWhenNamesMatch() = setup(cancel = true, different = true)
    @Test fun checkAndCancelNeverDial() = setup(cancel = true)
    @Test fun explicitConfirmationDoesNotPairOnNetworkFailure() = setup(cancel = false)
}
