package com.tanuki

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.chat.WorkbenchEngine
import com.tanuki.chat.WorkbenchFrame
import io.flutter.embedding.engine.dart.DartExecutor
import kotlin.math.abs
import kotlin.math.ceil
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** 真实工作台、引擎和聊天渲染。只将宿主的会话来源替换为合成增量，不打开主界面和用户归档。 */
@RunWith(AndroidJUnit4::class)
class FlutterChatFollowDeviceTest : FlutterSurfaceFixture() {
    private val marker = "阅读停留点"
    private val latest = "回到最新消息"
    private val density get() = context.resources.displayMetrics.density
    private val rows = (1..800).map { index ->
        mapOf("seq" to index, "user" to true, "text" to if (index == 796) marker else "合成记录 $index")
    }
    private val reading = mutableListOf<Boolean>()
    private lateinit var host: WorkbenchEngine
    private var unexpected = false

    private fun status(value: String) {
        instrumentation.sendStatus(2, Bundle().apply { putString("chatFollow", value) })
    }

    private fun mount(activity: ComponentActivity) {
        host = WorkbenchEngine(activity)
        host.channel.setMethodCallHandler { call, result ->
            when (call.method) {
                "ready" -> {
                    check(!host.ready)
                    host.ready = true
                    host.channel.invokeMethod("snapshot", mapOf(
                        "id" to "fixture-read", "host" to "本机", "title" to "合成甲",
                        "agent" to "Codex", "cli" to true, "program" to "CODEX", "live" to true,
                        "online" to true, "baseReady" to true, "simple" to true, "running" to true,
                        "customTheme" to true, "dark" to false, "reduceMotion" to true,
                        "history" to rows, "stream" to "起始段落"
                    ))
                }
                "viewport" -> reading.add(checkNotNull(call.argument<Boolean>("reading")))
                else -> unexpected = true
            }
            result.success(null)
        }
        activity.setContent {
            WorkbenchFrame(activity, host, Modifier.fillMaxSize().systemBarsPadding())
            DisposableEffect(host) {
                host.engine.dartExecutor.executeDartEntrypoint(DartExecutor.DartEntrypoint.createDefault())
                host.engine.lifecycleChannel.appIsResumed()
                onDispose {
                    host.channel.setMethodCallHandler(null)
                    host.close()
                }
            }
        }
    }

    private data class Line(val top: Int, val bottom: Int, val ink: Int, val hash: Int)
    private data class Sample(val title: Int, val row: Line)

    // 语义只负责圈定候选区域。明亮主题里按实际深色笔画的首末像素行测量，不把节点位置当画面。
    private fun line(bitmap: Bitmap, surface: Rect, bounds: Rect): Line {
        check(surface.contains(bounds) && !bounds.isEmpty && bounds.height() < surface.height() / 3)
        val x = bounds.left - surface.left
        val y = bounds.top - surface.top
        val pixels = IntArray(bounds.width() * bounds.height())
        bitmap.getPixels(pixels, 0, bounds.width(), x, y, bounds.width(), bounds.height())
        var top = Int.MAX_VALUE
        var bottom = -1
        var ink = 0
        pixels.forEachIndexed { index, color ->
            if (Color.alpha(color) > 127 && Color.red(color) + Color.green(color) + Color.blue(color) < 3 * 144) {
                val row = y + index / bounds.width()
                top = minOf(top, row)
                bottom = maxOf(bottom, row)
                ink++
            }
        }
        return Line(top, bottom, ink, pixels.contentHashCode())
    }

    private fun sample(
        scenario: ActivityScenario<ComponentActivity>, title: String,
        previousTitle: Int? = null, target: String = marker
    ): Sample {
        val header = Rect().also(await(title)::getBoundsInScreen)
        val deadline = SystemClock.elapsedRealtime() + 5_000
        do {
            val node = find(target, false)
            if (node == null) {
                status("missing title=$title")
                error("当前目标已经离开画面，阶段 $title")
            }
            val bounds = Rect().also(node::getBoundsInScreen)
            val frame = readPixels(scenario) { bitmap, surface ->
                val head = line(bitmap, surface, header)
                if (head.ink < 16 || head.hash == previousTitle) null
                else Sample(head.hash, line(bitmap, surface, bounds))
            }
            if (frame != null) {
                check(frame.row.ink >= 16 && frame.row.bottom > frame.row.top) { "指定区域没有可见笔画，阶段 $title" }
                return frame
            }
            // 等待本次标题的像素到达，不能重发增量或重新执行手势。
            SystemClock.sleep(30)
        } while (SystemClock.elapsedRealtime() < deadline)
        error("未绘制本次标题，阶段 $title")
    }

