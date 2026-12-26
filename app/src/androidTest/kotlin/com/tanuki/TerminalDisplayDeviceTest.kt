package com.tanuki

import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.runtime.*
import com.tanuki.tools.LocalTerminal
import com.tanuki.tools.ToolsBridge
import com.tanuki.web.*
import io.flutter.embedding.android.FlutterSurfaceView
import io.flutter.embedding.android.FlutterView
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.embedding.engine.dart.DartExecutor
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.StandardMethodCodec
import io.flutter.plugin.platform.PlatformPlugin
import java.nio.ByteBuffer
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** 仅供无用户数据的隔离 AVD。工作台状态是合成数据，PTY、宿主通道、Flutter 和 xterm 均为实际实现。 */
class TerminalDisplayDeviceTest {
    @get:Rule val accessibility = VisibleAccessibilityRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val runtime get() = (context.applicationContext as TanukiApp).runtime

    private object NoService : DshTransport {
        override val connection = MutableStateFlow(DshConnectionState.DISCONNECTED)
        override suspend fun call(method: String, args: JSONObject): Nothing = error("终端不应调用 DSH")
        override fun live(sessionId: String): Nothing = error("终端不应连接 DSH")
        override fun reset() = Unit
    }

    // 只旁路统计本测试引擎的工具通道，不改写消息。数字为解析回执往返，不是 GPU 呈现时间。
    private class Meter(private val source: BinaryMessenger, private val keys: TerminalInputTimes?) : BinaryMessenger by source {
        private val codec = StandardMethodCodec.INSTANCE
        private val latency = mutableListOf<Long>()
        private var startNs = 0L
        private var sentNs = 0L
        private var sequence = 0L
        private var units = 0
        private var high = 0
        private var count = 0
        private var replyNs = 0L
        private var packets = 0
        private var waitingNs = 0L
        private var disconnected = false

        override fun send(channel: String, message: ByteBuffer?) {
            if (channel == "tanuki/tools/events" && message != null) {
                val frame = codec.decodeEnvelope(message.duplicate().apply { flip() }) as Map<*,*>
                if (frame["type"] == "disconnected") disconnected = true
                if (frame["type"] == "output" && replyNs == 0L) {
                    val data = frame["data"] as String
                    packets++
                    keys?.output(data)
                    val z = data.count { it == 'z' }
                    if (z > 0 && startNs == 0L) startNs = System.nanoTime()
                    count += z
                    units += data.length
                    high = maxOf(high, units)
                    (frame["displaySequence"] as? Number)?.let {
                        check(sentNs == 0L && it.toLong() == ++sequence)
                        sentNs = System.nanoTime()
                    }
                }
            }
            source.send(channel, message)
        }

        override fun setMessageHandler(channel: String, handler: BinaryMessenger.BinaryMessageHandler?) {
            if (channel != "tanuki/tools" || handler == null) return source.setMessageHandler(channel,handler)
            source.setMessageHandler(channel) { message, reply ->
                val call = codec.decodeMethodCall(checkNotNull(message).duplicate())
                if (call.method == "displayConsumed") {
                    check(sentNs != 0L && call.argument<Number>("displaySequence")?.toLong() == sequence)
                    val now = System.nanoTime()
                    latency += (now-sentNs)/1000
                    // 只累加首包到查询应答之间确实在等待回执的区间。最后一次应答可能先于末批回执。
                    if (startNs != 0L) {
                        val end = if (replyNs == 0L) now else minOf(now, replyNs)
                        waitingNs += (end - maxOf(startNs, sentNs)).coerceAtLeast(0L)
                    }
                    sentNs = 0
                    units = 0
                } else if (call.method == "write" && call.argument<Boolean>("typed") == true) {
                    keys?.typed(call.argument<String>("data"))
                } else if (call.method == "write" && call.argument<Boolean>("typed") == false && count > 0) {
                    replyNs = System.nanoTime()
                }
                handler.onMessage(message,reply)
            }
        }

