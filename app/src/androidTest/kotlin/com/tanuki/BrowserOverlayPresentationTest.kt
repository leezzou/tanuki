package com.tanuki

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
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

/** Real SYSTEM_ALERT_WINDOW + native WindowManager gestures. Only the verification package. */
class BrowserOverlayPresentationTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val automation get() = instrumentation.uiAutomation
    private val context get() = instrumentation.targetContext
    private val app get() = context.applicationContext as TanukiApp
    private fun ui(block: () -> Unit) = instrumentation.runOnMainSync(block)
    private fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).bufferedReader().use { it.readText() }
    private fun await(message: String = "Overlay state did not settle", condition: () -> Boolean) {
        repeat(160) { if (condition()) return; SystemClock.sleep(50) }; assertTrue(message, condition())
    }
    private fun nodes(onlyApp: Boolean = true): List<AccessibilityNodeInfo> {
        val result = arrayListOf<AccessibilityNodeInfo>()
        val queue = java.util.ArrayDeque<AccessibilityNodeInfo>()
        automation.windows.mapNotNull { it.root }.filter { !onlyApp || it.packageName?.toString() == context.packageName }.forEach(queue::add)
        if (queue.isEmpty()) automation.rootInActiveWindow?.takeIf { !onlyApp || it.packageName?.toString() == context.packageName }?.let(queue::add)
        while (queue.isNotEmpty() && result.size < 1800) {
            val node = queue.removeFirst(); if (!node.refresh()) continue
            result += node; for (index in 0 until node.childCount) node.getChild(index)?.let(queue::addLast)
        }
        return result
    }
    private fun find(label: String): AccessibilityNodeInfo {
        repeat(60) {
            nodes().lastOrNull { it.isVisibleToUser && (it.text?.toString() == label || it.contentDescription?.toString() == label) }?.let { return it }
            SystemClock.sleep(100)
        }
        error("Missing overlay control: $label")
    }
    private fun click(label: String) {
        var node: AccessibilityNodeInfo? = find(label)
        while (node != null && !node.isClickable) node = node.parent
        check(node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) { "Cannot click $label" }; SystemClock.sleep(150)
    }
    private fun bounds(label: String) = Rect().also(find(label)::getBoundsInScreen)
    private fun gesture(x: Float, y: Float, dx: Float = 0f, dy: Float = 0f) {
        val down = SystemClock.uptimeMillis()
        for (step in 0..7) {
            val action = when (step) { 0 -> MotionEvent.ACTION_DOWN; 7 -> MotionEvent.ACTION_UP; else -> MotionEvent.ACTION_MOVE }
            val fraction = step / 7f
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x + dx * fraction, y + dy * fraction, 0)
            // Unlike Instrumentation.sendPointerSync, UiAutomation does not supply a pointer
            // source for us. An UNKNOWN-source event is not a real finger tap for EditText/IME.
            event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
            try { assertTrue(automation.injectInputEvent(event, true)) } finally { event.recycle() }; SystemClock.sleep(35)
        }
        SystemClock.sleep(200)
    }
    private fun tap(label: String, settleMs: Long = 200) {
        val r = bounds(label); val down = SystemClock.uptimeMillis()
        // A tap is not the multi-MOVE drag helper: a slow injected drag can become an
        // EditText selection long-press, which correctly suppresses click/soft keyboard.
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, r.exactCenterX(), r.exactCenterY(), 0)
            event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
            try { assertTrue(automation.injectInputEvent(event, true)) } finally { event.recycle() }
            if (action == MotionEvent.ACTION_DOWN) SystemClock.sleep(45)
        }
        if (settleMs > 0) SystemClock.sleep(settleMs)
    }
    private fun screenshot(name: String) {
        instrumentation.waitForIdleSync(); SystemClock.sleep(350)
        val bitmap = requireNotNull(automation.takeScreenshot())
        File(context.cacheDir, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle()
    }
    private fun js(browser: AgentBrowserController, source: String): Any? {
        val done = CountDownLatch(1); var result: Any? = null
        ui { browser.webView.evaluateJavascript(source) { result = JSONTokener(it).nextValue(); done.countDown() } }
        assertTrue(done.await(10, TimeUnit.SECONDS)); return result
    }
    private fun snapshot(browser: AgentBrowserController) = rpc(browser, "snapshot")
    private fun rpc(browser: AgentBrowserController, method: String, params: JSONObject = JSONObject()): JSONObject {
        val c = browser.connection
        val body = JSONObject().put("id", 1).put("clientId", c.clientId).put("method", method).put("params", params).toString().toByteArray()
        return Socket("127.0.0.1", c.port).use { socket ->
            socket.soTimeout = 15_000
            socket.getOutputStream().apply { write("POST /rpc HTTP/1.1\r\nHost: 127.0.0.1:${c.port}\r\nAuthorization: Bearer ${c.token}\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray()); write(body); flush() }
            JSONObject(socket.getInputStream().bufferedReader().readText().substringAfter("\r\n\r\n"))
        }
    }
    private fun permission(allow: Boolean) {
        shell("appops set ${context.packageName} SYSTEM_ALERT_WINDOW ${if (allow) "allow" else "deny"}")
        await("Overlay AppOp did not change") { Settings.canDrawOverlays(context) == allow }
    }
    private fun fixture(block: (MainActivity, AgentBrowserController, BrowserFixtureServer) -> Unit) {
        check(context.packageName.endsWith(".workspacecheck")); check(!app.runtime.hasLiveChild)
        val oldFlags = automation.serviceInfo.flags
        automation.serviceInfo = automation.serviceInfo.apply { flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS }
        val oldMode = Regex("SYSTEM_ALERT_WINDOW: (allow|deny|ignore|default)").find(shell("appops get ${context.packageName} SYSTEM_ALERT_WINDOW"))?.groupValues?.get(1) ?: "default"
        val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
        prepareTestBrowser(app)
        await { app.browserController?.state?.value?.closed == false }
        val browser = requireNotNull(app.browserController)
        check(browser.state.value.overlayFrame == null) { "Do not disrupt an existing user overlay" }
        val before = browser.state.value; val wasEnabled = browser.library.state.value.aiControlEnabled
        val geometry = context.getSharedPreferences("browser-overlay-geometry", 0)
        val oldGeometry = geometry.all
        check(geometry.edit().clear().commit())
        try {
            // 前一用例可能已撤权；通过原生入口恢复当前连接，不借RPC自行授权。
            openFromChatDrawer("浏览器") { nodes() }; await { browser.state.value.visible }
            ui {
                check(browser.newTab() != null); browser.grantConnection()
                assertEquals(browser.connection.clientId, browser.state.value.authorizedClient)
            }
            await("浏览器前台服务没有完成启动") { browser.state.value.backgroundEnabled }
            BrowserFixtureServer().use { block(activity, browser, it) }
        }
        catch (error: Throwable) {
            runCatching { screenshot("system-overlay-failure.png") }
            File(context.cacheDir, "system-overlay-failure.txt").writeText(nodes().joinToString("\n") { "${it.className} | ${it.text} | ${it.contentDescription} | ${Rect().also(it::getBoundsInScreen)}" })
            throw error
        } finally {
            ui { app.hideBrowserOverlay() }
            await { browser.state.value.overlayFrame == null }
            shell("appops set ${context.packageName} SYSTEM_ALERT_WINDOW $oldMode")
            ui {
                browser.state.value.tabs.filter { tab -> before.tabs.none { it.id == tab.id } }.forEach { browser.closeTab(it.id) }
                browser.selectTab(before.activeTab)
                if (before.authorizedClient == browser.connection.clientId) browser.grantConnection() else browser.revoke()
                browser.library.setAiControlEnabled(wasEnabled)
                if (before.backgroundEnabled && before.authorizedClient == null) restoreManualBackground(browser)
                ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).filterIsInstance<MainActivity>().forEach { it.finish() }
                if (!activity.isDestroyed) activity.finish()
            }
            // 通知停止会真正销毁服务。若测试之前已有授权，恢复它也会异步申请前台服务。
            if (before.backgroundEnabled) {
                await("恢复浏览器后台后未完成前台注册") { browser.state.value.backgroundEnabled }
                assertEquals(before.authorizedClient, browser.state.value.authorizedClient)
            } else if (browser.state.value.backgroundEnabled) {
                context.stopService(Intent(context, BrowserService::class.java))
                await("测试创建的浏览器服务未退出") { !browser.state.value.backgroundEnabled }
            }
            geometry.edit().clear().apply {
                oldGeometry.forEach { (key, value) -> when (value) {
                    is Float -> putFloat(key, value); is Int -> putInt(key, value); is Long -> putLong(key, value)
                    is Boolean -> putBoolean(key, value); is String -> putString(key, value)
                } }
            }.commit()
            automation.serviceInfo = automation.serviceInfo.apply { flags = oldFlags }
        }
    }
    private fun restoreManualBackground(browser: AgentBrowserController) {
        // 只恢复这台测试机原有的后台服务，不能把手动浏览状态变成 AI 获权。
        check(browser.state.value.authorizedClient == null)
        if (!browser.state.value.backgroundEnabled) app.startBrowserBackground()
    }

    @Test fun backgroundWithoutAiControlCanBeRestoredIndependently() = fixture { _, browser, _ ->
        ui { browser.takeControl() }
        assertFalse(browser.library.state.value.aiControlEnabled)
        val service = Intent(context, BrowserService::class.java)
        check(context.stopService(service))
        await { !browser.state.value.backgroundEnabled }
        ui { restoreManualBackground(browser) }
        await { browser.state.value.backgroundEnabled }
        assertFalse(browser.library.state.value.aiControlEnabled)
        assertNull(browser.state.value.authorizedClient)
        assertFalse(rpc(browser, "back").getBoolean("ok"))
    }

    private fun show(browser: AgentBrowserController, server: BrowserFixtureServer) {
        permission(true)
        ui { browser.navigate(server.base + "/") }
        await { !browser.state.value.loading && browser.state.value.title == "Browser laboratory" }
        click("浏览器小窗")
        await { browser.state.value.overlayFrame != null }
        find("拖动浏览器悬浮窗"); find("Browser laboratory")
    }

    @Test fun revokedAiCanStillOpenAndViewBrowserOverlay() = fixture { _, browser, server ->
        permission(true)
        ui { browser.navigate(server.base + "/") }
        await { !browser.state.value.loading && browser.state.value.title == "Browser laboratory" }
        click("浏览器控制")
        val view = browser.webView
        val epoch = js(browser, "performance.timeOrigin")
        assertNull(browser.state.value.authorizedClient); click("浏览器小窗")
        await { browser.state.value.overlayFrame != null }
        find("Browser laboratory"); find("你在操作 · AI 可查看")
        val page = Rect()
        ui { assertSame(view, browser.webView); assertTrue(view.isShown); assertTrue(view.getGlobalVisibleRect(page)) }
        assertTrue(page.width() > 0 && page.height() > 0)
        assertEquals(epoch, js(browser, "performance.timeOrigin"))
        assertNull(browser.state.value.authorizedClient)
        assertFalse(browser.library.state.value.aiControlEnabled)
        assertTrue(rpc(browser, "snapshot").getJSONObject("result").getString("text").contains("Browser laboratory"))
        assertTrue(rpc(browser, "screenshot").getJSONObject("result").getInt("width") > 0)
        assertEquals("permission_required", rpc(browser, "back").getJSONObject("error").getString("code"))
        click("打开完整浏览器"); await { browser.state.value.overlayFrame == null }
        find("Browser laboratory")
        assertSame(view, browser.webView)
        assertNull(browser.state.value.authorizedClient)
    }

    @Test fun permissionDisclosureAndDeniedReturnNeverOpenAnOverlay() = fixture { activity, browser, _ ->
        permission(false)
        click("浏览器小窗")
        find("允许浏览器悬浮窗"); find("前往系统设置"); screenshot("system-overlay-permission.png")
        assertNull(browser.state.value.overlayFrame)
        click("暂不开启"); assertNull(browser.state.value.overlayFrame)
        click("浏览器小窗"); click("前往系统设置")
        await { automation.rootInActiveWindow?.packageName?.toString() == "com.android.settings" }
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        await { var resumed = false; ui { resumed = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).contains(activity) }; resumed }
        assertFalse(Settings.canDrawOverlays(context)); assertNull(browser.state.value.overlayFrame)
    }

    @Test fun windowSurvivesHomeMovesAndResizesWithoutReloadAndReturnsToBrowser() = fixture { _, browser, server ->
        show(browser, server)
        val view = browser.webView; val epoch = js(browser, "performance.timeOrigin")
        js(browser, "document.querySelector('#draft').value='overlay draft';true")
        val first = requireNotNull(browser.state.value.overlayFrame)
        val actual = bounds("浏览器系统悬浮窗")
        assertEquals(first.width, actual.width()); assertEquals(first.height, actual.height())
        assertEquals(first.x, actual.left); assertEquals(first.y, actual.top)
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_HOME)
        await { browser.state.value.overlayFrame != null && nodes(false).any { it.packageName?.toString()?.contains("launcher") == true } }
        find("Browser laboratory"); assertSame(view, browser.webView)
        assertTrue(browser.state.value.visible); assertTrue(snapshot(browser).getBoolean("ok"))
        screenshot("system-overlay-home.png")
        val header = bounds("拖动浏览器悬浮窗")
        gesture(header.exactCenterX(), header.exactCenterY(), -60f, 100f)
        val moved = requireNotNull(browser.state.value.overlayFrame)
        assertTrue(moved.x < first.x); assertTrue(moved.y > first.y)
        val grip = bounds("拖动右下角调整悬浮窗大小")
        gesture(grip.exactCenterX(), grip.exactCenterY(), -110f, -170f)
        val resized = requireNotNull(browser.state.value.overlayFrame)
        assertTrue(resized.width < moved.width); assertTrue(resized.height < moved.height)
        assertEquals(moved.x, resized.x); assertEquals(moved.y, resized.y)
        val leftGrip = bounds("拖动左下角调整悬浮窗大小")
        gesture(leftGrip.exactCenterX(), leftGrip.exactCenterY(), 75f, 140f)
        val leftResized = requireNotNull(browser.state.value.overlayFrame)
        assertTrue(leftResized.x > resized.x); assertTrue(leftResized.width < resized.width)
        assertEquals(resized.y, leftResized.y); assertTrue(leftResized.height > resized.height)
        assertEquals(resized.x + resized.width, leftResized.x + leftResized.width)
        find("悬浮窗网址输入框"); find("拖动右下角调整悬浮窗大小"); find("拖动左下角调整悬浮窗大小")
        screenshot("system-overlay-resized.png")
        // Settings deliberately hides overlays. Use a genuinely separate app/UID with public fixture data.
        val otherPackage = instrumentation.context.packageName
        assertNotEquals(context.packageName, otherPackage)
        shell("am start -n $otherPackage/com.tanuki.OverlayBackdropActivity")
        await { nodes(false).any { it.packageName?.toString() == otherPackage && it.text?.toString() == "验证窗口外的触摸" } }
        find("拖动浏览器悬浮窗"); find("Browser laboratory")
        val outside = nodes(false).first { it.text?.toString() == "验证窗口外的触摸" }
        val outsideBounds = Rect().also(outside::getBoundsInScreen)
        assertTrue("Fixture control must be outside the overlay", outsideBounds.top > requireNotNull(browser.state.value.overlayFrame).let { it.y + it.height })
        gesture(outsideBounds.exactCenterX(), outsideBounds.exactCenterY())
        await { nodes(false).any { it.text?.toString() == "底层应用点击：1" } }
        screenshot("system-overlay-other-app.png")
        click("收起浏览器悬浮窗"); await { browser.state.value.overlayCollapsed }
        val compact = requireNotNull(browser.state.value.overlayFrame)
        assertTrue(compact.height < leftResized.height); assertTrue(snapshot(browser).getBoolean("ok"))
        screenshot("system-overlay-collapsed.png")
        click("展开浏览器悬浮窗"); await { !browser.state.value.overlayCollapsed }
        assertSame(view, browser.webView); assertEquals(epoch, js(browser, "performance.timeOrigin"))
        assertEquals("overlay draft", js(browser, "document.querySelector('#draft').value"))
        click("打开完整浏览器"); await { browser.state.value.overlayFrame == null }
        find("前往"); find("Browser laboratory")
        assertSame(view, browser.webView); assertEquals(epoch, js(browser, "performance.timeOrigin"))
    }

    @Test fun fullDocumentAndAiZoomAreIndependentOfSmallWindow() = fixture { _, browser, server ->
        show(browser, server)
        ui { browser.navigate(server.base + "/full") }
        await { !browser.state.value.loading && browser.state.value.title == "Full-page fixture" }
        await("Default view must fit the full fixed-width document") { js(browser, "document.documentElement.scrollWidth <= innerWidth + 2") == true }
        val first = requireNotNull(snapshot(browser).getJSONObject("result"))
        assertEquals("full_document", first.getString("scope"))
        assertTrue(first.getString("text").contains("页面底部离屏内容"))
        assertTrue(first.getJSONObject("document").getInt("width") >= 1440)
        assertTrue(first.getJSONObject("document").getInt("height") >= 2400)
        val web = browser.webView; val epoch = js(browser, "performance.timeOrigin")
        fun fullCapture(label: String) {
            val capture = rpc(browser, "screenshot").getJSONObject("result")
            assertEquals(label, "full_document", capture.getString("scope"))
            assertTrue(capture.getInt("sourceHeight") > capture.getInt("viewportHeight"))
            val bytes = android.util.Base64.decode(capture.getString("base64"), android.util.Base64.DEFAULT)
            val bitmap = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            assertNotNull(bitmap)
            File(context.cacheDir, "full-document-${label.replace(' ', '-')}.png").writeBytes(bytes)
            android.util.Log.i("TANUKI_DOCUMENT", "capture=$label source=${capture.getInt("sourceWidth")}x${capture.getInt("sourceHeight")} bitmap=${bitmap.width}x${bitmap.height} " + js(browser, "JSON.stringify({innerWidth,innerHeight,scrollWidth:document.documentElement.scrollWidth,scrollHeight:document.documentElement.scrollHeight,scale:visualViewport.scale})"))
            // Layout/bitmap rounding can add a white edge pixel. Assert inside the 80px
            // sentinel instead of mistaking that edge for missing document content.
            var sentinel = false
            for (x in (bitmap.width - 64).coerceAtLeast(0) until bitmap.width)
                for (y in (bitmap.height - 64).coerceAtLeast(0) until bitmap.height)
                    if (bitmap.getPixel(x, y) == android.graphics.Color.rgb(216, 27, 96)) sentinel = true
            try { assertTrue("Full page must include its lower-right sentinel ($label)", sentinel) }
            finally { bitmap.recycle() }
        }
        fullCapture("expanded")
        val elements = first.getJSONArray("elements")
        val far = (0 until elements.length()).map { elements.getJSONObject(it) }.first { it.getString("label") == "页面底部操作" }
        assertFalse(far.getBoolean("inViewport"))
        assertTrue(rpc(browser, "click", JSONObject().put("documentId", first.getString("documentId")).put("elementId", far.getString("elementId"))).getBoolean("ok"))
        assertEquals("yes", js(browser, "document.querySelector('#far-action').dataset.clicked"))
        assertTrue((js(browser, "scrollY") as Number).toInt() > 0)
        assertTrue(rpc(browser, "zoom", JSONObject().put("percent", 200)).getBoolean("ok"))
        await { browser.state.value.zoomPercent > 100 }
        assertTrue(snapshot(browser).getJSONObject("result").getString("text").contains("页面底部离屏内容"))
        fullCapture("AI zoom")
        click("收起浏览器悬浮窗"); await { browser.state.value.overlayCollapsed }
        assertTrue(snapshot(browser).getJSONObject("result").getString("text").contains("页面底部离屏内容"))
        fullCapture("collapsed")
        assertTrue(rpc(browser, "zoom", JSONObject().put("fit", true)).getBoolean("ok"))
        click("展开浏览器悬浮窗"); await { !browser.state.value.overlayCollapsed }
        assertSame(web, browser.webView); assertEquals(epoch, js(browser, "performance.timeOrigin"))
    }

    @Test fun displayDensityKeepsCollapsedControlsReachableAndNotificationStopIsFinal() = fixture { _, browser, server ->
        val originalDensity = Regex("Override density: (\\d+)").find(shell("wm density"))?.groupValues?.get(1)
        try {
            show(browser, server)
            val web = browser.webView; val epoch = js(browser, "performance.timeOrigin")
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_HOME)
            shell("wm density 360")
            await("Display density did not change") { context.resources.displayMetrics.densityDpi == 360 }
            SystemClock.sleep(750)
            click("收起浏览器悬浮窗"); await { browser.state.value.overlayCollapsed }
            val frame = bounds("浏览器系统悬浮窗")
            for (label in listOf("展开浏览器悬浮窗", "打开完整浏览器", "关闭浏览器悬浮窗")) {
                val control = bounds(label)
                assertTrue("$label must fit the collapsed window after density change", frame.contains(control))
                assertTrue(control.height() >= 48 * 360 / 160)
            }
            screenshot("system-overlay-density.png")
            click("展开浏览器悬浮窗"); await { !browser.state.value.overlayCollapsed }
            assertSame(web, browser.webView); assertEquals(epoch, js(browser, "performance.timeOrigin"))
            val notifications = context.getSystemService(android.app.NotificationManager::class.java)
            val stop = requireNotNull(notifications.activeNotifications.firstOrNull { it.id == 2 }?.notification?.actions
                ?.firstOrNull { it.title.toString() == "停止后台浏览器" })
            stop.actionIntent.send()
            await { browser.state.value.overlayFrame == null && !browser.state.value.backgroundEnabled }
            SystemClock.sleep(750)
            assertFalse("No stale browser notification after STOP", notifications.activeNotifications.any { it.id == 2 })
            assertNull(browser.state.value.authorizedClient); assertTrue(snapshot(browser).getBoolean("ok")); assertFalse(rpc(browser, "back").getBoolean("ok"))
        } finally {
            shell("wm density ${originalDensity ?: "reset"}")
            SystemClock.sleep(750)
        }
    }

    private fun keyboardVisible() =
        automation.windows.any { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }

    @Test fun addressKeyboardFollowsTapCollapseAndRevocation() = fixture { _, browser, server ->
        show(browser, server)
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_HOME)
        automation.waitForIdle(250, 5_000)
        await("打开小窗时不抢输入焦点") { !keyboardVisible() }
        // 立即提交收起操作，不额外等待编辑器就绪。
        tap("悬浮窗网址输入框", settleMs = 0)
        click("收起浏览器悬浮窗")
        await("收起后释放键盘") { browser.state.value.overlayCollapsed && !keyboardVisible() }
        click("展开浏览器悬浮窗")
        await { !browser.state.value.overlayCollapsed }
        // 超过待显示请求的有效期。仅展开不能重新弹出键盘。
        SystemClock.sleep(1_100)
        assertFalse("已收起的请求不能重新生效", keyboardVisible())
        tap("悬浮窗网址输入框")
        await("展开后再次点击可输入") { keyboardVisible() }
        permission(false)
        await("系统撤销悬浮权限后关闭输入法") {
            browser.state.value.overlayFrame == null && !keyboardVisible()
        }
        assertTrue(browser.state.value.backgroundEnabled)
    }

    @Test fun keyboardTouchTakeoverAndSystemRevocationRemainUsable() = fixture { _, browser, server ->
        show(browser, server)
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_HOME)
        automation.waitForIdle(250, 5_000)
        tap("悬浮窗网址输入框")
        // 先核对真实输入法，再改文字。无障碍写入或自行提交字符都不能代替首次点按。
        await("首次点按应直接显示键盘") { keyboardVisible() }
        val field = find("悬浮窗网址输入框")
        assertTrue(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, server.base + "/#keyboard") }))
        // Exercise the actual focused native editor connection without changing the user's Chinese IME.
        ui {
            fun editor(view: android.view.View): android.widget.EditText? {
                if (view is android.widget.EditText) return view
                if (view is android.view.ViewGroup) for (index in 0 until view.childCount) editor(view.getChildAt(index))?.let { return it }
                return null
            }
            val target = requireNotNull(editor(browser.webView.rootView))
            assertTrue("Editor must retain real window focus", target.hasWindowFocus() && target.hasFocus())
            target.setSelection(target.text.length)
            val connection = requireNotNull(target.onCreateInputConnection(android.view.inputmethod.EditorInfo()))
            connection.finishComposingText(); assertTrue(connection.commitText("7", 1))
        }
        await { nodes().any { it.contentDescription?.toString() == "悬浮窗网址输入框" && it.text?.toString() == server.base + "/#keyboard7" } }
        await("输入后键盘仍然可用") { keyboardVisible() }
        ui { val root = browser.webView.rootView; android.util.Log.i("TANUKI_OVERLAY", "ime=${root.rootWindowInsets?.getInsets(android.view.WindowInsets.Type.ime())?.bottom} root=${root.width}x${root.height} frame=${browser.state.value.overlayFrame}") }
        val ime = requireNotNull(automation.windows.firstOrNull { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD })
        val imeBounds = Rect().also(ime::getBoundsInScreen)
        await("Window controls must remain above the keyboard") { bounds("拖动右下角调整悬浮窗大小").bottom <= imeBounds.top }
        screenshot("system-overlay-keyboard.png")
        tap("悬浮窗前往网址")
        await { browser.state.value.url.endsWith("#keyboard7") && !browser.state.value.loading }
        assertEquals(browser.connection.clientId, browser.state.value.authorizedClient)
        tap("Browser laboratory")
        find("收回 AI 浏览器操作权限？"); assertTrue(snapshot(browser).getBoolean("ok")); assertFalse(rpc(browser, "back").getBoolean("ok"))
        screenshot("system-overlay-takeover.png")
        click("继续交给 AI"); await { !browser.state.value.takeoverRequested }; assertTrue(snapshot(browser).getBoolean("ok"))
        tap("Browser laboratory"); click("撤销 AI 操作权限")
        assertNull(browser.state.value.authorizedClient); assertFalse(browser.library.state.value.aiControlEnabled)
        click("交回 AI 浏览器操作权限"); assertTrue(snapshot(browser).getBoolean("ok"))
        val originalPage = browser.webView
        permission(false)
        await("Revoking the OS permission must remove the overlay") { browser.state.value.overlayFrame == null }
        assertTrue(browser.state.value.backgroundEnabled); assertTrue(snapshot(browser).getBoolean("ok"))
        assertFalse(nodes().any { it.contentDescription?.toString() == "浏览器系统悬浮窗" && it.isVisibleToUser })
        // 系统返回应用时可能直接恢复浏览器，先等宿主页面就绪，不能在后台误判需要打开抽屉。
        shell("am start -W -n ${context.packageName}/com.tanuki.MainActivity")
        await("切回豆芽后应恢复浏览器或显示对话入口") {
            browser.state.value.visible || nodes().any { node ->
                // 宽屏常驻侧栏，可直接选择浏览器。
                fun entry(label: CharSequence?) = label?.toString()?.trim() in setOf("对话列表", "浏览器")
                node.isVisibleToUser && (entry(node.contentDescription) || entry(node.text) ||
                    (android.os.Build.VERSION.SDK_INT >= 28 && entry(node.tooltipText)))
            }
        }
        if (!browser.state.value.visible) openFromChatDrawer("浏览器") { nodes() }
        find("网址输入框"); find("返回聊天"); find("Browser laboratory")
        assertTrue(browser.state.value.visible)
        assertTrue(browser.state.value.url.endsWith("#keyboard7"))
        assertSame(originalPage, browser.webView)
    }
}
