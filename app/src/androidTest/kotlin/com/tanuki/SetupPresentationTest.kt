package com.tanuki

import com.tanuki.ui.PageDestination

import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import android.view.Choreographer
import android.view.ContextThemeWrapper
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.webkit.WebView
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import kotlinx.coroutines.flow.MutableStateFlow
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import com.tanuki.runtime.*
import com.tanuki.storage.WorkspaceStorageState
import com.tanuki.ui.FileTransferOverlay
import com.tanuki.ui.BrowserControlButton
import com.tanuki.ui.BrowserControlUiState
import com.tanuki.ui.TanukiTheme
import com.tanuki.ui.design.TanukiDesignTheme
import com.tanuki.ui.DshPendingApproval
import com.tanuki.ui.DshApprovalSheet
import com.tanuki.ui.DshApprovalState
import com.tanuki.web.DshApprovalOutcome
import com.tanuki.web.DshApprovalRequest
import com.tanuki.web.DshApprovalRisk
import com.tanuki.ui.TanukiUi
import com.tanuki.ui.TanukiUiCallbacks
import com.tanuki.ui.TanukiUiModel
import com.tanuki.update.Release
import org.json.JSONTokener
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 在工作区验证包中挂载真实导航与引导，使用合成运行环境、聊天状态和文件列表。 */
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
    private fun cancelSourceTests() {
        runCatching { (context.applicationContext as TanukiApp).runtime.components.sourceTests.values.forEach { it.cancel() } }
    }
    private fun cleanup(activity: MainActivity) {
        cancelSourceTests(); runCatching { instrumentation.runOnMainSync { activity.finish() } }; SystemClock.sleep(200)
    }

    // 不定进度持续请求绘制，低帧率时消息队列可能一直不空闲。等待跨过完整的一帧，再按控件状态断言。
    private fun awaitUiFrame() {
        val drawn = CountDownLatch(1)
        instrumentation.runOnMainSync {
            val frames = Choreographer.getInstance()
            frames.postFrameCallback { frames.postFrameCallback { drawn.countDown() } }
        }
        assertTrue("未收到界面刷新", drawn.await(8, TimeUnit.SECONDS))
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
            awaitUiFrame()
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
    // Compose 将描述拆成只读叶节点，进度状态、按钮边界与操作留在父节点。抽屉标题不能当作按钮。
    private fun progressNode(label: String = "操作进度"): AccessibilityNodeInfo {
        var details = ""
        repeat(50) {
            val visible = nodes().filter { it.isVisibleToUser }
            for (candidate in visible.filter { matches(it, label) }) {
                var node: AccessibilityNodeInfo? = candidate
                while (node != null) {
                    if (node.stateDescription != null && (label != "操作进度" || node.isClickable)) return node
                    node = node.parent
                }
            }
            details = visible.filter { matches(it, label) || it.stateDescription != null || it.rangeInfo != null }
                .take(12).joinToString { "${it.className}/${it.isClickable}/${it.stateDescription}/${it.rangeInfo?.current}" }
            SystemClock.sleep(120)
        }
        throw AssertionError("未找到${label}的状态节点，实际 $details")
    }

    private fun tap(text: String) = click(text)

    private fun fromChat(page: String) {
        click("打开合成抽屉")
        click(page)
    }

    private fun backToChat(activity: MainActivity) {
        instrumentation.runOnMainSync { activity.onBackPressedDispatcher.onBackPressed() }
        find("打开合成抽屉")
    }

    private fun visibleFrame(activity: MainActivity) = Rect().also { frame ->
        instrumentation.runOnMainSync { activity.window.decorView.getWindowVisibleDisplayFrame(frame) }
    }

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
    private fun isNight(config: Configuration) =
        (config.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private fun mount(activity: MainActivity, state: MutableState<TanukiUiModel>, rec: Recorder,
                      night: Boolean, fontScale: Float,
                      filesPage: @Composable (Modifier, Dp) -> Unit = { modifier, bottomInset ->
                           Box(modifier) {
                               Text("合成文件列表")
                               FileTransferOverlay(state.value.transfers, bottomInset, { rec.cancelledTransfers += it })
                           }
                       }) {
        val config = Configuration(activity.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                (if (night) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO)
        }
        val density = activity.resources.displayMetrics.density
        instrumentation.runOnMainSync {
            activity.setContent {
                CompositionLocalProvider(LocalConfiguration provides config, LocalDensity provides Density(density, fontScale)) {
                    TanukiDesignTheme(dark = night) { Surface(Modifier.fillMaxSize()) {
                        val cb = remember { callbacks(state, rec) }
                        TanukiUi(state.value, cb, filesPage = filesPage,
                            pendingPage = rec.pendingPage.value,
                            onPageOpened = { if (rec.pendingPage.value == it) rec.pendingPage.value = null },
                            agentBrowserPage = { modifier, _, _, _, _ ->
                                Box(modifier) { Text("合成浏览器") }
                            },
                            nativeDshPage = { modifier, go ->
                                // 独立模拟抽屉回调，不创建真实会话、浏览器或工作区。
                                val drawer = remember { mutableStateOf(false) }
                                Box(modifier, contentAlignment = Alignment.Center) {
                                    Column {
                                        TextButton(onClick = { drawer.value = true }) { Text("打开合成抽屉") }
                                        if (drawer.value) {
                                            TextButton(onClick = { go("workspace") }) { Text("工作台") }
                                            TextButton(onClick = { go("files") }) { Text("文件") }
                                            TextButton(onClick = { go("openBrowser") }) { Text("浏览器") }
                                            TextButton(onClick = { go("settings") }) { Text("设置") }
                                            TextButton(onClick = { go("appearance") }) { Text("外观入口") }
                                        }
                                    }
                                    TextButton(onClick = { rec.chatLabel.value = "合成会话乙" },
                                        modifier = Modifier.align(Alignment.BottomCenter)) { Text(rec.chatLabel.value) }
                                }
                            })
                    } }
                }
            }
        }
        awaitUiFrame(); SystemClock.sleep(400)
    }

    private fun callbacks(state: MutableState<TanukiUiModel>, rec: Recorder) = TanukiUiCallbacks(
        command = { rec.commands += it }, install = { rec.installs += it }, checkUpdates = {}, importFiles = {},
        cancelTransfer = { rec.cancelledTransfers += it },
        measureStorage = {}, showNotices = {}, updateWebView = {},
        webViewSettings = {}, appSettings = {}, notifications = {},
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
        testSources = {}, cancelSourceTests = {},
        refreshWorkspaceStorage = {}, saveWorkspaceCapacity = {},
        onboardingPrepare = { rec.commands += "INIT" },
        onboardingCancelPrepare = { rec.commands += "CANCEL" },
        onboardingContinue = {
            state.value = state.value.copy(onboarding = state.value.onboarding?.copy(
                step = com.tanuki.onboarding.OnboardingStep.ENVIRONMENT))
        },
        onboardingComplete = { rec.onboardingFinishes += it }
    )
    private fun model(snapshot: Snapshot = Snapshot()) = TanukiUiModel(
        snapshot = snapshot, versions = emptyList(), recentLogs = emptyList(), storageUsage = "fixture",
        deviceInfo = "fixture", backgroundResult = null, versionName = "fixture",
        freeBytes = 0L, components = ComponentInventory(), ubuntuSources = UBUNTU_SOURCES, nodeSources = NODE_SOURCES,
        ubuntuSpeed = SourceSpeedSnapshot(measuredAtMillis = 1L), nodeSpeed = SourceSpeedSnapshot(measuredAtMillis = 1L),
        nodeRequirement = "", workspaceStorage = WorkspaceStorageState(), tools = RequiredToolsStatus())
    private fun runningSnapshot() = Snapshot(environment = EnvironmentState.READY, health = HealthState.HEALTHY,
        service = ServiceState.RUNNING, webHealthy = true, update = UpdateState.CURRENT)

    private fun eval(view: WebView, script: String): String? {
        val latch = CountDownLatch(1); var result: String? = null
        instrumentation.runOnMainSync { view.evaluateJavascript(script) { value -> result = value; latch.countDown() } }
        return if (latch.await(5, TimeUnit.SECONDS)) result else null
    }
    private fun evalBoolean(view: WebView, expression: String): Boolean? = eval(view, expression)?.toBooleanStrictOrNull()
    private fun evalString(view: WebView, expression: String): String? =
        runCatching { JSONTokener(eval(view, expression) ?: return null).nextValue() as? String }.getOrNull()
    private fun loadHtml(view: WebView, html: String, ready: String) {
        instrumentation.runOnMainSync { view.loadDataWithBaseURL(BASE_URL, html, "text/html", "UTF-8", null) }
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) { if (evalBoolean(view, ready) == true) return; SystemClock.sleep(100) }
        error("HTML did not load: $ready")
    }
    private fun createThemedWebView(dark: Boolean): WebView {
        lateinit var view: WebView
        instrumentation.runOnMainSync {
            val config = Configuration(context.resources.configuration).apply {
                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                    (if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO)
            }
            val wrapper = ContextThemeWrapper(context.createConfigurationContext(config), R.style.Theme_Tanuki)
            com.tanuki.browser.browserDrawing.prepare()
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

    private inner class ScreenTouch(private var x: Float, private val y: Float) : java.io.Closeable {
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
            awaitUiFrame(); SystemClock.sleep(200)
        }
        fun finish(cancel: Boolean = false) {
            check(active)
            inject(if (cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP)
            active = false
            awaitUiFrame(); SystemClock.sleep(700)
        }
        override fun close() { if (active) finish(cancel = true) }
    }
    @Test(timeout = 120_000) fun browserControlRejectsDragButAcceptsClick() {
        val activity = launch(); cancelSourceTests()
        val clicks = java.util.concurrent.atomic.AtomicInteger()
        try {
            instrumentation.runOnMainSync { activity.setContent {
                TanukiTheme { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    BrowserControlButton(BrowserControlUiState(enabled = true), onToggle = { clicks.incrementAndGet() })
                } }
            } }
            val bounds = Rect().also(find("浏览器控制")::getBoundsInScreen)
            ScreenTouch(bounds.exactCenterX(), bounds.exactCenterY()).use {
                it.moveTo(bounds.exactCenterX() + bounds.width() * .35f); it.finish()
            }
            assertEquals("拖动浏览器控制按钮不能触发点击", 0, clicks.get())
            ScreenTouch(bounds.exactCenterX(), bounds.exactCenterY()).use { it.finish() }
            assertEquals(1, clicks.get())
        } finally { cleanup(activity) }
    }

    private fun firstRunModel() = model().copy(onboarding = com.tanuki.onboarding.OnboardingPresentation(
        open = true, step = com.tanuki.onboarding.OnboardingStep.WELCOME,
        record = com.tanuki.onboarding.OnboardingRecord(),
        device = com.tanuki.onboarding.DeviceProfile(8L * 1024 * 1024 * 1024, 8L * 1024 * 1024 * 1024,
            listOf("arm64-v8a"), 34), banner = null))

    @Test fun welcomeOffersRemoteBeforeAnyLocalInstallation() {
        val activity = launch(); cancelSourceTests()
        val state = mutableStateOf(firstRunModel()); val rec = Recorder()
        try {
            mount(activity, state, rec, night = true, fontScale = 1.5f)
            find("选择运行位置")
            find("在这台手机上准备")
            click("远程主机")
            assertTrue(rec.onboardingFinishes.isEmpty())
            click("连接远程电脑")
            assertEquals(listOf(com.tanuki.onboarding.OnboardingFinish.REMOTE), rec.onboardingFinishes)
            assertTrue("remote selection must not prepare a local runtime", rec.commands.isEmpty())
        } finally { cleanup(activity) }
    }

    @Test fun welcomeLeadsDirectlyToExplicitPreparation() {
        val activity = launch(); cancelSourceTests()
        val state = mutableStateOf(firstRunModel()); val rec = Recorder()
        try {
            mount(activity, state, rec, night = false, fontScale = 1.3f)
            find("选择运行位置")
            find("这台手机")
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
            mount(activity, state, rec, night = true, fontScale = 1.5f)
            fromChat("工作台")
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
            mount(activity, state, Recorder(), night = true, fontScale = 1.3f)
            fromChat("工作台")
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
            mount(activity, state, rec, night = false, fontScale = 1.3f)
            fromChat("工作台")
            click("启动并进入对话")
            assertEquals(listOf("START"), rec.commands)
            find("返回聊天")
            assertFalse(nodes().any { matches(it, "合成会话甲") && it.isVisibleToUser })
            instrumentation.runOnMainSync { state.value = state.value.copy(snapshot = runningSnapshot()) }
            awaitUiFrame()
            find("合成会话甲")
            assertEquals("rendering running status cannot start twice", listOf("START"), rec.commands)
        } finally { cleanup(activity) }
    }

    @Test fun setupGuideFirstStepSourceVersionAndLocalThemeScreenshots() {
        val activity = launch(); cancelSourceTests()
        val state = mutableStateOf(model()); val rec = Recorder()
        val originalNight = isNight(activity.resources.configuration)
        var light: Bitmap? = null; var dark: Bitmap? = null
        try {
            mount(activity, state, rec, night = false, fontScale = 1.3f)
            fromChat("工作台")
            click("组件与下载设置")
            find("第 1 步，系统组件"); tap("第 2 步，运行组件"); find("先完成 系统组件")
            tap("第 3 步，基础工具"); find("先完成 系统组件")
            assertTrue("previewing guide steps must not install", rec.installs.isEmpty())
            assertTrue("previewing guide steps must not issue commands", rec.commands.isEmpty())
            tap("第 1 步，系统组件")
            click("查看下载源"); click("使用清华 TUNA"); find("优先使用：清华 TUNA")
            assertTrue(rec.sourceSelections.contains(RuntimeComponent.UBUNTU to "tuna"))
            assertEquals("tuna", state.value.components.ubuntuSource)
            click("系统组件版本：Ubuntu Base 24.04.5 LTS"); click("Ubuntu Base 26.04.1 LTS")
            find("系统组件版本：Ubuntu Base 26.04.1 LTS")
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
            find("返回聊天")
            mount(activity, state, rec, night = true, fontScale = 1.3f)
            find("优先使用：清华 TUNA"); find("系统组件版本：Ubuntu Base 26.04.1 LTS")
            dark = run { SystemClock.sleep(300); screenshot("setup-guide-dark-font130.png") }
            assertEquals("local night override must not mutate device/app configuration",
                originalNight, isNight(activity.resources.configuration))
            assertTrue("light and dark130% screenshots should differ", differ(light!!, dark!!))
            click("查看下载源"); click("自动选择")
            assertTrue("automatic selection can be restored",state.value.components.ubuntuAutomatic)
        } finally { light?.recycle(); dark?.recycle(); cleanup(activity) }
    }

    @Test fun progressCoversSilentInstallStagesAndStaysVisibleAcrossPages() {
        val activity = launch(); cancelSourceTests()
        try {
            val now = SystemClock.elapsedRealtime()
            val state = mutableStateOf(model(Snapshot(environment=EnvironmentState.INSTALLING, update=UpdateState.STAGING,
                stage="解析 DSH 依赖", timing=OperationTiming(now-20_000,now))))
            val rec = Recorder(); mount(activity,state,rec,false,1f)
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
                awaitUiFrame()
                val bounds = Rect().also(progressNode()::getBoundsInScreen)
                val frame = visibleFrame(activity)
                assertTrue("进度入口须在可见区内且至少 48dp 高：${stage.stage} $bounds / $frame",
                    bounds.height() >= (48 * activity.resources.displayMetrics.density).toInt() &&
                        frame.contains(bounds))
                // 检查运行环境时要覆盖上一阶段遗留的文案，其余阶段在详情里显示实际步骤。
                click("操作进度")
                find(if (stage.environment == EnvironmentState.CHECKING) "正在检查运行环境" else stage.stage)
                click("关闭进度详情")
            }
            fromChat("浏览器"); find("合成浏览器"); find("操作进度")
            backToChat(activity)
            fromChat("文件"); find("合成文件列表"); find("操作进度")
            backToChat(activity)
            fromChat("设置"); find("操作进度")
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
            val transfers = MutableStateFlow(listOf(FileTransferProgress(42, "测试导入", 25, 100,
                OperationTiming(1, 1), FileTransferKind.IMPORT)))
            val state = mutableStateOf(model(Snapshot(operation = "init", stage = "下载组件")).copy(transfers = transfers))
            val rec = Recorder()
            mount(activity, state, rec, true, 2f, filesPage = { modifier, bottomInset ->
                Box(modifier) {
                    Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(72.dp)
                        .semantics { contentDescription = "查看器操作栏测试区域" }) {
                        TextButton(onClick = { rec.fileActionClicks++ }) { Text("测试文件操作") }
                    }
                    FileTransferOverlay(transfers, bottomInset, { rec.cancelledTransfers += it },
                        viewerActionBarVisible = true, viewerActionBarHeight = 72.dp)
                }
            })
            fromChat("文件")
            fun touch(label: String) {
                val area = Rect().also(find(label)::getBoundsInScreen)
                val down = SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                        area.exactCenterX(), area.exactCenterY(), 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                    try { instrumentation.sendPointerSync(event) } finally { event.recycle() }
                }
                awaitUiFrame(); SystemClock.sleep(200)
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

    @Test fun lastSettingsRowIsFullyVisibleInDarkLargeFonts() {
        val activity = launch(); cancelSourceTests()
        try {
            val state = mutableStateOf(model(Snapshot(environment = EnvironmentState.READY)))
            mount(activity, state, Recorder(), true, 2f)
            fromChat("设置")
            fun aboutRow(): AccessibilityNodeInfo {
                var row = find("关于与诊断")
                while (!row.isClickable) row = requireNotNull(row.parent)
                return row
            }
            aboutRow().performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.id)
            awaitUiFrame(); SystemClock.sleep(250)
            val row = Rect().also(aboutRow()::getBoundsInScreen)
            assertTrue("关于与诊断整行必须可滚入可见区域", visibleFrame(activity).contains(row))
            click("关于与诊断"); find("诊断与高级")
        } finally { cleanup(activity) }
    }

    @Test fun progressEntryNeverResizesFileContent() {
        val activity = launch(); cancelSourceTests()
        try {
            val state = mutableStateOf(model(Snapshot(environment = EnvironmentState.READY)))
            val area = java.util.concurrent.atomic.AtomicReference<androidx.compose.ui.geometry.Rect>()
            mount(activity, state, Recorder(), false, 1f, filesPage = { modifier, _ ->
                Box(modifier.onGloballyPositioned { area.set(it.boundsInWindow()) }) {
                    Text("文件内容测试区域")
                    FileTransferOverlay(state.value.transfers, 0.dp, {})
                }
            })
            fromChat("文件"); find("文件内容测试区域")
            val idle = requireNotNull(area.get())
            instrumentation.runOnMainSync {
                state.value = state.value.copy(snapshot = Snapshot(environment = EnvironmentState.INSTALLING,
                    stage = "离线安装 DSH 依赖"))
            }
            find("操作进度"); awaitUiFrame()
            assertEquals("安装入口出现不能改变文件页边界", idle, area.get())
            click("操作进度"); find("正在安装"); click("关闭进度详情")
            instrumentation.runOnMainSync {
                state.value = state.value.copy(snapshot = Snapshot(environment = EnvironmentState.READY))
            }
            awaitUiFrame()
            assertEquals("安装结束也不能改变文件页边界", idle, area.get())
        } finally { cleanup(activity) }
    }

    @Test fun progressShowsMeasuredBytesUnknownTransfersAndAdvancingElapsedTime() {
        val activity=launch();cancelSourceTests()
        try {
            val now=SystemClock.elapsedRealtime()
            val state=mutableStateOf(model(Snapshot(environment=EnvironmentState.DOWNLOADING,stage="下载 Node.js",
                download=RuntimeDownloadProgress("node","本地测试源",256,1024,64),timing=OperationTiming(now-5000,now))))
            mount(activity,state,Recorder(),false,1f)
            assertEquals("下载，25%",progressNode().stateDescription?.toString())
            click("操作进度")
            assertEquals("当前阶段 25%", progressNode("当前阶段进度").stateDescription?.toString())
            assertTrue(nodes().any { it.text?.contains("百分比只代表当前阶段") == true })
            val before=nodes().first { it.text?.startsWith("已用 ")==true }.text.toString()
            screenshot("progress-known-bytes.png").recycle()
            SystemClock.sleep(1400)
            val after=nodes().first { it.text?.startsWith("已用 ")==true }.text.toString()
            assertNotEquals("clock must keep responding while bytes are unchanged",before,after)
            click("关闭进度详情")
            instrumentation.runOnMainSync { state.value=state.value.copy(snapshot=Snapshot(environment=EnvironmentState.READY),
                transfers=MutableStateFlow(listOf(FileTransferProgress(1,"下载测试文件",2048,-1,OperationTiming(now,now)),
                    FileTransferProgress(2,"正在准备导出文件",0,-1,OperationTiming(now,now))))) }
            find("操作进度");assertEquals("传输中",progressNode().stateDescription?.toString())
            click("操作进度");find("正在准备导出文件");find("已传输 2.0 KB · 总大小未知")
            screenshot("progress-unknown-transfers.png").recycle()
            click("关闭进度详情")
            instrumentation.runOnMainSync { state.value=state.value.copy(transfers=MutableStateFlow(emptyList())) }
            SystemClock.sleep(200);assertFalse(nodes().any { matches(it,"操作进度") })
        } finally { cleanup(activity) }
    }

    @Test fun quietProgressWarnsWithoutPretendingSuccessAtDarkLargeFont() {
        val activity=launch();cancelSourceTests()
        try {
            val now=SystemClock.elapsedRealtime()
            val state=mutableStateOf(model(Snapshot(environment=EnvironmentState.INSTALLING,update=UpdateState.STAGING,
                stage="解析 DSH 依赖",timing=OperationTiming(now-180_000,now-90_000))))
            mount(activity,state,Recorder(),true,2f)
            find("操作进度")
            click("操作进度")
            // 依赖解析没有下载总量，检查真实的不定进度。百分比说明属于有下载进度的场景。
            assertEquals("进行中，未提供可信总量", progressNode("当前阶段进度").stateDescription?.toString())
            assertTrue(nodes().any { it.text?.contains("没有新进展")==true })
            screenshot("progress-quiet-dark-font200.png").recycle()
            assertFalse(nodes().any { it.text?.contains("百分比只代表当前阶段") == true })
            click("关闭进度详情")
        } finally { cleanup(activity) }
    }

    @Test fun toolApprovalShowsDecisionBeforeDetailsAndResetsWhenArgumentsChange() {
        val activity = launch()
        cancelSourceTests()
        try {
            val command = mutableStateOf("pwd")
            val replies = java.util.concurrent.CopyOnWriteArrayList<Triple<String, DshApprovalOutcome, Boolean>>()
            instrumentation.runOnMainSync {
                activity.setContent {
                    TanukiTheme {
                        val reason = "演示说明".repeat(300)
                        val args = """{"command":"${command.value}","sandbox_permissions":"danger-full-access","justification":"$reason"}"""
                        val pending = DshPendingApproval(
                            DshApprovalRequest("fixture", "session", "bash", callId = "tool", reason = reason),
                            arguments = args, risk = DshApprovalRisk.assess("bash", args)
                        )
                        DshApprovalSheet(
                            visible = true, onDismiss = {},
                            state = DshApprovalState(ready = true, connected = true, pending = listOf(pending)),
                            sessionId = "session", sessionTitle = "合成审批",
                            onAnswer = { id, outcome, keep -> replies.add(Triple(id, outcome, keep)) },
                            onRetry = {}, onClearRemembered = {}
                        )
                    }
                }
            }
            awaitUiFrame()
            // 首次连接 UiAutomation 与弹窗动画异步完成。只读等待首屏，不调用会自动滚动的 find。
            val labels = listOf("pwd", "拒绝", "允许一次", "查看原因和参数")
            val deadline = SystemClock.elapsedRealtime() + 8_000
            var first: List<AccessibilityNodeInfo>
            do {
                SystemClock.sleep(100)
                first = nodes().filter { it.isVisibleToUser }
            } while (labels.any { label -> first.none { matches(it, label) } } &&
                SystemClock.elapsedRealtime() < deadline)
            for (label in labels) {
                assertTrue("首屏应可见 $label", first.any { matches(it, label) })
            }
            assertFalse(first.any { it.text?.contains("演示说明") == true })
            click("允许一次")
            find("确认允许高风险")
            assertTrue(replies.isEmpty())
            instrumentation.runOnMainSync { command.value = "ls" }
            find("ls")
            find("允许一次")
            click("查看原因和参数")
            find("收起详情")
            assertTrue(nodes().any { it.text?.contains("演示说明") == true })
            click("收起详情")
            click("拒绝")
            awaitUiFrame()
            assertEquals(listOf(Triple("fixture", DshApprovalOutcome.REJECTED, false)), replies.toList())
        } finally { cleanup(activity) }
    }

    @Test fun directSectionsNeverInsertAnExtraSettingsPage() {
        val activity = launch()
        cancelSourceTests()
        try {
            val rec = Recorder()
            mount(activity, mutableStateOf(model()), rec, night = false, fontScale = 1f)
            fromChat("外观入口")
            find("外观与语言")
            click("存储与空间")
            find("项目与备份")
            click("返回上一页")
            find("外观与语言")
            backToChat(activity)
            assertFalse(nodes().any { matches(it, "搜索设置") })
            instrumentation.runOnMainSync { rec.pendingPage.value = PageDestination.REMOTE }
            find("输入电脑地址")
            click("返回上一页")
            find("打开合成抽屉")
            assertFalse(nodes().any { matches(it, "搜索设置") })
            assertTrue(rec.commands.isEmpty())
        } finally { cleanup(activity) }
    }

    @Test fun nativeChatIsDefaultAndSurvivesNavigationAndNotificationReturn() {
        val activity = launch(); cancelSourceTests()
        try {
            val rec = Recorder()
            val state = mutableStateOf(model())
            mount(activity, state, rec, night = false, fontScale = 1f)
            find("合成会话甲")
            assertFalse(nodes().any { matches(it, "主导航栏") || matches(it, "工作台") })
            assertTrue("打开聊天不得自动下载或启动", rec.commands.isEmpty())

            val action = Rect().also(find("合成会话甲")::getBoundsInScreen)
            assertTrue("聊天页底部控件保持可见", visibleFrame(activity).contains(action))
            ScreenTouch(action.exactCenterX(), action.exactCenterY()).use { touch ->
                SystemClock.sleep(60); touch.finish()
            }
            find("合成会话乙")
            fromChat("工作台")
            find("开始准备")
            click("返回聊天")
            find("合成会话乙")
            fromChat("设置")
            click("关于与诊断")
            find("诊断与高级")
            click("返回上一页")
            click("返回聊天")
            find("合成会话乙")
            fromChat("工作台")
            find("开始准备")
            instrumentation.runOnMainSync { rec.pendingPage.value = PageDestination.CHAT }
            find("合成会话乙")
            assertFalse(nodes().any { matches(it, "主导航栏") })
            assertTrue(rec.commands.isEmpty())
        } finally { cleanup(activity) }
    }

    @Test fun reopeningGuideDoesNotReplayRemoteRequest() {
        val activity = launch(); cancelSourceTests()
        val state = mutableStateOf(model())
        val rec = Recorder()
        try {
            rec.pendingPage.value = PageDestination.REMOTE
            mount(activity, state, rec, night = false, fontScale = 1f)
            // 切到远程页不应自动触发附近设备权限，手动连接必须立即可用。
            find("连接电脑")
            find("输入电脑地址")
            instrumentation.runOnMainSync {
                org.junit.Assert.assertNull(rec.pendingPage.value)
                state.value = firstRunModel()
            }
            find("选择运行位置")
            instrumentation.runOnMainSync {
                state.value = model()
                rec.pendingPage.value = PageDestination.CHAT
            }
            find("合成会话甲")
            awaitUiFrame()
            org.junit.Assert.assertNull(rec.pendingPage.value)
            assertFalse(nodes().any { matches(it, "连接电脑") })
        } finally { cleanup(activity) }
    }

    @Test fun filesLastRowStaysTouchableAndReturnsToNativeChat() {
        val activity = launch(); cancelSourceTests()
        var tailShot: Bitmap? = null
        try {
            val state = mutableStateOf(model(snapshot = runningSnapshot()))
            var openedTail = false
            // 只挂载合成列表，验证真实页面槽与尾部避让；不读取工作区或调用模型。
            mount(activity, state, Recorder(), night = false, fontScale = 1f) { modifier, bottomInset ->
                LazyColumn(modifier, contentPadding = PaddingValues(bottom = bottomInset)) {
                    items(40) { index ->
                        Text("合成文件 $index", Modifier.fillMaxWidth().height(64.dp).background(Color.Green)
                            .clickable { openedTail = index == 39 }.padding(16.dp), color = Color.Black)
                    }
                }
            }
            find("合成会话甲")
            fromChat("文件")
            find("合成文件 0")
            val listBounds = Rect().also(nodes().first { it.isScrollable }::getBoundsInScreen)
            assertFalse(nodes().any { matches(it, "主导航栏") })
            assertFalse("The tail must start off screen", nodes().any { matches(it, "合成文件 39") && it.isVisibleToUser })
            find("合成文件 39")
            // 找到末项可能只露出一部分，再向前滚到尾部，让 contentPadding 完全进入视口。
            nodes().firstOrNull { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            awaitUiFrame(); SystemClock.sleep(500)
            val tail = Rect().also(find("合成文件 39")::getBoundsInScreen)
            assertTrue("最后一行应完整出现在文件列表内，行范围 $tail，列表范围 $listBounds",
                listBounds.contains(tail) && visibleFrame(activity).contains(tail) &&
                    tail.height() >= (64 * context.resources.displayMetrics.density).toInt() - 1)
            tailShot = screenshot("files-navigation-tail.png")
            assertTrue("The final row text must actually paint", hasMultipleColors(tailShot!!, tail))
            ScreenTouch(tail.exactCenterX(), tail.exactCenterY()).use { touch ->
                SystemClock.sleep(60); touch.finish()
            }
            instrumentation.runOnMainSync { assertTrue("The exposed final row must accept a real tap", openedTail) }
            backToChat(activity)
            find("合成会话甲")
        } finally { tailShot?.recycle(); cleanup(activity) }
    }

    @Test fun appThemeResourceDrivesWebViewColorSchemeWithoutGlobalChanges() {
        val activity = launch(); cancelSourceTests(); val themed = ArrayList<WebView>()
        try {
            val original = Configuration(activity.resources.configuration)
            for (dark in listOf(false, true)) {
                val view = createThemedWebView(dark); themed += view
                loadHtml(view, THEME_HTML, "window.__hpThemeReady==='hp-theme'")
                assertEquals("Theme.Tanuki must expose prefers-color-scheme=$dark",
                    dark, evalBoolean(view, "matchMedia('(prefers-color-scheme: dark)').matches"))
                assertEquals(if (dark) "rgb(0, 0, 0)" else "rgb(255, 255, 255)",
                    evalString(view, "getComputedStyle(document.body).backgroundColor"))
            }
            val expectedDark = isNight(original)
            assertEquals("theme checks must not mutate the activity configuration",
                expectedDark, isNight(activity.resources.configuration))
        } finally { runCatching { instrumentation.runOnMainSync { themed.forEach { it.destroy() } } }; cleanup(activity) }
    }
    @Test fun guidedDiskFailureOpensStorageSettings() {
        val activity = launch(); cancelSourceTests()
        try {
            val failure = FailureCatalog.describe(FailureInput("ENOSPC", operation = "component-ubuntu"))
            val state = mutableStateOf(model(Snapshot(environment = EnvironmentState.FAILED, error = failure.detail, failure = failure)))
            mount(activity, state, Recorder(), night = false, fontScale = 1f)
            fromChat("工作台")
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
            mount(activity, state, record, night = false, fontScale = 1f)
            fromChat("工作台")
            click("组件与下载设置")
            click("换个版本")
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
            mount(activity, state, Recorder(), night = false, fontScale = 1f)
            fromChat("工作台")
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
        val pendingPage = mutableStateOf<PageDestination?>(null)
        val chatLabel = mutableStateOf("合成会话甲")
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
        private val THEME_HTML = """<!doctype html><html><head><meta charset="utf-8"><style>html,body{margin:0;width:100%;height:100%}body{background-color:rgb(255,255,255)}@media (prefers-color-scheme: dark){body{background-color:rgb(0,0,0)}}</style></head><body><script>window.__hpThemeReady='hp-theme';</script></body></html>"""
    }
}