    private fun dragOnce(scenario: ActivityScenario<ComponentActivity>) {
        val location = IntArray(2)
        var x = 0f
        var y = 0f
        val distance = 172 * density
        scenario.onActivity { activity ->
            val surface = checkNotNull(flutterSurface(activity.window.decorView))
            surface.getLocationOnScreen(location)
            x = location[0] + surface.width * .35f
            y = location[1] + surface.height * .36f
            check(y + distance < location[1] + surface.height * .8f)
        }
        // 从消息区空白处向下拖动，经过 Android 窗口和 Flutter 手势识别。抬手前暂停，排除惯性。
        val down = SystemClock.uptimeMillis()
        fun dispatch(action: Int, delta: Float) {
            scenario.onActivity { activity -> check(activity.hasWindowFocus()) }
            // 由系统输入分发器生成真实的窗口事件。Activity 直接转发可能被嵌入的视图拒绝。
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y + delta, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try {
                check(instrumentation.uiAutomation.injectInputEvent(event, true)) { "未能投递触摸事件 $action" }
            } finally { event.recycle() }
        }
        dispatch(MotionEvent.ACTION_DOWN, 0f)
        for (step in 1..12) {
            SystemClock.sleep(20)
            dispatch(MotionEvent.ACTION_MOVE, distance * step / 12f)
        }
        SystemClock.sleep(200)
        dispatch(MotionEvent.ACTION_MOVE, distance)
        dispatch(MotionEvent.ACTION_UP, distance)
    }

    private fun measure(scenario: ActivityScenario<ComponentActivity>) {
        // 与聊天 Widget 用例相同的 1 个逻辑像素，物理边沿另保留至少两次整数舍入的余量。
        val tolerance = maxOf(2, ceil(density).toInt())
        fun drift(a: Line, b: Line) = maxOf(abs(a.top - b.top), abs(a.bottom - b.bottom))
        var text = "起始段落"
        await(marker)
        val first = sample(scenario, "合成甲")
        check(find(latest, false) == null)
        status("start top=" + first.row.top + " tolerance=$tolerance density=" + (density * 1000).toInt())
        var title = first.title
        fun update(label: String, append: String?): Sample {
            val state = if (append != null) {
                text += "\n\n$append"
                mapOf("title" to label, "stream" to text)
            } else mapOf("title" to label, "running" to false, "stream" to "",
                "history" to rows + mapOf("seq" to 801, "text" to text))
            scenario.onActivity { host.channel.invokeMethod("state", state) }
            return sample(scenario, label, title).also { title = it.title }
        }
        val followed = update("合成乙", "跟随首段\n\n跟随末段").row
        // 多段流式 Markdown 在落盘前可能没有逐段语义，跟随以同一条已绘制消息的位移验收。
        val advance = first.row.top - followed.top
        status("follow advance=$advance")
        check(advance > tolerance && find(latest, false) == null)
        dragOnce(scenario)
        await(latest, action = true)
        val held = sample(scenario, "合成乙").row
        SystemClock.sleep(180)
        val resting = sample(scenario, "合成乙").row
        val movement = held.top - followed.top
        val noise = drift(held, resting)
        status("hold movement=$movement noise=$noise")
        check(movement > 96 * density && noise <= tolerance)
        scenario.onActivity { check(reading == listOf(true)) }

        val stages = listOf("合成丙", "合成丁", "合成戊", "合成己", "合成庚", "合成辛")
        for ((index, label) in stages.withIndex()) {
            val line = update(label, "持续段落 $index").row
            val offset = drift(resting, line)
            status("chunk index=$index drift=$offset")
            check(offset <= tolerance) { "增量 $index 后阅读位置跳动 $offset px" }
        }
        val saved = update("合成壬", null).row
        val stored = drift(resting, saved)
        status("stored drift=$stored")
        check(stored <= tolerance)
        tap(latest)
        await("持续段落 5")
        await("引用回答", action = true)
        val last = sample(scenario, "合成壬", target = "引用回答").row
        check(find(latest, false) == null)
        scenario.onActivity { check(!unexpected && reading == listOf(true, false)) }
        status("returned ink=" + last.ink)
    }

    @Test fun streamKeepsReadingLineAndReturnsToLatest() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("douyaChatFollow") == "yes")
        check(benchmarkDevice(args.getString("douyaFixture"), context.packageName,
            context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0,
            Build.TYPE, Build.HARDWARE, Build.SUPPORTED_ABIS.firstOrNull()))
        awaitIdleWorkbench()
        val intent = Intent(context, ComponentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ActivityScenario.launch<ComponentActivity>(intent).use { scenario ->
            scenario.onActivity(::mount)
            measure(scenario)
        }
        requireIdle()
        status("verified chunks=6")
    }
}