        fun report(engine: String) {
            if (keys != null) {
                check(!disconnected && sentNs == 0L && replyNs > 0 && high <= 32768)
                return
            }
            check(!disconnected && count == 1048576 && high <= 32768)
            check(startNs > 0 && replyNs > startNs && sentNs == 0L && latency.size >= 32)
            latency.sort()
            val elapsedNs = replyNs - startNs
            check(waitingNs in 0L..elapsedNs)
            // 这里包括双方调度、通道、等待显示帧和解析，不能作为绘制或字符解析的单独耗时。
            Log.i("DOUYA_BENCH", "engine=$engine outputPackets=$packets displayWindowUs=${elapsedNs/1000} " +
                "waitingReceiptUs=${waitingNs/1000} outsideReceiptUs=${(elapsedNs-waitingNs)/1000} " +
                "receiptMaxUs=${latency.last()}")
            Log.i("DOUYA_BENCH", "engine=$engine terminalUiBytes=$count maxBatchUnits=$high " +
                "displayReceipts=${latency.size} receiptMedianUs=${latency[latency.size/2]} " +
                "receiptP95Us=${latency[(latency.size*95-1)/100]} firstOutputToReplyMs=${(replyNs-startNs)/1000000}")
        }
    }

    private class Surface(activity: MainActivity, keys: TerminalInputTimes?) : AutoCloseable {
        private val engine = FlutterEngine(activity, null, false)
        private val view = FlutterView(activity, FlutterSurfaceView(activity))
        private val platform = PlatformPlugin(activity, engine.platformChannel)
        val meter = Meter(engine.dartExecutor.binaryMessenger, keys)
        private val bridge = ToolsBridge(activity,meter,NoService)
        private val chat = MethodChannel(engine.dartExecutor.binaryMessenger, "tanuki/chat")

        init {
            chat.setMethodCallHandler { call, result ->
                result.success(null)
                if (call.method == "ready") chat.invokeMethod("snapshot", mapOf(
                    "id" to "synthetic", "baseReady" to true, "simple" to false, "online" to false
                ))
            }
            activity.setContentView(view)
            view.attachToFlutterEngine(engine)
            engine.dartExecutor.executeDartEntrypoint(DartExecutor.DartEntrypoint.createDefault())
            engine.lifecycleChannel.appIsResumed()
        }

        override fun close() {
            bridge.close()
            chat.setMethodCallHandler(null)
            view.detachFromFlutterEngine()
            platform.destroy()
            engine.lifecycleChannel.appIsDetached()
            engine.destroy()
        }
    }

