package com.tanuki

import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import android.view.ContextThemeWrapper
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.webkit.WebView
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import kotlinx.coroutines.flow.MutableStateFlow
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.tanuki.runtime.*
import com.tanuki.storage.WorkspaceStorageState
import com.tanuki.ui.GlassNavigationBar
import com.tanuki.ui.FileTransferOverlay
import com.tanuki.ui.BrowserControlButton
import com.tanuki.ui.BrowserControlUiState
import com.tanuki.ui.TanukiGlyph
import com.tanuki.ui.TanukiIcon
import com.tanuki.ui.TanukiTheme
import com.tanuki.ui.TanukiUi
import com.tanuki.ui.TanukiUiCallbacks
import com.tanuki.ui.TanukiUiModel
import com.tanuki.update.Release
import com.tanuki.web.DshWebView
import com.tanuki.web.WebViewSupport
import com.tanuki.web.WebViewSupportState
import org.json.JSONObject
import org.json.JSONTokener
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Fixture-only: inventory/model/callbacks. Actual: MainActivity DshWebView, inline HTML, fullscreen, screenshots, Theme.Tanuki. */
class SetupPresentationTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private fun requireIsolation() = check(context.packageName.endsWith(".workspacecheck")) {
        "Use scripts/workspace-verification.init.gradle for UI test isolation"
    }
    private fun launch() = requireIsolation().let {
        instrumentation.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
    }
    private fun browserOf(activity: MainActivity): DshWebView =
        MainActivity::class.java.getDeclaredField("browser").apply { isAccessible = true }.get(activity) as DshWebView
    private fun cancelSourceTests() {
        runCatching { (context.applicationContext as TanukiApp).runtime.components.sourceTests.values.forEach { it.cancel() } }
    }
    private fun cleanup(activity: MainActivity) {
        cancelSourceTests(); runCatching { instrumentation.runOnMainSync { activity.finish() } }; SystemClock.sleep(200)
    }

    private fun nodes(): List<AccessibilityNodeInfo> {
        val root = instrumentation.uiAutomation.rootInActiveWindow ?: return emptyList()
        if (root.packageName?.toString() != context.packageName) return emptyList()
        val all = ArrayList<AccessibilityNodeInfo>(); val pending = ArrayDeque<AccessibilityNodeInfo>(); pending.add(root)
        while (pending.isNotEmpty() && all.size < 1000) {
            val node = pending.removeFirst()
            if (!node.refresh()) continue
            all.add(node)
            for (i in 0 until node.childCount) node.getChild(i)?.let(pending::addLast)
        }
        return all
    }
    private fun matches(node: AccessibilityNodeInfo, text: String) =
        node.text?.toString() == text || node.contentDescription?.toString() == text
    private fun find(text: String): AccessibilityNodeInfo {
        var revealRequested = false
        var backwards = false
        repeat(50) {
            val current = nodes()
            current.firstOrNull { matches(it, text) && it.isVisibleToUser }?.let { return it }
            if (!revealRequested && current.firstOrNull { matches(it, text) }
                    ?.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.id) == true) {
                revealRequested = true
                SystemClock.sleep(150)
                return@repeat
            }
            // 离屏节点可能不在当前无障碍树中；到达边界后反向查找，不一直向下滚。
            val action = if (backwards) AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD else AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            val scrollable = current.firstOrNull { it.isScrollable && it.actionList.any { a -> a.id == action } }
            if (scrollable?.performAction(action) != true) backwards = !backwards
            SystemClock.sleep(150)
        }
        screenshot("setup-visible-control-failure.png").recycle()
        throw AssertionError("Visible control not found: $text")
    }
    private fun click(text: String) {
        find(text)
        repeat(8) {
            instrumentation.waitForIdleSync()
            for (candidate in nodes().filter { matches(it, text) && it.isVisibleToUser }.asReversed()) {
                var node: AccessibilityNodeInfo? = candidate
                while (node != null && !node.isClickable) node = node.parent
                if (node?.isEnabled == true && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    SystemClock.sleep(200)
                    return
                }
            }
            SystemClock.sleep(120)
        }
        screenshot("setup-control-failure.png").recycle()
        File(context.cacheDir,"setup-control-failure-tree.txt").writeText(nodes().joinToString("\n") {
            val bounds=Rect().also(it::getBoundsInScreen)
            "${it.text} ${it.contentDescription} clickable=${it.isClickable} enabled=${it.isEnabled} visible=${it.isVisibleToUser} bounds=$bounds"
        })
        error("Control did not accept click: $text")
    }
    private fun tap(text: String) = click(text)

    private fun screenshot(name: String): Bitmap {
        val image = instrumentation.uiAutomation.takeScreenshot() ?: error("screenshot unavailable")
        File(context.cacheDir, name).outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        return image
    }
    private fun differ(a: Bitmap, b: Bitmap): Boolean {
        if (a.width != b.width || a.height != b.height) return true
        var changed = 0
        for (x in 0 until a.width step 40) for (y in 0 until a.height step 40) if (a.getPixel(x, y) != b.getPixel(x, y)) changed++
        return changed > 10
    }
    private fun hasMultipleColors(image: Bitmap, bounds: Rect): Boolean {
        val left = bounds.left.coerceIn(0, image.width - 1); val top = bounds.top.coerceIn(0, image.height - 1)
        val right = bounds.right.coerceIn(left + 1, image.width); val bottom = bounds.bottom.coerceIn(top + 1, image.height)
        val colors = HashSet<Int>()
        for (x in 0..20) for (y in 0..20) colors += image.getPixel(left + (right - left - 1) * x / 20, top + (bottom - top - 1) * y / 20)
        return colors.size > 1
    }
    private fun boundsOf(view: View): Rect {
        val location = IntArray(2); view.getLocationOnScreen(location)
        return Rect(location[0], location[1], location[0] + view.width, location[1] + view.height)
    }
    private fun isNight(config: Configuration) =
        (config.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private fun mount(activity: MainActivity, state: MutableState<TanukiUiModel>, rec: Recorder,
                      browser: WebView, night: Boolean, fontScale: Float,
                      filesPage: @Composable (Modifier, Dp) -> Unit = { modifier, bottomInset ->
                           Box(modifier) { FileTransferOverlay(state.value.transfers, bottomInset, { rec.cancelledTransfers += it }) }
                       }) {
        val config = Configuration(activity.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                (if (night) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO)
        }
        val density = activity.resources.displayMetrics.density
        instrumentation.runOnMainSync {
            (browser.parent as? ViewGroup)?.removeView(browser)
            activity.setContent {
                CompositionLocalProvider(LocalConfiguration provides config, LocalDensity provides Density(density, fontScale)) {
                    TanukiTheme { Surface(Modifier.fillMaxSize()) {
                        val cb = remember { callbacks(state, rec, activity) }
                        TanukiUi(state.value, cb, browser, filesPage = filesPage)
                    } }
                }
            }
        }
        instrumentation.waitForIdleSync(); SystemClock.sleep(400)
    }

    private fun callbacks(state: MutableState<TanukiUiModel>, rec: Recorder, activity: MainActivity,
                          windowMode: com.tanuki.ui.DshWindowMode = com.tanuki.ui.DshWindowMode(activity.window)) = TanukiUiCallbacks(
        command = { rec.commands += it }, install = { rec.installs += it }, checkUpdates = {}, importFiles = {},
        cancelTransfer = { rec.cancelledTransfers += it },
        measureStorage = {}, toggleLegacy = {}, toggleBlob = {}, showNotices = {}, updateWebView = {},
        webViewSettings = {}, appSettings = {}, notifications = {}, connectDsh = {},
        selectSource = { component, id ->
            rec.sourceSelections += component to id
            if (component == RuntimeComponent.UBUNTU) state.value = state.value.copy(
                components = state.value.components.copy(ubuntuSource = id, ubuntuAutomatic = id == "auto"))
            if (component == RuntimeComponent.NODE) state.value = state.value.copy(
                components = state.value.components.copy(nodeSource = id, nodeAutomatic = id == "auto"))
        },
        selectVersion = { component, version ->
            rec.versionSelections += component to version
            if (component == RuntimeComponent.UBUNTU) state.value = state.value.copy(
                components = state.value.components.copy(selectedUbuntuVersion = version))
            if (component == RuntimeComponent.NODE) state.value = state.value.copy(
                components = state.value.components.copy(selectedNodeVersion = version))
        },
        setFullscreen = { full -> rec.fullscreen += full; windowMode.setFullscreen(full) }, testSources = {}, cancelSourceTests = {},
        refreshWorkspaceStorage = {}, saveWorkspaceCapacity = {},
        onboardingPrepare = { rec.commands += "INIT" },
        onboardingCancelPrepare = { rec.commands += "CANCEL" },
        onboardingContinue = {
            state.value = state.value.copy(onboarding = state.value.onboarding?.copy(
                step = com.tanuki.onboarding.OnboardingStep.ENVIRONMENT))
        },
        onboardingComplete = { rec.onboardingFinishes += it }
    )
    private fun model(snapshot: Snapshot = Snapshot(), support: WebViewSupport = supported()) = TanukiUiModel(
        snapshot = snapshot, support = support, versions = emptyList(), recentLogs = emptyList(), storageUsage = "fixture",
        deviceInfo = "fixture", backgroundResult = null, legacyShim = false, blobExport = false, versionName = "fixture",
        freeBytes = 0L, components = ComponentInventory(), ubuntuSources = UBUNTU_SOURCES, nodeSources = NODE_SOURCES,
        ubuntuSpeed = SourceSpeedSnapshot(measuredAtMillis = 1L), nodeSpeed = SourceSpeedSnapshot(measuredAtMillis = 1L),
        nodeRequirement = "", workspaceStorage = WorkspaceStorageState(), tools = RequiredToolsStatus())
    private fun supported() = WebViewSupport(WebViewSupportState.SUPPORTED, "test", "130.0.0.0", true, true)
    private fun runningSnapshot() = Snapshot(environment = EnvironmentState.READY, health = HealthState.HEALTHY,
        service = ServiceState.RUNNING, web = WebState.CONNECTED, webHealthy = true, update = UpdateState.CURRENT)

    private fun awaitProbe(browser: DshWebView) {
        val deadline = System.currentTimeMillis() + 15_000
        while (browser.support.value.state in setOf(WebViewSupportState.UNCHECKED, WebViewSupportState.CHECKING) &&
            System.currentTimeMillis() < deadline) SystemClock.sleep(50)
        val measured = browser.support.value
        assertNotEquals("capability probe did not finish", WebViewSupportState.UNCHECKED, measured.state)
        assertNotEquals("capability probe did not finish", WebViewSupportState.CHECKING, measured.state)
        assertNotEquals("capability probe failed", WebViewSupportState.FAILED, measured.state)
        assertNotNull(measured.subgrid); assertNotNull(measured.lightDark)
    }

    private fun eval(view: WebView, script: String): String? {
        val latch = CountDownLatch(1); var result: String? = null
        instrumentation.runOnMainSync { view.evaluateJavascript(script) { value -> result = value; latch.countDown() } }
        return if (latch.await(5, TimeUnit.SECONDS)) result else null
    }
    private fun evalBoolean(view: WebView, expression: String): Boolean? = eval(view, expression)?.toBooleanStrictOrNull()
    private fun evalString(view: WebView, expression: String): String? =
        runCatching { JSONTokener(eval(view, expression) ?: return null).nextValue() as? String }.getOrNull()
    private fun evalObject(view: WebView, expression: String): JSONObject? {
        val raw = eval(view, "JSON.stringify($expression)") ?: return null
        val inner = runCatching { JSONTokener(raw).nextValue() as? String }.getOrNull() ?: return null
        return runCatching { JSONObject(inner) }.getOrNull()
    }

    private fun loadHtml(view: WebView, html: String, ready: String) {
        instrumentation.runOnMainSync { view.loadDataWithBaseURL(BASE_URL, html, "text/html", "UTF-8", null) }
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) { if (evalBoolean(view, ready) == true) return; SystemClock.sleep(100) }
        error("HTML did not load: $ready")
    }
    private data class Viewport(val w: Int, val h: Int, val marker: String, val timeOrigin: Double)
    private fun viewport(view: WebView): Viewport? {
        val obj = evalObject(view, "({w:document.documentElement.clientWidth,h:document.documentElement.clientHeight," +
            "marker:window.__setupMarker,timeOrigin:performance.timeOrigin})") ?: return null
        if (obj.optInt("w") <= 0 || obj.optInt("h") <= 0 || obj.optString("marker").isBlank()) return null
        return Viewport(obj.getInt("w"), obj.getInt("h"), obj.getString("marker"), obj.getDouble("timeOrigin"))
    }
    private fun awaitViewport(view: WebView, until: (Viewport) -> Boolean = { true }): Viewport {
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) { viewport(view)?.let { if (until(it)) return it }; SystemClock.sleep(100) }
        error("WebView viewport condition not met")
    }
    private fun attachedWebView(activity: MainActivity, expected: WebView): WebView? {
        fun walk(view: View): WebView? {
            if (view is WebView && view === expected) return view
            if (view is ViewGroup) for (i in 0 until view.childCount) walk(view.getChildAt(i))?.let { return it }
            return null
        }
        return walk(activity.window.decorView)
    }
    private fun awaitAttached(activity: MainActivity, web: WebView) {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) { if (attachedWebView(activity, web) === web) return; SystemClock.sleep(100) }
        error("actual WebView was not attached")
    }
    private fun createThemedWebView(dark: Boolean): WebView {
        lateinit var view: WebView
        instrumentation.runOnMainSync {
            val config = Configuration(context.resources.configuration).apply {
                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                    (if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO)
            }
            val wrapper = ContextThemeWrapper(context.createConfigurationContext(config), R.style.Theme_Tanuki)
            view = WebView(wrapper).apply {
                settings.javaScriptEnabled = true
                if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING))
                    WebSettingsCompat.setAlgorithmicDarkeningAllowed(settings, false)
                measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY))
                layout(0, 0, 1080, 1920)
            }
        }
        return view
    }

    private class GlassFixture(backdrop: Boolean = true, rtl: Boolean = false, fontScale: Float = 1f) {
        val labels = listOf("工作台", "DSH", "文件", "浏览器")
        val selected = mutableStateOf(0)
        val selections = ArrayList<Int>()
        val useBackdrop = mutableStateOf(backdrop)
        val rtl = mutableStateOf(rtl)
        val fontScale = mutableStateOf(fontScale)
        val narrow = mutableStateOf(false)
        val radius = mutableStateOf(16.dp)
        val centerAction = mutableStateOf(false)
        val aiControlled = mutableStateOf(false)
        val controlClicks = java.util.concurrent.atomic.AtomicInteger()
        val bounds = java.util.concurrent.atomic.AtomicReference<Rect>()
    }

    private fun mountGlassNavigation(activity: MainActivity, fixture: GlassFixture) {
        val glyphs = listOf(TanukiGlyph.Home, TanukiGlyph.Terminal, TanukiGlyph.Folder, TanukiGlyph.Browser)
        instrumentation.runOnMainSync {
            activity.setContent {
                CompositionLocalProvider(
                    LocalDensity provides Density(activity.resources.displayMetrics.density, fixture.fontScale.value),
                    LocalLayoutDirection provides if (fixture.rtl.value) LayoutDirection.Rtl else LayoutDirection.Ltr,
                ) {
                    TanukiTheme {
                        val backdrop = rememberLayerBackdrop()
                        Box(Modifier.fillMaxSize()) {
                            // 只录制合成原生条纹，不挂载或捕获任何 WebView；模糊半径由导航层控制。
                            Canvas(Modifier.fillMaxSize().then(
                                if (fixture.useBackdrop.value) Modifier.layerBackdrop(backdrop) else Modifier,
                            )) {
                                val stripe = 6.dp.toPx()
                                for (index in 0..(size.width / stripe).toInt()) {
                                    drawRect(if (index % 2 == 0) Color.Black else Color.White,
                                        Offset(index * stripe, 0f), Size(stripe, size.height))
                                }
                            }
                            GlassNavigationBar(
                                selectedIndex = fixture.selected.value,
                                labels = fixture.labels,
                                onSelect = { fixture.selections += it; fixture.selected.value = it },
                                backdrop = if (fixture.useBackdrop.value) backdrop else null,
                                modifier = Modifier.align(Alignment.BottomCenter)
                                    .widthIn(max = if (fixture.narrow.value) 320.dp else androidx.compose.ui.unit.Dp.Infinity)
                                    .navigationBarsPadding().padding(16.dp)
                                    .onGloballyPositioned { coordinates ->
                                        val r = coordinates.boundsInWindow()
                                        val origin = IntArray(2).also(activity.window.decorView::getLocationOnScreen)
                                        fixture.bounds.set(Rect(r.left.toInt() + origin[0], r.top.toInt() + origin[1],
                                            r.right.toInt() + origin[0], r.bottom.toInt() + origin[1]))
                                    },
                                blurRadius = fixture.radius.value,
                                centerAction = if (fixture.centerAction.value) ({
                                    BrowserControlButton(BrowserControlUiState(fixture.aiControlled.value, true,
                                        if (fixture.aiControlled.value) "AI控制" else "人工控制"), onToggle = {
                                        fixture.controlClicks.incrementAndGet(); fixture.aiControlled.value = !fixture.aiControlled.value
                                    })
                                }) else null,
                            ) { index, tint -> TanukiIcon(glyphs[index], tint = tint) }
                        }
                    }
                }
            }
        }
        fixture.labels.forEach { find(it) }
        instrumentation.waitForIdleSync(); SystemClock.sleep(700)
    }

    private fun glassTab(label: String): AccessibilityNodeInfo {
        find(label)
        // 页面标题可能与页签同名；逐个检查候选，不能误把非交互标题当作导航。
        for (candidate in nodes().filter { matches(it, label) && it.isVisibleToUser }.asReversed()) {
            var node: AccessibilityNodeInfo? = candidate
            // 已选 Tab 不暴露点击动作；父节点也须刷新，避免读取缓存中的旧选择。
            while (node != null && node.refresh()) {
                if (node.isClickable || node.isSelected) return node
                node = node.parent
            }
        }
        error("Tab has no selectable ancestor: $label")
    }
    private fun glassTabBounds(label: String) = Rect().also(glassTab(label)::getBoundsInScreen)
    private fun assertGlassSelection(fixture: GlassFixture, selected: Int, calls: List<Int>) {
        var actual: Pair<Int, List<Int>>? = null
        // 回调在主线程写入；在同一线程复制后再断言，避免读取可变列表时发生竞争。
        instrumentation.runOnMainSync { actual = fixture.selected.value to fixture.selections.toList() }
        assertEquals("Selected index and exact callback history", selected to calls, actual)
        fixture.labels.forEachIndexed { index, label ->
            assertEquals("Accessibility selection must follow committed state: $label", selected == index, glassTab(label).isSelected)
        }
    }
    private fun assertGlassLabelsVisible(fixture: GlassFixture) {
        val bar = requireNotNull(fixture.bounds.get())
        // 无障碍使用屏幕坐标，不能拿减去系统栏后的应用 DisplayMetrics 高度作为屏幕下界。
        val windowBounds = Rect().also(requireNotNull(instrumentation.uiAutomation.rootInActiveWindow)::getBoundsInScreen)
        fixture.labels.forEach { label ->
            val node = find(label)
            val r = Rect().also(node::getBoundsInScreen)
            assertTrue("Large label stays inside the visible bar: $label $r in $bar / $windowBounds", node.isVisibleToUser &&
                r.width() > 0 && r.height() > 0 && bar.contains(r) && windowBounds.contains(r))
        }
    }

    private inner class GlassTouch(private var x: Float, private val y: Float) : java.io.Closeable {
        private val downTime = SystemClock.uptimeMillis()
        private var active = true
        init { inject(MotionEvent.ACTION_DOWN) }
        private fun inject(action: Int) {
            val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0).apply {
                source = InputDevice.SOURCE_TOUCHSCREEN
            }
            try { assertTrue("Touch injection failed: $action", instrumentation.uiAutomation.injectInputEvent(event, true)) }
            finally { event.recycle() }
        }
        fun moveTo(targetX: Float) {
            check(active)
            val from = x
            // 连续 MOVE 越过触摸阈值，不能以无障碍 ACTION_CLICK 冒充拖动。
            for (step in 1..8) {
                SystemClock.sleep(25)
                x = from + (targetX - from) * step / 8f
                inject(MotionEvent.ACTION_MOVE)
            }
            instrumentation.waitForIdleSync(); SystemClock.sleep(200)
        }
        fun finish(cancel: Boolean = false) {
            check(active)
            inject(if (cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP)
            active = false
            instrumentation.waitForIdleSync(); SystemClock.sleep(700)
        }
        override fun close() { if (active) finish(cancel = true) }
    }
    private fun glassEdge(fixture: GlassFixture, right: Boolean): Float {
        val bar = requireNotNull(fixture.bounds.get())
        val margin = 8 * context.resources.displayMetrics.density
        val x = if (right) (bar.right + margin).coerceAtMost(context.resources.displayMetrics.widthPixels - 1f)
            else (bar.left - margin).coerceAtLeast(1f)
        assertTrue("Edge probe must leave the bar but stay on screen", if (right) x > bar.right else x < bar.left)
        return x
    }
    private fun changedGlassPixels(before: Bitmap, after: Bitmap, bounds: Rect): Int {
        assertEquals(before.width, after.width); assertEquals(before.height, after.height)
        assertTrue("Pixel probe stays inside screenshot: $bounds", bounds.left >= 0 && bounds.top >= 0 &&
            bounds.right <= before.width && bounds.bottom <= before.height)
        var changed = 0
        for (y in bounds.top until bounds.bottom) for (x in bounds.left until bounds.right) {
            val a = before.getPixel(x, y); val b = after.getPixel(x, y)
            // 忽略极小的混色舍入差异，仍检测真实高光、胶囊移动和跨 Tab 的反馈污染。
            if (kotlin.math.abs(android.graphics.Color.red(a) - android.graphics.Color.red(b)) > 6 ||
                kotlin.math.abs(android.graphics.Color.green(a) - android.graphics.Color.green(b)) > 6 ||
                kotlin.math.abs(android.graphics.Color.blue(a) - android.graphics.Color.blue(b)) > 6) changed++
        }
        return changed
    }

    private fun GlassTouch.holdOverCenter(control: Rect, side: String, targetX: Float, name: String) {
        val tab = glassTabBounds(side)
        moveTo(tab.exactCenterX()); SystemClock.sleep(500)
        val before = screenshot("$name-side.png")
        var held: Bitmap? = null
        try {
            moveTo(targetX); SystemClock.sleep(700)
            held = screenshot("$name-held.png")
            // 保持同一按压状态对照中央像素：不能只验证松手回调而漏掉提前吸附。
            val center = Rect(control.left, tab.top, control.right, tab.bottom)
            val changed = changedGlassPixels(before, held, center)
            assertTrue("Held lens must enter the center before release: changed=$changed",
                changed > center.width() * center.height() / 20)
        } finally { before.recycle(); held?.recycle() }
    }

    @Test(timeout = 120_000) fun browserControlWithoutGlassRejectsDragButAcceptsClick() {
        val activity = launch(); cancelSourceTests()
        val clicks = java.util.concurrent.atomic.AtomicInteger()
        try {
            instrumentation.runOnMainSync { activity.setContent {
                TanukiTheme { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    BrowserControlButton(BrowserControlUiState(enabled = true), onToggle = { clicks.incrementAndGet() })
                } }
            } }
            val bounds = Rect().also(find("浏览器控制")::getBoundsInScreen)
            GlassTouch(bounds.exactCenterX(), bounds.exactCenterY()).use {
                it.moveTo(bounds.exactCenterX() + bounds.width() * .35f); it.finish()
            }
            assertEquals("Dragging inside the button must not toggle control without a glass parent", 0, clicks.get())
            GlassTouch(bounds.exactCenterX(), bounds.exactCenterY()).use { it.finish() }
            assertEquals(1, clicks.get())
        } finally { cleanup(activity) }
    }

    @Test(timeout = 120_000) fun glassCenterOnlyClicksAndDragsSnapPastTheAction() {
        val activity = launch(); cancelSourceTests()
        val fixture = GlassFixture().apply { centerAction.value = true }
        var reference: Bitmap? = null; var settled: Bitmap? = null
        try {
            mountGlassNavigation(activity, fixture)
            val control = Rect().also(find("浏览器控制")::getBoundsInScreen)
            GlassTouch(control.exactCenterX(), control.exactCenterY()).use { it.finish() }
            assertEquals(1, fixture.controlClicks.get()); assertGlassSelection(fixture, 0, emptyList())
            GlassTouch(control.exactCenterX(), control.exactCenterY()).use { it.finish(cancel = true) }
            assertEquals(1, fixture.controlClicks.get()); assertGlassSelection(fixture, 0, emptyList())
            instrumentation.runOnMainSync { fixture.selected.value = 1 }; SystemClock.sleep(700)
            reference = screenshot("glass-center-left-reference.png")
            instrumentation.runOnMainSync { fixture.selected.value = 0 }; SystemClock.sleep(700)
            GlassTouch(control.exactCenterX(), control.exactCenterY()).use { it.moveTo(glassTabBounds("浏览器").exactCenterX()); it.finish() }
            assertEquals(1, fixture.controlClicks.get()); assertGlassSelection(fixture, 0, emptyList())
            GlassTouch(glassTabBounds("工作台").exactCenterX(), control.exactCenterY()).use {
                it.holdOverCenter(control, "DSH", control.exactCenterX() - control.width() / 4f, "glass-release-left")
                assertGlassSelection(fixture, 0, emptyList()); assertEquals(1, fixture.controlClicks.get())
                it.finish()
            }
            assertGlassSelection(fixture, 1, listOf(1))
            settled = screenshot("glass-center-left-snapped.png")
            val bar = requireNotNull(fixture.bounds.get())
            assertTrue("Lens must settle on DSH, not the center action", changedGlassPixels(reference!!, settled!!, bar) < bar.width() * bar.height() / 20)
            GlassTouch(glassTabBounds("浏览器").exactCenterX(), control.exactCenterY()).use {
                it.holdOverCenter(control, "文件", control.exactCenterX() + control.width() / 4f, "glass-release-right")
                assertGlassSelection(fixture, 1, listOf(1)); assertEquals(1, fixture.controlClicks.get())
                it.finish()
            }
            assertGlassSelection(fixture, 2, listOf(1, 2)); assertEquals(1, fixture.controlClicks.get())
            GlassTouch(glassTabBounds("文件").exactCenterX(), control.exactCenterY()).use {
                it.moveTo(control.exactCenterX() - control.width() / 4f); it.finish(cancel = true)
            }
            assertGlassSelection(fixture, 2, listOf(1, 2)); assertEquals(1, fixture.controlClicks.get())
        } finally { reference?.recycle(); settled?.recycle(); cleanup(activity) }
    }

    @Test(timeout = 120_000) fun glassCenterSkipsRtlGapAtLargeFontsAndCancelsVerticalPress() {
        val activity = launch(); cancelSourceTests()
        val fixture = GlassFixture(backdrop = false, rtl = true, fontScale = 2f).apply {
            centerAction.value = true; narrow.value = true
        }
        try {
            mountGlassNavigation(activity, fixture); assertGlassLabelsVisible(fixture)
            val control = Rect().also(find("浏览器控制")::getBoundsInScreen)
            assertTrue(control.width() >= (48 * context.resources.displayMetrics.density).toInt())
            assertFalse(find("浏览器控制").isSelected)
            val down = SystemClock.uptimeMillis()
            for ((action, dy) in listOf(MotionEvent.ACTION_DOWN to 0f, MotionEvent.ACTION_MOVE to control.height() * .35f, MotionEvent.ACTION_UP to control.height() * .35f)) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, control.exactCenterX(), control.exactCenterY() + dy, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                try { instrumentation.sendPointerSync(event) } finally { event.recycle() }
                SystemClock.sleep(100)
            }
            assertEquals(0, fixture.controlClicks.get()); assertGlassSelection(fixture, 0, emptyList())
            GlassTouch(glassTabBounds("工作台").exactCenterX(), control.exactCenterY()).use {
                it.holdOverCenter(control, "文件", control.exactCenterX() - control.width() / 4f, "glass-release-rtl-left")
                assertGlassSelection(fixture, 0, emptyList()); assertEquals(0, fixture.controlClicks.get())
                it.finish()
            }
            assertGlassSelection(fixture, 2, listOf(2))
            GlassTouch(glassTabBounds("浏览器").exactCenterX(), control.exactCenterY()).use {
                it.holdOverCenter(control, "DSH", control.exactCenterX() + control.width() / 4f, "glass-release-rtl-right")
                assertGlassSelection(fixture, 2, listOf(2)); assertEquals(0, fixture.controlClicks.get())
                it.finish()
            }
            assertGlassSelection(fixture, 1, listOf(2, 1)); assertEquals(0, fixture.controlClicks.get())
            screenshot("glass-center-rtl-font200.png")
            repeat(6) {
                if (!find("浏览器控制").isFocused) { instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_TAB); SystemClock.sleep(100) }
            }
            assertTrue(find("浏览器控制").isFocused)
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_ENTER); SystemClock.sleep(200)
            assertEquals(1, fixture.controlClicks.get())
            assertTrue(find("浏览器控制").performAction(AccessibilityNodeInfo.ACTION_CLICK)); SystemClock.sleep(200)
            assertEquals(2, fixture.controlClicks.get()); assertGlassSelection(fixture, 1, listOf(2, 1))
        } finally { cleanup(activity) }
    }

    @Test(timeout = 120_000) fun glassNavigationBlursPixelsAndKeepsTabsClickable() {
        org.junit.Assume.assumeTrue("Native lens and blur require API 33+", android.os.Build.VERSION.SDK_INT >= 33)
        val activity = launch(); cancelSourceTests()
        val fixture = GlassFixture().apply { radius.value = 0.dp }
        var sharp: Bitmap? = null; var blurred: Bitmap? = null
        try {
            mountGlassNavigation(activity, fixture)
            sharp = screenshot("glass-source-sharp.png")
            instrumentation.runOnMainSync { fixture.radius.value = 18.dp }
            SystemClock.sleep(700)
            blurred = screenshot("glass-source-blurred.png")
            val bar = requireNotNull(fixture.bounds.get())
            // 在中间两个未选 Tab 的间隙取多行像素，避开文字、图标、胶囊与镜片边缘。
            val sample = Rect(bar.left + (bar.width() * 0.46f).toInt(), bar.top + (bar.height() * 0.30f).toInt(),
                bar.left + (bar.width() * 0.54f).toInt(), bar.top + (bar.height() * 0.52f).toInt())
            fun stripeEnergy(image: Bitmap, region: Rect): Double {
                assertTrue("Stripe sample stays inside screenshot: $region", region.width() > 1 && region.height() > 0 &&
                    region.left >= 0 && region.top >= 0 && region.right <= image.width && region.bottom <= image.height)
                var energy = 0L; var count = 0
                for (y in region.top until region.bottom) for (x in region.left until region.right - 1) {
                    energy += kotlin.math.abs(android.graphics.Color.red(image.getPixel(x + 1, y)) -
                        android.graphics.Color.red(image.getPixel(x, y)))
                    count++
                }
                return energy.toDouble() / count
            }
            val sharpEnergy = stripeEnergy(sharp!!, sample)
            val blurredEnergy = stripeEnergy(blurred!!, sample)
            assertTrue("Fixture must contain visible sharp stripes: $sharpEnergy", sharpEnergy > 3)
            assertTrue("Backdrop blur must reduce stripe edges: $sharpEnergy -> $blurredEnergy", blurredEnergy < sharpEnergy * 0.55)
            val sourceSample = Rect(sample).apply { offset(0, -(bar.height() + 16 * context.resources.displayMetrics.density).toInt()) }
            val sourceEnergy = stripeEnergy(sharp!!, sourceSample)
            assertTrue("Native source stripes must remain sharp", sourceEnergy > 3)
            assertEquals("Changing bar blur must not blur the source Canvas", sourceEnergy, stripeEnergy(blurred!!, sourceSample), 0.1)
            assertTrue("Navigation label must remain painted above the blur",
                hasMultipleColors(blurred!!, Rect().also(find("工作台")::getBoundsInScreen)))
            click("浏览器"); assertGlassSelection(fixture, 3, listOf(3))
            SystemClock.sleep(700)
            val beforePress = screenshot("glass-navigation-before-press.png")
            var pressed: Bitmap? = null
            val target = glassTabBounds("浏览器")
            try {
                GlassTouch(target.exactCenterX(), target.exactCenterY()).use {
                    SystemClock.sleep(350)
                    pressed = screenshot("glass-navigation-pressed.png")
                    val nearby = Rect(target).apply { inset(-(8 * context.resources.displayMetrics.density).toInt(),
                        -(8 * context.resources.displayMetrics.density).toInt()); intersect(bar) }
                    val localChanges = changedGlassPixels(beforePress, pressed!!, nearby)
                    val outsideChanges = changedGlassPixels(beforePress, pressed!!, bar) - localChanges
                    // 允许选中胶囊放大和高光，但反馈不能蔓延到其他 Tab 或提前提交选择。
                    assertTrue("Selected capsule must provide press feedback", localChanges > 0)
                    assertTrue("Press feedback must stay near the selected capsule: $outsideChanges pixels",
                        outsideChanges <= (bar.width() * bar.height() - nearby.width() * nearby.height()) / 200)
                    fixture.labels.dropLast(1).forEach { label ->
                        val other = glassTabBounds(label).apply { inset((8 * context.resources.displayMetrics.density).toInt(), 0) }
                        assertTrue("Press must not change another tab: $label",
                            changedGlassPixels(beforePress, pressed!!, other) <= other.width() * other.height() / 200)
                    }
                    assertGlassSelection(fixture, 3, listOf(3))
                }
                assertGlassSelection(fixture, 3, listOf(3))
            } finally { beforePress.recycle(); pressed?.recycle() }
            instrumentation.runOnMainSync { fixture.selected.value = 4 }
            SystemClock.sleep(700)
            assertGlassSelection(fixture, 4, listOf(3))
            screenshot("glass-navigation-no-selection.png").recycle()
            instrumentation.runOnMainSync { fixture.useBackdrop.value = false }
            click("文件"); assertGlassSelection(fixture, 2, listOf(3, 2))
            screenshot("glass-navigation-fallback.png").recycle()
            instrumentation.runOnMainSync { fixture.rtl.value = true; fixture.fontScale.value = 2f }
            SystemClock.sleep(700)
            assertGlassLabelsVisible(fixture)
            click("DSH"); assertGlassSelection(fixture, 1, listOf(3, 2, 1))
            screenshot("glass-navigation-rtl-font200.png").recycle()
        } finally { sharp?.recycle(); blurred?.recycle(); cleanup(activity) }
    }

    @Test(timeout = 120_000) fun glassNavigationDragPreviewsThenCommitsOnceAndCancels() {
        val activity = launch(); cancelSourceTests()
        val fixture = GlassFixture()
        var before: Bitmap? = null; var during: Bitmap? = null; var committed: Bitmap? = null; var cancelled: Bitmap? = null
        try {
            mountGlassNavigation(activity, fixture)
            assertGlassSelection(fixture, 0, emptyList())
            val bar = requireNotNull(fixture.bounds.get())
            before = screenshot("glass-drag-before.png")
            // 从未选中的 Tab 开始，证明可拖区域不是只有当前胶囊。
            val start = glassTabBounds("DSH")
            GlassTouch(start.exactCenterX(), start.exactCenterY()).use { touch ->
                touch.moveTo(glassTabBounds("文件").exactCenterX())
                assertGlassSelection(fixture, 0, emptyList())
                touch.moveTo(glassEdge(fixture, right = true))
                during = screenshot("glass-drag-during.png")
                assertGlassSelection(fixture, 0, emptyList())
                val previewTarget = glassTabBounds("浏览器")
                assertTrue("Drag preview must reach the far tab without committing",
                    changedGlassPixels(before!!, during!!, previewTarget) > previewTarget.width() * previewTarget.height() / 100)
                touch.finish()
            }
            committed = screenshot("glass-drag-end.png")
            assertGlassSelection(fixture, 3, listOf(3))
            val last = glassTabBounds("浏览器")
            GlassTouch(last.exactCenterX(), last.exactCenterY()).use { touch ->
                touch.moveTo(glassEdge(fixture, right = false))
                assertGlassSelection(fixture, 3, listOf(3))
                screenshot("glass-drag-cancel-during.png").recycle()
                touch.finish(cancel = true)
            }
            cancelled = screenshot("glass-drag-cancel-end.png")
            assertGlassSelection(fixture, 3, listOf(3))
            assertTrue("Cancellation must restore the committed capsule", changedGlassPixels(committed!!, cancelled!!, bar) <= bar.width() * bar.height() / 100)
            GlassTouch(last.exactCenterX(), last.exactCenterY()).use { touch ->
                touch.moveTo(glassEdge(fixture, right = false))
                assertGlassSelection(fixture, 3, listOf(3))
                touch.finish()
            }
            assertGlassSelection(fixture, 0, listOf(3, 0))
            screenshot("glass-drag-left-clamped-end.png").recycle()
            val first = glassTabBounds("工作台")
            GlassTouch(first.exactCenterX(), first.exactCenterY()).use { touch ->
                touch.moveTo(glassTabBounds("文件").exactCenterX())
                assertGlassSelection(fixture, 0, listOf(3, 0))
                instrumentation.runOnMainSync { fixture.selected.value = 1 }
                SystemClock.sleep(700)
                touch.moveTo(glassEdge(fixture, right = true))
                touch.finish()
            }
            assertGlassSelection(fixture, 1, listOf(3, 0))
            screenshot("glass-drag-external-selection-end.png").recycle()
        } finally { before?.recycle(); during?.recycle(); committed?.recycle(); cancelled?.recycle(); cleanup(activity) }
    }

    @Test(timeout = 120_000) fun glassNavigationNullBackdropDragsInRtlAndKeepsLargeTabsClickable() {
        val activity = launch(); cancelSourceTests()
        val fixture = GlassFixture(backdrop = false, rtl = true, fontScale = 2f)
        var before: Bitmap? = null; var during: Bitmap? = null
        try {
            mountGlassNavigation(activity, fixture)
            assertGlassLabelsVisible(fixture)
            assertGlassSelection(fixture, 0, emptyList())
            val first = glassTabBounds("工作台"); val last = glassTabBounds("浏览器")
            assertTrue("RTL reverses physical tab order", first.centerX() > last.centerX())
            before = screenshot("glass-null-rtl-font200-before.png")
            GlassTouch(first.exactCenterX(), first.exactCenterY()).use { touch ->
                touch.moveTo(glassTabBounds("文件").exactCenterX())
                assertGlassSelection(fixture, 0, emptyList())
                touch.moveTo(glassEdge(fixture, right = false))
                during = screenshot("glass-null-rtl-font200-during.png")
                assertTrue("Null backdrop still previews the far tab",
                    changedGlassPixels(before!!, during!!, last) > last.width() * last.height() / 100)
                assertGlassSelection(fixture, 0, emptyList())
                touch.finish()
            }
            screenshot("glass-null-rtl-font200-end.png").recycle()
            assertGlassSelection(fixture, 3, listOf(3))
            GlassTouch(last.exactCenterX(), last.exactCenterY()).use { touch ->
                touch.moveTo(glassEdge(fixture, right = true))
                assertGlassSelection(fixture, 3, listOf(3))
                touch.finish()
            }
            assertGlassSelection(fixture, 0, listOf(3, 0))
            // 真实 DOWN/UP 验证拖动之后仍能点击，另保留无障碍点击路径。
            val file = glassTabBounds("文件")
            GlassTouch(file.exactCenterX(), file.exactCenterY()).use { touch ->
                SystemClock.sleep(60)
                touch.finish()
            }
            assertGlassSelection(fixture, 2, listOf(3, 0, 2))
            click("DSH"); assertGlassSelection(fixture, 1, listOf(3, 0, 2, 1))
            val dsh = glassTabBounds("DSH")
            GlassTouch(dsh.exactCenterX(), dsh.exactCenterY()).use { touch ->
                touch.moveTo(glassEdge(fixture, right = false))
                assertGlassSelection(fixture, 1, listOf(3, 0, 2, 1))
                // 布局方向重建后，旧手势的 UP 不能提交旧坐标映射得到的 Tab。
                instrumentation.runOnMainSync { fixture.rtl.value = false }
                SystemClock.sleep(700)
                touch.moveTo(glassEdge(fixture, right = true))
                touch.finish()
            }
            assertGlassSelection(fixture, 1, listOf(3, 0, 2, 1))
            assertGlassLabelsVisible(fixture)
            screenshot("glass-null-layout-change-end.png").recycle()
            val resizedStart = glassTabBounds("DSH")
            GlassTouch(resizedStart.exactCenterX(), resizedStart.exactCenterY()).use { touch ->
                touch.moveTo(glassTabBounds("文件").exactCenterX())
                instrumentation.runOnMainSync { fixture.narrow.value = true }
                SystemClock.sleep(700)
                touch.moveTo(glassEdge(fixture, right = true))
                touch.finish()
            }
            assertGlassSelection(fixture, 1, listOf(3, 0, 2, 1))
            assertGlassLabelsVisible(fixture)
            assertTrue("Tab supports keyboard focus", glassTab("文件").performAction(AccessibilityNodeInfo.ACTION_FOCUS))
            instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_ENTER)
            instrumentation.waitForIdleSync(); SystemClock.sleep(700)
            assertGlassSelection(fixture, 2, listOf(3, 0, 2, 1, 2))
            screenshot("glass-null-narrow-keyboard-end.png").recycle()
        } finally { before?.recycle(); during?.recycle(); cleanup(activity) }
    }

    private fun firstRunModel() = model().copy(onboarding = com.tanuki.onboarding.OnboardingPresentation(
        open = true, step = com.tanuki.onboarding.OnboardingStep.WELCOME,
        record = com.tanuki.onboarding.OnboardingRecord(),
        device = com.tanuki.onboarding.DeviceProfile(8L * 1024 * 1024 * 1024, 8L * 1024 * 1024 * 1024,
            listOf("arm64-v8a"), 34), interfaceNative = false, banner = null))

    @Test fun welcomeOffersRemoteBeforeAnyLocalInstallation() {
        val activity = launch(); cancelSourceTests()
        val state = mutableStateOf(firstRunModel()); val rec = Recorder()
        try {
            mount(activity, state, rec, browserOf(activity).view, night = true, fontScale = 1.5f)
            click("连接远程电脑")
            assertEquals(listOf(com.tanuki.onboarding.OnboardingFinish.REMOTE), rec.onboardingFinishes)
            assertTrue("remote selection must not prepare a local runtime", rec.commands.isEmpty())
        } finally { cleanup(activity) }
    }

    @Test fun welcomeLeadsDirectlyToExplicitPreparation() {
        val activity = launch(); cancelSourceTests()
        val state = mutableStateOf(firstRunModel()); val rec = Recorder()
        try {
            mount(activity, state, rec, browserOf(activity).view, night = false, fontScale = 1.3f)
            click("在这台手机上准备")
            find("开始准备")
            assertTrue("welcome navigation cannot trigger downloads", rec.commands.isEmpty())
            assertFalse(nodes().any { matches(it, "发第一条消息") || matches(it, "设置完成") })
            click("开始准备")
            assertEquals(listOf("INIT"), rec.commands)
        } finally { cleanup(activity) }
    }

    @Test fun preparationIsExplicitAndUbuntuReadyDoesNotFinishWholeJourney() {
        val activity = launch(); cancelSourceTests()
        val state = mutableStateOf(model()); val rec = Recorder()
        try {
            mount(activity, state, rec, browserOf(activity).view, night = true, fontScale = 1.5f)
            find("开始准备")
            assertTrue("viewing preparation cannot install or start", rec.commands.isEmpty())
            click("开始准备")
            assertEquals(listOf("INIT"), rec.commands)
            instrumentation.runOnMainSync {
                state.value = state.value.copy(snapshot = Snapshot(environment = EnvironmentState.READY,
                    operation = "initialize", stage = "安装运行组件"),
                    components = ComponentInventory(ubuntuInstalled = true))
            }
            find("正在准备本机环境")
            assertFalse(nodes().any { matches(it, "进入对话") })
            click("停止准备")
            assertEquals(listOf("INIT", "CANCEL"), rec.commands)
        } finally { cleanup(activity) }
    }

    @Test fun activeStartupDoesNotShowPreviousRecoveryFailureAsCurrent() {
        val activity = launch(); cancelSourceTests()
        val recovery = RuntimeRecoveryState(lastFailure = FailureKind.KILLED)
        val previousTitle = FailureCatalog.fromRuntimeFailure(FailureKind.KILLED, recovery, "", 0L, 0).title
        val state = mutableStateOf(model(Snapshot(environment = EnvironmentState.READY,
            service = ServiceState.STARTING, recovery = recovery)))
        try {
            mount(activity, state, Recorder(), browserOf(activity).view, night = true, fontScale = 1.3f)
            find("正在启动助手")
            assertFalse("previous attempt must not appear as a current failure", nodes().any { matches(it, previousTitle) })
            instrumentation.runOnMainSync { state.value = state.value.copy(snapshot = state.value.snapshot.copy(service = ServiceState.FAILED)) }
            find(previousTitle)
        } finally { cleanup(activity) }
    }

    @Test fun installedComponentsStartBeforeConversationEntry() {
        val activity = launch(); cancelSourceTests()
        val state = mutableStateOf(model(Snapshot(environment = EnvironmentState.READY)).copy(
            components = ComponentInventory(ubuntuInstalled = true, nodeInstalled = true,
                dshInstalled = true, ubuntuVersion = "24.04"),
            tools = RequiredToolsStatus(checked = true, ubuntuMarker = "24.04 profile")))
        val rec = Recorder()
        try {
            mount(activity, state, rec, browserOf(activity).view, night = false, fontScale = 1.3f)
            click("启动并进入对话")
            assertEquals(listOf("START"), rec.commands)
            assertFalse("must await actual readiness", glassTab("DSH").isSelected)
            instrumentation.runOnMainSync { state.value = state.value.copy(snapshot = runningSnapshot()) }
            instrumentation.waitForIdleSync()
            assertTrue("explicit startup should enter chat after readiness", glassTab("DSH").isSelected)
            assertEquals("rendering running status cannot start twice", listOf("START"), rec.commands)
        } finally { cleanup(activity) }
    }

    @Test fun setupGuideFirstStepSourceVersionAndLocalThemeScreenshots() {
        val activity = launch(); cancelSourceTests()
        val state = mutableStateOf(model()); val rec = Recorder()
        val originalNight = isNight(activity.resources.configuration)
        var light: Bitmap? = null; var dark: Bitmap? = null
        try {
            val browser = browserOf(activity)
            mount(activity, state, rec, browser.view, night = false, fontScale = 1.3f)
            click("组件与下载设置")
            find("第 1 步，系统组件"); tap("第 2 步，运行组件"); find("先完成 系统组件")
            tap("第 3 步，基础工具"); find("先完成 系统组件")
            assertTrue("previewing guide steps must not install", rec.installs.isEmpty())
            assertTrue("previewing guide steps must not issue commands", rec.commands.isEmpty())
            tap("第 1 步，系统组件")
            click("查看测速与下载源"); click("使用清华 TUNA"); find("手动优先：清华 TUNA")
            assertTrue(rec.sourceSelections.contains(RuntimeComponent.UBUNTU to "tuna"))
            assertEquals("tuna", state.value.components.ubuntuSource)
            click("Ubuntu 镜像：Ubuntu Base 24.04.5 LTS"); click("Ubuntu Base 26.04.1 LTS")
            find("Ubuntu 镜像：Ubuntu Base 26.04.1 LTS")
            assertTrue(rec.versionSelections.contains(RuntimeComponent.UBUNTU to "26.04.1"))
            assertEquals("26.04.1", state.value.components.selectedUbuntuVersion)
            val beforeDownload=state.value.snapshot
            instrumentation.runOnMainSync {
                state.value=state.value.copy(snapshot=beforeDownload.copy(environment=EnvironmentState.DOWNLOADING,
                    stage="正在下载 Ubuntu",download=RuntimeDownloadProgress("ubuntu","测试源",2,10,1,false)))
            }
            tap("第 2 步，运行组件"); find("安装仍在继续")
            assertTrue("step navigation must not cancel the running install",rec.commands.isEmpty())
            tap("第 1 步，系统组件")
            instrumentation.runOnMainSync { state.value=state.value.copy(snapshot=beforeDownload) }
            light = run { SystemClock.sleep(300); screenshot("setup-guide-light-font130.png") }
            val nav = glassTabBounds("DSH")
            val density = context.resources.displayMetrics.density
            fun backgroundRed(y: Int) = (nav.centerX() - 8..nav.centerX() + 8).map { x ->
                android.graphics.Color.red(light!!.getPixel(x, y))
            }.average()
            // 此处上下都是合成页面留白，玻璃不能因顶部 inset 坐标错位而采到远处的深色安装按钮。
            val pageBackground = backgroundRed(nav.top - (24 * density).toInt())
            val glassBackground = backgroundRed(nav.top + (2 * density).toInt())
            assertTrue("Native backdrop must stay aligned with the page: $pageBackground -> $glassBackground",
                kotlin.math.abs(pageBackground - glassBackground) < 35)
            mount(activity, state, rec, browser.view, night = true, fontScale = 1.3f)
            find("手动优先：清华 TUNA"); find("Ubuntu 镜像：Ubuntu Base 26.04.1 LTS")
            dark = run { SystemClock.sleep(300); screenshot("setup-guide-dark-font130.png") }
            assertEquals("local night override must not mutate device/app configuration",
                originalNight, isNight(activity.resources.configuration))
            assertTrue("light and dark130% screenshots should differ", differ(light!!, dark!!))
            click("查看测速与下载源"); click("恢复自动择优")
            assertTrue("automatic selection can be restored",state.value.components.ubuntuAutomatic)
        } finally { light?.recycle(); dark?.recycle(); cleanup(activity) }
    }

    private fun hasDocumentPixels(image: Bitmap, view: WebView): Boolean {
        val r = boundsOf(view)
        val counts = HashMap<Int, Int>()
        // Exclude native toolbars and the floating exit button: they cannot prove web content painted.
        val top = (r.top + r.height() / 5).coerceIn(0, image.height - 1)
        val bottom = (r.bottom - r.height() / 5).coerceIn(top + 1, image.height)
        for (x in r.left.coerceAtLeast(0) until r.right.coerceAtMost(image.width) step 8)
            for (y in top until bottom step 8) {
                val color = image.getPixel(x, y)
                counts[color] = (counts[color] ?: 0) + 1
            }
        return counts.size >= 3 && counts.values.sum() - (counts.values.maxOrNull() ?: 0) > 80
    }

    @Test fun progressCoversSilentInstallStagesAndStaysVisibleAcrossPages() {
        val activity = launch(); cancelSourceTests()
        try {
            val browser = browserOf(activity); awaitProbe(browser)
            val now = SystemClock.elapsedRealtime()
            val state = mutableStateOf(model(Snapshot(environment=EnvironmentState.INSTALLING, update=UpdateState.STAGING,
                stage="解析 DSH 依赖", timing=OperationTiming(now-20_000,now))))
            val rec = Recorder(); mount(activity,state,rec,browser.view,false,1f)
            val stages = listOf(
                Snapshot(update=UpdateState.CHECKING,stage="获取官方 DSH 版本列表"),
                Snapshot(environment=EnvironmentState.CHECKING,stage="测速下载源"),
                Snapshot(environment=EnvironmentState.DOWNLOADING,stage="下载 Ubuntu",download=RuntimeDownloadProgress("ubuntu","测试源",100,-1,0)),
                Snapshot(environment=EnvironmentState.INSTALLING,stage="校验与解压 Node.js"),
                Snapshot(environment=EnvironmentState.INSTALLING,update=UpdateState.STAGING,stage="解析 DSH 依赖"),
                Snapshot(environment=EnvironmentState.INSTALLING,update=UpdateState.STAGING,stage="离线安装 DSH 依赖"),
                Snapshot(environment=EnvironmentState.VERIFYING,stage="检测必要组件",phasePercent=35),
                Snapshot(update=UpdateState.TESTING,stage="检查 DSH 候选启动"))
            for (stage in stages) {
                instrumentation.runOnMainSync { state.value=state.value.copy(snapshot=stage.copy(timing=OperationTiming(now-20_000,now))) }
                val bounds=Rect().also(find("操作进度")::getBoundsInScreen)
                assertTrue("进度入口必须在屏幕内且至少 48dp 高：${stage.stage}",
                    bounds.height() >= (48 * activity.resources.displayMetrics.density).toInt() &&
                        bounds.top >= 0 && bounds.bottom <= activity.resources.displayMetrics.heightPixels)
                // 细入口只显示短状态；原始阶段说明在抽屉里，点开才能确认文案没有丢。
                click("操作进度")
                find(stage.stage)
                click("关闭进度详情")
            }
            click("浏览器"); find("操作进度")
            click("文件"); find("操作进度")
            click("设置"); find("操作进度")
            click("操作进度"); click("取消当前操作")
            assertEquals(listOf("CANCEL"),rec.commands)
            click("关闭进度详情")
            instrumentation.runOnMainSync { state.value=state.value.copy(snapshot=Snapshot(environment=EnvironmentState.READY)) }
            SystemClock.sleep(300)
            assertFalse("completed operation must remove entry",nodes().any { matches(it,"操作进度") })
        } finally { cleanup(activity) }
    }

    @Test fun runtimeAndFailureShareFileProgressHostAndKeepViewerActionsClickable() {
        val activity = launch(); cancelSourceTests()
        try {
            val browser = browserOf(activity); awaitProbe(browser)
            val transfers = MutableStateFlow(listOf(FileTransferProgress(42, "测试导入", 25, 100,
                OperationTiming(1, 1), FileTransferKind.IMPORT)))
            val state = mutableStateOf(model(Snapshot(operation = "init", stage = "下载组件")).copy(transfers = transfers))
            val rec = Recorder()
            mount(activity, state, rec, browser.view, true, 2f, filesPage = { modifier, bottomInset ->
                Box(modifier) {
                    Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(72.dp)
                        .semantics { contentDescription = "查看器操作栏测试区域" }) {
                        TextButton(onClick = { rec.fileActionClicks++ }) { Text("测试文件操作") }
                    }
                    FileTransferOverlay(transfers, bottomInset, { rec.cancelledTransfers += it },
                        viewerActionBarVisible = true, viewerActionBarHeight = 72.dp)
                }
            })
            click("文件")
            fun touch(label: String) {
                val area = Rect().also(find(label)::getBoundsInScreen)
                val down = SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                        area.exactCenterX(), area.exactCenterY(), 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                    try { instrumentation.sendPointerSync(event) } finally { event.recycle() }
                }
                instrumentation.waitForIdleSync(); SystemClock.sleep(200)
            }
            val snapshots = listOf(Snapshot(operation = "init", stage = "下载组件"),
                Snapshot(failedOperation = FailedOperation(17, "下载组件", "合成失败原因", 2_000)))
            snapshots.forEachIndexed { index, snapshot ->
                instrumentation.runOnMainSync { state.value = state.value.copy(snapshot = snapshot) }
                val actionBar = Rect().also(find("查看器操作栏测试区域")::getBoundsInScreen)
                val progress = Rect().also(find("操作进度")::getBoundsInScreen)
                assertTrue("运行或失败入口都不能压住查看器操作栏", progress.bottom <= actionBar.top)
                assertFalse("不得同时绘制第二个文件传输胶囊", nodes().any {
                    it.isVisibleToUser && it.contentDescription?.toString()?.startsWith("文件传输") == true
                })
                touch("测试文件操作")
                assertEquals(index + 1, rec.fileActionClicks)
                touch("操作进度")
                find("测试导入"); click("取消此文件")
                assertEquals(List(index + 1) { 42L }, rec.cancelledTransfers)
                assertTrue("文件取消不能误触运行时取消或重试", rec.commands.isEmpty())
                click("关闭进度详情")
            }
        } finally { cleanup(activity) }
    }

    @Test fun lastSettingsRowIsFullyVisibleAboveNavigationInDarkLargeFonts() {
        val activity = launch(); cancelSourceTests()
        try {
            val browser = browserOf(activity); awaitProbe(browser)
            val state = mutableStateOf(model(Snapshot(environment = EnvironmentState.READY)))
            mount(activity, state, Recorder(), browser.view, true, 2f)
            click("设置")
            fun aboutRow(): AccessibilityNodeInfo {
                var row = find("关于与诊断")
                while (!row.isClickable) row = requireNotNull(row.parent)
                return row
            }
            aboutRow().performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.id)
            instrumentation.waitForIdleSync(); SystemClock.sleep(250)
            val row = Rect().also(aboutRow()::getBoundsInScreen)
            val navigation = Rect().also(find("主导航栏")::getBoundsInScreen)
            assertTrue("关于与诊断整行必须可滚到导航上方", row.top >= 0 && row.bottom <= navigation.top)
            click("关于与诊断"); find("诊断与高级")
        } finally { cleanup(activity) }
    }

    @Test fun progressEntryNeverResizesFileContent() {
        val activity = launch(); cancelSourceTests()
        try {
            val browser = browserOf(activity); awaitProbe(browser)
            val state = mutableStateOf(model(Snapshot(environment = EnvironmentState.READY)))
            val area = java.util.concurrent.atomic.AtomicReference<androidx.compose.ui.geometry.Rect>()
            mount(activity, state, Recorder(), browser.view, false, 1f, filesPage = { modifier, _ ->
                Box(modifier.onGloballyPositioned { area.set(it.boundsInWindow()) }) {
                    Text("文件内容测试区域")
                    FileTransferOverlay(state.value.transfers, 0.dp, {})
                }
            })
            click("文件"); find("文件内容测试区域")
            val idle = requireNotNull(area.get())
            instrumentation.runOnMainSync {
                state.value = state.value.copy(snapshot = Snapshot(environment = EnvironmentState.INSTALLING,
                    stage = "离线安装 DSH 依赖"))
            }
            find("操作进度"); instrumentation.waitForIdleSync()
            assertEquals("安装入口出现不能改变文件页边界", idle, area.get())
            click("操作进度"); find("正在安装"); click("关闭进度详情")
            instrumentation.runOnMainSync {
                state.value = state.value.copy(snapshot = Snapshot(environment = EnvironmentState.READY))
            }
            instrumentation.waitForIdleSync()
            assertEquals("安装结束也不能改变文件页边界", idle, area.get())
        } finally { cleanup(activity) }
    }

    @Test fun progressShowsMeasuredBytesUnknownTransfersAndAdvancingElapsedTime() {
        val activity=launch();cancelSourceTests()
        try {
            val browser=browserOf(activity);awaitProbe(browser)
            val now=SystemClock.elapsedRealtime()
            val state=mutableStateOf(model(Snapshot(environment=EnvironmentState.DOWNLOADING,stage="下载 Node.js",
                download=RuntimeDownloadProgress("node","本地测试源",256,1024,64),timing=OperationTiming(now-5000,now))))
            mount(activity,state,Recorder(),browser.view,false,1f)
            assertEquals("下载，25%",find("操作进度").stateDescription?.toString())
            click("操作进度")
            val before=nodes().first { it.text?.startsWith("已用 ")==true }.text.toString()
            screenshot("progress-known-bytes.png").recycle()
            SystemClock.sleep(1400)
            val after=nodes().first { it.text?.startsWith("已用 ")==true }.text.toString()
            assertNotEquals("clock must keep responding while bytes are unchanged",before,after)
            click("关闭进度详情")
            instrumentation.runOnMainSync { state.value=state.value.copy(snapshot=Snapshot(environment=EnvironmentState.READY),
                transfers=MutableStateFlow(listOf(FileTransferProgress(1,"下载网页文件",2048,-1,OperationTiming(now,now)),
                    FileTransferProgress(2,"准备网页 Blob 下载",0,-1,OperationTiming(now,now))))) }
            find("操作进度");assertEquals("传输中",find("操作进度").stateDescription?.toString())
            click("操作进度");find("准备网页 Blob 下载");find("已传输 2.0 KB · 总大小未知")
            screenshot("progress-unknown-transfers.png").recycle()
            click("关闭进度详情")
            instrumentation.runOnMainSync { state.value=state.value.copy(transfers=MutableStateFlow(emptyList())) }
            SystemClock.sleep(200);assertFalse(nodes().any { matches(it,"操作进度") })
        } finally { cleanup(activity) }
    }

    @Test fun quietProgressWarnsWithoutPretendingSuccessAtDarkLargeFont() {
        val activity=launch();cancelSourceTests()
        try {
            val browser=browserOf(activity);awaitProbe(browser)
            val now=SystemClock.elapsedRealtime()
            val state=mutableStateOf(model(Snapshot(environment=EnvironmentState.INSTALLING,update=UpdateState.STAGING,
                stage="解析 DSH 依赖",timing=OperationTiming(now-180_000,now-90_000))))
            mount(activity,state,Recorder(),browser.view,true,2f)
            find("操作进度")
            click("操作进度")
            assertTrue(nodes().any { it.text?.contains("没有新进展")==true })
            screenshot("progress-quiet-dark-font200.png").recycle()
            assertTrue(nodes().any { it.text?.contains("百分比只代表当前阶段")==true })
            click("关闭进度详情")
        } finally { cleanup(activity) }
    }

    @Test fun installedOfficialDshPageSurvivesRealSystemBarFullscreen() {
        val runtime=(context.applicationContext as TanukiApp).runtime
        org.junit.Assume.assumeTrue("Requires an existing isolated DSH installation; never downloads or calls a model",runtime.components.state.value.dshInstalled)
        val startedByTest=runtime.state.value.service!=ServiceState.RUNNING
        val activity=launch();cancelSourceTests()
        try {
            if(startedByTest)runtime.start()
            val deadline=SystemClock.elapsedRealtime()+180_000
            while(runtime.state.value.service!=ServiceState.RUNNING && SystemClock.elapsedRealtime()<deadline)SystemClock.sleep(200)
            assertEquals(ServiceState.RUNNING,runtime.state.value.service)
            click("DSH")
            val browser=browserOf(activity);val web=browser.view
            while(SystemClock.elapsedRealtime()<deadline && evalBoolean(web,"document.readyState==='complete' && location.protocol==='http:' && document.body.innerText.length>20")!=true)SystemClock.sleep(200)
            assertEquals(true,evalBoolean(web,"document.readyState==='complete' && location.protocol==='http:' && document.body.innerText.length>20"))
            eval(web,"window.__setupMarker='official-fullscreen-regression'")
            val before=awaitViewport(web)
            repeat(3) { cycle ->
                click("进入全屏");find("退出全屏")
                val full=awaitViewport(web) { it.h>before.h }
                assertEquals(before.timeOrigin,full.timeOrigin,0.0)
                assertEquals(before.marker,full.marker)
                SystemClock.sleep(500)
                assertEquals("fullscreen must not leave a black cutout strip above the window",0,boundsOf(activity.window.decorView).top)
                assertEquals("document must reach the top edge",0,boundsOf(web).top)
                val shot=screenshot("dsh-official-fullscreen-$cycle.png")
                try { assertTrue("official document pixels missing in fullscreen cycle $cycle",hasDocumentPixels(shot,web)) } finally { shot.recycle() }
                assertSame(web,attachedWebView(activity, web))
                if(cycle==1) { instrumentation.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK);SystemClock.sleep(300) }
                else click("退出全屏")
                find("进入全屏")
                assertEquals(before.timeOrigin,awaitViewport(web).timeOrigin,0.0)
            }
            screenshot("dsh-official-after-fullscreen.png").recycle()
        } finally {
            try { if(startedByTest) kotlinx.coroutines.runBlocking { runtime.stop() } }
            finally { cleanup(activity) }
        }
    }

    @Test fun officialPageReturnsToSameChatWithoutChangingPreference() {
        val activity = launch()
        cancelSourceTests()
        try {
            val web = browserOf(activity).view
            val state = mutableStateOf(model(snapshot = runningSnapshot()).copy(nativeDshPreferred = true))
            val rec = Recorder()
            val changes = mutableListOf<Boolean>()
            instrumentation.runOnMainSync {
                activity.setContent {
                    TanukiTheme {
                        val cb = remember { callbacks(state, rec, activity).copy(toggleNativeDsh = {
                            changes += it
                            state.value = state.value.copy(nativeDshPreferred = it)
                        }) }
                        TanukiUi(state.value, cb, web, dshOpenRequest = 1,
                            nativeDshPage = { modifier, open ->
                                Box(modifier, contentAlignment = Alignment.Center) {
                                    TextButton(onClick = open) { Text("原会话打开网页") }
                                }
                            })
                    }
                }
            }
            click("原会话打开网页")
            find("返回豆芽对话")
            instrumentation.runOnMainSync { activity.onBackPressedDispatcher.onBackPressed() }
            click("原会话打开网页")
            click("返回豆芽对话")
            find("原会话打开网页")
            assertTrue(changes.isEmpty())
            // 旧版已经保存网页偏好的用户也能从工具栏直接恢复。
            instrumentation.runOnMainSync { state.value = state.value.copy(nativeDshPreferred = false) }
            click("返回豆芽对话")
            find("原会话打开网页")
            assertEquals(listOf(true), changes)
        } finally { cleanup(activity) }
    }

    @Test fun actualDshWebViewSurvivesFullscreenWithoutReload() {
        val activity = launch(); cancelSourceTests()
        var beforeShot: Bitmap? = null; var fullShot: Bitmap? = null; var afterShot: Bitmap? = null
        try {
            val browser = browserOf(activity)
            awaitProbe(browser); val web = browser.view
            val state = mutableStateOf(model(snapshot = runningSnapshot())); val rec = Recorder()
            mount(activity, state, rec, web, night = isNight(activity.resources.configuration), fontScale = 1f)
            click("DSH"); awaitAttached(activity, web)
            loadHtml(web, VIEWPORT_HTML, "typeof window.__setupMarker==='string'")
            val before = awaitViewport(web); val marker = before.marker; val origin = before.timeOrigin
            // 在真实 DshWebView 附着时跨越多个页签拖动，预览和取消都不能拆卸或重载文档。
            val dragStart = glassTabBounds("DSH")
            GlassTouch(dragStart.exactCenterX(), dragStart.exactCenterY()).use { touch ->
                touch.moveTo(glassTabBounds("浏览器").exactCenterX())
                assertSame(web, attachedWebView(activity, web))
                assertEquals(origin, awaitViewport(web).timeOrigin, 0.0)
                touch.finish(cancel = true)
            }
            // 实际释放切到原生页再返回，也必须复用同一个网页实例与文档。
            GlassTouch(dragStart.exactCenterX(), dragStart.exactCenterY()).use { touch ->
                touch.moveTo(glassTabBounds("工作台").exactCenterX())
                touch.finish()
            }
            assertFalse(glassTab("DSH").isSelected)
            click("DSH"); awaitAttached(activity, web)
            assertSame(web, attachedWebView(activity, web))
            assertEquals(origin, awaitViewport(web).timeOrigin, 0.0)
            assertEquals(marker, awaitViewport(web).marker)
            find("进入全屏")
            val beforeBounds = boundsOf(web)
            beforeShot = run { SystemClock.sleep(300); screenshot("setup-webview-before.png") }
            assertTrue(before.w > 0 && before.h > 0 && boundsOf(web).width() > 0 && boundsOf(web).height() > 0)
            val navigation = glassTabBounds("文件")
            assertTrue("DSH viewport must end above the floating navigation", boundsOf(web).bottom <= navigation.top)
            assertTrue("DSH document must actually paint inside its safe viewport", hasDocumentPixels(beforeShot!!, web))
            click("进入全屏"); find("退出全屏")
            val full = awaitViewport(web) { it.h > before.h }
            fullShot = run { SystemClock.sleep(300); screenshot("setup-webview-fullscreen.png") }
            assertTrue("fullscreen callback was not exercised", rec.fullscreen.contains(true))
            assertSame("fullscreen must keep the same WebView instance", web, browser.view)
            assertSame("the attached browser must be the native DshWebView", web, attachedWebView(activity, web))
            assertEquals("page must not reload in fullscreen", marker, full.marker)
            assertEquals("timeOrigin must not change in fullscreen", origin, full.timeOrigin, 0.0)
            assertTrue("fullscreen viewport must be positive", full.w > 0 && full.h > 0)
            assertTrue("fullscreen must increase WebView height", full.h > before.h)
            assertTrue("fullscreen document pixels must paint outside native overlays", hasDocumentPixels(fullShot!!, web))
            assertEquals("no reserved cutout strip",0,boundsOf(activity.window.decorView).top)
            assertEquals("document reaches top edge",0,boundsOf(web).top)
            assertEquals(View.LAYER_TYPE_HARDWARE,web.layerType)
            click("退出全屏"); val after = awaitViewport(web) { it.marker == marker && it.h == before.h && boundsOf(web) == beforeBounds }
            afterShot = run { SystemClock.sleep(300); screenshot("setup-webview-after.png") }
            assertEquals(false, rec.fullscreen.last())
            assertEquals("release fullscreen texture on exit",View.LAYER_TYPE_NONE,web.layerType)
            assertEquals("DSH bounds must restore without an extra inset", beforeBounds, boundsOf(web))
            assertTrue("DSH must paint after leaving fullscreen", hasDocumentPixels(afterShot!!, web))
            assertEquals("page must not reload after exiting fullscreen", marker, after.marker)
            assertEquals("timeOrigin must not change after exiting fullscreen", origin, after.timeOrigin, 0.0)
        } finally { beforeShot?.recycle(); fullShot?.recycle(); afterShot?.recycle(); cleanup(activity) }
    }
    @Test fun fixedBottomDshControlsAcceptRealTouchesWithoutChangingNavigation() {
        val activity = launch(); cancelSourceTests()
        try {
            val browser = browserOf(activity); awaitProbe(browser)
            val web = browser.view
            val state = mutableStateOf(model(snapshot = runningSnapshot()))
            mount(activity, state, Recorder(), web, night = false, fontScale = 1f)
            click("DSH"); awaitAttached(activity, web)
            loadHtml(web, FixedBottomControlsFixture.HTML, "typeof window.__fixedBottomEvents==='object'")
            instrumentation.waitForIdleSync(); SystemClock.sleep(300)
            assertTrue("DSH navigation must be selected before the touch", glassTab("DSH").isSelected)
            screenshot("dsh-fixed-bottom-before.png").recycle()
            for ((id, event) in listOf("fixed-send" to "send", "fixed-more" to "more", "fixed-input" to "focus")) {
                val geometry = requireNotNull(evalObject(web, "(()=>{const r=document.getElementById('$id').getBoundingClientRect();return {x:r.x+r.width/2,y:r.y+r.height/2,w:innerWidth,h:innerHeight}})()"))
                var screen = Rect()
                instrumentation.runOnMainSync { screen = boundsOf(web) }
                val x = screen.left + geometry.getDouble("x").toFloat() * screen.width() / geometry.getDouble("w").toFloat()
                val y = screen.top + geometry.getDouble("y").toFloat() * screen.height() / geometry.getDouble("h").toFloat()
                // 只读坐标后触摸屏幕中心；只读输入框可验证焦点，避免软键盘改变本用例的导航布局。
                GlassTouch(x, y).use { touch -> SystemClock.sleep(60); touch.finish() }
                val count = evalObject(web, "window.__fixedBottomEvents")?.optInt(event, -1)
                val selected = glassTab("DSH").isSelected
                assertTrue("Fixed-bottom $id must receive its center touch ($x,$y), event=$count, dshSelected=$selected", count == 1 && selected)
            }
        } finally { cleanup(activity) }
    }

    @Test fun filesListExtendsBehindNavigationAndScrollsTailClearWithoutReloadingDsh() {
        val activity = launch(); cancelSourceTests()
        var overlapShot: Bitmap? = null; var tailShot: Bitmap? = null
        try {
            val browser = browserOf(activity); awaitProbe(browser)
            val web = browser.view
            val state = mutableStateOf(model(snapshot = runningSnapshot()))
            var openedTail = false
            // 只挂载合成列表，验证真实页面槽与尾部避让；不读取工作区或调用模型。
            mount(activity, state, Recorder(), web, night = false, fontScale = 1f) { modifier, bottomInset ->
                LazyColumn(modifier, contentPadding = PaddingValues(bottom = bottomInset)) {
                    items(40) { index ->
                        Text("合成文件 $index", Modifier.fillMaxWidth().height(64.dp).background(Color.Green)
                            .clickable { openedTail = index == 39 }.padding(16.dp), color = Color.Black)
                    }
                }
            }
            click("DSH"); awaitAttached(activity, web)
            loadHtml(web, VIEWPORT_HTML, "typeof window.__setupMarker==='string'")
            val before = awaitViewport(web)
            click("文件")
            val navigation = glassTabBounds("DSH")
            val listBounds = Rect().also(nodes().first { it.isScrollable }::getBoundsInScreen)
            assertTrue("Files content must extend behind the floating navigation", listBounds.contains(navigation))
            SystemClock.sleep(700)
            overlapShot = screenshot("files-floating-navigation-overlap.png")
            val pixel = overlapShot!!.getPixel(navigation.centerX(), navigation.top + (2 * context.resources.displayMetrics.density).toInt())
            assertTrue("Native list pixels must show through the navigation",
                android.graphics.Color.green(pixel) > android.graphics.Color.red(pixel) + 30 &&
                    android.graphics.Color.green(pixel) > android.graphics.Color.blue(pixel) + 30)
            assertFalse("The tail must start off screen", nodes().any { matches(it, "合成文件 39") && it.isVisibleToUser })
            find("合成文件 39")
            // 找到末项可能只露出一部分，再向前滚到尾部，让 contentPadding 完全进入视口。
            nodes().firstOrNull { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            instrumentation.waitForIdleSync(); SystemClock.sleep(500)
            val tail = Rect().also(find("合成文件 39")::getBoundsInScreen)
            assertTrue("The whole final row must remain above navigation: $tail / $navigation",
                tail.top >= listBounds.top && tail.bottom <= navigation.top &&
                    tail.height() >= (64 * context.resources.displayMetrics.density).toInt() - 1)
            tailShot = screenshot("files-floating-navigation-tail.png")
            assertTrue("The final row text must actually paint", hasMultipleColors(tailShot!!, tail))
            GlassTouch(tail.exactCenterX(), tail.exactCenterY()).use { touch ->
                SystemClock.sleep(60); touch.finish()
            }
            instrumentation.runOnMainSync { assertTrue("The exposed final row must accept a real tap", openedTail) }
            click("DSH"); awaitAttached(activity, web)
            val after = awaitViewport(web)
            assertSame(web, attachedWebView(activity, web))
            assertEquals("Files tab round trip must not reload DSH", before.timeOrigin, after.timeOrigin, 0.0)
            assertEquals(before.marker, after.marker)
        } finally { overlapShot?.recycle(); tailShot?.recycle(); cleanup(activity) }
    }

    @Test fun appThemeResourceDrivesWebViewColorSchemeWithoutGlobalChanges() {
        val activity = launch(); cancelSourceTests(); val themed = ArrayList<WebView>()
        try {
            val browser = browserOf(activity)
            awaitProbe(browser); val original = Configuration(activity.resources.configuration)
            for (dark in listOf(false, true)) {
                val view = createThemedWebView(dark); themed += view
                loadHtml(view, THEME_HTML, "window.__hpThemeReady==='hp-theme'")
                assertEquals("Theme.Tanuki must expose prefers-color-scheme=$dark",
                    dark, evalBoolean(view, "matchMedia('(prefers-color-scheme: dark)').matches"))
                assertEquals(if (dark) "rgb(0, 0, 0)" else "rgb(255, 255, 255)",
                    evalString(view, "getComputedStyle(document.body).backgroundColor"))
            }
            val expectedDark = isNight(original)
            loadHtml(browser.view, THEME_HTML, "window.__hpThemeReady==='hp-theme'")
            assertEquals("actual MainActivity WebView must match device uiMode",
                expectedDark, evalBoolean(browser.view, "matchMedia('(prefers-color-scheme: dark)').matches"))
            assertEquals(if (expectedDark) "rgb(0, 0, 0)" else "rgb(255, 255, 255)",
                evalString(browser.view, "getComputedStyle(document.body).backgroundColor"))
            assertEquals("theme checks must not mutate the activity configuration",
                expectedDark, isNight(activity.resources.configuration))
        } finally { runCatching { instrumentation.runOnMainSync { themed.forEach { it.destroy() } } }; cleanup(activity) }
    }
    @Test fun guidedDiskFailureOpensStorageSettings() {
        val activity = launch(); cancelSourceTests()
        try {
            val failure = FailureCatalog.describe(FailureInput("ENOSPC", operation = "component-ubuntu"))
            val state = mutableStateOf(model(Snapshot(environment = EnvironmentState.FAILED, error = failure.detail, failure = failure)))
            mount(activity, state, Recorder(), browserOf(activity).view, night = false, fontScale = 1f)
            click("查看存储占用")
            assertNotNull(find("存储与空间"))
        } finally { cleanup(activity) }
    }

    @Test fun componentCompatibilityActionOpensItsVersionSelector() {
        val activity = launch(); cancelSourceTests()
        try {
            val failure = FailureCatalog.describe(FailureInput("所选版本不兼容", operation = "component-node"))
            val state = mutableStateOf(model(Snapshot(environment = EnvironmentState.FAILED, error = failure.detail, failure = failure)).copy(
                components = ComponentInventory(ubuntuInstalled = true, ubuntuVersion = RuntimeManager.UBUNTU)
            ))
            val record = Recorder()
            mount(activity, state, record, browserOf(activity).view, night = false, fontScale = 1f)
            click("组件与下载设置")
            click("选择其他版本")
            val target = RuntimeCatalog.node.last()
            click("v${target.version}${if (target.lts) " · LTS" else " · 非 LTS"}")
            assertEquals(listOf(RuntimeComponent.NODE to target.version), record.versionSelections)
        } finally { cleanup(activity) }
    }

    @Test fun updateExceptionIsHiddenUntilTechnicalDetailsAreExpanded() {
        val activity = launch(); cancelSourceTests()
        try {
            val raw = "java.net.UnknownHostException: registry.example.invalid"
            val state = mutableStateOf(model(Snapshot(update = UpdateState.CHECK_FAILED, error = raw, stage = "官方 DSH 版本获取失败，可重试")))
            mount(activity, state, Recorder(), browserOf(activity).view, night = false, fontScale = 1f)
            assertFalse(nodes().any { it.text?.toString()?.contains(raw) == true })
            click("处理")
            assertFalse(nodes().any { it.text?.toString()?.contains(raw) == true })
            click("技术细节")
            assertTrue(nodes().any { it.text?.toString()?.contains(raw) == true })
        } finally { cleanup(activity) }
    }

    private class Recorder {
        val commands = ArrayList<String>(); val installs = ArrayList<Release>()
        val onboardingFinishes = ArrayList<com.tanuki.onboarding.OnboardingFinish>()
        val sourceSelections = ArrayList<Pair<RuntimeComponent, String>>()
        val versionSelections = ArrayList<Pair<RuntimeComponent, String>>()
        val fullscreen = ArrayList<Boolean>()
        val cancelledTransfers = ArrayList<Long>()
        var fileActionClicks = 0
    }
    companion object {
        private const val BASE_URL = "https://setup-presentation.tanuki.invalid/"
        private val UBUNTU_SOURCES = listOf(
            RuntimeSource("official", "Ubuntu 官方", "https://cdimage.ubuntu.com/ubuntu-base/", "cdimage.ubuntu.com"),
            RuntimeSource("tuna", "清华 TUNA", "https://mirrors.tuna.tsinghua.edu.cn/ubuntu-cdimage/", "mirrors.tuna.tsinghua.edu.cn"))
        private val NODE_SOURCES = listOf(
            RuntimeSource("official", "Node.js 官方", "https://nodejs.org/dist/", "nodejs.org"),
            RuntimeSource("tuna", "清华 TUNA", "https://mirrors.tuna.tsinghua.edu.cn/nodejs-release/", "mirrors.tuna.tsinghua.edu.cn"))
        private val VIEWPORT_HTML = """<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><style>html,body{margin:0;width:100%;height:100%;overflow:hidden}body{background:linear-gradient(90deg,#ff0000 0 33%,#00ff00 33% 66%,#0000ff 66% 100%)}#marker{position:absolute;left:8px;top:8px;width:40%;height:40%;background:#ffff00}</style></head><body><div id="marker"></div><script>window.__setupMarker='TANUKI_'+Math.random().toString(36).slice(2)+'_'+Date.now();</script></body></html>"""
        private val THEME_HTML = """<!doctype html><html><head><meta charset="utf-8"><style>html,body{margin:0;width:100%;height:100%}body{background-color:rgb(255,255,255)}@media (prefers-color-scheme: dark){body{background-color:rgb(0,0,0)}}</style></head><body><script>window.__hpThemeReady='hp-theme';</script></body></html>"""
    }
}
