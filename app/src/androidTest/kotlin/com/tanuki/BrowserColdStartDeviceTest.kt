package com.tanuki

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.browser.BrowserService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** 每个方法在独立的无 DSH 测试进程启动。只观察页面和控制器状态，不读取网址和会话内容。 */
class BrowserColdStartDeviceTest {
    @get:Rule val visibleAccessibility = VisibleAccessibilityRule()
    private val runner get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = runner.targetContext.applicationContext as TanukiApp
    private fun nodes(): List<AccessibilityNodeInfo> {
        val root = runner.uiAutomation.rootInActiveWindow ?: return emptyList()
        if (root.packageName?.toString() != app.packageName) return emptyList()
        val out = arrayListOf<AccessibilityNodeInfo>()
        val queue = java.util.ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty() && out.size < 800) {
            val item = queue.removeFirst()
            if (!item.refresh()) continue
            if (item.isVisibleToUser) out.add(item)
            for (index in 0 until item.childCount) item.getChild(index)?.let(queue::addLast)
        }
        return out
    }

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < deadline) { "等候前台界面超时" }
            SystemClock.sleep(50)
        }
    }

    private fun open(viaTool: Boolean) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("douyaFixture") == "isolated")
        check(app.packageName == "com.tanuki.modern.rewrite.workspacecheck")
        val runtime = app.runtime
        check(runBlocking { runtime.awaitInitialized() })
        check(!runtime.hasLiveChild && !runtime.hasActiveOperation && runtime.localAgentCount == 0)
        check(!runtime.components.state.value.dshInstalled && app.browserController == null)
        val intent = Intent(app, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        val activity = runner.startActivitySync(intent)
        val allowed = setOf("对话列表", "浏览器", "稍后设置")
        try {
            waitUntil {
                nodes().any { it.text?.toString()?.trim() in allowed || it.contentDescription?.toString()?.trim() in allowed }
            }
            // 留出完整的元数据加载时间，防止在旧版异步初始化返回前误判。
            SystemClock.sleep(1_500)
            runner.waitForIdleSync()
            check(app.browserController == null) { "只进入聊天就提前准备了浏览器" }
            val started = SystemClock.elapsedRealtime()
            val tool = if (viaTool) runBlocking(Dispatchers.Main) {
                check(app.acquireBrowser { false } == null && app.browserController == null)
                checkNotNull(app.acquireBrowser { true })
            } else null
            val toolMs = SystemClock.elapsedRealtime() - started
            openFromChatDrawer("浏览器", ::nodes)
            waitUntil { app.browserController?.state?.value?.visible == true }
            val controller = checkNotNull(app.browserController)
            if (tool != null) check(tool === controller)
            check(!controller.state.value.closed)
            runner.sendStatus(2, Bundle().apply {
                putString("lazyBrowser", "tool=$viaTool toolMs=$toolMs visibleMs=${SystemClock.elapsedRealtime() - started}")
            })
        } finally {
            runner.runOnMainSync { if (!activity.isDestroyed) activity.finish() }
            if (app.browserController != null) app.stopService(Intent(app, BrowserService::class.java))
        }
    }

    @Test fun manualFirstUse() = open(false)
    @Test fun toolFirstUse() = open(true)
}

/** 预先需要修改测试标签的用例按显式工具请求初始化。首次点开另由冷启动用例验证。 */
internal fun prepareTestBrowser(app: TanukiApp) = runBlocking(Dispatchers.Main) {
    check(app.packageName.endsWith(".workspacecheck"))
    val browser = checkNotNull(app.acquireBrowser { true })
    // 默认授权先发布，前台服务稍后才完成注册。不能把两者之间的状态保存成待恢复的初始状态。
    withTimeout(15_000) {
        browser.state.first { it.authorizedClient == null || it.backgroundEnabled }
    }
    browser
}