    private fun tap(label: String, beforeClick: () -> Unit = {}) {
        val deadline = SystemClock.elapsedRealtime() + 12000
        do {
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            instrumentation.uiAutomation.rootInActiveWindow?.let(queue::add)
            while (queue.isNotEmpty()) {
                val item = queue.removeFirst()
                if (!item.refresh() || item.packageName?.toString() != context.packageName) continue
                val tip = if (Build.VERSION.SDK_INT >= 28) item.tooltipText else null
                if (item.isVisibleToUser && listOf(item.text,item.contentDescription,tip).any {
                        it?.toString()?.trim() == label
                    }) {
                    var button = item
                    while (!button.isClickable) button = button.parent ?: break
                    if (button.isEnabled && button.isClickable && button.isVisibleToUser) {
                        beforeClick()
                        if (button.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return
                    }
                }
                repeat(item.childCount) { item.getChild(it)?.let(queue::addLast) }
            }
            SystemClock.sleep(80)
        } while (SystemClock.elapsedRealtime() < deadline)
        error("未找到测试控件 $label")
    }

    private suspend fun prepare(tab: LocalTerminal, keys: TerminalInputTimes?) {
        val feed = tab.attach()
        check(feed.receive()["type"] == "snapshot")
        // 初始列数故意设为 173。等 Flutter 首次设置实际尺寸后再开始，避免把启动快照算成吞吐量。
        // 光标位置请求置于全部输出之后，须由 xterm 解析并经宿主回到原 PTY 内，程序才正常退出。
        val output = if (keys == null) """
            sys.stdout.buffer.write(b'z'*1048576+b'\x1b[6n')
            sys.stdout.buffer.flush()
        """.trimIndent() else TerminalInputTimes.script
        val script = """
            import os,sys,time,tty,re,select
            tty.setcbreak(0)
            print('\x1earmed\x1e',flush=True)
            deadline=time.monotonic()+40
            while os.get_terminal_size(0).columns==173:
                assert time.monotonic()<deadline
                time.sleep(.01)
            ${output.prependIndent("            ").trimStart()}
            reply=b''
            while len(reply)<64 and not reply.endswith(b'R'):
                assert select.select([0],[],[],10)[0]
                reply+=os.read(0,64)
            assert re.fullmatch(rb'\x1b\[[0-9]+;[0-9]+R',reply)
        """.trimIndent()
        tab.write(feed, "stty -echo; python3 -I -c \"$script\"; exit\n")
        val buffer = StringBuilder()
        withTimeout(10000) {
            while (!buffer.contains("\u001earmed\u001e")) {
                buffer.append(feed.receive()["data"])
                check(buffer.length < 16384)
            }
        }
    }

    @Test fun throughFlutterAndBack(): Unit = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("douyaFixture") == "isolated")
        check(context.packageName.endsWith(".rewrite.workspacecheck"))
        check(runtime.awaitInitialized() && runtime.components.baseReady())
        val state = runtime.state.value
        val owner = runtime.backends
        check(!owner.stopped && !owner.current.getCapabilities().privileged)
        check(!runtime.hasLiveChild && !runtime.hasActiveOperation && !state.operationActive &&
            state.remote.usingPhone && !state.remote.connected && runtime.terminals.list().isEmpty())
        val selected = owner.current.id
        val manual = EngineLaunchPreferences.manual(context)
        val mode = InstrumentationRegistry.getArguments().getString("terminalMode") ?: selected
        check(mode in setOf("TAWCROOT", "DIRECT", "PROOT"))
        try {
            if (mode != selected) owner.select(mode)
            check(owner.current.id == mode)
            val intent = Intent(context,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ActivityScenario.launch<MainActivity>(intent).use { scenario ->
                // 测试入口已确认环境空闲。首帧可能触发只读环境检查或助手清单进程。
                // 等待启动检查退出，不把它计入终端耗时。安装、后台服务、已有终端或后端变化仍然拒绝。
                val opened = SystemClock.elapsedRealtime()
                val inspecting = runtime.hasActiveOperation
                val probing = runtime.hasLiveChild
                withTimeout(15_000) {
                    while (runtime.hasActiveOperation || runtime.hasLiveChild) {
                        val latest = runtime.state.value
                        check(!latest.operationActive && latest.service == state.service && latest.remote.usingPhone)
                        check(owner.current.id == mode && runtime.terminals.list().isEmpty())
                        delay(30)
                    }
                }
                check(!runtime.hasLiveChild && !runtime.hasActiveOperation && !runtime.state.value.operationActive)
                check(owner.current.id == mode && runtime.state.value.remote.usingPhone && runtime.terminals.list().isEmpty())
                Log.i("DOUYA_BENCH", "terminalEntryWaitMs=${SystemClock.elapsedRealtime() - opened} checking=$inspecting child=$probing")
                lateinit var surface: Surface
                val keys = if (InstrumentationRegistry.getArguments().getString("terminalInput") == "burst")
                    TerminalInputTimes() else null
                scenario.onActivity { surface = Surface(it, keys) }
                try {
                    val tab = runtime.terminals.create(173,47)
                    try {
                        tab.rename("ui-bench")
                        prepare(tab, keys)
                        tap("终端")
                        tap("ui-bench")
                        keys?.exercise { mark -> tap("Tab", mark) }
                        withTimeout(30000) { while (tab.info()["state"] == "running") delay(30) }
                        check(tab.info()["exitCode"] == 0)
                        scenario.onActivity { surface.meter.report(owner.current.id) }
                        keys?.report(owner.current.id)
                    } finally {
                        runtime.terminals.close(tab.id)
                        withTimeout(12000) { while(runtime.localAgentCount != 0) delay(30) }
                    }
                } finally {
                    scenario.onActivity { surface.close() }
                }
            }
        } finally {
            if (mode != selected) {
                if (owner.current.id != selected) owner.select(selected)
                if (!manual) EngineLaunchPreferences.recommend(context, EngineLaunchMode.valueOf(selected))
            }
        }
    }
}
