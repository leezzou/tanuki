package com.tanuki

import android.content.ContextWrapper
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.browser.AgentBrowserController
import com.tanuki.runtime.FileTransferProgress
import com.tanuki.runtime.OperationTiming
import com.tanuki.runtime.Paths
import com.tanuki.storage.WorkspaceFileManager
import com.tanuki.ui.TanukiTheme
import com.tanuki.ui.AgentBrowserPage
import com.tanuki.ui.WorkspaceFilesPage
import com.tanuki.ui.WorkspaceImportEvent
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.Socket
import java.util.UUID

/** Actual MainActivity navigation + native controls, isolated synthetic files only. No inference. */
class FilesBrowserPresentationTest {
    @get:org.junit.Rule val visibleAccessibility = VisibleAccessibilityRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val runtime get() = (context.applicationContext as TanukiApp).runtime
    private fun ui(block: () -> Unit) = instrumentation.runOnMainSync(block)
    private fun launch(): MainActivity {
        check(context.packageName.endsWith(".workspacecheck")) { "Use the isolated verification applicationId" }
        check(!runtime.hasLiveChild)
        return instrumentation.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
    }
    private fun activeBrowser(): AgentBrowserController {
        val app = context.applicationContext as TanukiApp
        prepareTestBrowser(app)
        await { app.browserController?.state?.value?.closed == false }
        return requireNotNull(app.browserController)
    }
    private fun nodes(): List<AccessibilityNodeInfo> {
        val root = instrumentation.uiAutomation.rootInActiveWindow ?: return emptyList()
        if (root.packageName?.toString() != context.packageName) return emptyList()
        val result = arrayListOf<AccessibilityNodeInfo>()
        val queue = java.util.ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
        while (queue.isNotEmpty() && result.size < 1000) {
            val node = queue.removeFirst()
            if (!node.refresh()) continue
            result += node
            for (index in 0 until node.childCount) node.getChild(index)?.let(queue::addLast)
        }
        return result
    }
    private fun matches(node: AccessibilityNodeInfo, label: String) = node.text?.toString() == label || node.contentDescription?.toString() == label
    private fun find(label: String): AccessibilityNodeInfo {
        repeat(40) {
            val current = nodes()
            current.lastOrNull { matches(it, label) && it.isVisibleToUser }?.let { return it }
            current.firstOrNull { matches(it, label) }?.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.id)
            current.firstOrNull { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            SystemClock.sleep(100)
        }
        screenshot("files-browser-failure.png")
        File(context.cacheDir, "files-browser-failure-tree.txt").writeText(nodes().joinToString("\n") { "${it.text} / ${it.contentDescription} ${it.className} ${it.isClickable}" })
        error("Visible control not found: $label")
    }
    private fun click(label: String) {
        var node: AccessibilityNodeInfo? = find(label)
        while (node != null && !node.isClickable) node = node.parent
        check(node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) { "Cannot click $label" }
        SystemClock.sleep(180)
    }
    private fun tap(label: String) {
        val node = find(label)
        val bounds = Rect().also(node::getBoundsInScreen)
        val now = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(now, SystemClock.uptimeMillis(), action, bounds.exactCenterX(), bounds.exactCenterY(), 0)
            try { instrumentation.sendPointerSync(event) } finally { event.recycle() }
        }
        SystemClock.sleep(180)
    }
    /** A semantics node can exist while a WebView paints over it. Assert actual text pixels too. */
    private fun assertRenderedText(label: String) {
        val bounds = Rect().also(find(label)::getBoundsInScreen)
        instrumentation.waitForIdleSync(); SystemClock.sleep(350)
        val image = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            assertTrue("$label must be inside the screen", bounds.left >= 0 && bounds.top >= 0 && bounds.right <= image.width && bounds.bottom <= image.height)
            val colors = hashSetOf<Int>()
            for (y in bounds.top until bounds.bottom) for (x in bounds.left until bounds.right) colors += image.getPixel(x, y)
            assertTrue("$label exists in accessibility but is not visibly painted (${colors.size} colors)", colors.size > 8)
        } finally { image.recycle() }
    }
    /** 前往已改成箭头；核验实际图形和对比，不能套用文字抗锯齿的颜色数量。 */
    private fun assertRenderedGoIcon(expectedEnabled: Boolean, expectedAddress: String = "") {
        // Icon子节点不合并按钮的disabled语义；启用状态取最近的按钮祖先，像素仍取图标边界。
        var settledNode: AccessibilityNodeInfo? = null
        var actualAddress: String? = null
        var actualEnabled: Boolean? = null
        var ancestry = arrayListOf<String>()
        val deadline = SystemClock.elapsedRealtime() + 3000
        while (SystemClock.elapsedRealtime() < deadline) {
            instrumentation.waitForIdleSync()
            val fresh = nodes()
            val node = fresh.lastOrNull { matches(it, "前往") && it.isVisibleToUser }
            val address = fresh.lastOrNull { matches(it, "网址输入框") && it.isVisibleToUser }
            val addressBounds = address?.let { Rect().also(it::getBoundsInScreen) }
            val field = fresh.firstOrNull { candidate ->
                candidate.isEditable && candidate.isVisibleToUser && addressBounds?.let { area ->
                    val r = Rect().also(candidate::getBoundsInScreen)
                    area.contains(r.centerX(), r.centerY())
                } == true
            }
            actualAddress = field?.let { it.text?.toString().orEmpty() }
            var current: AccessibilityNodeInfo? = node
            var button: AccessibilityNodeInfo? = null
            ancestry = arrayListOf()
            while (current != null && ancestry.size < 10) {
                val candidate = current
                if (!candidate.refresh()) break
                ancestry += "${candidate.className}:enabled=${candidate.isEnabled},clickable=${candidate.isClickable}"
                if (candidate.isClickable || candidate.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK } ||
                    !candidate.isEnabled || candidate.className?.toString() in setOf("android.widget.Button", "android.widget.ImageButton")) {
                    button = candidate; break
                }
                current = candidate.parent
            }
            actualEnabled = button?.isEnabled
            // 输入动作和Compose语义更新异步；轮询新树，必须同时观察到原URL和按钮状态，不能只多等固定时长。
            if (node != null && actualAddress == expectedAddress && actualEnabled == expectedEnabled) {
                settledNode = node; break
            }
            SystemClock.sleep(50)
        }
        if (settledNode == null) {
            screenshot("browser-go-icon-state-failure.png")
            fail("前往状态未收敛：expectedAddress=$expectedAddress, actualAddress=$actualAddress, expectedEnabled=$expectedEnabled, actualEnabled=$actualEnabled, ancestors=$ancestry")
        }
        assertEquals("地址输入必须保留合成URL", expectedAddress, actualAddress)
        assertEquals("空地址禁用前往，输入地址后启用", expectedEnabled, actualEnabled)
        val bounds = Rect().also(checkNotNull(settledNode)::getBoundsInScreen)
        instrumentation.waitForIdleSync(); SystemClock.sleep(350)
        val image = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            assertTrue("前往完整位于屏幕内", bounds.width() > 0 && bounds.height() > 0 && bounds.left >= 0 && bounds.top >= 0 && bounds.right <= image.width && bounds.bottom <= image.height)
            // 无障碍可能报告整个48dp按钮；只检查居中的20dp实际图标区域。
            val size = (20 * context.resources.displayMetrics.density).toInt()
            val icon = Rect(bounds.centerX() - size / 2, bounds.centerY() - size / 2,
                bounds.centerX() - size / 2 + size, bounds.centerY() - size / 2 + size)
            assertTrue("前往的20dp图标不能被裁切", bounds.contains(icon))
            fun pixel(x: Float, y: Float) = image.getPixel(icon.left + (x * size).toInt(), icon.top + (y * size).toInt())
            val background = pixel(0.08f, 0.08f)
            fun contrast(x: Float, y: Float): Int {
                val color = pixel(x, y)
                return maxOf(kotlin.math.abs(android.graphics.Color.red(color) - android.graphics.Color.red(background)),
                    kotlin.math.abs(android.graphics.Color.green(color) - android.graphics.Color.green(background)),
                    kotlin.math.abs(android.graphics.Color.blue(color) - android.graphics.Color.blue(background)))
            }
            // 探针位于箭杆、箭尖和上下斜边的内部；纯色覆盖或只剩语义节点都不能通过。
            for ((x, y) in listOf(0.30f to 0.50f, 0.55f to 0.50f, 0.78f to 0.50f, 0.60f to 0.31f, 0.60f to 0.69f)) {
                assertTrue("前往箭头在($x,$y)必须实际绘制且可辨，contrast=${contrast(x, y)}", contrast(x, y) >= 24)
            }
            assertTrue("箭头左上、左下必须保留背景，不能把整块前景当作图标",
                contrast(0.25f, 0.25f) < 24 && contrast(0.25f, 0.75f) < 24)
        } catch (error: AssertionError) {
            File(context.cacheDir, "browser-go-icon-failure.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
            throw error
        } finally { image.recycle() }
    }
    private fun input(value: String) {
        // 菜单收起和输入框获取焦点分属两个窗口，等待编辑节点真正可见。
        var target: AccessibilityNodeInfo? = null
        await {
            target = nodes().firstOrNull { it.isEditable && it.isVisibleToUser && it.isEnabled }
            target != null
        }
        val field = requireNotNull(target)
        assertTrue(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        }))
        await { nodes().any { it.isEditable && it.isVisibleToUser && it.text?.toString() == value } }
    }
    private fun await(condition: () -> Boolean) {
        repeat(100) { if (condition()) return; SystemClock.sleep(50) }
        assertTrue("State did not settle", condition())
    }
    private fun screenshot(name: String) {
        instrumentation.waitForIdleSync()
        SystemClock.sleep(350) // Accessibility semantics can precede the rendered Compose frame.
        val image = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        File(context.cacheDir, name).outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        image.recycle()
    }
    private fun fixture(): File {
        check(context.packageName.endsWith(".workspacecheck"))
        return File(runtime.paths.workspaces, "files-ui-${UUID.randomUUID().toString().take(8)}").apply {
            check(mkdirs()); File(this, "inbox").mkdir()
            File(this, "hello.txt").writeText("original text")
            File(this, ".hidden.txt").writeText("hidden fixture")
        }
    }
    @Test fun skippedCopiesQueueByBatchAndForgetDetailsWhenWorkspaceChanges() {
        val activity = launch()
        val cache = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "files-results-").toFile()
        try {
            fun workspace(name: String): Paths {
                val root = File(cache, name).apply { check(mkdir()) }
                return Paths(object : ContextWrapper(context) { override fun getFilesDir() = root })
            }
            val first = workspace("first")
            val second = workspace("second")
            val project = File(first.workspaces, "demo").apply { check(mkdir()) }
            val inbox = File(project, "inbox").apply { check(mkdir()) }
            for (file in listOf("one.txt", "two.txt")) {
                File(project, file).writeText("source")
                File(inbox, file).writeText("destination")
            }
            val next = File(second.workspaces, "demo").apply { check(mkdir()) }
            File(next, "fresh.txt").writeText("next")
            val manager = mutableStateOf(WorkspaceFileManager(first))
            ui {
                activity.setContent {
                    TanukiTheme {
                        WorkspaceFilesPage(manager.value, {}, {}, Modifier.fillMaxSize().safeDrawingPadding())
                    }
                }
            }
            fun copy(name: String) {
                click("${name}的操作")
                click("复制")
                click("inbox")
                click("复制到这里")
                find("查看")
            }
            click("demo")
            // 两次提示文案完全相同，第一批未处理时第二批也已完成。
            copy("one.txt")
            copy("two.txt")
            click("查看")
            find("· one.txt")
            assertFalse(nodes().any { matches(it, "· two.txt") })
            click("关闭")
            click("查看")
            find("· two.txt")
            assertFalse(nodes().any { matches(it, "· one.txt") })
            click("关闭")
            // 内容完全相同的操作也能分别查看。第二次查看时切换到同名目录，第三批仍在排队。
            repeat(3) { copy("one.txt") }
            click("查看")
            find("· one.txt")
            click("关闭")
            click("查看")
            find("· one.txt")
            val replacement = WorkspaceFileManager(second)
            ui { manager.value = replacement }
            find("fresh.txt")
            instrumentation.waitForIdleSync()
            assertFalse(nodes().any { matches(it, "复制结果") || matches(it, "查看") || matches(it, "· one.txt") })
            for (file in listOf("one.txt", "two.txt")) assertEquals("destination", File(inbox, file).readText())
        } finally {
            ui { activity.finish() }
            cache.deleteRecursively()
        }
    }

    @Test fun viewSkippedCopyWhileReadingKeepsReaderAndShowsTheCorrectResultImmediately() {
        val folder = fixture()
        val existing = File(folder, "inbox/hello.txt").apply { writeText("synthetic destination") }
        val activity = launch()
        try {
            openFromChatDrawer("文件", ::nodes)
            click(folder.name)
            click("hello.txt的操作")
            click("复制")
            click("inbox")
            click("复制到这里")
            find("查看")
            click("hello.txt")
            val actionBar = Rect().also(find("导出此文件")::getBoundsInScreen)
            val feedback = Rect().also(find("查看")::getBoundsInScreen)
            assertTrue("结果提示不得挡住阅读器操作栏", feedback.bottom <= actionBar.top)
            click("查看")
            find("复制结果")
            find("同名已存在（1 个）")
            click("关闭")
            find("关闭文件")
            assertEquals("synthetic destination", existing.readText())
            click("关闭文件")
            find("hello.txt")
            assertFalse(nodes().any { matches(it, "复制结果") })
        } finally {
            ui { activity.finish() }
            folder.deleteRecursively()
        }
    }

    @Test fun fileEditingCopyPickerAndSelectionWorkThroughActualActivity() {
        val folder = fixture()
        val activity = launch()
        try {
            openFromChatDrawer("文件", ::nodes); click(folder.name); find("hello.txt")
            screenshot("files-list-light.png")
            click("hello.txt"); click("编辑"); input("edited on Android")
            click("保存"); await { File(folder, "hello.txt").readText() == "edited on Android" }
            click("hello.txt的操作"); click("复制")
            screenshot("files-copy-picker.png")
            click("inbox"); click("复制到这里")
            await { File(folder, "inbox/hello.txt").exists() }
            assertEquals("edited on Android", File(folder, "inbox/hello.txt").readText())
            click("hello.txt的操作"); click("选择"); find("已选 1")
            screenshot("files-selection.png")
            click("取消选择"); click("文件操作"); click("排序与显示"); click("显示隐藏文件"); find(".hidden.txt")
            click("文件操作"); click("排序与显示"); click("切换为网格"); find("hello.txt")
            screenshot("files-grid.png")
            click("工作区"); find("Ubuntu 文件 · 只读"); screenshot("files-locations.png")
            instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            click("返回聊天"); openFromChatDrawer("文件", ::nodes); find("hello.txt")
            assertTrue("Original source survives copying", File(folder, "hello.txt").exists())
        } finally { ui { activity.finish() }; folder.deleteRecursively() }
    }
    @Test fun canonicalGrantAndTabExitKeepControlUntilExplicitTakeback() {
        val activity = launch()
        val controller = activeBrowser()
        val originalTab = controller.state.value.activeTab
        var fixtureTab: String? = null
        ui { fixtureTab = controller.newTab() }
        val client = controller.connection.clientId
        val originalPolicy = controller.library.state.value.aiControlEnabled
        ui { controller.revoke() }
        fun rpc(method: String, params: JSONObject = JSONObject()): JSONObject {
            val body = JSONObject().put("clientId", client).put("method", method).put("params", params).toString().toByteArray()
            return Socket("127.0.0.1", controller.connection.port).use { socket ->
                socket.soTimeout = 8000
                socket.getOutputStream().write(("POST /rpc HTTP/1.1\r\nAuthorization: Bearer ${controller.connection.token}\r\nContent-Length: ${body.size}\r\n\r\n").toByteArray())
                socket.getOutputStream().write(body)
                JSONObject(socket.getInputStream().bufferedReader().readText().substringAfter("\r\n\r\n"))
            }
        }
        try {
            AgentBrowserControlTest.LocalPage().use { page ->
                assertTrue(rpc("request_control").getBoolean("ok"))
                assertNull(controller.state.value.authorizedClient)
                find("浏览器有待处理请求"); screenshot("browser-request-banner.png")
                click("查看请求"); assertNull(controller.state.value.authorizedClient)
                find("浏览器控制"); screenshot("browser-request.png")
                click("浏览器控制"); await { controller.state.value.authorizedClient == client }
                assertTrue(rpc("navigate", JSONObject().put("url", page.url)).getBoolean("ok"))
                await { controller.state.value.url == page.url && !controller.state.value.loading }
                find("Browser fixture"); screenshot("browser-controlled-page.png")
                click("浏览器控制"); assertNull(controller.state.value.authorizedClient)
                assertTrue(rpc("snapshot").getBoolean("ok")); assertFalse(rpc("back").getBoolean("ok"))
                assertTrue(rpc("request_control").getBoolean("ok")); click("浏览器控制")
                click("返回聊天"); openFromChatDrawer("文件", ::nodes); await { !controller.state.value.visible }
                assertEquals(client, controller.state.value.authorizedClient)
                assertTrue(rpc("snapshot").getJSONObject("result").getString("text").contains("Browser fixture"))
                click("返回聊天"); openFromChatDrawer("浏览器", ::nodes); find("Browser fixture")
                assertEquals(page.url, controller.state.value.url)
                assertEquals(client, controller.state.value.authorizedClient)
                click("浏览器控制"); assertNull(controller.state.value.authorizedClient)
                click("浏览器菜单"); click("历史记录"); find("Browser fixture"); screenshot("browser-history.png"); click("返回浏览器")
                click("返回聊天"); openFromChatDrawer("浏览器", ::nodes); find("Browser fixture")
            }
        } finally { ui { controller.revoke(); controller.library.setAiControlEnabled(originalPolicy); fixtureTab?.let(controller::closeTab); controller.selectTab(originalTab); activity.finish() } }
    }
    @Test fun addressBarIsActuallyPaintedAndRealTouchCanNavigateBeforeAndAfterPageLoad() {
        val activity = launch()
        val controller = activeBrowser()
        val originalTab = controller.state.value.activeTab
        var fixtureTab: String? = null
        try {
            AgentBrowserControlTest.LocalPage().use { page ->
                openFromChatDrawer("浏览器", ::nodes)
                ui { controller.revoke(); fixtureTab = controller.newTab() }
                assertRenderedText("网址输入框"); assertRenderedGoIcon(expectedEnabled = false)
                screenshot("browser-address-empty.png")
                tap("网址输入框")
                assertTrue("Touch must reach the address field, not an overlapping WebView", nodes().any { it.isEditable && it.isFocused })
                input(page.url); assertRenderedGoIcon(expectedEnabled = true, expectedAddress = page.url); screenshot("browser-address-keyboard.png")
                tap("前往")
                await { controller.state.value.url == page.url && !controller.state.value.loading }
                find("Browser fixture")
                assertRenderedText("网址输入框"); assertRenderedGoIcon(expectedEnabled = true, expectedAddress = page.url)
                screenshot("browser-address-loaded.png")
                tap("网址输入框")
                try {
                    await {
                        nodes().firstOrNull { it.isEditable && it.isFocused }?.let {
                            it.textSelectionStart == 0 && it.textSelectionEnd == page.url.length
                        } == true
                    }
                } catch (error: AssertionError) {
                    screenshot("browser-address-selection-failure.png")
                    val field = nodes().firstOrNull { it.isEditable && it.isFocused }
                    throw AssertionError("Address selection ${field?.textSelectionStart}..${field?.textSelectionEnd}, length=${field?.text?.length}, expected=${page.url.length}", error)
                }
                // 已聚焦后的再次点击只定位光标，不把每次点击都强制改成全选。
                SystemClock.sleep(500); tap("网址输入框")
                await { nodes().firstOrNull { it.isEditable && it.isFocused }?.let { it.textSelectionStart == it.textSelectionEnd } == true }
                input(page.url + "?second=1"); tap("前往")
                await { controller.state.value.url.endsWith("?second=1") && !controller.state.value.loading }
                assertNull(controller.state.value.authorizedClient)
                assertRenderedText("网址输入框")
            }
        } finally { ui { fixtureTab?.let(controller::closeTab); controller.selectTab(originalTab); activity.finish() } }
    }
    @Test fun browserAddressRemainsVisibleAndTouchableInDarkThemeAtTwoHundredPercent() {
        val activity = launch()
        val controller = activeBrowser()
        val originalTab = controller.state.value.activeTab
        var fixtureTab: String? = null
        try {
            ui {
                fixtureTab = checkNotNull(controller.newTab())
                val config = Configuration(activity.resources.configuration).apply {
                    uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_YES
                }
                val density = activity.resources.displayMetrics.density
                activity.setContent {
                    CompositionLocalProvider(LocalConfiguration provides config, LocalDensity provides Density(density, 2f)) {
                        TanukiTheme { AgentBrowserPage(controller, Modifier.widthIn(max = 320.dp).fillMaxSize().safeDrawingPadding(), onSettings = {}) }
                    }
                }
            }
            assertRenderedText("网址输入框"); assertRenderedGoIcon(expectedEnabled = false)
            screenshot("browser-address-dark-font200.png")
            tap("网址输入框")
            assertTrue(nodes().any { it.isEditable && it.isFocused })
        } finally { ui { fixtureTab?.let(controller::closeTab); controller.selectTab(originalTab); activity.finish() } }
    }
    @Test fun fileControlsRemainReachableInDarkThemeAtTwoHundredPercent() {
        val folder = fixture()
        val activity = launch()
        try {
            ui {
                val config = Configuration(activity.resources.configuration).apply {
                    uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_YES
                }
                val density = activity.resources.displayMetrics.density
                activity.setContent {
                    CompositionLocalProvider(LocalConfiguration provides config, LocalDensity provides Density(density, 2f)) {
                        TanukiTheme { Surface(Modifier.fillMaxSize()) {
                            WorkspaceFilesPage(WorkspaceFileManager(runtime.paths), {}, {}, Modifier.fillMaxSize())
                        } }
                    }
                }
            }
            click(folder.name); find("hello.txt")
            screenshot("files-dark-font200.png")
            click("文件操作"); find("新建文件夹"); screenshot("files-menu-dark-font200.png")
            val node = find("新建文件夹")
            val bounds = Rect().also(node::getBoundsInScreen)
            assertTrue(bounds.left >= 0 && bounds.right <= context.resources.displayMetrics.widthPixels)
        } finally { ui { activity.finish() }; folder.deleteRecursively() }
    }
    @Test fun runningFilePageKeepsBrowsingTextAndTransferActionsAvailable() {
        val folder = fixture()
        val activity = launch()
        var imports = 0
        var exports = 0
        try {
            ui {
                activity.setContent {
                    TanukiTheme {
                        WorkspaceFilesPage(WorkspaceFileManager(runtime.paths), { imports++ }, { exports++ },
                            Modifier.fillMaxSize().safeDrawingPadding(), runtimeRunning = true)
                    }
                }
            }
            click(folder.name); click("hello.txt")
            find("1  original text"); find("查找文本"); find("增大字号")
            click("增大字号"); click("关闭文件")
            click("文件操作")
            var createControl: AccessibilityNodeInfo? = find("新建文件夹")
            // 文本子节点不继承禁用状态，沿父链检查真正承载点击或禁用语义的控件。
            while (createControl != null && createControl.isEnabled && !createControl.isClickable &&
                createControl.className?.toString() != "android.widget.Button" &&
                createControl.actionList.none { it.id == AccessibilityNodeInfo.ACTION_CLICK }) {
                createControl = createControl.parent
            }
            val disabledCreate = requireNotNull(createControl) { "找不到新建文件夹的操作控件" }
            assertFalse("运行中仍禁止创建已有工作区内容", disabledCreate.isEnabled)
            disabledCreate.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            instrumentation.waitForIdleSync()
            assertFalse("禁用入口收到点击动作后也不能打开新建编辑器", nodes().any { it.isEditable && it.isVisibleToUser })
            find("导入为新项目")
            click("导入为新项目"); await { imports == 1 }
            click("＋ 导入"); await { imports == 2 }
            click("文件操作"); click("导出整个工作区"); await { exports == 1 }
            find("hello.txt")
        } finally { ui { activity.finish() }; folder.deleteRecursively() }
    }
    @Test fun localTerminalKeepsWorkspaceReadableAndIdleRootCanCreateAndEnterProject() {
        val activity = launch()
        // 只使用本次测试创建的缓存目录，不访问已安装环境的现有项目。
        val cache = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "files-local-").toFile()
        val occupied = mutableStateOf(true)
        var stops = 0
        try {
            val paths = Paths(object : ContextWrapper(context) { override fun getFilesDir() = cache })
            val source = File(paths.workspaces, "demo").apply { check(mkdir()) }
            File(source, "hello.txt").writeText("original text")
            val manager = WorkspaceFileManager(paths, requireIdle = { check(!occupied.value) })
            ui {
                activity.setContent {
                    TanukiTheme {
                        WorkspaceFilesPage(manager, {}, {}, Modifier.fillMaxSize().safeDrawingPadding(),
                            localClients = occupied.value, onStop = { stops++ })
                    }
                }
            }
            click("权限：只读，点击管理")
            find("工作区使用中，修改已暂停")
            assertFalse(nodes().any { it.isVisibleToUser && matches(it, "停止 DSH") })
            click("关闭权限说明")
            find("新建项目")
            click("demo"); find("hello.txt")
            assertFalse(nodes().any { it.isVisibleToUser && matches(it, "新建项目") })
            click("hello.txt"); find("1  original text"); find("查找文本")
            assertFalse(nodes().any { it.isVisibleToUser && matches(it, "编辑") })
            click("关闭文件"); click("返回上一级")
            ui { occupied.value = false }
            find("权限：可写，点击管理")
            click("新建项目"); input("../bad"); find("项目名无效或属于保留名称")
            input("project-ok")
            // 编辑框已打开时再次出现占用，保留名称并阻止提交。
            ui { occupied.value = true }
            find("请先关闭本机 Agent 和终端，等待工具任务结束")
            assertFalse(File(paths.workspaces, "project-ok").exists())
            ui { occupied.value = false }
            await { nodes().none { matches(it, "请先关闭本机 Agent 和终端，等待工具任务结束") } }
            click("创建并打开")
            find("返回上一级")
            val created = File(paths.workspaces, "project-ok")
            assertTrue(created.isDirectory)
            assertEquals(0, requireNotNull(created.list()).size)
            find("新建文件夹")
            click("新建文本文件")
            await { nodes().count { it.isEditable && it.isVisibleToUser } >= 2 }
            click("取消")
            assertEquals("original text", File(source, "hello.txt").readText())
            assertEquals(0, stops)
        } finally { ui { activity.finish() }; cache.deleteRecursively() }
    }

    @Test fun viewerKeepsTransferPillAndCancelAvailable() {
        val folder = fixture()
        val activity = launch()
        val transfers = MutableStateFlow<List<FileTransferProgress>>(emptyList())
        var cancelled = 0L
        try {
            ui {
                activity.setContent {
                    TanukiTheme {
                        WorkspaceFilesPage(
                            WorkspaceFileManager(runtime.paths), {}, {},
                            Modifier.fillMaxSize().safeDrawingPadding(),
                            onExportFile = { _, path, _ ->
                                val now = SystemClock.elapsedRealtime()
                                transfers.value = listOf(FileTransferProgress(
                                    id = 7L,
                                    label = "导出 ${path.substringAfterLast('/')}",
                                    received = 1024L * 1024,
                                    total = 4L * 1024 * 1024,
                                    timing = OperationTiming(now - 2_000, now),
                                ))
                            },
                            transfers = transfers,
                            onCancelTransfer = { id ->
                                cancelled = id
                                transfers.value = emptyList()
                            },
                        )
                    }
                }
            }
            click(folder.name); click("hello.txt")
            find("1  original text")
            // 从查看器发起一个仍在复制中的长任务；浮层必须留在查看器上而不是被早返回吞掉。
            click("导出此文件")
            find("文件传输25%，共 1 项，点击查看详情")
            click("取消文件传输")
            await { cancelled == 7L }
            assertTrue("取消后浮层必须消失", nodes().none {
                it.contentDescription?.toString()?.startsWith("文件传输") == true
            })
        } finally { ui { activity.finish() }; folder.deleteRecursively() }
    }

    @Test fun searchSelectionKeepsBatchActionsAndSelectsOnlyMatches() {
        val folder = fixture()
        val activity = launch()
        try {
            ui {
                activity.setContent {
                    TanukiTheme {
                        WorkspaceFilesPage(WorkspaceFileManager(runtime.paths), {}, {},
                            Modifier.fillMaxSize().safeDrawingPadding())
                    }
                }
            }
            click(folder.name)
            click("文件操作"); click("搜索当前文件夹")
            input("hello")
            find("hello.txt")
            click("hello.txt的操作"); click("选择")
            // 选择态必须优先于搜索行，否则批量操作被遮住；query 仍保留。
            find("已选 1"); find("筛选：hello")
            find("全选"); find("复制"); find("移动"); find("删除")
            click("全选")
            find("已选 1")
            click("取消选择")
            await { nodes().any { it.isEditable && it.text?.toString() == "hello" } }
            find("hello.txt")
        } finally { ui { activity.finish() }; folder.deleteRecursively() }
    }

    @Test fun textViewerCanReadPastEditorLimitAndUnknownFilesOfferOpenWith() {
        val folder = fixture()
        File(folder, "large.txt").writeText("start of document\n" + "分段阅读内容\n".repeat(40000) + "end of document")
        File(folder, "document.pdf").writeBytes("%PDF-1.4\nsynthetic document\n".toByteArray())
        val activity = launch()
        try {
            openFromChatDrawer("文件", ::nodes); click(folder.name); click("large.txt")
            find("下一段"); find("文本编码"); find("使用其他应用打开")
            click("下一段"); find("上一段"); click("关闭文件")
            click("document.pdf"); find("28 B · application/pdf"); find("使用其他应用打开")
            click("关闭文件"); find("large.txt")
        } finally { ui { activity.finish() }; folder.deleteRecursively() }
    }
    @Test fun phoneLocationExplainsPermissionAndLoadsGrantedVolume() {
        val folder = fixture()
        val activity = launch()
        val granted = mutableStateOf(false)
        try {
            ui {
                activity.setContent {
                    TanukiTheme {
                        WorkspaceFilesPage(WorkspaceFileManager(runtime.paths, phoneRoots = { mapOf("internal" to folder) }), {}, {},
                            Modifier.fillMaxSize().safeDrawingPadding(),
                            onRequestStoragePermission = { granted.value = true }, phoneStorageGranted = granted.value)
                    }
                }
            }
            click("工作区"); click("手机存储 · 只读")
            find("浏览手机文件"); click("允许访问文件")
            find("内部共享存储"); click("内部共享存储"); click("hello.txt")
            find("1  original text"); find("导出此文件"); click("关闭文件")
            click("文件操作"); find("导入为新项目")
        } finally { ui { activity.finish() }; folder.deleteRecursively() }
    }
    @Test fun audioFileOpensWithNativePlaybackControls() {
        val folder = fixture()
        val activity = launch()
        val sampleBytes = 44100 * 2 * 5
        val wave = java.nio.ByteBuffer.allocate(44 + sampleBytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        wave.put("RIFF".toByteArray()).putInt(36 + sampleBytes).put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(1).putInt(44100).putInt(88200).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(sampleBytes)
        File(folder, "silence.wav").writeBytes(wave.array())
        try {
            openFromChatDrawer("文件", ::nodes); click(folder.name); click("silence.wav")
            find("播放"); click("播放"); find("暂停")
            click("暂停"); find("播放"); click("关闭文件")
            find("silence.wav")
        } finally { ui { activity.finish() }; folder.deleteRecursively() }
    }
    @Test fun largeDirectoryUsesLatestFilterAndNeverShowsPreviousDirectoryResults() {
        val folder = fixture()
        repeat(6000) { index -> File(folder, "entry${index.toString().padStart(4, '0')}.txt").writeText("synthetic $index") }
        val activity = launch()
        try {
            openFromChatDrawer("文件", ::nodes); click(folder.name)
            find("6002 项")
            click("文件操作"); click("搜索当前文件夹"); input("entry5999"); input("missing"); input("entry5999")
            find("entry5999.txt")
            assertFalse("搜索只应显示匹配项", nodes().any { it.text?.toString() == "entry0000.txt" && it.isVisibleToUser })
            click("关闭搜索"); click("返回上一级"); find(folder.name)
            assertFalse("切换目录后不能保留旧目录的筛选结果", nodes().any { it.text?.toString() == "entry5999.txt" })
        } finally { ui { activity.finish() }; folder.deleteRecursively() }
    }
    /**
     * 同目录刷新新增条目时，旧列表要保留到新结果就绪；不能先清空列表导致滚动位置归零。
     * 目前只编译、未在本会话设备上执行（设备由独立 QA 独占）。
     */
    @Test fun sameDirectoryRefreshWithNewFilesKeepsScrollPosition() {
        val folder = fixture()
        repeat(400) { index -> File(folder, "scroll${index.toString().padStart(3, '0')}.txt").writeText("synthetic $index") }
        val activity = launch()
        try {
            ui {
                activity.setContent {
                    TanukiTheme { Surface(Modifier.fillMaxSize()) {
                        WorkspaceFilesPage(WorkspaceFileManager(runtime.paths), {}, {}, Modifier.fillMaxSize().safeDrawingPadding())
                    } }
                }
            }
            click(folder.name); find("scroll000.txt")
            // 选取面积最大的可滚动节点（页面工具栏自身也是横向可滚动的小容器）。
            val list = requireNotNull(nodes().filter { it.isScrollable && it.actionList.any { action -> action.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD } }
                .maxByOrNull { Rect().also(it::getBoundsInScreen).height() }) { "找不到文件列表滚动容器" }
            repeat(4) { list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD); SystemClock.sleep(120) }
            instrumentation.waitForIdleSync()
            assertFalse("列表应已离开顶部", nodes().any { it.isVisibleToUser && it.text?.toString() == "scroll000.txt" })
            val visibleBefore = nodes().filter { it.isVisibleToUser }.mapNotNull { it.text?.toString() }
                .filter { it.startsWith("scroll") }.toSet()
            assertTrue("滚动后应能看到文件条目", visibleBefore.isNotEmpty())
            // 同目录新增文件后刷新：列表内容变化会触发重新筛选/排序。
            File(folder, "scroll-new.txt").writeText("new")
            click("文件操作"); click("刷新文件")
            val total = folder.listFiles().orEmpty().size
            find("${total - 1} 项")
            assertTrue("刷新后仍应停留在原滚动位置", nodes().any { it.isVisibleToUser && it.text?.toString() in visibleBefore })
            assertFalse("刷新不能把列表拉回顶部", nodes().any { it.isVisibleToUser && it.text?.toString() == "scroll000.txt" })
        } finally { ui { activity.finish() }; folder.deleteRecursively() }
    }

    /** 完成事件更新列表并保留“打开”出口；只操作本用例的合成目录。 */
    @Test fun importCompletionRefreshesListAndOpensItsProject() {
        val folder = fixture()
        val activity = launch()
        val event = mutableStateOf<WorkspaceImportEvent?>(null)
        var importClicks = 0
        try {
            ui {
                activity.setContent {
                    TanukiTheme {
                        WorkspaceFilesPage(WorkspaceFileManager(runtime.paths), { importClicks++ }, {},
                            Modifier.fillMaxSize().safeDrawingPadding(), importEvent = event.value)
                    }
                }
            }
            find("＋ 导入")
            click("＋ 导入"); await { importClicks == 1 }
            click(folder.name); click("inbox")
            ui { event.value = WorkspaceImportEvent("synthetic-import", folder.name, 1) }
            find("已导入 1 个文件到「${folder.name}」")
            find("刚刚导入：${folder.name}")
            click("打开")
            find("hello.txt")
            assertEquals("original text", File(folder, "hello.txt").readText())
        } finally { ui { activity.finish() }; folder.deleteRecursively() }
    }
}
