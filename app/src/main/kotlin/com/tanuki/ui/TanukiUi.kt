package com.tanuki.ui

import com.tanuki.ui.design.TanukiOutlinedButton as OutlinedButton

import com.tanuki.ui.design.TanukiButton as Button

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tanuki.power.DeviceConditionState
import com.tanuki.runtime.*
import com.tanuki.storage.WorkspaceStorageState
import com.tanuki.update.ApkUpdateCheckState
import com.tanuki.update.DshUpdateCheckState
import com.tanuki.update.Release
import com.tanuki.ui.design.TanukiMotion as TanukiMotionTokens
import com.tanuki.ui.design.TanukiShapeTokens
import com.tanuki.ui.design.TanukiSpace
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale

/** 未持有传输时共用的空流；模型在每次重组时构造，不能为默认值新建实例。 */
private val EMPTY_TRANSFERS: StateFlow<List<FileTransferProgress>> = MutableStateFlow(emptyList())

/** Presentation only. The host owns permissions, confirmations, jobs and WebView lifetime. */
data class TanukiUiModel(
    val snapshot: Snapshot,
    val versions: List<Release>,
    val recentLogs: List<String>,
    val storageUsage: String,
    val deviceInfo: String,
    val backgroundResult: String?,
    val versionName: String,
    val freeBytes: Long,
    val components: ComponentInventory = ComponentInventory(),
    val ubuntuSources: List<RuntimeSource> = emptyList(),
    val nodeSources: List<RuntimeSource> = emptyList(),
    val ubuntuSpeed:SourceSpeedSnapshot=SourceSpeedSnapshot(),
    val nodeSpeed:SourceSpeedSnapshot=SourceSpeedSnapshot(),
    val nodeRequirement:String="",
    val workspaceStorage: WorkspaceStorageState = WorkspaceStorageState(),
    val tools: RequiredToolsStatus = RequiredToolsStatus(),
    val npmSelection: NpmSourceSelection = NpmSourceSelection(),
    val npmSources: List<RuntimeSource> = emptyList(),
    val npmSpeed: SourceSpeedSnapshot = SourceSpeedSnapshot(),
    // 只传递流，不在根组合里 collect：进度更新只重组进度条，不重排整页列表。
    val transfers: StateFlow<List<FileTransferProgress>> = EMPTY_TRANSFERS,
    val liveLogs: kotlinx.coroutines.flow.StateFlow<List<String>>? = null,
    val appUpdate: com.tanuki.update.AppUpdateState = com.tanuki.update.AppUpdateState(),
    val appInstallAllowed: Boolean = false,
    val apkUpdateCheck: ApkUpdateCheckState = ApkUpdateCheckState(),
    val dshUpdateCheck: DshUpdateCheckState = DshUpdateCheckState(),
    val chatNotifications: com.tanuki.notify.ChatNotificationStatus = com.tanuki.notify.ChatNotificationStatus(),
    val fileFullscreen: Boolean = false,
    val remoteHost: RemoteHostConfig? = null,
    val remote: RemoteHostStatus = RemoteHostStatus(),
    val remoteBusy: Boolean = false,
    val remoteMessage: String = "",
    val remoteError: String = "",
    val remotePendingFingerprint: String? = null,
    val remotePendingHost: String = "",
    val remoteProfiles: List<RemoteHostProfile> = emptyList(),
    val remoteActiveProfileId: String? = null,
    val remoteSourceProfileId: String? = null,
    val remoteStage: RemoteConnectionStage? = null,
    val remoteCompletedStages: Set<RemoteConnectionStage> = emptySet(),
    val remoteFailure: RemoteFailureInfo? = null,
    val remoteAttemptSucceeded: Boolean = false,
    val remoteLocalPort: Int? = null,
    val remoteAttemptConfig: RemoteHostConfig? = null,
    val remoteAttemptProfileId: String? = null,
    val remoteCancellableId: Long? = null,
    val remoteAttemptReceipt: Long? = null,
    val cookieReady: Boolean = true,
    val deviceCondition: DeviceConditionState = DeviceConditionState(),
    val earlyStart: Boolean = true,
    /** 首次启动引导；为空表示从未打开过，不显示提示条。 */
    val onboarding: com.tanuki.onboarding.OnboardingPresentation? = null,
    val componentControls: ComponentControls = ComponentControls.UBUNTU_NODE)

data class TanukiUiCallbacks(
    val command: (String) -> Unit,
    val install: (Release) -> Unit,
    val checkUpdates: () -> Unit,
    val checkDshUpdate: () -> Unit = {},
    val importFiles: () -> Unit,
    val measureStorage: () -> Unit,
    val toggleEarlyStart: (Boolean) -> Unit = {},
    val showNotices: () -> Unit,
    val updateWebView: () -> Unit,
    val webViewSettings: () -> Unit,
    val appSettings: () -> Unit,
    val notifications: () -> Unit,
    /** 生产入口继续走确认框与前台服务，并携带失败时的目标版本。 */
    val retryFailure: (FailureRetry) -> Unit = { command(it.command) },
    val selectSource: (RuntimeComponent, String) -> Unit = { _, _ -> },
    val reinstallDsh: (Release) -> Unit = { },
    val repairDshProgram: (Release) -> Unit = { },
    val uninstallDsh: (Release?) -> Unit = { },
    val cacheDsh: (Release) -> Unit = { },
    val loadInstalledDsh: suspend () -> InstalledDshInventory = { InstalledDshInventory() },
    val switchInstalledDsh: (String) -> Unit = { },
    val maintenanceHints: () -> MaintenanceHints = { MaintenanceHints() },
    val uninstallInstalledDsh: (String) -> Unit = { },
    val setFullscreen: (Boolean) -> Unit = { },
    val selectVersion:(RuntimeComponent,String)->Unit={_,_->},
    val testSources:(RuntimeComponent)->Unit={},
    val prepareSources:(RuntimeComponent)->Unit={},
    val cancelSourceTests:(RuntimeComponent)->Unit={},
    val refreshWorkspaceStorage: () -> Unit = {},
    val saveWorkspaceCapacity: suspend (Long?) -> Unit = {},
    val selectNpmSource: (String) -> Unit = {},
    val prepareNpmSources: (String) -> Unit = {},
    val testNpmSources: (String) -> Unit = {},
    val cancelNpmSourceTests: () -> Unit = {},
    val openBrowser: () -> Unit = {},
    val checkAppUpdates: () -> Unit = {},
    val downloadAppUpdate: () -> Unit = {},
    val installAppUpdate: (com.tanuki.update.AppUpdateAsset, () -> Boolean) -> Unit = { _, _ -> },
    val allowAppUpdate: () -> Unit = {},
    val cancelAppUpdate: () -> Unit = {},
    val agentControls: @Composable (Boolean) -> Unit = {},
    val testRemoteHost: (RemoteHostConfig, String?) -> Long? = { _, _ -> null },
    val connectRemoteHost: (RemoteHostConfig, String?) -> Unit = { _, _ -> },
    val confirmRemoteAttempt: (Long) -> Boolean = { false },
    val cancelRemoteAttempt: (Long) -> Boolean = { false },
    val disconnectRemoteHost: () -> Unit = {},
    val stopManagedRemote: (Int) -> Unit = {},
    val forgetRemoteHost: () -> Unit = {},
    val saveRemoteProfile: (String, RemoteHostConfig, String?, Boolean) -> Unit = { _, _, _, _ -> },
    val deleteRemoteProfile: (String) -> Unit = {},
    val connectRemoteProfile: (RemoteHostProfile) -> Unit = {},
    val setDeviceConditionEnabled: (Boolean) -> Unit = {},
    val setLowBatteryThreshold: (Int) -> Unit = {},
    val dshVisible: (Boolean) -> Unit = {},
    val chatNotifications: () -> Unit = {},
    val toggleChatNotifications: (Boolean) -> Unit = {},
    val cancelTransfer: (Long) -> Unit = {},
    /** 打开会话管理并保留当前对话。 */
    val openSessionManager: () -> Unit = {},
    // 首次启动引导：界面只转发用户动作，状态与持久化由 OnboardingController 负责。
    val onboardingContinue: () -> Unit = {},
    val onboardingBack: () -> Unit = {},
    val onboardingSkip: () -> Unit = {},
    val onboardingPrepare: () -> Unit = {},
    val onboardingCancelPrepare: () -> Unit = { command("CANCEL") },
    val onboardingRefreshDevice: () -> Unit = {},
    val onboardingComplete: (com.tanuki.onboarding.OnboardingFinish) -> Unit = {},
    val onboardingOpen: () -> Unit = {},
    val onboardingDismissBanner: () -> Unit = {},
    val computerVerified: () -> Unit = {},
    val forgetChangedHostKey: suspend (HostKeyReview) -> Boolean = { false },
    val backgroundProbeHint: () -> String? = { null },
    val environmentStopped: () -> Boolean = { false },
    val normalModeHint: () -> String? = { null }
)

internal val Snapshot.tanukiBusy: Boolean get() = operationActive
internal val Snapshot.tanukiIdle: Boolean get() = !tanukiBusy &&
    service in setOf(ServiceState.STOPPED, ServiceState.FAILED, ServiceState.INTERRUPTED)
