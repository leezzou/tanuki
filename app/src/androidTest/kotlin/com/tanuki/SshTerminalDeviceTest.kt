package com.tanuki

import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.runtime.*
import com.tanuki.tools.ToolsBridge
import com.tanuki.web.DshConnectionState
import com.tanuki.web.DshTransport
import io.flutter.embedding.android.FlutterSurfaceView
import io.flutter.embedding.android.FlutterView
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.embedding.engine.dart.DartExecutor
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.FlutterException
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.StandardMethodCodec
import io.flutter.plugin.platform.PlatformPlugin
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.KeyGenerator
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** 专用测试盘：合成工作台与内存登录，实际 Flutter、xterm、工具桥、JSch 和回环 SSH 服务。 */
class SshTerminalDeviceTest {
    @get:Rule val accessibility = VisibleAccessibilityRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    private class Memory : KeyValueStore {
        private val data = ConcurrentHashMap<String, String>()
        override fun getString(key: String) = data[key]
        override fun putString(key: String, value: String) { data[key] = value }
        override fun remove(key: String) { data.remove(key) }
        override fun clear() = data.clear()
    }

    private class NoService : DshTransport {
        val contacted = AtomicBoolean()
        override val connection = MutableStateFlow(DshConnectionState.DISCONNECTED)
        private fun reject(): Nothing {
            contacted.set(true)
            error("SSH_TEST_DSH")
        }
        override suspend fun call(method: String, args: JSONObject): Nothing = reject()
        override fun live(sessionId: String): Nothing = reject()
        override fun reset() = Unit
    }

    // 在平台线程上旁路观测真实双向消息，不改写任何字段，不把终端内容或配置写入日志。
    private class Meter(private val source: BinaryMessenger, private val scope: String) : BinaryMessenger by source {
        private val codec = StandardMethodCodec.INSTANCE
        private var tools: BinaryMessenger.BinaryMessageHandler? = null
        val pages = mutableListOf<String>()
        val tabs = mutableListOf<String>()
        val tickets = mutableSetOf<String>()
        val resized = mutableSetOf<String>()
        val created = mutableListOf<Pair<Int,Int>>()
        val grid = mutableMapOf<String, Pair<Int,Int>>()
        var fontChange = false

        private fun size(call: MethodCall): Pair<Int,Int> {
            val cols = call.argument<Int>("cols") ?: 0
            val rows = call.argument<Int>("rows") ?: 0
            if (cols !in 2..500 || rows !in 1..200) invalid = true
            return cols to rows
        }

        val keys = mutableListOf<String>()
        var disposed = false
        var parsed = false
        var acknowledged = false
        var exited = false
        var exitObserved = false
        var disconnected = false
        var text = ""
        private var ticket = ""
        private var invalid = false

        fun assertValid() = check(!invalid) { "SSH_TEST_PROTOCOL" }

        override fun send(channel: String, message: ByteBuffer?) {
            if (channel == "tanuki/tools/events" && message != null) {
                val frame = codec.decodeEnvelope(message.duplicate().apply { flip() }) as Map<*,*>
                if (frame["page"] != pages.lastOrNull() || frame["attachment"] != ticket ||
                    frame["sshScope"] != scope || disposed) invalid = true
                when (frame["type"]) {
                    "snapshot" -> {
                        if ((frame["info"] as? Map<*,*>)?.get("id") != tabs.lastOrNull()) invalid = true
                        text = frame["screen"] as String
                    }
                    "output" -> text = (text + frame["data"]).takeLast(65536)
                    "state" -> {
                        exitObserved = true
                        if ((frame["info"] as? Map<*,*>)?.get("exitCode") == 17 &&
                            frame["writable"] == false && tabs.lastOrNull() == tabs.getOrNull(1)) exited = true
                    }
                    "disconnected" -> {
                        if (pages.size != 2 || frame.containsKey("data") || frame.containsKey("screen")) invalid = true
                        disconnected = true
                    }
                }
            }
            source.send(channel, message)
        }

