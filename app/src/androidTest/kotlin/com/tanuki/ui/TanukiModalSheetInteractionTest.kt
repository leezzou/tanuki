package com.tanuki.ui

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.KeyEvent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import com.tanuki.runtime.FileTransferProgress
import com.tanuki.runtime.Snapshot
import com.tanuki.runtime.OperationTiming
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.ui.design.TanukiDesignTheme
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 真实挂载 Material 窗口并注入系统触摸；只用合成内容，不启动 MainActivity/DSH。 */
@OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
@RunWith(AndroidJUnit4::class)
class TanukiModalSheetInteractionTest {
    // 测试组合固定正常时长，避免设备的动画设置把“退出中触摸”退化为瞬切。
    @get:Rule val compose = createComposeRule(effectContext = object : MotionDurationScale {
        override val scaleFactor: Float = 1f
    })

    private class Fixture {
        var mountedHost by mutableStateOf(true)
        var value by mutableStateOf<String?>("第一份内容")
        val mounted = AtomicInteger()
        val backgroundClicks = AtomicInteger()
        val keyClicks = AtomicInteger()
        val actions = AtomicInteger()
        val focused = AtomicBoolean()
        val focus = AtomicReference<() -> Unit>()
        val dispatch = AtomicReference<(Int) -> Unit>()
        val action = AtomicReference<() -> Unit>()
        val requester = FocusRequester()
        val handle = AtomicReference(Offset.Zero)
        val background = AtomicReference(Offset.Zero)
    }