internal enum class TanukiGlyph { Home, Terminal, Layers, Settings, Folder, File, Browser, Back, Refresh, Stop, Chevron, Download, Expand, Contract, Desktop, Scan, Paste, Photo }

/** 宿主只保留最近一次尚未处理的请求，避免退出引导时重新跳到旧页面。 */
enum class PageDestination { WORKSPACE, CHAT, FILES, BROWSER, REMOTE, APP_UPDATE, MAINTENANCE }

/** 同一设置页只入栈一次。子页面相互跳转时回到已存在的那一层。 */
internal fun nextSettingsPath(path: List<String>, section: String): ArrayList<String> {
    val index = path.indexOf(section)
    return ArrayList(if (index < 0) path + section else path.take(index + 1))
}

@Composable
fun TanukiUi(model: TanukiUiModel, callbacks: TanukiUiCallbacks,
             filesPage: @Composable (Modifier, Dp) -> Unit = { _, _ -> },
             agentBrowserPage: @Composable (Modifier, Boolean, (Boolean) -> Unit, (() -> Unit)?, Dp) -> Unit = { _, _, _, _, _ -> },
             nativeDshPage: @Composable (Modifier, (String) -> Unit) -> Unit = { _, _ -> },
             pendingPage: PageDestination? = null,
             onPageOpened: (PageDestination) -> Unit = {},
             browserControl: BrowserControlUiState = BrowserControlUiState()) {
    // 首次启动引导占据整屏；此时不创建导航与 WebView 相关的页面状态。
    val onboarding = model.onboarding
    if (onboarding?.open == true) {
        OnboardingScreen(
            presentation = onboarding,
            snapshot = model.snapshot,
            conversationReady = model.cookieReady,
            components = model.components,
            tools = model.tools,
            onCommand = callbacks.command,
            onContinue = callbacks.onboardingContinue,
            onBack = callbacks.onboardingBack,
            onSkip = callbacks.onboardingSkip,
            onPrepare = callbacks.onboardingPrepare,
            onCancelPrepare = callbacks.onboardingCancelPrepare,
            onRefreshDevice = callbacks.onboardingRefreshDevice,
            onComplete = callbacks.onboardingComplete,
        )
        return
    }
    // 会话抽屉是唯一主入口。子页沿用原有编号，便于恢复文件和浏览器状态。
    var tab by rememberSaveable(key = "douya-navigation") { mutableIntStateOf(1) }
    val pageStates = rememberSaveableStateHolder()
    var browserFullscreen by rememberSaveable { mutableStateOf(false) }
    var settingsReturn by rememberSaveable { mutableIntStateOf(1) }
    // 仅显式打开原生设置目录时保留空标题。直接入口返回实际来源，避免多出一套设置首页。
    var sections by rememberSaveable { mutableStateOf<List<String>>(emptyList()) }
    val settingsSection = sections.lastOrNull()?.ifEmpty { null }
    var query by rememberSaveable { mutableStateOf("") }
    var searchTarget by rememberSaveable { mutableStateOf<String?>(null) }
    fun navigate(index: Int) {
        if (index == 3) callbacks.openBrowser()
        if (index == 4 || tab == 4) {
            settingsReturn = 1
            sections = emptyList()
            searchTarget = null
            query = ""
        }
        tab = index
    }
    LaunchedEffect(tab) { callbacks.dshVisible(tab == 1) }
    DisposableEffect(Unit) { onDispose { callbacks.dshVisible(false) } }
    val s = model.snapshot
    val activeFullscreen = (browserFullscreen && tab == 3) || (model.fileFullscreen && tab == 2)
    LaunchedEffect(activeFullscreen) { callbacks.setFullscreen(activeFullscreen) }
    DisposableEffect(Unit) { onDispose { callbacks.setFullscreen(false) } }
    fun openSection(section: String? = null) {
        if (tab != 4) {
            val previous = tab
            navigate(4)
            settingsReturn = previous
        }
        sections = nextSettingsPath(sections, section.orEmpty())
        searchTarget = null
    }
    fun openSettings() = openSection()
    fun openStorageSettings() = openSection("存储与空间")
    fun settingsBack() {
        when {
            sections.size > 1 -> {
                sections = sections.dropLast(1)
                searchTarget = null
            }
            settingsSection == null && query.isNotEmpty() -> query = ""
            else -> navigate(settingsReturn)
        }
    }
    LaunchedEffect(pendingPage) {
        val destination = pendingPage ?: return@LaunchedEffect
        when (destination) {
            PageDestination.WORKSPACE -> navigate(0)
            PageDestination.CHAT -> navigate(1)
            PageDestination.FILES -> navigate(2)
            PageDestination.BROWSER -> navigate(3)
            PageDestination.REMOTE -> openSection("远程主机")
            PageDestination.APP_UPDATE -> openSection("应用更新")
            PageDestination.MAINTENANCE -> openSection("组件维护与诊断")
        }
        onPageOpened(destination)
    }

    // 全局错误条只认一份统一模型；运行失败优先，应用更新失败在其后。
    val runtimeFailure = s.displayFailure()
    val appUpdateFailure = com.tanuki.update.AppUpdateFailure.from(model.appUpdate)
    val activeFailure = runtimeFailure ?: appUpdateFailure
    var dismissedFailureKey by rememberSaveable { mutableStateOf<String?>(null) }
    var failureDetail by remember { mutableStateOf<AppFailure?>(null) }
    LaunchedEffect(activeFailure?.stableKey) { if (activeFailure == null) dismissedFailureKey = null }
    val visibleFailure = activeFailure.afterDismiss(dismissedFailureKey)

    fun runFailureAction(failure: AppFailure, kind: FailureActionKind) {
        if (failure.componentId == "app" && kind == FailureActionKind.RETRY) {
            if (model.appUpdate.candidate != null) callbacks.downloadAppUpdate() else callbacks.checkAppUpdates()
            return
        }
        performFailureAction(failure, kind, callbacks, ::openStorageSettings,
            onViewVersions = { openSection("组件维护与诊断") },
            versionsAvailable = model.versions.isNotEmpty(),
            onSwitchSource = {
                val component = when (failure.componentId) {
                    "ubuntu" -> RuntimeComponent.UBUNTU
                    "node" -> RuntimeComponent.NODE
                    else -> null
                }
                if (component != null) {
                    val sources = if (component == RuntimeComponent.UBUNTU) model.ubuntuSources else model.nodeSources
                    val current = if (component == RuntimeComponent.UBUNTU) model.components.ubuntuSource else model.components.nodeSource
                    val next = sources.firstOrNull { it.id != current } ?: sources.firstOrNull()
                    if (next != null) callbacks.selectSource(component, next.id)
                }
            })
    }
    BackHandler(tab != 1 && tab != 4) {
        if (tab == 3 && activeFullscreen) browserFullscreen = false else navigate(1)
    }
    BackHandler(tab == 4) { settingsBack() }
    val progressEntry: @Composable (Modifier) -> Unit = { modifier ->
        // 聊天页用标题显示连接状态，底部只保留可以取消的准备任务和文件传输。
        if (tab != 1 || !s.preparingComponents) OperationProgressEntry(snapshot = s, transfers = model.transfers,
            showRuntime = tab != 1 || s.service !in setOf(ServiceState.STARTING, ServiceState.STOPPING),
            onCancel = { callbacks.command("CANCEL") }, onCancelTransfer = callbacks.cancelTransfer,
            onRetry = { command ->
                if (command == "OPEN_COMPONENTS") {
                    openSection("组件维护与诊断")
                } else callbacks.command(command)
            }, modifier = modifier.widthIn(max = 360.dp))
    }
    // 页面共用静止背景，浏览器只给地址栏与空白页着色，网页自行绘制。
    Scaffold(modifier = Modifier.fillMaxSize().workbenchBackground(),
        containerColor = Color.Transparent,
        contentWindowInsets = if (activeFullscreen) WindowInsets(0, 0, 0, 0) else ScaffoldDefaults.contentWindowInsets,
        topBar = {
            Column {
                if (tab == 0 || tab == 4) TanukiHeader(
                    title = if (tab != 4) "工作台" else when (settingsSection) {
                        "远程主机" -> "连接电脑"
                        else -> settingsSection ?: "设置"
                    },
                    nested = tab == 4 && (settingsSection != null || settingsReturn != 1),
                    back = { if (tab == 4) settingsBack() else navigate(1) },
                ) {
                    if (tab == 0 && s.service in setOf(ServiceState.STARTING, ServiceState.RUNNING))
                        StopButton(callbacks, true)
                }
                if (browserControl.requestPending && tab != 3) Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                ) {
                    Row(Modifier.fillMaxWidth().then(if (tab == 1 || tab == 2) Modifier.statusBarsPadding() else Modifier).padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("浏览器有待处理请求", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                        TextButton(onClick = { navigate(3) }) { Text("查看请求") }
                    }
                }
                visibleFailure?.takeUnless {
                    tab == 1 && it.domain == FailureDomain.RUNTIME &&
                        s.service in setOf(ServiceState.STARTING, ServiceState.STOPPING)
                }?.let { failure ->
                    GlobalFailureBar(
                        failure = failure,
                        onOpen = { failureDetail = failure },
                        onDismiss = { dismissedFailureKey = failure.stableKey },
                        modifier = when {
                            tab == 3 && activeFullscreen -> Modifier.displayCutoutPadding().statusBarsPadding()
                            tab == 3 || (tab in 1..2 && !browserControl.requestPending) -> Modifier.statusBarsPadding()
                            else -> Modifier
                        }
                    )
                }
            }
        }) { padding ->
        // 外壳统一预留系统栏，子页不重复叠加同一 inset。
        val bottomInset = 0.dp
        val pageModifier = Modifier.fillMaxSize()
            .padding(padding)
            .consumeWindowInsets(padding)
            // Flutter 保持固定绘制表面大小，自行避让输入法。其他原生页面仍由 Compose 避让。
            .then(if (tab == 1) Modifier else Modifier.imePadding())
        Box(Modifier.fillMaxSize()) {
            TanukiPageTransitionHost(
                target = TanukiPageRoute(tab, settingsSection.takeIf { tab == 4 }),
                navigation = ::tanukiPageNavigation,
                modifier = pageModifier,
                fixedSurface = tab == 1 || tab == 3,
            ) { pageContentModifier ->
                when (tab) {
                    1 -> nativeDshPage(pageContentModifier) { destination ->
                        when (destination) {
                            "workspace" -> navigate(0)
                            "files" -> navigate(2)
                            "openBrowser" -> navigate(3)
                            "settings" -> openSettings()
                            "storage" -> openStorageSettings()
                            "backups" -> openSection("项目与备份")
                            "maintenance" -> openSection("组件维护与诊断")
                            "notifications" -> openSection("通知与后台")
                            "appearance" -> openSection("外观与语言")
                            "appUpdate" -> openSection("应用更新")
                            "browserPrefs" -> openSection("浏览器设置")
                            "diagnostics" -> openSection("关于与诊断")
                        }
                    }
                    2 -> pageStates.SaveableStateProvider("files") {
                        CompositionLocalProvider(LocalFileOperationOverlay provides FileOperationOverlay(s, progressEntry)) {
                            filesPage(pageContentModifier, bottomInset)
                        }
                    }
                    3 -> pageStates.SaveableStateProvider("browser") {
                        agentBrowserPage(pageContentModifier, browserFullscreen, { browserFullscreen = it }, { openSection("浏览器设置") }, bottomInset)
                    }
                    else -> pageStates.SaveableStateProvider("content-$tab-${settingsSection.takeIf { tab == 4 }}") {
                        val bottomSpace = 32.dp + bottomInset
                        Box(pageContentModifier) {
                            // 远程页自带滚动与下拉刷新；放进外层 verticalScroll 会嵌套滚动并让手势失效。
                            if (tab == 4 && settingsSection == "远程主机") {
                                Box(Modifier.align(Alignment.TopCenter).widthIn(max = 760.dp).fillMaxSize()) {
                                    RemoteHostSettingsPage(model, callbacks, bottomInset) {
                                        callbacks.computerVerified()
                                        navigate(1)
                                    }
                                }
                            } else {
                                Column(Modifier.align(Alignment.TopCenter).widthIn(max = 760.dp).fillMaxSize()
                                    .verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = bottomSpace),
                                    verticalArrangement = Arrangement.spacedBy(16.dp)) {
                                    if (tab == 0) {
                                        model.onboarding?.banner?.let { banner ->
                                            OnboardingBannerCard(
                                                banner = banner,
                                                onOpen = callbacks.onboardingOpen,
                                                onDismiss = callbacks.onboardingDismissBanner,
                                            )
                                        }
                                        SetupOverview(model, callbacks, openDsh = { navigate(1) },
                                            onOpenStorage = ::openStorageSettings, onOpenHosts = { openSection("远程主机") })
                                    }
                                    else SettingsPage(model, callbacks, settingsSection, ::openStorageSettings,
                                        query, { query = it }, SettingsTarget.fromSavedName(searchTarget),
                                        onSearch = { target ->
                                            openSection(target.section)
                                            searchTarget = target.name
                                        }, select = { openSection(it) })
                                }
                            }
                        }
                    }
                }
            }
            // 文件页的唯一宿主按查看器高度定位；其他页面由外壳统一定位。
            if (tab != 2) progressEntry(Modifier.align(Alignment.BottomCenter)
                .padding(padding).consumeWindowInsets(padding).imePadding()
                .padding(horizontal = 24.dp)
                .padding(bottom = FileViewerLayout.FloatingGap))
        }
    }
    val shownFailure = failureDetail
    FailureDetailSheet(
        failure = shownFailure,
        versionName = model.versionName,
        onAction = { kind -> shownFailure?.let { runFailureAction(it, kind) } },
        onDismiss = { failureDetail = null }
    )
}