        override fun setMessageHandler(channel: String, handler: BinaryMessenger.BinaryMessageHandler?) {
            if (channel != "tanuki/tools" || handler == null) return source.setMessageHandler(channel, handler)
            tools = handler
            source.setMessageHandler(channel) { message, reply ->
                val call = codec.decodeMethodCall(checkNotNull(message).duplicate())
                val page = call.argument<String>("page").orEmpty()
                val attachment = call.argument<String>("attachment").orEmpty()
                if (call.argument<String>("session") != "ssh" || call.argument<String>("sshScope") != scope ||
                    call.argument<Boolean>("local") == true || page.isEmpty()) invalid = true
                if (call.method == "terminals" && page !in pages) {
                    if (pages.isNotEmpty() && !disposed) invalid = true
                    pages.add(page)
                    disposed = false
                }
                if (page != pages.lastOrNull()) invalid = true
                when (call.method) {
                    "dispose" -> disposed = true
                    "create" -> {
                        val requested = size(call)
                        // A 和 C 是两个页面的首个窗口。B 必须使用 A 的实测网格，不能先闪回默认值。
                        val expected = when (created.size) {
                            0 -> if (pages.size == 1) 80 to 24 else null
                            1 -> tabs.singleOrNull()?.takeIf { it in resized }?.let(grid::get)
                            2 -> if (pages.size == 2) 80 to 24 else null
                            else -> null
                        }
                        if (requested != expected || created.size == 1 && requested == (80 to 24)) invalid = true
                        created.add(requested)
                    }
                    "attach" -> {
                        if (attachment.isEmpty() || !tickets.add(attachment)) invalid = true
                        ticket = attachment
                        val id = call.argument<String>("id").orEmpty()
                        if (id !in grid) {
                            if (created.size != grid.size + 1 || id.isEmpty()) invalid = true
                            else grid[id] = created.last()
                        }
                        tabs.add(id)
                        text = ""
                    }
                    "resize", "write", "displayConsumed" -> {
                        if (attachment != ticket || tabs.isEmpty() || disposed) invalid = true
                        when (call.method) {
                            "resize" -> {
                                val id = tabs.last()
                                val next = size(call)
                                if (grid[id] == next || id == tabs.getOrNull(1) && !fontChange) invalid = true
                                grid[id] = next
                                resized.add(id)
                            }
                            "displayConsumed" -> acknowledged = true
                            "write" -> {
                                val data = call.argument<String>("data")
                                if (call.argument<Boolean>("typed") == true) {
                                    if (data == "\u001b" || data == "\t") keys.add(data) else invalid = true
                                } else parsed = true
                            }
                        }
                    }
                }
                handler.onMessage(message,reply)
            }
        }

        // 使用已失效的页面和附件尝试调整尺寸。只能收到明确拒绝，不得重连、发送输入或回落到本机。
        fun rejectExpiredResize() {
            val call = MethodCall("resize", mapOf("session" to "ssh", "sshScope" to scope,
                "page" to pages.last(), "attachment" to ticket, "cols" to 64, "rows" to 32))
            var rejected = false
            checkNotNull(tools).onMessage(codec.encodeMethodCall(call).apply { flip() }) { reply ->
                try {
                    codec.decodeEnvelope(checkNotNull(reply).duplicate().apply { flip() })
                } catch (failure: FlutterException) {
                    rejected = failure.code == "tools"
                }
            }
            check(rejected) { "SSH_TEST_EXPIRED" }
        }
    }

    private class Surface(activity: ComponentActivity, controller: RemoteHostController, service: NoService) :
        AutoCloseable {
        private val engine = FlutterEngine(activity, null, false)
        private val view = FlutterView(activity, FlutterSurfaceView(activity))
        private val platform = PlatformPlugin(activity, engine.platformChannel)
        private val scope = UUID.randomUUID().toString()
        val meter = Meter(engine.dartExecutor.binaryMessenger, scope)
        private val bridge = ToolsBridge.forSshHost(activity, meter, service, controller, scope)
        private val chat = MethodChannel(engine.dartExecutor.binaryMessenger, "tanuki/chat")

        init {
            chat.setMethodCallHandler { call, result ->
                result.success(null)
                if (call.method == "ready") chat.invokeMethod("snapshot", mapOf(
                    "id" to "", "simple" to false, "online" to false, "sshOnly" to true,
                    "agentReady" to true, "host" to "测试电脑", "agentScope" to scope
                ))
            }
            activity.setContentView(view)
            view.attachToFlutterEngine(engine)
            engine.dartExecutor.executeDartEntrypoint(DartExecutor.DartEntrypoint.createDefault())
            engine.lifecycleChannel.appIsResumed()
        }

        fun back() = chat.invokeMethod("back",null)

        override fun close() {
            bridge.close()
            chat.setMethodCallHandler(null)
            view.detachFromFlutterEngine()
            platform.destroy()
            engine.lifecycleChannel.appIsDetached()
            engine.destroy()
        }
    }

