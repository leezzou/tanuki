package com.tanuki

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.webkit.WebView
import androidx.test.platform.app.InstrumentationRegistry
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.tanuki.browser.*
import org.json.JSONObject
import org.json.JSONTokener
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Real native controls + real WebViews. Public loopback fixture, no model or real project. */
class BrowserWorkspacePresentationTest {
    @get:org.junit.Rule val visibleAccessibility = VisibleAccessibilityRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val app get() = context.applicationContext as TanukiApp
    private fun ui(block: () -> Unit) = instrumentation.runOnMainSync(block)
    private fun await(block: () -> Boolean) { repeat(200) { if (block()) return; SystemClock.sleep(50) }; assertTrue("Browser state did not settle", block()) }
    private fun nodes(): List<AccessibilityNodeInfo> {
        val root = instrumentation.uiAutomation.rootInActiveWindow ?: return emptyList()
        if (root.packageName?.toString() != context.packageName) return emptyList()
        val result = arrayListOf<AccessibilityNodeInfo>(); val queue = java.util.ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
        while (queue.isNotEmpty() && result.size < 1200) {
            val node = queue.removeFirst(); if (!node.refresh()) continue
            result += node; for (i in 0 until node.childCount) node.getChild(i)?.let(queue::addLast)
        }
        return result
    }
    private fun AccessibilityNodeInfo.webContent(): Boolean {
        var ancestor: AccessibilityNodeInfo? = this
        repeat(30) {
            val node = ancestor ?: return false
            if (node.className?.toString()?.contains("WebView") == true) return true
            ancestor = node.parent
        }
        return true
    }
    private fun AccessibilityNodeInfo.bounds() = Rect().also(::getBoundsInScreen)
    // Compose 可能把描述拆成只读叶节点，开关值、禁用状态和操作仍在同一个父开关上。
    private fun control(browser: AgentBrowserController, expected: String, checked: Boolean,
                        enabled: Boolean = true): AccessibilityNodeInfo {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        val suffix = if (checked) listOf("On", "开", "开启", "已开启") else listOf("Off", "关", "关闭", "已关闭")
        var report = "未找到开关"
        do {
            val labels = nodes().filter { it.isVisibleToUser && it.contentDescription?.toString() == "浏览器控制" && !it.webContent() }
            for (label in labels) {
                val chain = generateSequence(label) { it.parent }.take(6).toList()
                val index = chain.indexOfFirst { it.isCheckable }
                if (index < 0) continue
                val toggle = chain[index]
                val selected = AccessibilityNodeInfoCompat.wrap(toggle).isChecked
                val descriptions = chain.take(index + 1).mapNotNull {
                    AccessibilityNodeInfoCompat.wrap(it).stateDescription?.toString()?.trim()?.takeIf(String::isNotEmpty)
                }.distinct()
                // 仅接受完整中文状态或系统附加的同义开关值，同时校验真实授权和无障碍选中值。
                fun exact(value: String) = value == expected || suffix.any {
                    value == "$expected, $it" || value == "$it, $expected" || value == "$expected，$it"
                }
                val matches = descriptions.any(::exact) && descriptions.all { exact(it) || it in suffix }
                val state = browser.state.value
                val authorized = if (checked) state.authorizedClient == browser.connection.clientId else state.authorizedClient == null
                if (toggle.isVisibleToUser && toggle.isEnabled == enabled && selected == checked &&
                    authorized && matches) return toggle
                report = "状态匹配=$matches 描述长度=${descriptions.map(String::length)} 选中=$selected " +
                    "启用=${toggle.isEnabled} 授权匹配=$authorized"
            }
            SystemClock.sleep(100)
        } while (SystemClock.elapsedRealtime() < deadline)
        throw AssertionError("浏览器控制未达到「$expected」，$report")
    }
    private fun find(label: String): AccessibilityNodeInfo {
        var backwards = false
        var revealed = false
        repeat(50) { attempt ->
            val all = nodes()
            val matches = all.filter { it.text?.toString() == label || it.contentDescription?.toString() == label }
            matches.lastOrNull { it.isVisibleToUser }?.let { return it }
            // 原生页面、弹层与网页之间切换时，无障碍树晚于视觉动画。查找工具栏不能误滚动网页。
            if (attempt < 4 || label == "浏览器退出全屏" || label == "浏览器进入全屏") {
                SystemClock.sleep(100)
                return@repeat
            }
            // ponytail-lite: 沿用现有UI回归的显露/双向查找，返回网页后目标可能在当前滚动位置上方。
            if (!revealed && matches.lastOrNull()?.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.id) == true) {
                revealed = true
            } else {
                val action = if (backwards) AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD else AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                val scroller = all.firstOrNull { it.isScrollable && it.actionList.any { a -> a.id == action } &&
                    (label == "下载测试文件" || label == "Open second page" || !it.webContent()) }
                if (scroller?.performAction(action) != true || attempt == 24) backwards = !backwards
            }
            SystemClock.sleep(100)
        }
        File(context.cacheDir, "browser-workspace-failure-tree.txt").writeText(nodes().joinToString("\n") { "${it.text} / ${it.contentDescription}" })
        screenshot("browser-workspace-failure.png")
        error("Missing control: $label")
    }
    private fun click(label: String) {
        var node: AccessibilityNodeInfo? = find(label)
        while (node != null && !node.isClickable) node = node.parent
        check(node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) { "Cannot click $label" }
        SystemClock.sleep(200)
    }
    private fun editor(field: String): AccessibilityNodeInfo? {
        val all = nodes().filter { it.isVisibleToUser && it.isEnabled }
        val fields = all.filter { it.isEditable && !it.webContent() && !it.bounds().isEmpty &&
            it.actionList.any { action -> action.id == AccessibilityNodeInfo.ACTION_SET_TEXT } }
        if (field == "收藏名称" || field == "收藏文件夹") {
            // 仅在收藏对话框的两个原生输入框同时可用后操作，避免误改背景地址栏。
            if (fields.size != 2 || all.none { it.text?.toString() == "保存收藏" && !it.webContent() }) return null
            val row = fields.sortedBy { it.bounds().centerY() }
            if (row[0].bounds().bottom > row[1].bounds().top) return null
            return row[if (field == "收藏名称") 0 else 1]
        }
        // 地址栏用外层容器标记，页内查找直接标在文本框上。坐标必须取自同一帧的节点树。
        val box = all.singleOrNull { it.contentDescription?.toString() == field && !it.webContent() }?.bounds() ?: return null
        return fields.singleOrNull { val rect = it.bounds(); box.contains(rect.centerX(), rect.centerY()) }
    }
    private fun input(value: String, field: String = "网址输入框") {
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value) }
        val deadline = SystemClock.elapsedRealtime() + 10_000
        var submitted = false
        do {
            val node = editor(field)
            if (node != null) {
                if (submitted && node.text?.toString() == value) return
                if (!submitted) submitted = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            }
            SystemClock.sleep(80)
        } while (SystemClock.elapsedRealtime() < deadline)
        screenshot("browser-input-missing.png")
        error("未能确认原生编辑器写入，控件=$field 已提交=$submitted")
    }
    private fun screenshot(name: String) {
        instrumentation.waitForIdleSync(); SystemClock.sleep(350)
        val image = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        File(context.cacheDir, name).outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }; image.recycle()
    }
    // JS 返回仅代表脚本执行结束。等 WebView 确认当前文档可绘制，并让下一帧提交到窗口合成器。
    private fun visualFrame(view: WebView) {
        val submitted = CountDownLatch(1)
        ui {
            check(view.isAttachedToWindow && view.isShown)
            view.postVisualStateCallback(SystemClock.uptimeMillis(), object : WebView.VisualStateCallback() {
                override fun onComplete(requestId: Long) {
                    view.postOnAnimation { view.postOnAnimation { submitted.countDown() } }
                }
            })
        }
        assertTrue("网页未完成绘制", submitted.await(8, TimeUnit.SECONDS))
    }
    private fun awaitPixels(details: () -> String, matches: (Bitmap) -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 6_000
        do {
            val pixels = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
            try { if (matches(pixels)) return } finally { pixels.recycle() }
            SystemClock.sleep(150)
        } while (SystemClock.elapsedRealtime() < deadline)
        throw AssertionError(details())
    }
    private fun js(browser: AgentBrowserController, script: String): Any? {
        var result: Any? = null; val latch = CountDownLatch(1)
        ui { browser.webView.evaluateJavascript(script) { result = JSONTokener(it).nextValue(); latch.countDown() } }
        assertTrue(latch.await(10, TimeUnit.SECONDS)); return result
    }
    private fun rpc(browser: AgentBrowserController, method: String): JSONObject {
        val c = browser.connection
        val body = JSONObject().put("id", 1).put("clientId", c.clientId).put("method", method).put("params", JSONObject()).toString().toByteArray()
        Socket("127.0.0.1", c.port).use { socket ->
            socket.soTimeout = 15_000
            socket.getOutputStream().apply { write("POST /rpc HTTP/1.1\r\nHost: 127.0.0.1:${c.port}\r\nAuthorization: Bearer ${c.token}\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray()); write(body); flush() }
            return JSONObject(socket.getInputStream().bufferedReader().readText().substringAfter("\r\n\r\n"))
        }
    }
    private fun fixture(block: (MainActivity, AgentBrowserController, BrowserFixtureServer) -> Unit) {
        check(context.packageName.endsWith(".workspacecheck")); check(!app.runtime.hasLiveChild)
        val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
        prepareTestBrowser(app)
        await { app.browserController?.state?.value?.closed == false }
        val browser = requireNotNull(app.browserController)
        // Clean only our prior failed public fixtures, never arbitrary user pages.
        ui { browser.state.value.tabs.filter { it.title in setOf("Browser laboratory", "Browser fixture") && it.url.startsWith("http://127.0.0.1:") }.forEach { browser.closeTab(it.id) } }
        val before = browser.state.value; val library = browser.library.state.value
        ui { check(browser.newTab() != null) }
        try { BrowserFixtureServer().use { block(activity, browser, it) } }
        catch (error: Throwable) {
            screenshot("browser-workspace-failure.png")
            File(context.cacheDir, "browser-workspace-failure-tree.txt").writeText(nodes().joinToString("\n") { "${it.text} / ${it.contentDescription}" })
            throw error
        } finally {
            ui {
                browser.revoke()
                browser.state.value.tabs.filter { tab -> before.tabs.none { it.id == tab.id } }.forEach { browser.closeTab(it.id) }
                browser.selectTab(before.activeTab)
                browser.library.setSearchEngine(BrowserSearchEngine.from(library.searchEngine))
                browser.library.setAvoidBottomControls(library.avoidBottomControls)
                browser.library.setAiControlEnabled(library.aiControlEnabled)
                if (before.authorizedClient == browser.connection.clientId) {
                    browser.setVisible(true); browser.grantConnection(); browser.setVisible(false)
                }
                browser.library.state.value.bookmarks.filter { b -> library.bookmarks.none { it.id == b.id } }.forEach { browser.library.removeBookmark(it.id) }
                browser.library.state.value.downloads.filter { d -> library.downloads.none { it.id == d.id } }.forEach { browser.library.cancel(it.id) }
            }
            SystemClock.sleep(250)
            browser.library.state.value.downloads.filter { d -> library.downloads.none { it.id == d.id } }.forEach { runCatching { browser.library.removeDownload(it.id) } }
            if (!before.backgroundEnabled) context.stopService(Intent(context, BrowserService::class.java))
            ui { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).filterIsInstance<MainActivity>().forEach { it.finish() }; if (!activity.isDestroyed) activity.finish() }
        }
    }
    private fun openPage(browser: AgentBrowserController, url: String) {
        openFromChatDrawer("浏览器", ::nodes); input(url); click("前往")
        await { !browser.state.value.loading && browser.state.value.title == "Browser laboratory" }
        find("Browser laboratory")
    }
    @Test fun browserControlTogglesWithoutReloadAndDoesNotFollowChat() = fixture { _, browser, server ->
        openPage(browser, server.base + "/")
        ui { browser.grantConnection() }
        val view = browser.webView; val origin = js(browser, "performance.timeOrigin")
        js(browser, "document.querySelector('#draft').value='control draft';true")
        fun tapControl() {
            val r = Rect().also(find("浏览器控制")::getBoundsInScreen)
            val down = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, r.exactCenterX(), r.exactCenterY(), 0)
                try { instrumentation.sendPointerSync(event) } finally { event.recycle() }
                SystemClock.sleep(60)
            }
        }
        val top = Rect().also(find("网址输入框")::getBoundsInScreen)
        tapControl(); await { browser.state.value.authorizedClient == null }
        assertFalse(browser.library.state.value.aiControlEnabled); assertTrue(browser.state.value.visible)
        assertEquals("权限切换应保留地址栏尺寸", top, Rect().also(find("网址输入框")::getBoundsInScreen))
        tapControl(); await { browser.state.value.authorizedClient == browser.connection.clientId }
        assertTrue(browser.library.state.value.aiControlEnabled); assertTrue(browser.state.value.visible)
        click("返回聊天"); await { !browser.state.value.visible }
        assertFalse("操作权开关只在浏览器内显示", nodes().any {
            it.contentDescription?.toString() == "浏览器控制" && it.isVisibleToUser
        })
        assertEquals(browser.connection.clientId, browser.state.value.authorizedClient)
        openFromChatDrawer("浏览器", ::nodes); await { browser.state.value.visible }
        find("浏览器控制")
        assertSame(view, browser.webView); assertEquals(origin, js(browser, "performance.timeOrigin"))
        assertEquals("control draft", js(browser, "document.querySelector('#draft').value"))
        screenshot("navigation-browser-control-ai.png")
        tapControl(); await { browser.state.value.authorizedClient == null }
        assertTrue(rpc(browser, "snapshot").getBoolean("ok"))
        assertEquals("permission_required", rpc(browser, "back").getJSONObject("error").getString("code"))
        screenshot("navigation-browser-control-human.png")
    }
    @Test(timeout = 120_000) fun browserControlTracksRealIdleReturnAndExplicitRevoke() = fixture { _, browser, server ->
        val originalNotice = browser.state.value.notice
        openPage(browser, server.base + "/")
        ui { browser.grantConnection() }
        val images = mutableListOf<Bitmap>()
        fun icon(expected: String, checked: Boolean): Bitmap {
            instrumentation.waitForIdleSync(); SystemClock.sleep(350)
            val r = control(browser, expected, checked).bounds()
            val inset = (8 * context.resources.displayMetrics.density).toInt(); r.inset(inset, inset)
            val full = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
            return Bitmap.createBitmap(full, r.left, r.top, r.width(), r.height()).also { full.recycle(); images.add(it) }
        }
        fun changed(a: Bitmap, b: Bitmap): Int {
            assertEquals(a.width, b.width); assertEquals(a.height, b.height)
            var count = 0
            for (y in 0 until a.height) for (x in 0 until a.width) {
                val p = a.getPixel(x, y); val q = b.getPixel(x, y)
                if (kotlin.math.abs(android.graphics.Color.red(p) - android.graphics.Color.red(q)) > 10 ||
                    kotlin.math.abs(android.graphics.Color.green(p) - android.graphics.Color.green(q)) > 10 ||
                    kotlin.math.abs(android.graphics.Color.blue(p) - android.graphics.Color.blue(q)) > 10) count++
            }
            return count
        }
        try {
            val ai = icon("AI 可操作浏览器", true)
            val location = IntArray(2); ui { browser.webView.getLocationOnScreen(location) }
            val down = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                    location[0] + browser.webView.width / 2f, location[1] + 72 * context.resources.displayMetrics.density, 0)
                try { instrumentation.sendPointerSync(event) } finally { event.recycle() }
                SystemClock.sleep(60)
            }
            val takeoverStart = SystemClock.elapsedRealtime()
            click("临时接管")
            val human = icon("你在临时操作，空闲30秒后交回 AI", false)
            assertNotNull(browser.state.value.idleReturnSeconds)
            assertTrue(changed(ai, human) > ai.width * ai.height / 4)
            click("返回聊天"); await { !browser.state.value.visible }
            // 切页后实际等待 30 秒，回到浏览器再核对授权、语义与图标。
            val deadline = SystemClock.elapsedRealtime() + 40_000
            while (browser.state.value.authorizedClient == null && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(100)
            // 授权和提示在同一个主线程回调内依次写入。在下一条主线程消息取一次快照，避免读到中间状态。
            lateinit var returned: com.tanuki.browser.BrowserState
            ui { returned = browser.state.value }
            val elapsed = SystemClock.elapsedRealtime() - takeoverStart
            assertEquals(browser.connection.clientId, returned.authorizedClient)
            assertEquals("30 秒未操作，浏览器权限已交回 AI", returned.notice)
            assertNull(returned.idleReturnSeconds)
            assertTrue("临时接管提前结束", elapsed >= 30_000)
            instrumentation.sendStatus(2, Bundle().apply { putString("idleReturn", "afterMs=$elapsed notice=true") })
            openFromChatDrawer("浏览器", ::nodes); await { browser.state.value.visible }
            assertTrue("Robot pixels must return without user input",
                changed(ai, icon("AI 可操作浏览器", true)) < ai.width * ai.height / 50)
            click("浏览器控制"); control(browser, "你在操作，AI 仅可查看", false)
            assertNull(browser.state.value.authorizedClient); assertNull(browser.state.value.idleReturnSeconds)
            assertFalse(browser.library.state.value.aiControlEnabled)
            assertTrue("Current UI must not retain an obsolete AI-return notice", nodes().none {
                it.text?.toString() == "30 秒未操作，浏览器权限已交回 AI"
            })
            SystemClock.sleep(31_000)
            assertNull(browser.state.value.authorizedClient)
            assertTrue(changed(human, icon("你在操作，AI 仅可查看", false)) < human.width * human.height / 50)
            ui { browser.notify("合成下载提示"); browser.grantConnection(); browser.takeControl() }
            assertEquals("Other notices survive authority changes", "合成下载提示", browser.state.value.notice)
        } finally {
            images.forEach { it.recycle() }
            ui { if (originalNotice == null) browser.dismissNotice() else browser.notify(originalNotice) }
        }
    }
    @Test fun browserControlCannotGrantOnPrivateLoginPage() = fixture { _, browser, server ->
        openPage(browser, server.base + "/")
        ui {
            browser.takeControl()
            // 仅标记本轮新建的合成页，不访问真实登录数据。
            val tabs = AgentBrowserController::class.java.getDeclaredField("tabs").apply { isAccessible = true }.get(browser) as List<*>
            val state = browser.state.value
            val index = state.tabs.indexOfFirst { it.id == state.activeTab && it.url == server.base + "/" }
            check(index >= 0)
            val tab = tabs[index]!!
            check(tab.javaClass.getDeclaredField("id").apply { isAccessible = true }.get(tab) == state.activeTab)
            tab.javaClass.getDeclaredField("privateLogin").apply { isAccessible = true }.setBoolean(tab, true)
            browser.selectTab(browser.state.value.activeTab)
        }
        assertTrue(browser.state.value.privatePage)
        control(browser, "登录授权页，AI 不可查看或操作", false, enabled = false)
        find("登录授权页 · AI 不可查看或操作")
        click("返回聊天"); await { !browser.state.value.visible }
        openFromChatDrawer("浏览器", ::nodes); await { browser.state.value.visible }
        val point = control(browser, "登录授权页，AI 不可查看或操作", false, enabled = false).bounds()
        val down = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, point.exactCenterX(), point.exactCenterY(), 0)
            try { instrumentation.sendPointerSync(event) } finally { event.recycle() }
        }
        assertNull(browser.state.value.authorizedClient)
        assertFalse(browser.library.state.value.aiControlEnabled)
        assertEquals("private_page", rpc(browser, "snapshot").getJSONObject("error").getString("code"))
    }
    @Test fun compactChromeUsesViewportToItsBottomEdge() = fixture { _, browser, server ->
        ui { browser.library.setAvoidBottomControls(false) }
        openPage(browser, server.base + "/")
        val web = browser.webView
        visualFrame(web)
        fun bounds(node: AccessibilityNodeInfo) = Rect().also(node::getBoundsInScreen)
        val address = bounds(find("网址输入框"))
        val control = bounds(find("浏览器控制"))
        assertTrue("地址和权限开关应同处顶栏", control.centerY() in address.top..address.bottom)
        assertTrue("权限开关不可覆盖输入区", control.left >= address.right)
        val back = bounds(find("后退")); val tabs = bounds(find("页面总览"))
        assertTrue("Navigation tools sit below the address", back.top >= address.bottom && tabs.top >= address.bottom)
        val location = IntArray(2)
        ui { web.getLocationOnScreen(location) }
        assertTrue("Tools stay above the page", back.bottom <= location[1] && tabs.bottom <= location[1])
        val close = bounds(find("返回聊天"))
        assertTrue("返回聊天与地址栏应在同一行", close.centerY() in address.top..address.bottom)
        val webBottom = location[1] + web.height
        assertFalse("网页下方不应保留导航栏", nodes().any {
            it.isVisibleToUser && bounds(it).top >= webBottom &&
                (it.text?.toString() in setOf("聊天", "文件", "工作台") || it.contentDescription?.toString() in setOf("聊天", "文件", "工作台"))
        })
        val origin = js(browser, "performance.timeOrigin")
        val x = location[0] + web.width / 2
        val y = webBottom - (2 * context.resources.displayMetrics.density).toInt()
        fun paint(color: String, red: Boolean): Int {
            js(browser, "document.documentElement.style.background='$color';document.body.style.background='$color'")
            visualFrame(web)
            var pixel = 0
            awaitPixels({ "网页底部未绘制 $color，采样=($x,$y) 底边=$webBottom 实际=${Integer.toHexString(pixel)}" }) { pixels ->
                pixel = pixels.getPixel(x, y)
                if (red) Color.red(pixel) - Color.blue(pixel) > 25 else Color.blue(pixel) - Color.red(pixel) > 25
            }
            ui {
                val end = IntArray(2)
                web.getLocationOnScreen(end)
                assertEquals(x, end[0] + web.width / 2)
                assertEquals(webBottom, end[1] + web.height)
            }
            return pixel
        }
        // 保持原来的正中、距视口底部 2dp 的同一像素和红蓝两次差值要求。
        val red = paint("rgb(255,32,32)", true)
        val blue = paint("rgb(32,32,255)", false)
        assertTrue("Red web pixels paint at the safe viewport bottom", Color.red(red) - Color.red(blue) > 25)
        assertTrue("Blue web pixels paint at the safe viewport bottom", Color.blue(blue) - Color.blue(red) > 25)
        screenshot("browser-compact.png")
        click("页面总览"); find("新建页面"); click("返回浏览器")
        click("返回聊天"); openFromChatDrawer("浏览器", ::nodes); find("网址输入框")
        assertSame(web, browser.webView); assertEquals(origin, js(browser, "performance.timeOrigin"))
        click("浏览器进入全屏"); find("浏览器退出全屏"); click("浏览器退出全屏"); find("网址输入框")
        assertSame(web, browser.webView); assertEquals(origin, js(browser, "performance.timeOrigin"))
    }

    @Test fun bottomPageControlsStayClickableWithoutNavigationOrExtraInsets() = fixture { _, browser, _ ->
        FixedBottomControlsFixture.Server().use { server ->
            ui { browser.library.setAvoidBottomControls(false) }
            openPage(browser, server.url)
            val view = browser.webView
            val origin = js(browser, "performance.timeOrigin")
            val initialHeight = view.height
            click("浏览器菜单"); click("浏览器设置"); click("通用")
            find("搜索引擎")
            assertFalse("无底栏时应隐藏避让选项", nodes().any { it.text?.toString() == "避让网页底部控件" })
            click("返回浏览器"); click("返回浏览器")
            await { view.height == initialHeight && view.isShown }
            val painted = CountDownLatch(1)
            ui { view.postVisualStateCallback(1, object : android.webkit.WebView.VisualStateCallback() {
                override fun onComplete(requestId: Long) { painted.countDown() }
            }) }
            assertTrue("网页必须恢复绘制", painted.await(10, TimeUnit.SECONDS))
            assertSame(view, browser.webView); assertEquals(origin, js(browser, "performance.timeOrigin"))
            ui { browser.takeControl() }
            instrumentation.waitForIdleSync(); SystemClock.sleep(300)
            fun browserSelected(): Boolean = browser.state.value.visible && nodes().any {
                it.isVisibleToUser && it.contentDescription?.toString() == "网址输入框"
            }
            assertTrue("触摸前应显示浏览器", browserSelected())
            screenshot("browser-fixed-bottom-before.png")
            for ((id, event) in listOf("fixed-send" to "send", "fixed-more" to "more", "fixed-input" to "focus")) {
                val geometry = js(browser, "(()=>{const r=document.getElementById('$id').getBoundingClientRect();return {x:r.x+r.width/2,y:r.y+r.height/2,w:innerWidth,h:innerHeight}})()") as JSONObject
                val location = IntArray(2)
                var width = 0; var height = 0
                ui { browser.webView.getLocationOnScreen(location); width = browser.webView.width; height = browser.webView.height }
                val x = location[0] + geometry.getDouble("x").toFloat() * width / geometry.getDouble("w").toFloat()
                val y = location[1] + geometry.getDouble("y").toFloat() * height / geometry.getDouble("h").toFloat()
                // 只从 DOM 读取坐标；事件必须经过屏幕触摸，不能用无障碍或 JS 点击绕过导航。
                // 同步发送按下事件会等待窗口事务。在设备繁忙时，等到可以发抬起事件已经成了长按。
                // 保留真实触摸和时间戳，只让抬起事件等待派发。禁止重复点击补偿失败。
                val automation = instrumentation.uiAutomation
                val down = SystemClock.uptimeMillis()
                fun inject(action: Int, at: Long) {
                    val touch = MotionEvent.obtain(down, at, action, x, y, 0).apply {
                        source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                    }
                    try {
                        assertTrue("触摸未注入 $id", automation.injectInputEvent(touch, action == MotionEvent.ACTION_UP))
                    } finally { touch.recycle() }
                }
                inject(MotionEvent.ACTION_DOWN, down)
                SystemClock.sleep(60)
                val up = SystemClock.uptimeMillis()
                inject(MotionEvent.ACTION_UP, up)
                val limit = android.view.ViewConfiguration.getLongPressTimeout()
                // 由合成网页记录实际收到的触摸及点击次数。读取不改变当前选择或焦点。
                val deadline = SystemClock.elapsedRealtime() + 3_000
                var report: JSONObject
                do {
                    report = js(browser, "window.__fixedBottomEvents") as JSONObject
                    if (report.getInt(event) != 0 || report.getInt("menus") != 0) break
                    SystemClock.sleep(50)
                } while (SystemClock.elapsedRealtime() < deadline)
                val count = report.getInt(event)
                val elapsed = report.getDouble("up") - report.getDouble("down")
                val selected = browserSelected()
                val evidence = "control=$event downMs=${up - down} pageMs=$elapsed count=$count selected=$selected"
                instrumentation.sendStatus(2, Bundle().apply { putString("bottomControl", evidence) })
                assertTrue("网页底部控件触摸失败 $evidence", up - down in 1 until limit.toLong() &&
                    elapsed > 0 && elapsed < limit && report.getInt("menus") == 0 &&
                    report.getString("target") == id && count == 1 && selected)
            }
            // 兼容旧版已开启避让的用户，无底栏时不能缩小可见区域。
            ui { browser.library.setAvoidBottomControls(true) }
            instrumentation.waitForIdleSync()
            assertEquals(initialHeight, view.height)
            assertSame(view, browser.webView); assertEquals(origin, js(browser, "performance.timeOrigin"))
            assertEquals(1, (js(browser, "window.__fixedBottomEvents.send") as Number).toInt())
        }
    }

    @Test fun revokedAiKeepsBrowserEntryAndUserPageVisible() = fixture { _, browser, server ->
        openPage(browser, server.base + "/")
        if (browser.state.value.authorizedClient == null) click("浏览器控制")
        val view = browser.webView
        val epoch = js(browser, "performance.timeOrigin")
        js(browser, "document.querySelector('#draft').value='human draft';true")
        click("浏览器控制")
        click("返回聊天"); await { !browser.state.value.visible }; assertNull(browser.state.value.authorizedClient); openFromChatDrawer("浏览器", ::nodes)
        find("Browser laboratory")
        assertSame(view, browser.webView)
        assertEquals(epoch, js(browser, "performance.timeOrigin"))
        assertEquals("human draft", js(browser, "document.querySelector('#draft').value"))
        visualFrame(view)
        val page = Rect()
        ui { assertTrue(view.isShown); assertTrue(view.getGlobalVisibleRect(page)) }
        assertTrue(page.width() > 0 && page.height() > 0)
        // 核对真实网页色块，避免仅有可访问性节点而画面空白仍被计为通过。
        var orange = 0
        awaitPixels({ "撤权后网页应继续绘制，视口=$page 橙色采样=$orange" }) { pixels ->
            orange = 0
            for (y in page.top.coerceAtLeast(0) until page.bottom.coerceAtMost(pixels.height) step 4)
                for (x in page.left.coerceAtLeast(0) until page.right.coerceAtMost(pixels.width) step 4)
                    if ((pixels.getPixel(x, y) and 0xffffff) == 0xee7733) orange++
            orange > 5
        }
        assertNull(browser.state.value.authorizedClient)
        assertFalse(browser.library.state.value.aiControlEnabled)
        assertTrue(rpc(browser, "snapshot").getJSONObject("result").getString("text").contains("Browser laboratory"))
        assertTrue(rpc(browser, "screenshot").getJSONObject("result").getInt("width") > 0)
        assertEquals("permission_required", rpc(browser, "back").getJSONObject("error").getString("code"))
        input(server.base + "/second"); click("前往")
        await { browser.state.value.url.endsWith("/second") && !browser.state.value.loading }
        find("Browser laboratory")
        assertNull(browser.state.value.authorizedClient)
        assertFalse(browser.library.state.value.aiControlEnabled)
    }
    @Test fun defaultConnectionAndTouchTakeoverSurviveBackgroundAndRecreation() = fixture { activity, browser, server ->
        openPage(browser, server.base + "/")
        if (browser.state.value.authorizedClient == null) click("浏览器控制")
        assertTrue(rpc(browser, "request_control").getJSONObject("result").getBoolean("authorized"))
        await { browser.state.value.backgroundEnabled && browser.state.value.authorizedClient == browser.connection.clientId }
        val target = Rect().also(find("Browser laboratory")::getBoundsInScreen)
        fun touchPage() {
            val down = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, target.exactCenterX(), target.exactCenterY(), 0)
                try { instrumentation.sendPointerSync(event) } finally { event.recycle() }
            }
        }
        touchPage(); find("收回 AI 浏览器操作权限？"); assertTrue(rpc(browser, "snapshot").getBoolean("ok")); assertFalse(rpc(browser, "back").getBoolean("ok"))
        screenshot("browser-touch-takeover.png"); click("继续交给 AI")
        assertTrue(rpc(browser, "snapshot").getBoolean("ok"))
        touchPage(); click("临时接管"); assertTrue(browser.library.state.value.aiControlEnabled)
        assertNotNull(browser.state.value.idleReturnSeconds)
        click("浏览器控制"); click("浏览器控制"); assertFalse(browser.library.state.value.aiControlEnabled)
        click("返回聊天"); openFromChatDrawer("文件", ::nodes); click("返回聊天"); openFromChatDrawer("浏览器", ::nodes); assertNull(browser.state.value.authorizedClient)
        click("浏览器控制"); assertTrue(browser.library.state.value.aiControlEnabled)
        val view = browser.webView
        val time = js(browser, "performance.timeOrigin")
        js(browser, "document.querySelector('#draft').value='keep draft';window.__probeTick=0;setInterval(()=>window.__probeTick++,200);true")
        click("返回聊天"); assertTrue(rpc(browser, "snapshot").getJSONObject("result").getString("text").contains("Browser laboratory"))
        // Real cross-app dragging/resizing is covered by BrowserOverlayPresentationTest.
        openFromChatDrawer("浏览器", ::nodes); find("Browser laboratory"); assertSame(view, browser.webView)
        assertEquals("keep draft", js(browser, "document.querySelector('#draft').value"))
        assertEquals(time, js(browser, "performance.timeOrigin"))
        ui { activity.moveTaskToBack(true) }
        await { !browser.state.value.visible }
        SystemClock.sleep(1200)
        assertTrue(rpc(browser, "snapshot").getJSONObject("result").getString("text").contains("Browser laboratory"))
        assertEquals(browser.connection.clientId, browser.state.value.authorizedClient)
        assertTrue((js(browser, "window.__probeTick") as Number).toInt() > 0)
        instrumentation.uiAutomation.executeShellCommand("am start -n ${context.packageName}/com.tanuki.MainActivity").close()
        var resumed: MainActivity? = null
        await { ui { resumed = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).filterIsInstance<MainActivity>().firstOrNull() }; resumed != null }
        val old = resumed!!
        ui { old.recreate() }
        await { ui { resumed = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).filterIsInstance<MainActivity>().firstOrNull() }; resumed != null && resumed !== old }
        assertSame(browser, app.browserController); assertSame(view, browser.webView)
        assertTrue(rpc(browser, "snapshot").getJSONObject("result").getString("text").contains("Browser laboratory"))
        assertEquals("keep draft", js(browser, "document.querySelector('#draft').value"))
        assertEquals(time, js(browser, "performance.timeOrigin"))
        context.startService(Intent(context, BrowserService::class.java).setAction("REVOKE"))
        await { browser.state.value.authorizedClient == null }
        assertTrue(rpc(browser, "snapshot").getBoolean("ok")); assertFalse(rpc(browser, "back").getBoolean("ok"))
    }
    @Test fun tabOverviewCanCreateBeyondTwelveWithAnAccessibleBadge() = fixture { _, browser, server ->
        openFromChatDrawer("浏览器", ::nodes)
        val count = maxOf(13, browser.state.value.tabs.size + 1)
        ui { while (browser.state.value.tabs.size < count) assertNotNull(browser.newTab()) }
        click("页面总览"); find("$count 个页面")
        assertTrue(find("新建页面").isEnabled)
        click("新建页面")
        await { browser.state.value.tabs.size == count + 1 }
        assertEquals("${count + 1} 个页面", androidx.core.view.accessibility.AccessibilityNodeInfoCompat.wrap(find("页面总览")).stateDescription?.toString())
        screenshot("browser-tab-badge.png")
        click("页面总览"); find("${count + 1} 个页面"); click("返回浏览器")
        input(server.base + "/"); click("前往")
        await { !browser.state.value.loading && browser.state.value.title == "Browser laboratory" }
        if (browser.state.value.authorizedClient != null) click("浏览器控制")
        js(browser, "window.open('/second','_blank');true")
        SystemClock.sleep(250)
        assertEquals("Automatic popups stay blocked", count + 1, browser.state.value.tabs.size)
        val link = Rect().also(find("Open second page")::getBoundsInScreen)
        val down = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, link.exactCenterX(), link.exactCenterY(), 0)
            try { instrumentation.sendPointerSync(event) } finally { event.recycle() }
            SystemClock.sleep(60)
        }
        await { browser.state.value.tabs.size == count + 2 && browser.state.value.url.endsWith("/second") }
    }
    @Test fun multiPageOverviewBookmarksAndHistoryUseNativeControls() = fixture { _, browser, server ->
        openPage(browser, server.base + "/")
        if (browser.state.value.authorizedClient != null) click("浏览器控制")
        val first = browser.state.value.activeTab; val view = browser.webView
        js(browser, "document.querySelector('#draft').value='tab one';true")
        click("页面总览"); click("新建页面"); await { browser.state.value.activeTab != first }; val second = browser.state.value.activeTab
        input(server.base + "/second"); click("前往"); await { browser.state.value.url.endsWith("/second") && !browser.state.value.loading }
        click("页面总览"); find("关闭此页"); screenshot("browser-pages-overview.png")
        click(server.base + "/"); await { browser.state.value.activeTab == first }
        assertSame(view, browser.webView); assertEquals("tab one", js(browser, "document.querySelector('#draft').value"))
        click("浏览器菜单"); click("收藏当前页")
        input("Native saved fixture", "收藏名称"); input("Research", "收藏文件夹"); click("保存收藏")
        await { browser.library.state.value.bookmarks.any { it.title == "Native saved fixture" && it.folder == "Research" } }
        click("浏览器菜单"); click("收藏夹"); find("Research"); find("Native saved fixture"); screenshot("browser-bookmarks.png"); click("返回浏览器")
        click("浏览器菜单"); click("历史记录"); find("Browser laboratory"); screenshot("browser-persistent-history.png"); click("返回浏览器")
        ui { browser.selectTab(second) }; await { browser.state.value.activeTab == second }
        click("页面总览"); click("关闭此页"); click("返回浏览器")
        assertTrue(browser.state.value.tabs.isNotEmpty()); assertNull(browser.state.value.authorizedClient)
    }
    @Test fun fullscreenRoundTripsRestoreChromePositionWithoutReload() = fixture { _, browser, server ->
        openPage(browser, server.base + "/")
        ui { browser.takeControl() }
        val view = browser.webView
        val origin = js(browser, "performance.timeOrigin")
        js(browser, "document.querySelector('#draft').value='round-trip draft';true")
        fun geometry(): List<Int> {
            val address = Rect().also(find("网址输入框")::getBoundsInScreen)
            val page = Rect()
            ui { view.getGlobalVisibleRect(page) }
            return listOf(address.top, page.top, page.height())
        }
        val before = geometry()
        repeat(3) { cycle ->
            click("浏览器进入全屏"); find("浏览器退出全屏")
            await { view.height > before[2] }
            if (cycle == 1) instrumentation.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
            else click("浏览器退出全屏")
            // 先等原生栏恢复，避免通用查找器在过渡帧误滚动网页寻找不存在的控件。
            await { nodes().any { it.contentDescription?.toString() == "网址输入框" && it.isVisibleToUser } }
            find("网址输入框")
            try { await { geometry() == before } }
            catch (error: AssertionError) { throw AssertionError("Fullscreen cycle $cycle shifted chrome: before=$before after=${geometry()}", error) }
            assertSame(view, browser.webView)
            assertEquals(origin, js(browser, "performance.timeOrigin"))
            assertEquals("round-trip draft", js(browser, "document.querySelector('#draft').value"))
        }
        screenshot("browser-fullscreen-roundtrip.png")
    }
    @Test fun newBrowserPageDefaultsToWindowsAndFullscreenKeepsTheDocument() = fixture { activity, browser, server ->
        assertEquals("WINDOWS", browser.state.value.pageMode)
        openPage(browser, server.base + "/")
        await { server.userAgent.contains("Windows NT") && !browser.state.value.loading }
        assertTrue(js(browser, "navigator.userAgent").toString().contains("Windows NT"))
        val view = browser.webView
        val epoch = js(browser, "performance.timeOrigin")
        js(browser, "document.querySelector('#draft').value='fullscreen draft';true")
        fun barVisibility(): List<Boolean> {
            var result = emptyList<Boolean>()
            ui {
                val insets = WindowInsetsCompat.toWindowInsetsCompat(requireNotNull(activity.window.decorView.rootWindowInsets), activity.window.decorView)
                result = listOf(WindowInsetsCompat.Type.statusBars(), WindowInsetsCompat.Type.navigationBars(),
                    WindowInsetsCompat.Type.captionBar(), WindowInsetsCompat.Type.systemBars()).map(insets::isVisible)
            }
            return result
        }
        val initialBars = barVisibility()
        assertTrue("Status/navigation bars must initially be visible", initialBars.take(2).all { it })
        var beforeHeight = 0
        ui { beforeHeight = view.height }
        click("浏览器进入全屏")
        find("浏览器退出全屏")
        await { var height = 0; ui { height = view.height }; height > beforeHeight }
        assertSame(view, browser.webView)
        assertEquals(epoch, js(browser, "performance.timeOrigin"))
        assertEquals("fullscreen draft", js(browser, "document.querySelector('#draft').value"))
        ui { assertEquals(android.view.View.LAYER_TYPE_HARDWARE, view.layerType) }
        // 手机没有captionBar，不能把组合systemBars的false当作状态栏/导航栏都已隐藏。
        await { barVisibility().take(2).none { it } }
        screenshot("browser-immersive-windows.png")
        instrumentation.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
        await { nodes().any { it.contentDescription?.toString() == "浏览器进入全屏" && it.isVisibleToUser } }
        find("浏览器进入全屏")
        ui { assertEquals(android.view.View.LAYER_TYPE_NONE, view.layerType) }
        try {
            await { barVisibility() == initialBars }
        } catch (error: AssertionError) {
            throw AssertionError("System bar visibility [status,navigation,caption,combined]: initial=$initialBars restored=${barVisibility()}", error)
        }
        assertEquals(epoch, js(browser, "performance.timeOrigin"))
        assertEquals("fullscreen draft", js(browser, "document.querySelector('#draft').value"))
        click("浏览器进入全屏"); click("浏览器退出全屏")
        find("浏览器进入全屏")
        assertEquals(epoch, js(browser, "performance.timeOrigin"))
    }
    @Test fun emptyBrowserCanExitFullscreenWithoutFocusingAMissingAddressField() = fixture { _, browser, _ ->
        openFromChatDrawer("浏览器", ::nodes)
        assertTrue(browser.state.value.url.isEmpty())
        click("浏览器进入全屏")
        find("浏览器退出全屏")
        click("退出全屏后输入网址")
        find("网址输入框")
        find("浏览器进入全屏")
    }
    @Test fun displayModesSearchFindZoomCaptureAndDownloadAreUsable() = fixture { _, browser, server ->
        openPage(browser, server.base + "/mode-sample")
        if (browser.state.value.authorizedClient != null) click("浏览器控制")
        click("浏览器菜单"); screenshot("browser-menu-grouped.png"); click("浏览器设置"); screenshot("browser-settings-groups.png")
        click("通用"); click("搜索引擎"); click("DuckDuckGo"); click("完成")
        assertEquals("DUCKDUCKGO", browser.library.state.value.searchEngine)
        click("返回浏览器"); click("返回浏览器")
        fun applyMode(label: String, mode: String, expected: String) {
            click("浏览器菜单"); click("工具箱")
            if (mode == "WINDOWS") screenshot("browser-toolbox.png")
            click("页面显示模式"); click(label)
            if (mode == "MAC") screenshot("browser-display-modes.png")
            // 默认已经是 Windows。旧文档的模式、请求头和空闲状态可能同时满足，必须先看到新的文档请求。
            val before = server.modePages.get()
            click("应用并重新加载")
            await { server.modePages.get() > before && server.modePageAgent.contains(expected) &&
                browser.state.value.pageMode == mode && !browser.state.value.loading }
            visualFrame(browser.webView)
            val result = js(browser, "({visit:Number(document.documentElement.dataset.visit),agent:navigator.userAgent})") as JSONObject
            val visit = result.getInt("visit")
            assertTrue("未核对到重载后的主文档", visit > before && visit == server.modePages.get())
            assertTrue("显示模式未更新", result.getString("agent").contains(expected))
            instrumentation.sendStatus(2, Bundle().apply { putString("displayMode", "mode=$mode before=$before visit=$visit") })
        }
        applyMode("Windows PC", "WINDOWS", "Windows NT")
        applyMode("Mac", "MAC", "Macintosh")
        applyMode("移动端", "MOBILE", "Android")
        val mobileTab = browser.state.value.activeTab
        ui { assertNotNull(browser.newTab()) }
        assertEquals("WINDOWS", browser.state.value.pageMode)
        ui { browser.selectTab(mobileTab) }
        assertEquals("MOBILE", browser.state.value.pageMode)
        click("浏览器菜单"); click("工具箱"); click("页内查找"); input("needle", field = "页内查找输入框"); await { browser.state.value.findCount == 3 }
        click("下一个匹配"); await { browser.state.value.findIndex > 0 }; screenshot("browser-find.png"); click("关闭查找")
        click("浏览器菜单"); click("工具箱"); click("网页缩放"); click("放大网页"); await { browser.state.value.zoomPercent > 100 }; screenshot("browser-zoom.png"); click("恢复 100%"); click("完成")
        click("浏览器菜单"); click("工具箱"); click("截取网页画面")
        await { browser.library.state.value.downloads.any { it.image && it.status == "已完成" } }
        find("打开"); find("导出"); screenshot("browser-capture-library.png"); click("返回浏览器")
        val link = Rect().also(find("下载测试文件")::getBoundsInScreen)
        val touchTime = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(touchTime, SystemClock.uptimeMillis(), action, link.exactCenterX(), link.exactCenterY(), 0)
            try { instrumentation.sendPointerSync(event) } finally { event.recycle() }
            SystemClock.sleep(60)
        }
        find("下载此文件？"); assertTrue(browser.library.state.value.downloads.none { !it.image && it.url.startsWith(server.base) })
        click("确认下载")
        await { browser.library.state.value.downloads.any { it.url == server.base + "/file" && it.status == "已完成" } }
        val record = browser.library.state.value.downloads.first { it.url == server.base + "/file" }
        assertEquals(BrowserFixtureServer.FILE_BODY, browser.library.file(record.id).readText())
        find("browser-fixture.txt"); screenshot("browser-downloads.png"); click("返回浏览器")
        assertNull(browser.state.value.authorizedClient)
    }
}
