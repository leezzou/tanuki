package com.tanuki

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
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
import com.tanuki.chat.AgentSessionStore
import com.tanuki.chat.WorkspaceHub
import com.tanuki.chat.ChatSurface
import com.tanuki.chat.WorkbenchEngine
import com.tanuki.runtime.SecretVault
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
class FlutterChatIntegrationTest : FlutterSurfaceFixture() {
    private companion object {
        const val SESSION = "synthetic-workbench"
        const val TITLE = "整理周末行程"
        const val QUESTION = "帮我整理一份周末骑行计划"
        const val ANSWER = "建议沿湖骑行"
    }

    // 即使设备已有测试账号，也只向工作台注入空内存里的合成账号和归档索引。
    private class Memory : SecretVault {
        val data = java.util.concurrent.ConcurrentHashMap<String, String>()
        override fun get(name: String) = data[name]
        override fun put(name: String, value: String) { data[name] = value }
        override fun remove(name: String) { data.remove(name) }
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
            "session/projections" -> JSONObject().put("kind", "sequenced").put("asOfSeq", 2)
                .put("sessionId", SESSION).put("values", JSONObject().put("modelSelection",
                    JSONObject().put("next", JSONObject().put("model", "sample-model").put("provider", "sample"))))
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

    private fun mount(
        activity: MainActivity, sample: Sample, connection: State<DshTransport>, engine: State<WorkbenchEngine>,
        online: State<Boolean>
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val controller = DshNativeController(sample, scope)
        val composer = DshComposerController(DshComposerClient(DshNativeComposerRemote(sample)), MemoryDshDraftStore(), scope)
        val approval = DshApprovalController({ null }, scope)
        val runtime = (activity.application as TanukiApp).runtime
        val memory = Memory()
        val agents = AgentPool(runtime, null, store = AgentSessionStore(memory) { prefix ->
            memory.data.keys.filter { it.startsWith(prefix) }
        }, device = { _, _ -> null })
        agents.accounts.save(mapOf(
            "name" to "合成渠道", "provider" to "openai", "noAuth" to true,
            "baseUrl" to "http://127.0.0.1:1/v1", "model" to "test-code", "models" to listOf("test-code", "test-next"),
            "visible" to listOf("CODEX"), "agents" to listOf("CODEX")
        ))
        composer.setSession(SESSION)
        controller.refresh()
        activity.setContent {
            val retained = engine.value
            val hub = androidx.compose.runtime.remember(connection.value) {
                WorkspaceHub(runtime, agents, connection.value, activity)
            }
            DisposableEffect(hub) { onDispose { hub.dismissRecovery() } }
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
                    Modifier.fillMaxSize().systemBarsPadding(), host = "本机", online = online.value, hub = hub,
                    sshOnly = false, installed = true, busy = false, agentReady = true,
                    onBrowser = { sample.forbidden() }, onLink = { sample.forbidden() },
                    onHosts = { sample.forbidden() },
                    onStart = { sample.forbidden() }, retained=retained
                )
            }
        }
    }

    @Test fun chatAgentPickerAndTerminalUseRealFlutterSurface() {
        check(context.packageName.endsWith(".workspacecheck")) { "仅允许独立的工作区验证包" }
        awaitIdleWorkbench()
        val args = InstrumentationRegistry.getArguments()
        val prepared = args.getString("douyaUi") == "prepared"
        if (prepared) check(benchmarkDevice(args.getString("douyaFixture"), context.packageName,
            context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0,
            Build.TYPE, Build.HARDWARE, Build.SUPPORTED_ABIS.firstOrNull()))
        val sample = Sample()
        val online = mutableStateOf(true)
        // 显式 Intent 不含 MAIN 和 LAUNCHER，防止触发冷启动自动运行。
        val intent = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ActivityScenario.launch<MainActivity>(intent).use { scenario ->
            val connection = mutableStateOf<DshTransport>(sample)
            lateinit var engine:androidx.compose.runtime.MutableState<WorkbenchEngine>
            scenario.onActivity {
                engine=mutableStateOf(WorkbenchEngine(it))
                mount(it, sample, connection, engine, online)
            }
            await(TITLE)
            await(QUESTION)
            await("登录 / API Key", action = true)
            await("sample-model")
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
            if (prepared) {
                // 在真实工作台中点开独立渠道。只改内存里 Codex 的下次默认选项，
                // 关闭并再次打开设置检查选择，没有给当前 DSH 会话发请求。
                tap("登录 / API Key")
                capture(scenario, "accounts", "账号与模型")
                tap("按 Agent")
                capture(scenario, "bindings", "test-code")
                tap("test-code")
                tap("选模型")
                capture(scenario, "choices", "test-next")
                tap("test-next")
                await("test-next", action = true)
                scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                await(QUESTION)
                await("sample-model")
                tap("登录 / API Key")
                await("账号与模型")
                tap("按 Agent")
                await("test-next", action = true)
                capture(scenario, "default", "test-next")
                scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                await(QUESTION)
                await("sample-model")
            }
            tap("切换 Agent")
            await("Claude Code")
            if (prepared) await("合成渠道")
            capture(scenario, "agents", "Codex")
            assertTrue(find("账号读取失败", false) == null)
            if (prepared) {
                assertTrue(find("部分渠道暂无可用模型", false) == null)
                assertTrue(find("刷新模型", true) == null)
            }
            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            await(QUESTION)
            // 精简模式和窄屏把终端收在对话工具里。
            if (find("终端", action = true) == null) tap("更多功能")
            tap("终端")
            // 合成 DSH 只有对话投影，没有真实服务。不能假装读到了空列表。
            await("未能读取终端列表")
            capture(scenario, "unavailable", "会话终端")
            assertTrue(find("新建终端", false) == null)
            assertTrue(find("没有打开的终端", false) == null)
            if (prepared) {
                scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                await(QUESTION)
                scenario.onActivity { online.value = false }
                instrumentation.waitForIdleSync()
                if (find("终端", action = true) == null) tap("更多功能")
                tap("终端")
                await("打开一个本机终端")
                capture(scenario, "terminal", "本机终端")
                assertTrue(find("未能读取终端列表", false) == null)
                tap("新建终端")
                await("新建终端？")
                tap("取消")
                await("打开一个本机终端")
            }
            assertFalse("出现非预期调用", sample.unexpected.get() || replacement.unexpected.get())
            requireIdle()
        }
    }
}