    // 原生快照只是进了消息队列，不能拿它当作新标签已绘制的证据。
    // 同一轮必须同时看到目标标签已选中和可输入，再按一次快捷键，丢失时绝不重按。
    private fun tap(label: String, stage: String, active: String? = null) {
        val deadline = SystemClock.elapsedRealtime() + 12000
        do {
            var selected = false
            var writable = false
            var target: AccessibilityNodeInfo? = null
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            instrumentation.uiAutomation.rootInActiveWindow?.let(queue::add)
            while (queue.isNotEmpty()) {
                val node = queue.removeFirst()
                if (!node.refresh() || node.packageName?.toString() != context.packageName) continue
                val tip = if (Build.VERSION.SDK_INT >= 28) node.tooltipText else null
                val names = listOfNotNull(node.text,node.contentDescription,tip).map { it.toString().trim() }
                if (active != null && node.isVisibleToUser) {
                    if ("可输入" in names) writable = true
                    if (active in names && node.isSelected) selected = true
                }
                if (node.isVisibleToUser && label in names) {
                    var button = node
                    while (!button.isClickable) button = button.parent ?: break
                    if (button.isEnabled && button.isClickable && button.isVisibleToUser) {
                        if (active == null && button.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return
                        target = button
                    }
                }
                repeat(node.childCount) { node.getChild(it)?.let(queue::addLast) }
            }
            if (active != null && selected && writable &&
                target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) return
            SystemClock.sleep(80)
        } while (SystemClock.elapsedRealtime() < deadline)
        error("SSH_TEST_TAP_$stage")
    }

    private fun exercise(controller: RemoteHostController, service: NoService) {
        val intent = Intent(context,ComponentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ActivityScenario.launch<ComponentActivity>(intent).use { scenario ->
            lateinit var surface: Surface
            scenario.onActivity { surface = Surface(it,controller,service) }
            fun waitFor(stage: String, condition: Meter.() -> Boolean) {
                val deadline = SystemClock.elapsedRealtime() + 12_000
                do {
                    var ready = false
                    scenario.onActivity {
                        surface.meter.assertValid()
                        ready = condition(surface.meter)
                    }
                    if (ready) return
                    SystemClock.sleep(40)
                } while (SystemClock.elapsedRealtime() < deadline)
                error("SSH_TEST_WAIT_$stage")
            }
            fun create(name: String) {
                if (name == "B") {
                    tap("新建终端","NEW_$name")
                    tap("新建","CONFIRM_$name")
                } else {
                    // 首次打开和重新进入都先核对电脑，确认前不能建立终端。
                    waitFor("EMPTY_$name") { created.size == if (name == "A") 0 else 2 }
                    tap("确认新建","CONFIRM_$name")
                }
                waitFor("PROMPT_$name") {
                    text.contains("~$name-豆芽🌱~") &&
                        if (name == "B") tabs.size == 2 && tabs.last() !in resized
                        else tabs.lastOrNull() in resized
                }
            }
            try {
                tap("电脑终端","OPEN")
                waitFor("LIST") { pages.size == 1 }
                create("A")
                tap("Esc","ESC_A")
                waitFor("XTERM") { parsed && acknowledged && text.contains("~A-PARSED~") }
                create("B")
                // 主动改变 B 的网格，既要验证没有多余首帧 resize，也要让三个窗口都经历真实尺寸更新。
                tap("终端选项","OPTIONS_B","SSH 2")
                scenario.onActivity { surface.meter.fontChange = true }
                tap("放大字号","LARGER_B")
                waitFor("RESIZE_B") { tabs[1] in resized && grid[tabs[1]] != created[1] }
                tap("Tab","TAB_B","SSH 2")
                waitFor("B") { text.contains("~B-TAB~") && !text.contains("~A-") }
                tap("SSH 1","SELECT_A")
                waitFor("A_AGAIN") {
                    tabs.size == 3 && tabs[2] == tabs[0] && tabs[1] != tabs[0] &&
                        text.contains("~A-PARSED~") && !text.contains("~B-")
                }
                tap("Tab","TAB_A","SSH 1")
                waitFor("KEY_A") { keys.size == 3 && keys.last() == "\t" }
                waitFor("A") { text.contains("~A-TAB~") }
                tap("SSH 2","SELECT_B")
                waitFor("B_AGAIN") { tabs.size == 4 && tabs[3] == tabs[1] && text.contains("~B-TAB~") }
                tap("Esc","ESC_B","SSH 2")
                waitFor("KEY_B") { keys.size == 4 && keys.last() == "\u001b" }
                waitFor("TAIL_B") { text.contains("~B-ESC~") }
                waitFor("EXIT_B") { exitObserved }
                scenario.onActivity { check(surface.meter.exited) { "SSH_TEST_EXIT_CODE_B" } }
                tap("SSH 1","RETURN_A")
                waitFor("A_RESTORED") { tabs.size == 5 && tabs[4] == tabs[0] && text.contains("~A-TAB~") }
                scenario.onActivity { surface.back() }
                tap("退出","CONFIRM_EXIT")
                waitFor("CLOSED") { disposed }
                check(controller.ui.value.status.phase == RemotePhase.SSH_ONLY)
                tap("电脑终端","REOPEN")
                waitFor("NEW_PAGE") { pages.size == 2 && !disposed }
                create("C")
                tap("Esc","ESC_C")
                waitFor("C") { text.contains("~C-ESC~") && !text.contains("~A-") && !text.contains("~B-") }
                runBlocking { controller.disconnectNow() }
                waitFor("DISCONNECTED") { disconnected }
                scenario.onActivity {
                    with(surface.meter) {
                        check(tabs.size == 6 && tabs.toSet().size == 3 && tabs.last() !in tabs.take(5))
                        check(tickets.size == 6 && resized.size == 3 && created.size == 3)
                        check(keys == listOf("\u001b","\t","\t","\u001b","\u001b"))
                        rejectExpiredResize()
                        assertValid()
                    }
                }
            } finally { scenario.onActivity { surface.close() } }
        }
    }

    // 配对房间、用户和口令仅为本机回环样例。两端独立构造，不在命令行传输配对链接。
    private fun relayTarget(port: Int, pin: String): RemoteHostConfig {
        require(pin.matches(Regex("sha256-[a-zA-Z0-9_-]{43}")))
        fun sample(count: Int) = android.util.Base64.encodeToString(
            ByteArray(count) { it.toByte() },
            android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP
        )
        val pairing = RemoteRelayPairing("127.0.0.1", port, sample(16), sample(32), "b4".repeat(16), pin)
        val wizard = RemoteHostWizard.newSshRelay(pairing.toUri())
        wizard.updateDraft { it.copy(user = "fixture", auth = RemoteAuthType.PASSWORD) }
        check(wizard.next() && wizard.state.value.step == RemoteWizardStep.PAIRING_CONFIRM)
        check(wizard.confirmPairing())
        wizard.updateDraft { it.copy(password = "isolated-test-only") }
        check(wizard.next())
        return checkNotNull(wizard.buildConfig()).also {
            check(it.relay == pairing && it.sshOnly && !it.managed && !it.installLatest && it.token.isEmpty())
        }
    }

    @Test fun verifiedLoginThroughFlutterAndBack() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("douyaFixture") == "isolated" && args.getString("sshFixtureTerminal") == "true")
        check(context.packageName == "com.tanuki.modern.rewrite.workspacecheck")
        val port = requireNotNull(args.getString("sshFixturePort")).toInt()
        val code = requireNotNull(args.getString("sshFixtureFingerprint"))
        require(port in 1024..65535 && code.matches(Regex("[a-zA-Z0-9_-]{43}")))
        val expected = "SHA256:" + code.replace('-', '+').replace('_', '/')
        val runtime = (context.applicationContext as TanukiApp).runtime
        check(runBlocking { runtime.awaitInitialized() } && runtime.state.value.remote.usingPhone &&
            !runtime.hasLiveChild && !runtime.hasActiveOperation && !runtime.state.value.operationActive)
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val storage = RemoteHostStorage(Memory(), Memory(), AesGcmSecretVault(key, Memory()))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val service = NoService()
        val pin = args.getString("sshFixtureRelayPin")
        val transport = if (pin == null) JschSshTransport(timeoutMs = 7000) else androidRemoteSshTransport(context)
        val controller = RemoteHostController(storage, transport, scope,
            RemoteHostMachine(), httpProbe = { error("SSH_TEST_HTTP") })
        try {
            val cfg = if (pin != null) relayTarget(port, pin) else
                RemoteHostConfig("127.0.0.1", port, "fixture", auth=RemoteAuthType.PASSWORD,
                    password="isolated-test-only", sshOnly=true)
            val identity = checkNotNull(cfg.hostIdentity())
            runBlocking {
                val request = controller.attempt(cfg,true)
                check(request is RemoteAttemptResult.HostKeyConfirmation && request.fingerprint == expected)
                check(storage.load() == null && storage.knownFingerprint(identity) == null)
                check(controller.confirmHostKeyNow() is RemoteAttemptResult.Success)
            }
            val host = controller.ui.value.status
            check(host.phase == RemotePhase.SSH_ONLY && host.fingerprint == expected && host.localPort == null)
            check(storage.knownFingerprint(identity) == expected)
            exercise(controller,service)
            check(!controller.ui.value.status.sshConnected && !service.contacted.get())
        } finally {
            controller.close()
            scope.cancel()
        }
    }
}