@Composable
internal fun TanukiHeader(
    title: String, nested: Boolean, back: () -> Unit,
    description: String = if (nested) "返回上一页" else "返回聊天",
    actions: @Composable RowScope.() -> Unit = {}
) {
    Box(Modifier.statusBarsPadding().fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 4.dp)) {
        IconButton(onClick = back, modifier = Modifier.align(Alignment.CenterStart)) {
            TanukiIcon(TanukiGlyph.Back, description)
        }
        Text(
            title, modifier = Modifier.align(Alignment.Center).padding(horizontal = 60.dp),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold, maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
        )
        Row(Modifier.align(Alignment.CenterEnd), verticalAlignment = Alignment.CenterVertically, content = actions)
    }
}

@Composable
internal fun OperationCard(s: Snapshot, c: TanukiUiCallbacks, onOpenStorage: () -> Unit = {}) {
    // 组件卡、更新卡和运行恢复卡各自负责对应错误；这里只收留没有专属位置的失败。
    val failure = s.displayFailure()?.takeIf {
        s.failure == null || it.componentId !in setOf("ubuntu", "node", "dsh", "app") || it.domain == FailureDomain.FILE || it.domain == FailureDomain.UNKNOWN
    } ?: return
    InlineFailureBlock(
        failure = failure,
        onAction = { kind ->
            performFailureAction(failure, kind, c, onOpenStorage, c.checkUpdates, versionsAvailable = false)
        }
    )
}

/** 组件卡错误动作：重试、换源、清理与查看存储都落到现有入口。 */
private fun componentFailureAction(
    failure: AppFailure,
    component: RuntimeComponent,
    sources: List<RuntimeSource>,
    currentSource: String,
    c: TanukiUiCallbacks,
    onOpenStorage: () -> Unit,
    onViewVersions: () -> Unit
): (FailureActionKind) -> Unit = { kind ->
    performFailureAction(failure, kind, c, onOpenStorage, onViewVersions,
        onSwitchSource = {
            // 选一个不是当前源的镜像；切源后仍由用户点安装，避免静默重装。
            val next = sources.firstOrNull { it.id != currentSource } ?: sources.firstOrNull()
            if (next != null) c.selectSource(component, next.id)
        })
}

private val DSH_VERSION = Regex("""[0-9]+\.[0-9]+\.[0-9]+.*""")

