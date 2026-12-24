package com.tanuki

import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.chat.AgentPool
import com.tanuki.chat.ChatSurface
import com.tanuki.chat.WorkbenchEngine
import com.tanuki.runtime.ServiceState
import com.tanuki.runtime.operationActive
import com.tanuki.ui.DshApprovalController
import com.tanuki.ui.DshComposerController
import com.tanuki.ui.DshNativeController
import com.tanuki.ui.MemoryDshDraftStore
import com.tanuki.ui.design.TanukiDesignTheme
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import com.tanuki.web.DshChatSource
import com.tanuki.web.DshComposerClient
import com.tanuki.web.DshConnectionState
import com.tanuki.web.DshLiveEvent
import com.tanuki.web.DshMessage
import com.tanuki.web.DshMessageRole
import com.tanuki.web.DshNativeComposerRemote
import com.tanuki.web.DshSession
import com.tanuki.web.DshSessionPage
import com.tanuki.web.DshTransport
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 真实 Flutter 引擎、宿主通道及语义树。只用合成会话，不启动 Agent、终端或语音服务。 */
@RunWith(AndroidJUnit4::class)
class FlutterChatIntegrationTest {
    @get:Rule val accessibility = VisibleAccessibilityRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    private companion object {
        const val SESSION = "synthetic-workbench"
        const val TITLE = "整理周末行程"
        const val QUESTION = "帮我整理一份周末骑行计划"
        const val ANSWER = "建议沿湖骑行"
    }

    private class Sample : DshChatSource, DshTransport {
        val unexpected = AtomicBoolean()
        override val connection = MutableStateFlow(DshConnectionState.CONNECTED)
        override suspend fun sessions() = Result.success(listOf(
            DshSession(SESSION, TITLE, 1L, false, false, true, 2, "/workspaces/weekend")
        ))
        override suspend fun messages(sessionId: String): Result<DshSessionPage> {
            check(sessionId == SESSION)
            return Result.success(DshSessionPage(listOf(
                DshMessage(1, DshMessageRole.USER, QUESTION, 1L),
                DshMessage(2, DshMessageRole.ASSISTANT,
                    "$ANSWER，全程约 18 公里。\n\n**周六上午**\n\n- 08:00 在北门集合，检查胎压\n- 09:30 到观景台补水\n- 11:00 回到北门，一起吃午餐",
                    2L)
            ), false))
        }
        override suspend fun messagesBefore(sessionId: String, beforeSeq: Int, maxMessages: Int) =
            Result.success(DshSessionPage(emptyList(), false))
        override fun live(sessionId: String): Flow<DshLiveEvent> = flow {
            check(sessionId == SESSION)
            emit(DshLiveEvent.Connected)
            awaitCancellation()
        }
        override suspend fun call(method: String, args: JSONObject): Any = when (method) {
            "commands/list", "terminal/list" -> JSONArray()
            "session/projections" -> JSONObject()
            else -> forbidden()
        }
        override suspend fun send(sessionId: String, text: String): Result<Unit> = forbidden()
        override suspend fun cancel(sessionId: String): Result<Unit> = forbidden()
        override fun reset() = Unit
        fun forbidden(): Nothing {
            unexpected.set(true)
            error("纯展示回归不应执行此操作")
        }
    }