/** 只导出当前测试 Flutter 表面的画面。坐标原点取自同一个 Surface，避免系统栏和宿主边距造成误差。 */
abstract class FlutterSurfaceFixture {
    @get:Rule val accessibility = VisibleAccessibilityRule()
    protected val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    protected val context get() = instrumentation.targetContext

    protected fun awaitIdleWorkbench() {
        val runtime = (context.applicationContext as TanukiApp).runtime
        // 冷进程先等磁盘恢复完成，避免把应用启动时的短暂内部互斥误判为用户操作。
        runBlocking { withTimeout(30_000) { check(runtime.awaitInitialized()) } }
        val deadline = SystemClock.elapsedRealtime() + 2_000
        while (runtime.hasActiveOperation && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(50)
        requireIdle()
    }

    protected fun requireIdle() {
        val runtime = (context.applicationContext as TanukiApp).runtime
        val state = runtime.state.value
        check(!runtime.hasLiveChild && !runtime.hasActiveOperation && !state.operationActive &&
            state.service !in setOf(ServiceState.RUNNING, ServiceState.STARTING, ServiceState.STOPPING) &&
            !state.remote.connected && state.remote.agentConnectionId == null) { "请勿干扰正在运行的环境或连接" }
    }

    protected fun find(label: String, action: Boolean): AccessibilityNodeInfo? {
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
                        // 模型名、操作名及副标题可能合并在同一个按钮。可点击目标须精确匹配一整行。
                        if (action) value?.toString()?.lineSequence()?.any { it.trim() == label } == true
                        else value?.contains(label) == true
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

    protected fun await(label: String, action: Boolean = false): AccessibilityNodeInfo {
        val deadline = SystemClock.elapsedRealtime() + 20_000
        do {
            val match = find(label, action)
            if (match != null) return match
            SystemClock.sleep(100)
        } while (SystemClock.elapsedRealtime() < deadline)
        error("Flutter 界面未出现预期控件：$label")
    }

    protected fun tap(label: String) {
        assertTrue("点击失败：$label", await(label, action = true).performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    protected fun flutterSurface(view: View): SurfaceView? {
        if (view is SurfaceView && view.javaClass.simpleName == "FlutterSurfaceView") return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                val surface = flutterSurface(view.getChildAt(index))
                if (surface != null) return surface
            }
        }
        return null
    }

    protected fun <A : Activity, T> readPixels(
        scenario: ActivityScenario<A>, sample: (Bitmap, Rect) -> T
    ): T {
        val copied = CountDownLatch(1)
        var result = PixelCopy.ERROR_UNKNOWN
        var frame: Bitmap? = null
        val location = IntArray(2)
        scenario.onActivity { activity ->
            val surface = requireNotNull(flutterSurface(activity.window.decorView))
            check(surface.isShown && surface.holder.surface.isValid && surface.hasWindowFocus())
            val snapshot = Bitmap.createBitmap(surface.width, surface.height, Bitmap.Config.ARGB_8888)
            surface.getLocationOnScreen(location)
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
            val bounds = Rect(0, 0, image.width, image.height).apply { offset(location[0], location[1]) }
            return sample(image, bounds)
        } finally {
            image.recycle()
        }
    }

    protected fun capture(scenario: ActivityScenario<MainActivity>, name: String, marker: String) {
        await(marker)
        // 语义树可先于弹层动画完成更新。只读取 Flutter 自身的绘制表面，避开通知、状态栏和其他窗口。
        SystemClock.sleep(1500)
        await(marker)
        readPixels(scenario) { image, _ ->
            val directory = File(context.filesDir, "flutter-ui-test")
            check(!Files.isSymbolicLink(directory.toPath()))
            Files.createDirectories(directory.toPath())
            val target = File(directory, "$name.png")
            check(!Files.isSymbolicLink(target.toPath()))
            target.outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        }
    }
}