@Composable
internal fun EnvironmentSection(model: TanukiUiModel, c: TanukiUiCallbacks, guideStep:Int?=null, onOpenStorage: () -> Unit = {}) {
    val s = model.snapshot
    val comps = model.components
    val guided=guideStep!=null
    val automatic=ComponentSourceOption("auto","自动择优","先测速再使用最快可用源，下载失败后自动换源")
    var showVersions by rememberSaveable { mutableStateOf(false) }
    var ubuntuVersionRequest by remember { mutableIntStateOf(0) }
    var nodeVersionRequest by remember { mutableIntStateOf(0) }
    var showInstalledDsh by rememberSaveable { mutableStateOf(false) }
    var selectedVersion by rememberSaveable { mutableStateOf<String?>(null) }
    val selected = model.versions.firstOrNull { it.version == selectedVersion }
        ?: model.versions.firstOrNull { it.version == s.dsh }
        ?: model.versions.firstOrNull { it.version == RuntimeManager.DSH }
        ?: model.versions.firstOrNull { it.version == s.candidate } ?: model.versions.firstOrNull()
    val actionsEnabled = s.tanukiIdle && !s.update.protectsData
    val controls = model.componentControls
    val activeFailure = s.displayFailure()
    val ubuntuFailure = activeFailure?.takeIf { it.componentId == "ubuntu" }
    val nodeFailure = activeFailure?.takeIf { it.componentId == "node" }
    val dshFailure = activeFailure?.takeIf { it.componentId == "dsh" }
    val download = s.download
    val ubuntuProgress = download?.takeIf { it.component.equals("ubuntu", ignoreCase = true) }
        ?.let { ComponentProgressModel(s.stage, it.source, it.received, it.total, it.bytesPerSecond,it.reused) }
    val nodeProgress = download?.takeIf { it.component.equals("node", ignoreCase = true) }
        ?.let { ComponentProgressModel(s.stage, it.source, it.received, it.total, it.bytesPerSecond,it.reused) }

    val currentVersion = comps.repairableDsh ?: s.dsh.takeIf { it.matches(DSH_VERSION) }
    val currentRelease = model.versions.firstOrNull { it.version == currentVersion }
    val dshSwitching = (s.versionActivity ?: s.update) in setOf(UpdateState.STAGING, UpdateState.TESTING, UpdateState.BACKUP, UpdateState.SWITCHING)
    Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
    if(!guided)Text("运行组件",Modifier.padding(start=16.dp),style=MaterialTheme.typography.labelLarge,color=MaterialTheme.colorScheme.onSurfaceVariant)
    Surface(
        shape=MaterialTheme.shapes.extraLarge,
        color=if(guided)Color.Transparent else MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
    Column {
    if (guided && ((guideStep == 0 && controls.ubuntu.isEmpty()) || (guideStep == 1 && controls.node.isEmpty()))) {
        Text("当前运行方式不提供此组件的单独维护，请返回准备页面检查基础环境。")
    }
    if ((guideStep == null || guideStep == 0) && controls.ubuntu.isNotEmpty()) RuntimeComponentCard(
        model = RuntimeComponentCardModel(
            id = "ubuntu", title = "Ubuntu Base", version = if(comps.ubuntuInstalled)comps.ubuntuVersion else "未安装",
            installed = comps.ubuntuInstalled, sources = listOf(automatic)+model.ubuntuSources.map { ComponentSourceOption(it.id, it.title, it.detail) },
            selectedSource = if(comps.ubuntuAutomatic)"auto" else comps.ubuntuSource, actionsEnabled = actionsEnabled, canInstall = true,
            dependencyHint = "官方 ARM64 精简基础镜像，不含桌面；Node、DSH、项目和配置独立保留",
            progress = ubuntuProgress, operations = controls.ubuntu,
            versions=RuntimeCatalog.ubuntu.map { ComponentVersionOption(it.version,"Ubuntu Base ${it.version} LTS","ARM64 · ${it.size/(1024*1024)} MB · 精简基础镜像") },
            selectedVersion=comps.selectedUbuntuVersion,guided=guided,failure=ubuntuFailure,
            incomplete = comps.incompleteUbuntu,
            selectionNotice = if (comps.incompleteUbuntu) UBUNTU_REPAIR_NOTICE else ""),
        onSource = { id -> c.selectSource(RuntimeComponent.UBUNTU, id) },
        onInstall = { c.command("UBUNTU_INSTALL") },
        onReinstall = { c.command("UBUNTU_REINSTALL") },
        onUninstall = { c.command("UBUNTU_UNINSTALL") },
        onCancel = { c.command("CANCEL") }, cancelBatch = s.cancelBatch,
        versionPickerRequest = ubuntuVersionRequest,
        onVersion={ c.selectVersion(RuntimeComponent.UBUNTU,it) },
        onFailureAction = ubuntuFailure?.let { failure ->
            componentFailureAction(failure, RuntimeComponent.UBUNTU, model.ubuntuSources, comps.ubuntuSource, c, onOpenStorage) { ubuntuVersionRequest++ }
        } ?: {},
        sourceControls={ SourceSpeedControls("Ubuntu",model.ubuntuSources.map { ComponentSourceOption(it.id,it.title,it.detail) },comps.ubuntuSource,
            model.ubuntuSpeed,actionsEnabled,!s.tanukiBusy && !model.nodeSpeed.running,
            {c.testSources(RuntimeComponent.UBUNTU)},{c.cancelSourceTests(RuntimeComponent.UBUNTU)},{c.selectSource(RuntimeComponent.UBUNTU,it)},automatic=comps.ubuntuAutomatic,
            probeKey=comps.selectedUbuntuVersion,onPrepare={c.prepareSources(RuntimeComponent.UBUNTU)}) })
    if (!guided && controls.ubuntu.isNotEmpty() && controls.node.isNotEmpty())
        HorizontalDivider(Modifier.padding(horizontal=16.dp),color=MaterialTheme.colorScheme.outlineVariant)
    if ((guideStep == null || guideStep == 1) && controls.node.isNotEmpty()) RuntimeComponentCard(
        model = RuntimeComponentCardModel(
            id = "node", title = "Node.js", version = if(comps.nodeInstalled)comps.nodeVersion else "未安装",
            installed = comps.nodeInstalled, sources = listOf(automatic)+model.nodeSources.map { ComponentSourceOption(it.id, it.title, it.detail) },
            selectedSource = if(comps.nodeAutomatic)"auto" else comps.nodeSource, actionsEnabled = actionsEnabled, canInstall = !controls.nodeRequiresUbuntu || comps.ubuntuInstalled,
            dependencyHint = if (controls.nodeRequiresUbuntu && !comps.ubuntuInstalled) "请先安装 Ubuntu 才能安装 Node；已安装 Node 可独立卸载" else "",
            progress = nodeProgress, operations = controls.node,
            versions=RuntimeCatalog.node.map { ComponentVersionOption(it.version,"v${it.version}${if(it.lts) " · LTS" else " · 非 LTS"}","ARM64 · ${it.size/(1024*1024)} MB") },
            selectedVersion=comps.selectedNodeVersion,guided=guided,failure=nodeFailure,
            incomplete = comps.incompleteNode,
            selectionNotice=if(comps.incompleteNode)"检测到不完整的 Node.js。建议先在运行环境页尝试修复，重新安装会替换整个 Node.js 目录。"
            else if(model.nodeRequirement.isBlank())"安装前验证 Node.js 和 npm。" else "当前 DSH 要求 Node.js ${model.nodeRequirement}。"),
        onSource = { id -> c.selectSource(RuntimeComponent.NODE, id) },
        onInstall = { c.command("NODE_INSTALL") },
        onReinstall = { c.command("NODE_REINSTALL") },
        onUninstall = { c.command("NODE_UNINSTALL") },
        onCancel = { c.command("CANCEL") }, cancelBatch = s.cancelBatch,
        versionPickerRequest = nodeVersionRequest,
        onVersion={ c.selectVersion(RuntimeComponent.NODE,it) },
        onFailureAction = nodeFailure?.let { failure ->
            componentFailureAction(failure, RuntimeComponent.NODE, model.nodeSources, comps.nodeSource, c, onOpenStorage) { nodeVersionRequest++ }
        } ?: {},
        sourceControls={ SourceSpeedControls("Node.js",model.nodeSources.map { ComponentSourceOption(it.id,it.title,it.detail) },comps.nodeSource,
            model.nodeSpeed,actionsEnabled,!s.tanukiBusy && !model.ubuntuSpeed.running,
            {c.testSources(RuntimeComponent.NODE)},{c.cancelSourceTests(RuntimeComponent.NODE)},{c.selectSource(RuntimeComponent.NODE,it)},automatic=comps.nodeAutomatic,
            probeKey=comps.selectedNodeVersion,onPrepare={c.prepareSources(RuntimeComponent.NODE)}) })

    if (!guided && (controls.ubuntu.isNotEmpty() || controls.node.isNotEmpty()))
        HorizontalDivider(Modifier.padding(horizontal=16.dp),color=MaterialTheme.colorScheme.outlineVariant)
    val dshSummary = buildString {
        append(when {
            comps.dshInstalled -> s.dsh
            comps.repairableDsh != null -> "${comps.repairableDsh} · 可修复"
            else -> "按需安装"
        })
        model.dshUpdateCheck.badgeText()?.let { append(" · $it") }
    }
    if(guideStep==null || guideStep==3)ComponentDisclosure("DSH",dshSummary,comps.dshInstalled,dshSwitching,guided=guided,
        failure=dshFailure,
        onFailureAction={ kind ->
            val failure=dshFailure
            if (failure != null) performFailureAction(failure, kind, c, onOpenStorage,
                onViewVersions = { showVersions = true }, versionsAvailable = model.versions.isNotEmpty())
        }) {
        val dshProgress=download?.takeIf { it.component.equals("dsh",ignoreCase=true) }
        if(dshProgress!=null) {
            ComponentDownloadProgress(ComponentProgressModel(s.stage,dshProgress.source,dshProgress.received,dshProgress.total,dshProgress.bytesPerSecond,dshProgress.reused))
        } else if (dshSwitching) {
            Text(s.stage, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Caption("解析、校验与安装无法准确估算总量；上方显示耗时和当前进展。")
        }
        DshUpdateStatus(model.dshUpdateCheck, c.checkDshUpdate)
        if (s.update == UpdateState.RESTORED_PENDING_CHECK) {
            Caption("数据已恢复。请正常启动 DSH 完成检查，再切换或卸载版本。")
        }
        if (s.update == UpdateState.AVAILABLE && s.service == ServiceState.RUNNING && s.candidate.isNotBlank()) {
            Caption("DSH ${s.candidate} 已发布。本机停止且没有任务后自动升级。")
            TextButton(onClick = { c.command("STOP") }) { Text("确认任务已完成并停止服务") }
        }
        SourceSpeedControls("DSH 依赖",model.npmSources.map { ComponentSourceOption(it.id,it.title,it.detail) },model.npmSelection.id,
            model.npmSpeed,actionsEnabled,!s.tanukiBusy && !model.ubuntuSpeed.running && !model.nodeSpeed.running,
            {c.testNpmSources(selected?.version ?: RuntimeManager.DSH)},c.cancelNpmSourceTests,c.selectNpmSource,
            automatic=model.npmSelection.automatic,probeKey=selected?.version ?: RuntimeManager.DSH,
            onPrepare={c.prepareNpmSources(selected?.version ?: RuntimeManager.DSH)})
        Caption("依赖归档自动选源，失败时换源；版本与校验信息仍来自 npm 官方。")
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp),verticalAlignment=Alignment.CenterVertically) {
            Button(onClick={if(model.versions.isEmpty())c.checkUpdates() else showVersions=true},enabled=!s.tanukiBusy,
                modifier=Modifier.weight(1f).heightIn(min=48.dp),shape=MaterialTheme.shapes.medium) {
                Text(if(model.versions.isEmpty())"获取官方版本" else "选择版本安装")
            }
            TextButton(onClick=c.checkUpdates,enabled=!s.tanukiBusy,modifier=Modifier.heightIn(min=48.dp)) { Text("刷新版本列表") }
        }
        // 已安装清单与“官方发布列表”分开：前者管理本机程序，后者负责下载/安装。
        OutlinedButton(onClick={showInstalledDsh=true},enabled=!s.tanukiBusy,
            modifier=Modifier.fillMaxWidth().heightIn(min=48.dp),shape=MaterialTheme.shapes.medium) {
            Text("已安装版本（${comps.installedDshVersions.size}）")
        }
        if(comps.repairableDsh != null && !guided) {
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp),verticalAlignment=Alignment.CenterVertically) {
                val repairOnly = s.update.protectsData
                OutlinedButton(onClick={currentRelease?.let(if (repairOnly) c.repairDshProgram else c.reinstallDsh)},
                    enabled=currentRelease!=null && s.tanukiIdle && comps.ubuntuInstalled && comps.nodeInstalled,
                    modifier=Modifier.weight(1f).heightIn(min=48.dp), shape=MaterialTheme.shapes.medium) {
                    Text(if (repairOnly) "仅修复同版程序" else "重新安装")
                }
                // 当前使用版本禁止卸载；多余版本统一在“已安装版本”中管理。
                TextButton(onClick={showInstalledDsh=true},enabled=s.tanukiIdle,modifier=Modifier.heightIn(min=48.dp)) { Text("管理版本") }
            }
            if(currentRelease==null)Caption(if(model.versions.isEmpty())"重新安装前请先获取官方版本列表。"
                else "官方列表缺少当前版本，请选择更新的版本。")
        }
        if(!guided)TanukiDetails("更新与恢复") {
            Fact("更新状态",s.update.label)
            if(s.candidate.isNotBlank())Fact("官方候选",s.candidate)
            Caption("选择官方发布后确认安装；切换数据版本前会执行检查并保留匹配快照。")
            if(s.update==UpdateState.RECOVERY_REQUIRED) {
                val stopped = c.environmentStopped()
                ActionRow("检查并保留当前版本", if (stopped) DSH_ENVIRONMENT_STOPPED else "不自动回滚项目",
                    enabled = s.tanukiIdle && !stopped) { c.command("RESUME_UPDATE") }
            }
            ActionRow("恢复匹配快照","恢复程序、配置和会话；项目不回滚",enabled=s.tanukiIdle) { c.command("RESTORE") }
        }
    }
    }
    }
    }

    if (showVersions) AlertDialog(onDismissRequest = { showVersions = false },
        title = { Text("选择 DSH 版本") },
        text = {
            Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
            LazyColumn(Modifier.weight(1f,fill=false).heightIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(model.versions, key = { it.version }) { release ->
                    Row(Modifier.fillMaxWidth().selectable(selected = selected?.version == release.version, role = Role.RadioButton,
                        onClick = { selectedVersion = release.version }).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = selected?.version == release.version, onClick = null)
                        Column(Modifier.padding(start = 12.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(release.version, style = MaterialTheme.typography.titleMedium)
                                if (release.version == currentVersion) StatusPill("当前", true)
                                if (release.version in comps.installedDshVersions) StatusPill("已安装", false)
                            }
                            Caption(if (release.verified) "已通过本机启动检查（历史记录）" else "尚未通过本机启动检查")
                        }
                    }
                }
                item {
                    selected?.let { release ->
                        TanukiDetails("所选版本详情 · ${release.version}") {
                            Caption("Node.js 要求：${release.node}")
                            Caption(release.notes)
                            SelectableCopy("来源：${release.source}\n完整性：${release.integrity}")
                            Caption("安装备用只保存程序，不切换当前数据。较旧版本需先恢复匹配的数据快照才能使用。")
                            Caption("验证记录不代表所有模型与数据迁移均兼容。")
                        }
                    }
                }
            }
            OutlinedButton(enabled=selected!=null && s.tanukiIdle && comps.ubuntuInstalled && comps.nodeInstalled,
                modifier=Modifier.fillMaxWidth().heightIn(min=48.dp),onClick={selected?.let(c.cacheDsh);showVersions=false}) { Text("安装为备用程序") }
            if(selected!=null && selected.version in comps.installedDshVersions && selected.version != s.dsh) {
                TextButton(enabled=actionsEnabled,modifier=Modifier.fillMaxWidth().heightIn(min=48.dp),
                    onClick={c.uninstallDsh(selected);showVersions=false}) { Text("卸载该备用版本") }
            }
            if(selected!=null && selected.version == s.dsh && selected.version in comps.installedDshVersions) {
                Caption("当前使用版本不能卸载；如需清理请先在“已安装版本”中切换到其他版本。")
            }
            }
        },
        confirmButton = {
            Row {
                TextButton(enabled = selected != null && s.tanukiIdle && comps.ubuntuInstalled && comps.nodeInstalled &&
                    !s.update.protectsData,
                    onClick = { selected?.let(c.install); showVersions = false }) { Text("安装并使用") }
            }
        },
        dismissButton = { TextButton(onClick = { showVersions = false }) { Text("取消") } })
    if(showInstalledDsh) DshVersionManagerDialog(
        activeVersion = s.dsh,
        idle = s.tanukiIdle && !s.update.protectsData,
        inventoryKey = comps.installedDshVersions,
        load = c.loadInstalledDsh,
        onSwitch = c.switchInstalledDsh,
        switchHint = c.maintenanceHints().switchDsh,
        onUninstall = c.uninstallInstalledDsh,
        onDismiss = { showInstalledDsh = false })
    if(!guided)TanukiCard {
        TanukiDetails("来源与完整性") {
            val ubuntu=RuntimeCatalog.find(RuntimeComponent.UBUNTU,comps.selectedUbuntuVersion)!!
            val node=RuntimeCatalog.find(RuntimeComponent.NODE,comps.selectedNodeVersion)!!
            Caption("Ubuntu、Node.js 与 DSH 分层安装；Ubuntu 镜像和 Node.js 版本按官方 SHA-256 校验，所有下载源必须提供相同文件。")
            SelectableCopy("Ubuntu ${ubuntu.version} SHA-256：${ubuntu.sha256}\nNode.js ${node.version} SHA-256：${node.sha256}")
            Caption("Ubuntu 附加工具由签名 apt 软件源补齐；PRoot 不提供恶意代码隔离。")
            OutlinedButton(onClick={c.command("BASE")},enabled=actionsEnabled,modifier=Modifier.heightIn(min=48.dp)) { Text("验证 Ubuntu 基础启动") }
        }
        HorizontalDivider(color=MaterialTheme.colorScheme.outlineVariant)
        TanukiDetails("运行诊断") {
        Fact("助手", s.service.label)
        Fact("本机 Web 健康", if (s.webHealthy) "就绪" else "未就绪")
        Fact("对话连接", if (model.cookieReady && (s.webHealthy || s.remote.connected)) "可连接" else "未连接")
        Fact("健康检查", s.health.label)
        Fact("DSH 沙箱探测", s.confinement.label)
        Fact("启动模式", s.recovery.mode.label)
        s.recovery.lastFailure?.let {
            Fact("最近失败", FailureCatalog.fromRuntimeFailure(it, s.recovery, s.error, s.recovery.lastFailureAtMillis).reason)
        }
        Caption("模型上下文会发送至你选择的 API 服务商。工具执行在 DSH 中逐次确认；停止后的任务不会自动重放。")
        val stopped = c.environmentStopped()
        ActionRow("重启 DSH", if (stopped) DSH_ENVIRONMENT_STOPPED else "可能中断当前任务",
            enabled = !stopped && s.dsh.matches(DshVersions.VERSION) && s.environment == EnvironmentState.READY && !s.tanukiBusy && s.update != UpdateState.RECOVERY_REQUIRED) { c.command("RESTART") }
        val healthHint = c.maintenanceHints().health
        ActionRow("固定健康检查", healthHint, enabled = healthHint == null && s.tanukiIdle &&
            s.environment == EnvironmentState.READY) { c.command("HEALTH") }
        val probeHint = c.backgroundProbeHint()
        ActionRow("一分钟后台自检", probeHint ?: "用当前运行方式计时并写入临时文件 60 次，不调用模型 API",
            enabled = probeHint == null && !s.tanukiBusy && s.environment == EnvironmentState.READY) { c.command("BACKGROUND") }
        Text(s.stage, style = MaterialTheme.typography.bodySmall)
        if (model.backgroundResult != null) Caption("上次完成的后台自检")
        SelectableCopy(model.backgroundResult ?: "暂无完整的后台自检结果")
        TanukiDetails("设备信息") { SelectableCopy(model.deviceInfo) }
        TanukiDetails("最近事件") { SelectableCopy(s.events.takeLast(12).joinToString("\n").ifBlank { "暂无事件" }) }
        TanukiDetails("脱敏日志") {
            val logs = model.liveLogs?.collectAsState()?.value ?: model.recentLogs
            // 热/低电时只减少界面展示行数，不影响落盘日志或正在执行的任务。
            SelectableCopy(logs.takeLast(model.deviceCondition.logLineLimit.coerceAtLeast(1)).joinToString("\n").ifBlank { "暂无日志" })
        }
        s.displayFailure()?.let { failure ->
            Text(failure.reason, style = MaterialTheme.typography.bodyMedium)
            FailureTechnicalDetails(failure.detail, failure.stableKey)
        }
        }
    }
}