    private fun mount(activity: MainActivity, sample: Sample, connection: State<DshTransport>, engine:State<WorkbenchEngine>) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val controller = DshNativeController(sample, scope)
        val composer = DshComposerController(DshComposerClient(DshNativeComposerRemote(sample)), MemoryDshDraftStore(), scope)
        val approval = DshApprovalController({ null }, scope)
        val agents = AgentPool((activity.application as TanukiApp).runtime, null)
        composer.setSession(SESSION)
        controller.refresh()
        activity.setContent {
            val retained=engine.value
            DisposableEffect(retained) { onDispose { retained.close() } }
            DisposableEffect(Unit) {
                onDispose {
                    approval.close()
                    composer.close()
                    controller.close()
                    agents.close()
                    scope.cancel()
                }
            }
            TanukiDesignTheme(dark = false) {
                ChatSurface(
                    activity, connection.value, controller, composer, approval, agents,
                    Modifier.fillMaxSize().systemBarsPadding(), host = "本机", online = true,
                    sshOnly = false, installed = true, busy = false, agentReady = true,
                    onBrowser = { sample.forbidden() }, onLink = { sample.forbidden() },
                    onHosts = { sample.forbidden() },
                    onStart = { sample.forbidden() }, retained=retained
                )
            }
        }
    }

    private fun find(label: String, action: Boolean): AccessibilityNodeInfo? {
        val root = instrumentation.uiAutomation.rootInActiveWindow ?: return null
        if (root.packageName?.toString() != context.packageName) return null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && ++visited < 1200) {
            val item = queue.removeFirst()
            if (!item.refresh()) continue
            if (item.isVisibleToUser && item.packageName?.toString() == context.packageName) {
                val tooltip = if (Build.VERSION.SDK_INT >= 28) item.tooltipText else null
                if (listOf(item.text, item.contentDescription, tooltip).any { value ->
                        if (action) value?.toString()?.trim() == label else value?.contains(label) == true
                    }) {
                    if (!action) return item
                    var button = item
                    while (!button.isClickable && button.parent != null) button = button.parent ?: break
                    if (button.isEnabled && button.isClickable && button.isVisibleToUser) return button
                }
            }
            repeat(item.childCount) { item.getChild(it)?.let(queue::addLast) }
        }
        return null
    }

    private fun await(label: String, action: Boolean = false): AccessibilityNodeInfo {
        val deadline = SystemClock.elapsedRealtime() + 20_000
        do {
            val match = find(label, action)
            if (match != null) return match
            SystemClock.sleep(100)
        } while (SystemClock.elapsedRealtime() < deadline)
        error("Flutter 界面未出现预期控件：$label")
    }

    private fun tap(label: String) {
        assertTrue("点击失败：$label", await(label, action = true).performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private fun flutterSurface(view: View): SurfaceView? {
        if (view is SurfaceView && view.javaClass.simpleName == "FlutterSurfaceView") return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                val surface = flutterSurface(view.getChildAt(index))
                if (surface != null) return surface
            }
        }
        return null
    }

    private fun capture(scenario: ActivityScenario<MainActivity>, name: String, marker: String) {
        await(marker)
        // 语义树可先于弹层动画完成更新。只读取 Flutter 自身的绘制表面，避开通知、状态栏和其他窗口。
        SystemClock.sleep(1500)
        await(marker)
        val copied = CountDownLatch(1)
        var result = PixelCopy.ERROR_UNKNOWN
        var frame: Bitmap? = null
        scenario.onActivity { activity ->
            val surface = requireNotNull(flutterSurface(activity.window.decorView))
            check(surface.isShown && surface.holder.surface.isValid && surface.hasWindowFocus())
            val snapshot = Bitmap.createBitmap(surface.width, surface.height, Bitmap.Config.ARGB_8888)
            frame = snapshot
            PixelCopy.request(surface, snapshot, { code ->
                result = code
                copied.countDown()
            }, Handler(Looper.getMainLooper()))
        }
        check(copied.await(8, TimeUnit.SECONDS)) { "Flutter 画面复制超时" }
        val image = requireNotNull(frame)
        try {
            check(result == PixelCopy.SUCCESS) { "Flutter 画面复制失败 ($result)" }
            assertTrue("Flutter 绘制表面面积异常", image.width >= 240 && image.height >= 240)
            val colors = HashSet<Int>()
            for (y in 0 until image.height step 5) {
                for (x in 0 until image.width step 5) colors += image.getPixel(x, y)
                if (colors.size >= 16) break
            }
            assertTrue("Flutter 绘制表面没有可见内容", colors.size >= 16)
            val directory = File(context.filesDir, "flutter-ui-test")
            check(!Files.isSymbolicLink(directory.toPath()))
            Files.createDirectories(directory.toPath())
            val target = File(directory, "$name.png")
            check(!Files.isSymbolicLink(target.toPath()))
            target.outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            image.recycle()
        }
    }

    @Test fun chatAgentPickerAndTerminalUseRealFlutterSurface() {
        check(context.packageName.endsWith(".workspacecheck")) { "仅允许独立的工作区验证包" }
        val runtime = (context.applicationContext as TanukiApp).runtime
        // 冷进程先等磁盘恢复完成，避免把应用启动时的短暂内部互斥误判为用户操作。
        runBlocking { withTimeout(30_000) { check(runtime.awaitInitialized()) } }
        val deadline = SystemClock.elapsedRealtime() + 2_000
        while (runtime.hasActiveOperation && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(50)
        fun requireIdle() {
            val state = runtime.state.value
            check(!runtime.hasLiveChild && !runtime.hasActiveOperation && !state.operationActive &&
                state.service !in setOf(ServiceState.RUNNING, ServiceState.STARTING, ServiceState.STOPPING) &&
                !state.remote.connected && state.remote.agentConnectionId == null) { "请勿干扰正在运行的环境或连接" }
        }
        requireIdle()
        val sample = Sample()
        // 显式 Intent 不含 MAIN 和 LAUNCHER，防止触发冷启动自动运行。
        val intent = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ActivityScenario.launch<MainActivity>(intent).use { scenario ->
            val connection = mutableStateOf<DshTransport>(sample)
            lateinit var engine:androidx.compose.runtime.MutableState<WorkbenchEngine>
            scenario.onActivity {
                engine=mutableStateOf(WorkbenchEngine(it))
                mount(it, sample, connection,engine)
            }
            await(TITLE)
            await(QUESTION)
            await("登录 / API Key", action = true)
            await("切换模型", action = true)
            capture(scenario, "chat", ANSWER)
            // 模拟同一主机服务重启。通道需要换新，但不能把正在显示的绘制表面一起拆掉。
            val replacement = Sample()
            lateinit var original: SurfaceView
            scenario.onActivity {
                original = checkNotNull(flutterSurface(it.window.decorView))
                connection.value = replacement
            }
            capture(scenario, "reconnected", ANSWER)
            scenario.onActivity {
                assertSame(original, flutterSurface(it.window.decorView))
                assertTrue(original.holder.surface.isValid)
            }
            // 重现首次安装完成和切换主机时，外层先于子页面释放的顺序。
            scenario.onActivity {
                val old=engine.value
                old.close()
                old.close()
                assertTrue(original.holder.surface.isValid)
                engine.value=WorkbenchEngine(it)
            }
            capture(scenario,"replaced",ANSWER)
            scenario.onActivity {
                assertTrue(original!==flutterSurface(it.window.decorView))
            }
            tap("切换 Agent")
            await("Claude Code")
            capture(scenario, "agents", "Codex")
            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            await(QUESTION)
            // 精简模式和窄屏把终端收在对话工具里。
            if (find("终端", action = true) == null) tap("更多功能")
            tap("终端")
            await("新建终端")
            capture(scenario, "terminal", "会话终端")
            assertFalse("出现非预期调用", sample.unexpected.get() || replacement.unexpected.get())
            requireIdle()
        }
    }
}