    private fun mount(): Fixture {
        check(InstrumentationRegistry.getInstrumentation().targetContext.packageName.endsWith(".workspacecheck"))
        val fixture = Fixture()
        compose.mainClock.autoAdvance = false
        compose.setContent {
            TanukiDesignTheme(reducedMotion = false) {
                val handleHalfHeight = with(LocalDensity.current) { 24.dp.toPx() }
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                    TextButton(
                        onClick = { fixture.backgroundClicks.incrementAndGet() },
                        modifier = Modifier.padding(top = 64.dp).onGloballyPositioned {
                            fixture.background.set(it.positionOnScreen() + Offset(it.size.width / 2f, it.size.height / 2f))
                        },
                    ) { Text("下层操作") }
                    if (fixture.mountedHost) TanukiModalSheet(fixture.value, onDismissRequest = { fixture.value = null }) { shown, canAct ->
                        val window = LocalView.current.rootView
                        val mode = LocalInputModeManager.current
                        val action: () -> Unit = { if (canAct()) fixture.actions.incrementAndGet() }
                        SideEffect {
                            fixture.action.set(action)
                            fixture.focus.set {
                                mode.requestInputMode(InputMode.Keyboard)
                                fixture.requester.requestFocus()
                            }
                            // 只向这个合成弹窗派发按键，不给后台或系统窗口发输入。
                            fixture.dispatch.set { key ->
                                window.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key))
                                window.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
                            }
                        }
                        DisposableEffect(Unit) {
                            fixture.mounted.incrementAndGet()
                            onDispose { fixture.mounted.decrementAndGet() }
                        }
                        Box(Modifier.fillMaxWidth().height(240.dp).onGloballyPositioned {
                            // 默认系统拖拽柄占 48dp；内容顶边上方 24dp 即柄的实际触摸中心。
                            fixture.handle.set(it.positionOnScreen() + Offset(it.size.width / 2f, -handleHalfHeight))
                        }) {
                            TextButton(
                                onClick = { fixture.keyClicks.incrementAndGet(); action() },
                                modifier = Modifier.focusRequester(fixture.requester)
                                    .onFocusChanged { fixture.focused.set(it.isFocused) },
                            ) { Text(shown) }
                        }
                    }
                }
            }
        }
        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()
        compose.onNodeWithText("第一份内容").assertIsDisplayed()
        assertEquals(1, fixture.mounted.get())
        return fixture
    }

    private fun beginClose(fixture: Fixture) {
        compose.runOnIdle { fixture.value = null }
        // 第一帧应用业务关闭，第二帧启动系统 hide；之后按住柄必须不能取消退出。
        repeat(2) { compose.mainClock.advanceTimeByFrame() }
        compose.waitForIdle()
        assertEquals("必须在内容仍实际挂载时触摸，而不是等动画结束", 1, fixture.mounted.get())
    }

    private fun touch(action: Int, point: Offset, downTime: Long): Boolean {
        val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, point.x, point.y, 0)
        event.source = InputDevice.SOURCE_TOUCHSCREEN
        return try {
            InstrumentationRegistry.getInstrumentation().uiAutomation.injectInputEvent(event, true)
        } finally {
            event.recycle()
        }
    }

    private fun assertBackgroundCanReceiveRealTouch(fixture: Fixture) {
        val point = fixture.background.get()
        val time = SystemClock.uptimeMillis()
        assertTrue(touch(MotionEvent.ACTION_DOWN, point, time))
        assertTrue(touch(MotionEvent.ACTION_UP, point, time))
        compose.waitForIdle()
        assertEquals("退出后的窗口不能继续拦截下层页面", 1, fixture.backgroundClicks.get())
    }

    @Test fun focusedActionStopsAtCloseEvenBeforeTheSheetLeavesTheWindow() {
        val fixture = mount()
        compose.runOnIdle { fixture.focus.get().invoke() }
        compose.waitForIdle()
        assertTrue("先验证按钮确实持有键盘焦点", fixture.focused.get())
        compose.runOnIdle { fixture.dispatch.get().invoke(KeyEvent.KEYCODE_ENTER) }
        assertEquals(1, fixture.keyClicks.get())
        assertEquals(1, fixture.actions.get())
        val previous = fixture.action.get()
        beginClose(fixture)
        compose.runOnIdle {
            for (key in listOf(KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_DPAD_CENTER)) {
                fixture.dispatch.get().invoke(key)
            }
            previous()
        }
        assertTrue("退出快照不再持有按钮焦点", !fixture.focused.get())
        assertEquals("按键不得重新进入按钮", 1, fixture.keyClicks.get())
        assertEquals("旧回调也不能发出业务操作", 1, fixture.actions.get())
        compose.runOnIdle { fixture.value = "第一份内容" }
        compose.mainClock.advanceTimeBy(2_000)
        compose.runOnIdle { previous(); fixture.action.get().invoke() }
        assertEquals("相同内容重开后只有新回调有效", 2, fixture.actions.get())
        beginClose(fixture)
        compose.mainClock.advanceTimeBy(2_000)
        assertBackgroundCanReceiveRealTouch(fixture)
    }

    @Test fun removedHostCannotReactivateCapturedActions() {
        val fixture = mount()
        val first = fixture.action.get()
        compose.runOnIdle { fixture.mountedHost = false }
        compose.mainClock.advanceTimeBy(1_000)
        compose.runOnIdle {
            assertEquals(0, fixture.mounted.get())
            first()
            fixture.mountedHost = true
        }
        compose.mainClock.advanceTimeBy(2_000)
        compose.runOnIdle {
            first()
            assertEquals(0, fixture.actions.get())
            fixture.action.get().invoke()
            assertEquals(1, fixture.actions.get())
        }
    }

    @Test fun heldFileCancelNeverExpandsToAnotherTransfer() {
        val a = FileTransferProgress(1, "A", 2, 10, OperationTiming(1))
        val b = a.copy(id = 2, label = "B")
        val transfers = MutableStateFlow(listOf(a))
        val cancelled = mutableListOf<Long>()
        compose.setContent {
            TanukiDesignTheme(reducedMotion = true) {
                FileTransferOverlay(transfers, 0.dp, { cancelled.add(it) })
            }
        }
        fun pressDuring(next: List<FileTransferProgress>) {
            compose.runOnIdle { transfers.value = listOf(a) }
            compose.onNodeWithContentDescription("取消文件传输").performTouchInput { down(center) }
            compose.runOnIdle { transfers.value = next }
            compose.waitForIdle()
            val label = if (next.size == 1) "取消文件传输" else "取消全部文件传输"
            compose.onNodeWithContentDescription(label).performTouchInput { up() }
            compose.waitForIdle()
        }
        pressDuring(listOf(b))
        pressDuring(listOf(a, b))
        assertTrue(cancelled.isEmpty())
        pressDuring(listOf(a.copy(received = 3)))
        assertEquals(listOf(1L), cancelled)
    }

    @Test fun heldOperationCancelIsBoundToTheDisplayedBatch() {
        val transfers = MutableStateFlow(emptyList<FileTransferProgress>())
        val state = mutableStateOf(Snapshot(operation = "initialize", stage = "下载组件", operationBatch = 11))
        val cancelled = mutableListOf<Long>()
        compose.setContent {
            TanukiDesignTheme(reducedMotion = true) {
                val snapshot = state.value
                OperationProgressEntry(snapshot, transfers, onCancel = { cancelled.add(snapshot.operationBatch) })
            }
        }
        compose.onNodeWithContentDescription("操作进度").performClick()
        fun hold(next: Snapshot) {
            compose.onNodeWithText("取消当前操作").performTouchInput { down(center) }
            compose.runOnIdle { state.value = next }
            compose.waitForIdle()
            compose.onNodeWithText("取消当前操作").performTouchInput { up() }
            compose.waitForIdle()
        }
        hold(state.value.copy(operationBatch = 12))
        assertTrue(cancelled.isEmpty())
        hold(state.value.copy(bytes = 8))
        assertEquals(listOf(12L), cancelled)
    }

    @Test fun fileProgressCompletesThroughTheRealFileOverlayAndUnmountsOnlyAfterExit() {
        check(InstrumentationRegistry.getInstrumentation().targetContext.packageName.endsWith(".workspacecheck"))
        val transfers = MutableStateFlow(emptyList<FileTransferProgress>())
        val state = mutableStateOf(Snapshot(operation = "init", stage = "下载组件"))
        val actions = AtomicInteger()
        compose.mainClock.autoAdvance = false
        compose.setContent {
            TanukiDesignTheme(reducedMotion = false) {
                val snapshot = state.value
                val entry = FileOperationOverlay(snapshot) { modifier ->
                    OperationProgressEntry(snapshot, transfers, onCancel = { actions.incrementAndGet() }, modifier = modifier)
                }
                CompositionLocalProvider(LocalFileOperationOverlay provides entry) {
                    FileTransferOverlay(transfers, 0.dp, { actions.incrementAndGet() })
                }
            }
        }
        fun windows() = compose.onAllNodes(isRoot(), useUnmergedTree = true).fetchSemanticsNodes().size
        compose.mainClock.advanceTimeByFrame()
        val base = windows()
        // 新窗口的首次布局由系统调度。不要在锚点就绪前一次推进完入场动画。
        compose.mainClock.autoAdvance = true
        compose.onNodeWithContentDescription("操作进度").performClick()
        compose.waitForIdle()
        compose.onNodeWithContentDescription("关闭进度详情").assertIsDisplayed()
        val opened = windows()
        assertTrue("必须先打开实际 Material 窗口", opened > base)
        // 只冻结待验证的退出阶段，分别观察开始离场和动画结束。
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { state.value = Snapshot() }
        repeat(2) { compose.mainClock.advanceTimeByFrame() }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("操作进度").assertDoesNotExist()
        assertEquals("业务完成时保留离场窗口", opened, windows())
        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()
        assertEquals("正常离场后必须释放窗口", base, windows())
        assertEquals(0, actions.get())
    }

    @Test fun touchingSystemHandleDuringCloseDisposesWindowAndRestoresBackgroundInput() {
        val fixture = mount()
        beginClose(fixture)
        val point = fixture.handle.get()
        val downTime = SystemClock.uptimeMillis()
        assertTrue(touch(MotionEvent.ACTION_DOWN, point, downTime))
        try {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            assertEquals("拖拽柄不能取消正在正常进行的 hide", 1, fixture.mounted.get())
            compose.mainClock.advanceTimeBy(2_000)
            compose.waitForIdle()
            assertEquals("按住系统拖拽柄时，旧内容和窗口也必须完成卸载", 0, fixture.mounted.get())
        } finally {
            // 原窗口此时应已消失，系统可能已取消该触摸序列，不要求 UP 仍被接收。
            touch(MotionEvent.ACTION_UP, point, downTime)
        }
        assertBackgroundCanReceiveRealTouch(fixture)
    }

    @Test fun rapidReopenSurvivesOldExitCleanupAndCanCloseAgain() {
        val fixture = mount()
        beginClose(fixture)
        compose.runOnIdle { fixture.value = "重新打开的内容" }
        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()
        compose.onNodeWithText("重新打开的内容").assertIsDisplayed()
        assertEquals("旧 hide 的 finally 不能卸载重开的内容", 1, fixture.mounted.get())
        beginClose(fixture)
        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()
        assertEquals(0, fixture.mounted.get())
        assertBackgroundCanReceiveRealTouch(fixture)
    }
}
