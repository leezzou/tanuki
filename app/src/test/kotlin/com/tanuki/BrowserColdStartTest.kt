package com.tanuki

import com.tanuki.browser.WholeDocumentDrawing
import com.tanuki.runtime.DshCookieIsolation
import com.tanuki.runtime.KeyValueStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class BrowserColdStartTest {
    @Test fun restoringTheCurrentHostDoesNotTouchAndroidOrRewriteItsScope() {
        // JVM 中 Android 的 CookieManager 和 Looper 不可用，提前访问会使本测试失败。
        val local = DshCookieIsolation()
        assertEquals("local", local.currentScope())
        local.switchTo("local")

        val saved = object : KeyValueStore {
            override fun getString(key: String) = "remote-a"
            override fun putString(key: String, value: String) = error("不能重写作用域")
            override fun remove(key: String) = error("不能删除作用域")
            override fun clear() = error("不能重置作用域")
        }
        val restored = DshCookieIsolation(scopeStore = saved, guardProvider = { error("同名主机不切换") })
        restored.switchTo("remote-a")
        assertEquals("remote-a", restored.currentScope())
    }

    @Test fun drawingStartsOnlyOnMainAndIsSharedByLaterViews() {
        var main = false
        var calls = 0
        val drawing = WholeDocumentDrawing({ main }) { calls++ }
        assertThrows(IllegalStateException::class.java) { drawing.prepare() }
        assertEquals(0, calls)
        main = true
        repeat(3) { drawing.prepare() }
        assertEquals(1, calls)
        main = false
        assertThrows(IllegalStateException::class.java) { drawing.prepare() }
        assertEquals(1, calls)
    }

    @Test fun aProviderFailureDoesNotAllowConstructionOrPoisonTheNextRequest() {
        val events = mutableListOf<String>()
        val drawing = WholeDocumentDrawing({ true }) {
            events += "enable"
            if (events.size == 1) error("首次初始化失败")
        }
        fun open() {
            drawing.prepare()
            events += "view"
        }
        assertThrows(IllegalStateException::class.java) { open() }
        open()
        open()
        assertEquals(listOf("enable", "enable", "view", "view"), events)
    }
}