@Composable
private fun SettingsPage(
    model: TanukiUiModel, c: TanukiUiCallbacks, section: String?, onOpenStorage: () -> Unit,
    query: String, onQuery: (String) -> Unit, target: SettingsTarget?,
    onSearch: (SettingsTarget) -> Unit, select: (String) -> Unit,
) {
    val s = model.snapshot
    if (section == null) {
        SettingsSearch(query, onQuery, onSearch)
        if (query.isNotBlank()) return
        val groups = listOf(
            listOf("外观与语言", "通知与后台", "浏览器设置"),
            listOf("远程主机", "存储与空间", "引擎与更新"),
            listOf("关于与诊断"),
        )
        groups.forEach { group ->
            Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.surface, shape = TanukiShapeTokens.card) {
                Column {
                    group.forEachIndexed { index, title ->
                        if (index > 0) HorizontalDivider(Modifier.padding(start = 60.dp), color = MaterialTheme.colorScheme.outlineVariant)
                        val icon = when (title) {
                            "外观与语言" -> Icons.Default.Edit
                            "通知与后台" -> Icons.Default.Notifications
                            "浏览器设置" -> Icons.Default.Search
                            "远程主机" -> Icons.Default.Share
                            "存储与空间" -> Icons.Default.List
                            "引擎与更新" -> Icons.Default.Settings
                            else -> Icons.Default.Info
                        }
                        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp)
                            .clickable(role = Role.Button) { select(title) }.padding(horizontal = 16.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(32.dp).background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(50)),
                                contentAlignment = Alignment.Center) {
                                Icon(icon, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                            }
                            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                            if (title == "引擎与更新") ApplicationUpdateMark(model.apkUpdateCheck)
                            TanukiIcon(TanukiGlyph.Chevron, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }
        }
        return
    }
    if (section == "外观与语言") {
        TanukiCard { AppearanceSettingsPage(select, target) }
        return
    }
    if (section == "浏览器设置") {
        TanukiCard {
            ActionRow("更新浏览器内核", enabled = s.tanukiIdle, onClick = c.updateWebView)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            ActionRow("系统 WebView 设置", enabled = s.tanukiIdle, onClick = c.webViewSettings)
            if (!s.tanukiIdle) Caption("请先停止本机服务")
        }
        return
    }
    if (section == "通知与后台") {
        NotificationAndBackgroundSettings(model, c)
        return
    }
    if (section == "存储与空间") {
        TanukiCard {
            WorkspaceStorageControls(model.workspaceStorage, s.tanukiIdle,
                onRefresh = c.refreshWorkspaceStorage, onSave = c.saveWorkspaceCapacity)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            TanukiDetails("其他目录占用") {
                Text(model.storageUsage, style = MaterialTheme.typography.bodyMedium)
                ActionRow("统计空间用量", "查看各目录实际占用的存储空间", onClick = c.measureStorage)
                ActionRow("整理安装缓存", "保留工具、项目与版权文件", enabled = s.tanukiIdle && s.environment == EnvironmentState.READY) { c.command("SLIM") }
            }
        }
        SettingsGroup("项目与备份") {
            ActionRow("导入导出与备份", "导入项目、导出文件或备份应用数据", onClick = { select("项目与备份") })
        }
        return
    }
    if (section == "引擎与更新") {
        SettingsGroup("更新与组件") {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ApplicationUpdateMark(model.apkUpdateCheck)
                ActionRow("应用更新", model.apkUpdateCheck.candidate?.let { "发现新版本 ${it.versionName}" } ?: "当前版本 ${model.versionName}", onClick = { select("应用更新") })
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            ActionRow("组件维护与诊断", "管理运行环境和助手版本，检查运行状态", onClick = { select("组件维护与诊断") })
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            ActionRow("管理 DSH 对话", "会话、模型与权限", onClick = c.openSessionManager)
        }
        return
    }
    if (section == "关于与诊断") {
        SettingsGroup("诊断与高级") {
            ActionRow("运行诊断与组件状态", "查看助手状态，排查启动或连接问题", onClick = { select("组件维护与诊断") })
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            ActionRow("许可与组件来源", onClick = c.showNotices)
        }
        SettingsGroup("首次启动引导") {
            ActionRow("重新查看引导", onClick = c.onboardingOpen)
        }
        SettingsGroup("关于") {
            ReadOnlyRow("应用版本", model.versionName)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            ReadOnlyRow("架构与许可", "ARM64 · GPL-3.0-or-later")
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            ActionRow("清除下载缓存", "保留运行环境和项目", enabled = s.tanukiIdle) { c.command("CACHE") }
        }
        return
    }
    if (section == "应用更新") {
        val update = ApplicationUpdatePresentation.resolve(model.appUpdate,model.apkUpdateCheck)
        val installAccess = update.phase == com.tanuki.update.AppUpdatePhase.READY && rememberInstallAccess()
        val visit = rememberCoroutineScope()
        ApplicationUpdateCard(update, model.versionName, model.appInstallAllowed,
            c.checkAppUpdates, c.downloadAppUpdate,
            { update.candidate?.let { candidate -> c.installAppUpdate(candidate) { visit.isActive } } }, c.cancelAppUpdate,
            background = model.apkUpdateCheck,
            permissionGranted = installAccess, onPermission = c.allowAppUpdate,
            agentControls = { c.agentControls(true) },
            onCleanCache = { c.command("CACHE") },
            onOpenStorage = onOpenStorage,
            onOpenSettings = c.appSettings)
        return
    }
    if (section == "组件维护与诊断") {
        c.agentControls(false)
        SettingsGroup("运行方式") { EngineLaunchSettings() }
        EnvironmentSection(model, c, onOpenStorage = onOpenStorage)
        return
    }
    if (section == "项目与备份") SettingsGroup("项目与备份") {
        ActionRow("导入文件", "保存为新项目", enabled = s.tanukiIdle, onClick = c.importFiles)
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        ActionRow("导出项目", "不含助手的对话与密钥；分享前请检查项目中的敏感文件", enabled = s.tanukiIdle) { c.command("EXPORT") }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        TanukiDetails("应用数据备份") {
            ActionRow("备份应用数据", "包含本机 Linux 主目录、CLI 安装与登录信息，以及 DSH 私有数据", enabled = s.tanukiIdle) { c.command("BACKUP") }
            ActionRow("恢复应用数据", "整份替换本机 Linux 私有数据，保留替换前的副本", enabled = s.tanukiIdle) { c.command("RESTORE") }
            Caption("不含手机独立账号、CLI 对话列表、项目和基础环境。快照仅保存在应用内，卸载即丢失。")
        }
    }
}

@Composable
private fun NotificationAndBackgroundSettings(model: TanukiUiModel, c: TanukiUiCallbacks) {
    SettingsGroup("通知") {
        ToggleRow("对话通知", model.chatNotifications.permission.userEnabled, c.toggleChatNotifications)
        Caption("对话不可见时，提醒本次回复完成、待确认、出错或待授权；不含对话内容。")
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        ActionRow("对话通知设置", model.chatNotifications.summaryText(), onClick = c.chatNotifications)
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        ActionRow("更新通知权限", "允许后提醒新版本；拒绝仍可手动检查，可在系统通知设置修改", onClick = c.notifications)
    }
    SettingsGroup("后台与启动") {
        if (model.components.dshInstalled) {
            ToggleRow("打开豆芽时启动 DSH", model.earlyStart, c.toggleEarlyStart)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
        ActionRow("电池与应用设置", "管理后台与锁屏行为", onClick = c.appSettings)
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        DeviceConditionSettings(model.deviceCondition, c)
        TanukiDetails("后台运行说明") {
            Caption("后台和息屏运行受系统限制。")
            Caption("若后台提醒延迟，请在系统通知、电池或自启动设置中允许豆芽。")
        }
    }
}

@Composable
private fun SettingsGroup(title: String, content: @Composable ColumnScope.() -> Unit) {
    // 分区标题使用说明字号 + 次级文字色；卡片统一为 20dp 圆角和抬升表面。
    Column(verticalArrangement = Arrangement.spacedBy(TanukiSpace.SM_DP.dp)) {
        Text(title, Modifier.padding(horizontal = TanukiSpace.XS_DP.dp), style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Surface(
            shape = TanukiShapeTokens.card,
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                Modifier.padding(horizontal = TanukiSpace.XL_DP.dp, vertical = TanukiSpace.XS_DP.dp),
                content = content,
            )
        }
    }
}

@Composable
private fun DshUpdateStatus(state: DshUpdateCheckState, onCheck: () -> Unit) {
    val lastChecked = remember(state.lastCheckedAt) {
        if (state.lastCheckedAt <= 0L) "尚未检查"
        else runCatching { java.text.SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(java.util.Date(state.lastCheckedAt)) }
            .getOrDefault("未知")
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("版本更新", style = MaterialTheme.typography.titleSmall)
                state.badgeText()?.let { StatusPill(it, true) }
            }
            Text(when {
                state.installedVersion.isBlank() -> "尚未安装 DSH；安装后可比较官方最新版本。"
                state.available && state.latestVersion.isNotBlank() -> "已安装 ${state.installedVersion} · 最新 ${state.latestVersion}"
                else -> "已安装 ${state.installedVersion} · 已是最新版本"
            }, style = MaterialTheme.typography.bodySmall)
            Caption(buildString {
                append("后台每 24 小时检查一次（需联网）")
                append(" · 上次 $lastChecked")
                if (state.source.isNotBlank()) append(" · ${state.source}")
                if (state.status == com.tanuki.update.UpdateCheckStatus.FAILED) append(" · 上次未成功，将按周期重试")
            })
        }
        TextButton(onClick = onCheck, enabled = !state.checking,
            modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = "检查 DSH 更新" }) {
            Text(if (state.checking) "检查中…" else "检查更新")
        }
    }
}

@Composable
private fun ComponentDisclosure(title:String,version:String,installed:Boolean,forceExpanded:Boolean=false,guided:Boolean=false,
                                failure:AppFailure?=null,onFailureAction:(FailureActionKind)->Unit={},content:@Composable ColumnScope.()->Unit) {
    var expanded by rememberSaveable(title) { mutableStateOf(false) }
    LaunchedEffect(forceExpanded, failure?.stableKey) { if (forceExpanded || failure != null) expanded = true }
    val rotation by animateFloatAsState(
        targetValue = if (expanded) 90f else 0f,
        animationSpec = tween(durationMillis = tanukiMotionMs(TanukiMotionTokens.toggle)),
        label = "componentChevron",
    )
    Column(Modifier.fillMaxWidth()) {
        if(!guided)Row(Modifier.fillMaxWidth().clickable(role=Role.Button,onClickLabel=if(expanded)"收起$title" else "展开$title") { expanded=forceExpanded || !expanded }
            .semantics { stateDescription=if(expanded)"已展开" else "已收起" }.padding(horizontal=20.dp,vertical=16.dp),
            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f)) {
                Text(title,style=MaterialTheme.typography.titleMedium)
                Text(version,style=MaterialTheme.typography.labelMedium,fontFamily=FontFamily.Monospace,color=MaterialTheme.colorScheme.onSurfaceVariant)
            }
            StatusPill(when { failure!=null -> "安装没有完成"; installed -> "已安装"; else -> "未安装" },failure==null && installed)
            Box(Modifier.size(48.dp),contentAlignment=Alignment.Center) {
                TanukiIcon(TanukiGlyph.Chevron,modifier=Modifier.size(20.dp).rotate(rotation),tint=MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        // 折叠状态下也保留错误原因与主行动，避免用户为了重试还要先展开卡片。
        failure?.let {
            InlineFailureBlock(
                failure = it,
                onAction = onFailureAction,
                modifier = Modifier.padding(
                    start = if (guided) 0.dp else TanukiSpace.XL_DP.dp,
                    end = if (guided) 0.dp else TanukiSpace.XL_DP.dp,
                    bottom = TanukiSpace.MD_DP.dp,
                ),
            )
        }
        TanukiExpandVisibility(visible = expanded || guided) {
            Column(
                Modifier.padding(
                    start = if (guided) 0.dp else TanukiSpace.XL_DP.dp,
                    end = if (guided) 0.dp else TanukiSpace.XL_DP.dp,
                    bottom = if (guided) 0.dp else TanukiSpace.XL_DP.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(TanukiSpace.MD_DP.dp),
                content = content,
            )
        }
    }
}

@Composable
private fun TanukiCard(content: @Composable ColumnScope.() -> Unit) {
    Surface(
        shape = TanukiShapeTokens.card,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = androidx.compose.foundation.BorderStroke(with(LocalDensity.current) { 1.toDp() }, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            Modifier.padding(TanukiSpace.XL_DP.dp),
            verticalArrangement = Arrangement.spacedBy(TanukiSpace.MD_DP.dp),
            content = content,
        )
    }
}

@Composable
private fun Caption(text: String) = Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun Fact(name: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(name, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, Modifier.weight(1.2f), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
    }
}

@Composable
internal fun StatusPill(text: String, active: Boolean) {
    Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        Box(Modifier.size(7.dp).background(if(active)MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,RoundedCornerShape(50)))
        Text(text,style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun StopButton(c: TanukiUiCallbacks, enabled: Boolean) {
    TextButton(onClick = { c.command("STOP") }, enabled=enabled, modifier=Modifier.heightIn(min=48.dp),contentPadding = PaddingValues(horizontal = 12.dp)) {
        TanukiIcon(TanukiGlyph.Stop, "停止助手", modifier = Modifier.size(17.dp))
        Spacer(Modifier.width(4.dp)); Text("停止")
    }
}

@Composable
private fun ReadOnlyRow(title: String, value: String) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(vertical = TanukiSpace.MD_DP.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        Text(value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun ActionRow(title: String, detail: String? = null, enabled: Boolean = true,
                      contentPadding: PaddingValues = PaddingValues(vertical = TanukiSpace.MD_DP.dp),
                      glyph: TanukiGlyph? = null, onClick: () -> Unit) {
    val contentColor = if (enabled) MaterialTheme.colorScheme.onSurface else tanukiDisabledContentColor()
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(enabled = enabled, role = Role.Button, onClick = onClick)
        .padding(contentPadding), verticalAlignment = Alignment.CenterVertically) {
        if (glyph != null) {
            TanukiIcon(glyph, tint = if (enabled) MaterialTheme.colorScheme.primary else tanukiDisabledContentColor(),
                modifier = Modifier.size(21.dp))
            Spacer(Modifier.width(14.dp))
        }
        Column(Modifier.weight(1f).padding(end = TanukiSpace.MD_DP.dp), verticalArrangement = Arrangement.spacedBy(TanukiSpace.XS_DP.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = contentColor)
            if (detail != null) Caption(detail)
        }
        TanukiIcon(TanukiGlyph.Chevron, tint = if (enabled) MaterialTheme.colorScheme.onSurfaceVariant else tanukiDisabledContentColor(), modifier = Modifier.size(18.dp))
    }
}

@Composable
internal fun TanukiDetails(title: String, content: @Composable ColumnScope.() -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    // 折叠箭头走反馈令牌，展开内容走结构令牌；系统移除动画时都立即完成。
    val rotation by animateFloatAsState(
        targetValue = if (expanded) 90f else 0f,
        animationSpec = tween(durationMillis = tanukiMotionMs(TanukiMotionTokens.toggle)),
        label = "detailsChevron",
    )
    Column {
        Row(Modifier.fillMaxWidth().heightIn(min=48.dp).clickable(role=Role.Button,onClickLabel=if(expanded)"收起" else "展开") { expanded=!expanded }
            .semantics { stateDescription=if(expanded)"已展开" else "已收起" },verticalAlignment=Alignment.CenterVertically) {
            Text(title,Modifier.weight(1f),style=MaterialTheme.typography.titleMedium)
            TanukiIcon(TanukiGlyph.Chevron,modifier=Modifier.size(20.dp).rotate(rotation),tint=MaterialTheme.colorScheme.onSurfaceVariant)
        }
        TanukiExpandVisibility(visible = expanded) {
            Column(
                Modifier.padding(top = TanukiSpace.MD_DP.dp),
                verticalArrangement = Arrangement.spacedBy(TanukiSpace.MD_DP.dp),
                content = content,
            )
        }
    }
}

@Composable
private fun ToggleRow(title: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, Modifier.weight(1f).padding(end = TanukiSpace.MD_DP.dp), style = MaterialTheme.typography.bodyMedium)
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            // 开关的轨道/滑块取主操作与边框令牌，避免默认 Material 紫色。
            colors = SwitchDefaults.colors(
                checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                checkedTrackColor = MaterialTheme.colorScheme.primary,
                checkedBorderColor = MaterialTheme.colorScheme.primary,
                uncheckedThumbColor = MaterialTheme.colorScheme.outline,
                uncheckedTrackColor = MaterialTheme.colorScheme.surfaceVariant,
                uncheckedBorderColor = MaterialTheme.colorScheme.outlineVariant,
            ),
            modifier = Modifier.semantics { contentDescription = title },
        )
    }
}

@Composable
internal fun SelectableCopy(text: String, error: Boolean = false) {
    SelectionContainer {
        Text(text, Modifier.fillMaxWidth(), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace,
            color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun byteSize(bytes: Long): String = when {
    bytes < 0 -> "未知"
    bytes >= 1024L * 1024 * 1024 -> String.format(Locale.ROOT, "%.1f GiB", bytes / (1024.0 * 1024 * 1024))
    bytes >= 1024L * 1024 -> String.format(Locale.ROOT, "%.1f MiB", bytes / (1024.0 * 1024))
    bytes >= 1024 -> String.format(Locale.ROOT, "%.1f KiB", bytes / 1024.0)
    else -> "$bytes B"
}

/** Small original line symbols; no icon font or additional dependency. */
@Composable
internal fun TanukiIcon(glyph: TanukiGlyph, description: String? = null, modifier: Modifier = Modifier.size(24.dp), tint: Color = LocalContentColor.current) {
    Canvas(if (description == null) modifier else modifier.semantics { contentDescription = description }) {
        scale(size.width / 24f, size.height / 24f, pivot = Offset.Zero) {
            val stroke = Stroke(width = 1.8f, cap = StrokeCap.Round)
            val path = Path()
            when (glyph) {
                TanukiGlyph.Home -> {
                    path.moveTo(3f, 10f); path.lineTo(12f, 3f); path.lineTo(21f, 10f)
                    path.moveTo(5f, 9f); path.lineTo(5f, 21f); path.lineTo(10f, 21f); path.lineTo(10f, 15f)
                    path.lineTo(14f, 15f); path.lineTo(14f, 21f); path.lineTo(19f, 21f); path.lineTo(19f, 9f)
                }
                TanukiGlyph.Terminal -> {
                    drawRoundRect(tint, Offset(2f, 4f), Size(20f, 16f), CornerRadius(3f), style = stroke)
                    path.moveTo(6f, 9f); path.lineTo(9f, 12f); path.lineTo(6f, 15f)
                    path.moveTo(12f, 15f); path.lineTo(17f, 15f)
                }
                TanukiGlyph.Folder -> {
                    path.moveTo(3f, 7f); path.lineTo(3f, 5f); path.lineTo(10f, 5f); path.lineTo(12f, 8f)
                    path.lineTo(21f, 8f); path.lineTo(21f, 20f); path.lineTo(3f, 20f); path.close()
                }
                TanukiGlyph.File -> {
                    path.moveTo(5f, 3f); path.lineTo(14f, 3f); path.lineTo(20f, 9f); path.lineTo(20f, 21f)
                    path.lineTo(5f, 21f); path.close(); path.moveTo(14f, 3f); path.lineTo(14f, 9f); path.lineTo(20f, 9f)
                    path.moveTo(9f, 13f); path.lineTo(16f, 13f); path.moveTo(9f, 17f); path.lineTo(16f, 17f)
                }
                TanukiGlyph.Desktop -> {
                    drawRoundRect(tint, Offset(2f, 3f), Size(20f, 14f), CornerRadius(2f), style = stroke)
                    path.moveTo(12f, 17f)
                    path.lineTo(12f, 21f)
                    path.moveTo(8f, 21f)
                    path.lineTo(16f, 21f)
                }
                TanukiGlyph.Scan -> {
                    for (corner in listOf(Offset(3f, 3f), Offset(3f, 15f), Offset(15f, 3f))) {
                        drawRoundRect(tint, corner, Size(6f, 6f), CornerRadius(1f), style = stroke)
                    }
                    path.moveTo(15f, 14f)
                    path.lineTo(15f, 17f)
                    path.lineTo(18f, 17f)
                    path.lineTo(18f, 21f)
                    path.lineTo(21f, 21f)
                    drawCircle(tint, 1.2f, Offset(21f, 14f))
                    drawCircle(tint, 1.2f, Offset(14f, 21f))
                }
                TanukiGlyph.Paste -> {
                    drawRoundRect(tint, Offset(8f, 2f), Size(8f, 5f), CornerRadius(2f), style = stroke)
                    path.moveTo(8f, 4f)
                    path.lineTo(4f, 4f)
                    path.lineTo(4f, 21f)
                    path.lineTo(20f, 21f)
                    path.lineTo(20f, 4f)
                    path.lineTo(16f, 4f)
                    for (y in listOf(12f, 16f)) {
                        path.moveTo(8f, y)
                        path.lineTo(16f, y)
                    }
                }
                TanukiGlyph.Photo -> {
                    drawRoundRect(tint, Offset(3f, 3f), Size(18f, 18f), CornerRadius(3f), style = stroke)
                    drawCircle(tint, 1.7f, Offset(8f, 8f))
                    path.moveTo(4f, 18f)
                    path.lineTo(9f, 13f)
                    path.lineTo(12f, 16f)
                    path.lineTo(17f, 10f)
                    path.lineTo(21f, 14f)
                }
                TanukiGlyph.Browser -> {
                    drawCircle(tint, 9f, Offset(12f, 12f), style = stroke)
                    drawOval(tint, Offset(8f, 3f), Size(8f, 18f), style = stroke)
                    path.moveTo(3f, 12f); path.lineTo(21f, 12f)
                }
                TanukiGlyph.Layers -> {
                    path.moveTo(3f, 7f); path.lineTo(12f, 3f); path.lineTo(21f, 7f); path.lineTo(12f, 11f); path.close()
                    path.moveTo(3f, 12f); path.lineTo(12f, 16f); path.lineTo(21f, 12f)
                    path.moveTo(3f, 17f); path.lineTo(12f, 21f); path.lineTo(21f, 17f)
                }
                TanukiGlyph.Settings -> {
                    for ((y, x) in listOf(6f to 8f, 12f to 16f, 18f to 10f)) {
                        drawLine(tint, Offset(3f, y), Offset(x - 3f, y), 1.8f, StrokeCap.Round)
                        drawLine(tint, Offset(x + 3f, y), Offset(21f, y), 1.8f, StrokeCap.Round)
                        drawCircle(tint, 2.5f, Offset(x, y), style = stroke)
                    }
                }
                TanukiGlyph.Back -> { path.moveTo(13f, 5f); path.lineTo(6f, 12f); path.lineTo(13f, 19f); path.moveTo(6f, 12f); path.lineTo(21f, 12f) }
                TanukiGlyph.Refresh -> {
                    drawArc(tint, 35f, 285f, false, Offset(4f, 4f), Size(16f, 16f), style = stroke)
                    path.moveTo(20f, 3f); path.lineTo(20f, 9f); path.lineTo(14f, 9f)
                }
                TanukiGlyph.Stop -> drawRoundRect(tint, Offset(5f, 5f), Size(14f, 14f), CornerRadius(3f), style = stroke)
                TanukiGlyph.Chevron -> { path.moveTo(9f, 6f); path.lineTo(15f, 12f); path.lineTo(9f, 18f) }
                TanukiGlyph.Download -> {
                    path.moveTo(12f, 3f); path.lineTo(12f, 15f); path.moveTo(7f, 10f); path.lineTo(12f, 15f); path.lineTo(17f, 10f)
                    path.moveTo(4f, 16f); path.lineTo(4f, 21f); path.lineTo(20f, 21f); path.lineTo(20f, 16f)
                }
                TanukiGlyph.Expand -> {
                    path.moveTo(9f, 3f); path.lineTo(3f, 3f); path.lineTo(3f, 9f)
                    path.moveTo(15f, 3f); path.lineTo(21f, 3f); path.lineTo(21f, 9f)
                    path.moveTo(3f, 15f); path.lineTo(3f, 21f); path.lineTo(9f, 21f)
                    path.moveTo(21f, 15f); path.lineTo(21f, 21f); path.lineTo(15f, 21f)
                }
                TanukiGlyph.Contract -> {
                    path.moveTo(10f, 10f); path.lineTo(4f, 4f); path.moveTo(4f, 9f); path.lineTo(4f, 4f); path.lineTo(9f, 4f)
                    path.moveTo(14f, 10f); path.lineTo(20f, 4f); path.moveTo(20f, 9f); path.lineTo(20f, 4f); path.lineTo(15f, 4f)
                    path.moveTo(10f, 14f); path.lineTo(4f, 20f); path.moveTo(9f, 20f); path.lineTo(4f, 20f); path.lineTo(4f, 15f)
                    path.moveTo(14f, 14f); path.lineTo(20f, 20f); path.moveTo(15f, 20f); path.lineTo(20f, 20f); path.lineTo(20f, 15f)
                }
            }
            drawPath(path, tint, style = stroke)
        }
    }
}

/**
 * 温控/省电设置。开关只影响非关键后台工作；阈值改变后立即重新采样，
 * 正在运行的 DSH 任务和用户主动下载不会被取消。
 */
@Composable
private fun DeviceConditionSettings(state: DeviceConditionState, c: TanukiUiCallbacks) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ToggleRow("温控与省电策略", state.enabled, c.setDeviceConditionEnabled)
        Caption("温度、电量或内存紧张时减少后台活动；助手当前任务继续运行。")
        Text("低电阈值", style = MaterialTheme.typography.bodyMedium)
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            listOf(10, 15, 20, 25, 30).forEach { percent ->
                FilterChip(
                    selected = state.lowBatteryEnterPercent == percent,
                    onClick = { c.setLowBatteryThreshold(percent) },
                    label = { Text("${percent}%") },
                )
            }
        }
        Caption("未充电且电量低于此值时，延后后台更新并降低下载速度；电量回升后恢复。")
        Text("当前状态：${state.condition.label} · ${state.reasonText()}", style = MaterialTheme.typography.bodyMedium)
        Caption("当前后台活动和预览质量会随设备状态调整。")
        if (state.deferredChecks.isNotEmpty()) {
            Caption("后台更新检查已延后，设备状态恢复后会自动继续。")
        }
    }
}
