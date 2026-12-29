package com.tanuki

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import com.tanuki.runtime.*
import com.tanuki.storage.ContentDocument
import com.tanuki.storage.DataSnapshots
import com.tanuki.storage.ExportCleanup
import com.tanuki.storage.ExternalDocumentAccess
import com.tanuki.storage.ExternalDocumentDescriptor
import com.tanuki.storage.ExternalDocumentPolicy
import com.tanuki.storage.ExternalDocumentSaveState
import com.tanuki.storage.FileLocation
import com.tanuki.storage.OpenDocument
import com.tanuki.storage.PhoneStorageAccess
import com.tanuki.storage.DirectoryUsage
import com.tanuki.storage.WorkspaceTransferMode
import com.tanuki.storage.WorkspaceFileManager
import com.tanuki.storage.environmentBlocksFileWrites
import com.tanuki.browser.AgentBrowserController
import com.tanuki.browser.BrowserLibrary
import com.tanuki.browser.awaitBrowserAction
import com.tanuki.ui.AgentBrowserPage
import com.tanuki.ui.PageDestination
import com.tanuki.ui.BrowserControlUiState
import com.tanuki.ui.DshApprovalController
import com.tanuki.ui.DshComposerController
import com.tanuki.ui.DshComposerSendRecorder
import com.tanuki.ui.DshNativeController
import com.tanuki.chat.PlanPort
import com.tanuki.chat.WorkspaceHub
import com.tanuki.chat.ChatSurface
import com.tanuki.chat.rememberWorkbenchEngine
import com.tanuki.ui.DshSessionManagerActivity
import com.tanuki.ui.SharedPreferencesDshDraftStore
import com.tanuki.ui.WorkspaceFilesPage
import com.tanuki.ui.WorkspaceImportEvent
import com.tanuki.ui.TanukiTheme
import com.tanuki.ui.TanukiUi
import com.tanuki.ui.TanukiUiCallbacks
import com.tanuki.ui.TanukiUiModel
import com.tanuki.notify.ChatNotificationPreferences
import com.tanuki.notify.ChatNotifier
import com.tanuki.notify.ChatNotificationRouting
import com.tanuki.notify.ChatNotificationSession
import com.tanuki.onboarding.OnboardingController
import com.tanuki.onboarding.OnboardingFinish
import com.tanuki.onboarding.OnboardingPermissionAction
import com.tanuki.onboarding.OnboardingPermissionNeed
import com.tanuki.onboarding.OnboardingPermissions
import com.tanuki.update.Release
import com.tanuki.update.ApkInstallAccess
import com.tanuki.web.ChatNotificationDecision
import com.tanuki.web.ChatNotificationTargetPolicy
import com.tanuki.web.DshEndpoint
import com.tanuki.web.DshAdminTransportAdapter
import com.tanuki.web.DshSessionAdminClient
import com.tanuki.web.DshComposerClient
import com.tanuki.web.DshNativeClient
import com.tanuki.web.DshNativeComposerRemote
import com.tanuki.web.OriginPolicy
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipOutputStream

class MainActivity : ComponentActivity() {
    private val manager get() = (application as TanukiApp).runtime
    private val updates get() = (application as TanukiApp).updates
    private val appUpdates get() = (application as TanukiApp).appUpdates
    private val apkUpdateChecks get() = (application as TanukiApp).apkUpdateChecks
    private val dshUpdateChecks get() = (application as TanukiApp).dshUpdateChecks
    private val deviceConditions get() = (application as TanukiApp).deviceConditions
    private val dshWindowMode by lazy { com.tanuki.ui.DshWindowMode(window) }
    private var agentBrowser by mutableStateOf<AgentBrowserController?>(null)
    private var browserStartup: Job? = null
    private var pendingBrowserState: Bundle? = null
    private var pendingBrowserBackground = false
    private var browserBackgroundHost: android.widget.FrameLayout? = null
    private var browserUnavailable by mutableStateOf<String?>(null)
    private var overlayPermissionPrompt by mutableStateOf(false)
    private var pendingPage by mutableStateOf<PageDestination?>(null)
    private var browserReset by mutableIntStateOf(0)
    private var pendingChatSession by mutableStateOf<ChatNotificationSession?>(null)
    private var activityResumed = false
    private var dshTabVisible = false
    private val overlayPermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (android.provider.Settings.canDrawOverlays(this)) lifecycleScope.launch {
            browserRequest().join()
            if (!isDestroyed && !isFinishing && agentBrowser != null && android.provider.Settings.canDrawOverlays(this@MainActivity)) {
                (application as TanukiApp).showBrowserOverlay()
            }
        } else {
            agentBrowser?.notify("尚未允许悬浮窗；完整浏览器仍可正常使用")
            android.widget.Toast.makeText(this, "尚未允许悬浮窗；完整浏览器仍可正常使用", android.widget.Toast.LENGTH_LONG).show()
        }
    }
    private val workspaceFiles by lazy {
        WorkspaceFileManager(manager.paths, manager.mutation, {
            check(!environmentBlocksFileWrites(manager.state.value, updates.hasActiveOperation)) {
                "环境操作正在进行，文件可继续浏览；请等待操作完成后再写入。"
            }
            manager.backends.checkWorkspaceReady()
        }, manager.workspaceStorage, phoneRoots = { PhoneStorageAccess.roots(this) }, requirePhoneWrite = {
            check(PhoneStorageAccess.isWriteGranted(this)) { "手机存储写权限已撤销，源文件未删除" }
        })
    }
    private var fileViewerFullscreen by mutableStateOf(false)
    // 外部 content:// 文档只在 Activity 状态中保存描述；进程重建后按描述重新申请读取。
    private var externalDescriptor by mutableStateOf<ExternalDocumentDescriptor?>(null)
    private var externalConsumedRequest: String? = null
    private val externalOpenSequence = AtomicLong(0)
    // 事件用独立标识去重，避免 Activity 重建后的计数归零吞掉下一次导入。
    private var importEvent by mutableStateOf<WorkspaceImportEvent?>(null)
    private var phoneStorageGranted by mutableStateOf(false)
    private var phoneFileWriteGranted by mutableStateOf(false)
    private val phoneFileWritePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        phoneFileWriteGranted = PhoneStorageAccess.isWriteGranted(this)
    }
    private fun requestPhoneMovePermission() {
        if (android.os.Build.VERSION.SDK_INT <= 29) {
            phoneFileWritePermission.launch(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } else requestPhoneStoragePermission()
    }
    private val phoneStoragePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        phoneStorageGranted = PhoneStorageAccess.isGranted(this)
        phoneFileWriteGranted = PhoneStorageAccess.isWriteGranted(this)
    }
    private var pendingPhoneWriteRun: Long? = null
    private val phoneWritePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val requestedRun = pendingPhoneWriteRun; pendingPhoneWriteRun = null
        if (granted && requestedRun != null && manager.state.value.service == ServiceState.RUNNING) enablePhoneWrites(requestedRun)
    }
    private fun grantPhoneWriteForCurrentRun() {
        if (!PhoneStorageAccess.isGranted(this) || manager.state.value.service != ServiceState.RUNNING) return
        val requestedRun = manager.phoneFiles.currentRunId() ?: return
        if (android.os.Build.VERSION.SDK_INT <= 29 && !PhoneStorageAccess.isWriteGranted(this)) {
            pendingPhoneWriteRun = requestedRun
            phoneWritePermission.launch(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } else enablePhoneWrites(requestedRun)
    }
    private fun enablePhoneWrites(requestedRun: Long) {
        runCatching { manager.phoneFiles.setWriteAllowed(true, requestedRun) }
            .onFailure { manager.event("手机写入权限尚未可用，DSH 保持只读；请检查系统存储权限。") }
    }
    private val phoneStorageSettings = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        phoneStorageGranted = PhoneStorageAccess.isGranted(this)
        phoneFileWriteGranted = PhoneStorageAccess.isWriteGranted(this)
    }
    private fun requestPhoneStoragePermission() {
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            val intent = PhoneStorageAccess.permissionIntent(this)
            try { phoneStorageSettings.launch(intent) }
            catch (_: android.content.ActivityNotFoundException) {
                try { phoneStorageSettings.launch(Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
                catch (_: android.content.ActivityNotFoundException) { manager.event("此设备未提供所有文件访问设置，可使用系统文件选择器导入和导出") }
            }
        } else phoneStoragePermission.launch(android.Manifest.permission.READ_EXTERNAL_STORAGE)
    }
    private var launchRequest: Job? = null
    private var foregroundChecks: Job? = null

    private fun consumeUpdateIntent(source: Intent?) {
        if (source?.action == com.tanuki.update.UpdateNotifier.OPEN_APP_UPDATE) {
            pendingPage = PageDestination.APP_UPDATE
        }
    }

    private fun startOnOpen(source: Intent?) {
        if (!EarlyRuntimeStart.launchedFromLauncher(source?.action,source?.hasCategory(Intent.CATEGORY_LAUNCHER) == true)) return
        if (launchRequest?.isActive == true) return
        val preferences = getSharedPreferences("runtime", MODE_PRIVATE)
        launchRequest = lifecycleScope.launch {
            manager.requestForegroundStart { preferences.getBoolean(EarlyRuntimeStart.PREFERENCE,true) }
        }
    }

    override fun onStart() {
        super.onStart()
        manager.hosts.tasks.visible(true)
        startOnOpen(intent)
    }

    override fun onStop() {
        manager.hosts.tasks.visible(false)
        manager.hosts.saveDrafts()
        launchRequest?.cancel()
        launchRequest = null
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        manager.hosts.tasks.refresh()
        foregroundChecks?.cancel()
        foregroundChecks = lifecycleScope.launch {
            while (isActive) {
                if (deviceConditions.beginBackgroundWork(com.tanuki.power.DeviceWork.APK_UPDATE_CHECK)) {
                    apkUpdateChecks.checkNow()
                }
                delay(60_000)
            }
        }
        (application as TanukiApp).updates.onForeground()
        activityResumed = true
        applyChatForeground()
        (application as TanukiApp).chatNotifications.refresh()
        phoneStorageGranted = PhoneStorageAccess.isGranted(this)
        phoneFileWriteGranted = PhoneStorageAccess.isWriteGranted(this)
        if (!PhoneStorageAccess.isWriteGranted(this)) manager.phoneFiles.setWriteAllowed(false)
    }
    private var pendingFileExport: Pair<WorkspaceFileManager, String>? = null
    private var pendingDocumentExport: OpenDocument? = null
    private val exportSingleFile = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val source = pendingFileExport
        val document = pendingDocumentExport
        pendingFileExport = null
        pendingDocumentExport = null
        if (uri != null && (source != null || document != null)) lifecycleScope.launch(Dispatchers.IO) {
            try {
                manager.fileTransfers.track("导出文件") { id ->
                    contentResolver.openOutputStream(uri, "w")!!.use { output ->
                        if (document != null) {
                            document.export(output) { received, total -> manager.fileTransfers.update(id, received, total) }
                        } else if (source != null) {
                            source.first.exportFile(source.second, output) { received, total -> manager.fileTransfers.update(id, received, total) }
                        }
                    }
                }
                manager.event("文件导出完成")
            } catch (cancelled: CancellationException) { discardIncompleteExport(uri); throw cancelled }
            catch (error: Exception) { discardIncompleteExport(uri); manager.fail(error) }
        }
    }

    /** 应用内文件选择器：既能打开内置预览，也能为不支持的类型提供显式复制回退。 */
    private val openExternalDocument = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) openExternal(uri)
    }

    private fun discardIncompleteExport(uri: Uri): Boolean {
        val cleaned = ExportCleanup.discard {
            check(android.provider.DocumentsContract.deleteDocument(contentResolver, uri))
            true
        }
        if (!cleaned) manager.event(ExportCleanup.CANNOT_DELETE)
        return cleaned
    }
    private val importFiles = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        // 取消系统选择器（空结果）不启动任务、不报错、不跳页。
        if (uris.isEmpty()) return@registerForActivityResult
        lifecycleScope.launch(Dispatchers.IO) {
            try { manager.fileTransfers.track("导入项目文件", kind = com.tanuki.runtime.FileTransferKind.IMPORT) { id -> importProjectFiles(uris, id) } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { manager.fail(error) }
        }
    }
    private val exportProject = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        uri?.let { destination -> lifecycleScope.launch(Dispatchers.IO) {
            try { manager.fileTransfers.track("导出项目 ZIP") { id -> exportProjects(destination, id) } }
            catch (cancelled: CancellationException) { discardIncompleteExport(destination); throw cancelled }
            catch (error: Exception) { discardIncompleteExport(destination); manager.fail(error) }
        } }
    }
    private val notifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        manager.event(if (granted) "通知权限已授予" else "通知权限未授予；可在系统设置开启")
        (application as TanukiApp).chatNotifications.refresh()
    }
    private val chatNotificationsPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        (application as TanukiApp).chatNotifications.refresh()
        if (!granted) openChatNotificationSettings()
    }

    /** 手动触发更新检查时顺带申请通知权限；拒绝后后台检查仍静默运行。 */
    private fun requestUpdateNotifications() {
        if (android.os.Build.VERSION.SDK_INT >= 33 && applicationInfo.targetSdkVersion >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            notifications.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun stoppedDshRequest(): Boolean {
        if (!manager.backends.stopped) return false
        android.widget.Toast.makeText(this, DSH_ENVIRONMENT_STOPPED, android.widget.Toast.LENGTH_LONG).show()
        return true
    }

    fun action(name: String, version: String? = null, requestNotifications: Boolean = true, backendId: String? = null) {
        if (name in setOf("START", "RECOVERY_TRIAL", "RECOVERY_SAFE") && stoppedDshRequest()) return
        val component = ComponentChange.parse(name, version, backendId)?.let { change ->
            val backend = manager.backends.current
            val inventory = manager.components.state.value
            val bound = change.bind(backend, inventory)
            bound.refusal(backend, manager.state.value, inventory)?.let { reason ->
                android.widget.Toast.makeText(this, reason, android.widget.Toast.LENGTH_LONG).show()
                return
            }
            bound
        }
        if (requestNotifications && (name in setOf("INIT", "DSH_INSTALL", "START", "BASE", "HEALTH", "BACKGROUND", "SLIM", "RECOVERY_TRIAL", "RECOVERY_SAFE") || component != null || name in setOf("DSH_UNINSTALL","DSH_SWITCH")) && android.os.Build.VERSION.SDK_INT >= 33 && applicationInfo.targetSdkVersion >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            notifications.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
        val request = when (name) {
            "START" -> manager.startServiceIntent()
            "STOP" -> manager.stopServiceIntent()
            else -> Intent(this, RuntimeService::class.java).setAction(name)
        }
        startForegroundService(request.apply {
            (component?.version ?: version)?.let { putExtra("version",it) }
            component?.backendId?.let { putExtra(COMPONENT_BACKEND, it) }
        })
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 系统栏占位始终交给Compose，避免全屏往返后窗口与页面重复避让。
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (savedInstanceState?.getBoolean("pendingBrowserPage") == true) requestBrowserPage()
        consumeBrowserIntent(intent)
        consumeChatIntent(intent)
        if (savedInstanceState == null) {
            consumeUpdateIntent(intent)
            if (manager.hosts.tasks.notification(intent)) pendingPage = PageDestination.CHAT
        }
        restoreExternalDocument(savedInstanceState)
        consumeExternalDocumentIntent(intent, restored = savedInstanceState != null)
        pendingBrowserState = savedInstanceState?.getBundle("agentBrowser")
        pendingBrowserBackground = savedInstanceState?.getBoolean("pendingBrowserBackground") == true
        // 只订阅进程内已有的控制器。普通聊天、更新和账号配置不会加载浏览器库。
        lifecycleScope.launch {
            (application as TanukiApp).availableBrowser.collect { controller ->
                if (controller != null && !controller.state.value.closed) bindBrowser(controller)
            }
        }
        if (pendingBrowserState != null || pendingBrowserBackground || pendingPage == PageDestination.BROWSER) {
            browserRequest().start()
        }
        setContent {
            TanukiTheme {
                val s by manager.state.collectAsState()
                val versions by updates.releases.collectAsState()
                val checkingLatest by updates.checkingLatest.collectAsState(initial = false)
                val agentLeases by manager.localAgentCounts.collectAsState()
                val components by manager.components.state.collectAsState()
                val workspaceGeneration by manager.backends.workspaceGeneration.collectAsState()
                // 这里只读取注册声明。切换、授权失效和运行占用变化都会刷新按钮，不执行探测。
                val componentBackend = remember(workspaceGeneration, agentLeases, components, s.service) { manager.backends.current }
                val controls = componentBackend.maintenance.controls
                val workspaceStorage by manager.workspaceStorage.state.collectAsState()
                val ubuntuSpeed by manager.components.sourceTests.getValue(RuntimeComponent.UBUNTU).state.collectAsState()
                val nodeSpeed by manager.components.sourceTests.getValue(RuntimeComponent.NODE).state.collectAsState()
                val npmSelection by manager.npmSources.state.collectAsState()
                val npmSpeed by manager.npmSources.speed.state.collectAsState()
                val npmSources=remember(npmSelection.version) { manager.npmSources.sources(npmSelection.version) }
                val tools by manager.requiredTools.collectAsState()
                val baseStatus by manager.components.verification.status.collectAsState()
                val reviewBase = s.remote.usingPhone && !s.operationActive && s.environment == EnvironmentState.READY &&
                    components.developmentReady && s.service in setOf(
                        ServiceState.STOPPED, ServiceState.INTERRUPTED, ServiceState.FAILED)
                LaunchedEffect(reviewBase) {
                    if (reviewBase) manager.checkExistingBase()
                }
                // 传输进度由进度条自行 collect，不能在这里 collect：否则每个分块都会重组整页。
                val phoneWriteAllowed by manager.phoneFiles.writeAllowed.collectAsState()
                val appUpdate by appUpdates.state.collectAsState()
                val apkUpdateCheck by apkUpdateChecks.state.collectAsState()
                val dshUpdateCheck by dshUpdateChecks.state.collectAsState()
                val remoteHost by manager.remoteHost.ui.collectAsState()
                val deviceCondition by deviceConditions.state.collectAsState()
                val chatStatus by (application as TanukiApp).chatNotifications.status.collectAsState()
                val nodeRequirement=remember(s.dsh,components.dshInstalled) { manager.components.dshNodeRequirement(s.dsh).orEmpty() }
                val ubuntuSources = remember(controls, components.ubuntuInstalled, components.incompleteNode, components.selectedUbuntuVersion) {
                    if (controls.canSelect(RuntimeComponent.UBUNTU, components)) manager.components.sources(RuntimeComponent.UBUNTU, components.selectedUbuntuVersion)
                    else emptyList()
                }
                val nodeSources = remember(controls, components.nodeInstalled, components.incompleteNode, components.selectedNodeVersion) {
                    if (controls.canSelect(RuntimeComponent.NODE, components)) manager.components.sources(RuntimeComponent.NODE, components.selectedNodeVersion)
                    else emptyList()
                }
                val onboarding = remember { OnboardingController(applicationContext) }
                val onboardingPresentation = onboarding.presentation()
                val connectionId = s.remote.agentConnectionId
                val sshOnly = connectionId != null && !s.remote.connected
                val agentReady = connectionId != null || componentBackend.maintenance.clientInstalled
                // 切换只重新绑定前台视图，进程、已打开的助手和草稿仍由原设备持有。
                val hostView = remember(manager, s.remote) { manager.hosts.bind(s.remote) }
                val agents = hostView.agents
                val endpointReady = !sshOnly && manager.cookieReady() &&
                    (s.remote.connected || (s.service == ServiceState.RUNNING && s.recovery.mode == RecoveryMode.NORMAL))
                val origin = manager.origin
                val launchUrl = manager.authenticatedUrl
                // 绑定本次连接，避免在切换主机后把旧会话的回调发送到新端点。
                val nativeEndpointProvider: () -> DshEndpoint? = remember(
                    endpointReady, origin, launchUrl, s.remote.cookieScope, connectionId, s.remote.usingPhone
                ) {
                    val scope = s.remote.cookieScope
                    val phone = s.remote.usingPhone
                    val fixed = if (endpointReady && origin != null && launchUrl != null) {
                        DshEndpoint(origin, launchUrl, if (phone) PlanPort::consumeIssue else null)
                    } else null
                    val provider = {
                        fixed?.takeIf {
                            val live = manager.state.value
                            manager.cookieReady() && manager.origin == it.origin && manager.authenticatedUrl == it.launchUrl &&
                                live.remote.cookieScope == scope && live.remote.agentConnectionId == connectionId &&
                                live.remote.usingPhone == phone &&
                                (!phone || live.service == ServiceState.RUNNING && live.recovery.mode == RecoveryMode.NORMAL)
                        }
                    }
                    provider
                }
                val nativeClient = remember(nativeEndpointProvider, agents) {
                    hostView.dshGate.bind(DshNativeClient(endpointProvider = nativeEndpointProvider))
                }
                val workbench = rememberWorkbenchEngine(this@MainActivity, agents, nativeClient)
                var confirmation by remember { mutableStateOf<String?>(null) }
                val prepareLocal: () -> Unit = prepare@ {
                    if (manager.hasActiveOperation || updates.hasActiveOperation || appUpdates.hasActiveOperation) return@prepare
                    val status = manager.components.verification.status.value
                    val command = when (checkedPreparation(manager.state.value, manager.components.state.value,
                        manager.requiredTools.value, status)) {
                        LocalPreparationAction.BUSY -> return@prepare
                        LocalPreparationAction.CHOOSE_AGENT, LocalPreparationAction.OPEN_CHAT -> { pendingPage = PageDestination.CHAT; return@prepare }
                        LocalPreparationAction.RECOVERY -> {
                            if (!stoppedDshRequest()) confirmation = "RESUME_UPDATE"
                            return@prepare
                        }
                        LocalPreparationAction.INITIALIZE -> "INIT"
                        LocalPreparationAction.TOOLS -> "TOOLS"
                        LocalPreparationAction.START -> "START"
                        LocalPreparationAction.HEALTH -> "HEALTH"
                    }
                    // 只有真正开始准备时才申请通知权限，用于前台安装进度；拒绝不阻止安装。
                    val need = OnboardingPermissions.needed(
                        action = OnboardingPermissionAction.PREPARE_ENVIRONMENT,
                        sdkInt = android.os.Build.VERSION.SDK_INT,
                        notificationsGranted = checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
                            android.content.pm.PackageManager.PERMISSION_GRANTED,
                        storageGranted = PhoneStorageAccess.isGranted(this@MainActivity),
                    )
                    if (need == OnboardingPermissionNeed.NOTIFICATIONS && applicationInfo.targetSdkVersion >= 33) {
                        notifications.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                    }
                    action(command, requestNotifications = false)
                }
                val hub = remember(nativeClient, agents) { WorkspaceHub(manager, agents, nativeClient, this@MainActivity) }
                val nativeController = remember(nativeClient) {
                    val admin = DshSessionAdminClient(DshAdminTransportAdapter(nativeClient::call))
                    DshNativeController(
                        client = nativeClient,
                        scope = lifecycleScope,
                        renameRemote = { sessionId, title ->
                            // 与会话管理页相同：本地安全/试用模式禁止写入；远程使用远端权限。
                            if (!manager.remoteHost.ui.value.status.connected &&
                                manager.state.value.recovery.mode != RecoveryMode.NORMAL
                            ) {
                                Result.failure(IllegalStateException("安全模式下不能重命名会话"))
                            } else {
                                admin.renameSession(sessionId, title)
                            }
                        },
                        createRemote = {
                            // 一键新建复用官方 session/create；安全模式下不伪造本地会话。
                            if (!manager.remoteHost.ui.value.status.connected &&
                                manager.state.value.recovery.mode != RecoveryMode.NORMAL
                            ) {
                                Result.failure(IllegalStateException("安全模式下不能新建会话"))
                            } else {
                                admin.createSession()
                            }
                        },
                        sessionSync = (application as TanukiApp).dshSessions
                    )
                }
                val notificationHost = remember(s.remote.cookieScope) { ChatNotificationRouting.hostId(s.remote.cookieScope) }
                val approvalController = remember(nativeClient) {
                    DshApprovalController(
                        endpointProvider = nativeEndpointProvider,
                        scope = lifecycleScope,
                        onChatSignal = { signal ->
                            if (nativeEndpointProvider() != null && hostView.current()) lifecycleScope.launch {
                                // 设置恢复可能挂起。投递前复核原主机和端点，不把旧连接的提醒套到新设备。
                                val mode = manager.hosts.tasks.dshMode(hostView.page.key.id, signal.sessionId)
                                if (!hostView.current() || nativeEndpointProvider() == null) return@launch
                                val visible = nativeController.state.value.selectedId.takeIf { agents.current == null }
                                (application as TanukiApp).chatNotifications.onSignal(
                                    signal.copy(visibleSessionId = visible), notificationHost, mode)
                            }
                        },
                        toolLookup = { sessionId, callId -> nativeController.tool(sessionId, callId) }
                    )
                }
                val composerRecorder = remember(nativeClient) {
                    DshComposerSendRecorder(DshNativeComposerRemote(nativeClient))
                }
                val nativeComposer = remember(nativeClient) {
                    DshComposerController(
                        client = DshComposerClient(composerRecorder),
                        drafts = if (s.remote.connected) hostView.drafts else SharedPreferencesDshDraftStore(this@MainActivity),
                        scope = lifecycleScope,
                        onSent = nativeController::onPromptAccepted
                    )
                }
                val nativeState by nativeController.state.collectAsState()
                LaunchedEffect(approvalController, nativeController) {
                    // 直接订阅当前控制器，避免主机切换首帧短暂复用上一次的列表。
                    approvalController.seedRunning(nativeController.state.first { it.sessions.isNotEmpty() }.sessions)
                }
                DisposableEffect(nativeClient) {
                    onDispose {
                        approvalController.close()
                        nativeComposer.close()
                        nativeController.close()
                    }
                }
                LaunchedEffect(nativeController, nativeComposer) {
                    com.tanuki.ui.bindDshComposerRunState(nativeController.state, nativeComposer)
                }
                LaunchedEffect(nativeClient) {
                    if (endpointReady) {
                        approvalController.start()
                        nativeController.refresh()
                    }
                }
                var storageUsage by remember { mutableStateOf("点击统计各目录的实际占用") }
                var notices by remember { mutableStateOf<String?>(null) }
                var pendingFailureRetry by remember { mutableStateOf<FailureRetry?>(null) }
                var chatNotifyDialog by remember { mutableStateOf(false) }
                var selected by remember { mutableStateOf<Release?>(null) }
                val deviceInfo = remember { manager.deviceInfo() }
                val backgroundResult by produceState<String?>(null, s.stage) {
                    value = withContext(Dispatchers.IO) { manager.readBackgroundReport() }
                }
                val freeBytes by produceState(0L) {
                    while (true) {
                        value = withContext(Dispatchers.IO) { manager.paths.base.usableSpace }
                        delay(5_000)
                    }
                }
                val dark = com.tanuki.ui.design.TanukiDesign.tokens.isDark
                // Pointer/scroll/progress updates in the browser must not recompose DSH.
                val browserAttention = remember(agentBrowser) {
                    agentBrowser?.state?.map { state ->
                        BrowserControlUiState(
                            aiControlled = state.authorizedClient != null && !state.privatePage && !state.closed && !state.rendererFailed,
                            enabled = !state.closed && !state.rendererFailed && !state.privatePage,
                            description = when {
                                state.closed || state.rendererFailed -> "浏览器不可用"
                                state.privatePage -> "登录授权页，AI 不可查看或操作"
                                state.takeoverRequested -> "AI 操作已暂停，等待接管选择"
                                state.authorizedClient != null -> "AI 可操作浏览器"
                                state.idleReturnSeconds != null -> "你在临时操作，空闲30秒后交回 AI"
                                else -> "你在操作，AI 仅可查看"
                            },
                            requestPending = state.pendingClient != null || state.downloadRequest != null,
                        )
                    }?.distinctUntilChanged()
                }
                val browserControl = browserAttention?.collectAsState(initial = BrowserControlUiState())?.value ?: BrowserControlUiState()
                // 由页面背景画到系统栏下方，宿主仍统一保留刘海、手势区与键盘的边距。
                LaunchedEffect(dark) {
                    window.statusBarColor = android.graphics.Color.TRANSPARENT
                    window.navigationBarColor = android.graphics.Color.TRANSPARENT
                    WindowCompat.getInsetsController(window, window.decorView).apply {
                        isAppearanceLightStatusBars = !dark
                        isAppearanceLightNavigationBars = !dark
                    }
                }
                // 在本帧捕获，不在回调里重新读取代理状态，以免触发后来启动的操作。
                val displayedBatch = s.cancelBatch
                TanukiUi(
                    model = TanukiUiModel(s, versions, emptyList(), storageUsage, deviceInfo,
                        backgroundResult, BuildConfig.VERSION_NAME, freeBytes,liveLogs=manager.log.recent,
                        earlyStart=hub.launchDsh,
                        components=components,componentControls=controls,ubuntuSources=ubuntuSources,nodeSources=nodeSources,
                        ubuntuSpeed=ubuntuSpeed,nodeSpeed=nodeSpeed,nodeRequirement=nodeRequirement,workspaceStorage=workspaceStorage,
                        tools=tools,npmSelection=npmSelection,npmSources=npmSources,npmSpeed=npmSpeed,transfers=manager.fileTransfers.state,
                        appUpdate=appUpdate,appInstallAllowed=agentLeases == 0 && appUpdates.installAllowed(),fileFullscreen=fileViewerFullscreen,
                        apkUpdateCheck=apkUpdateCheck,dshUpdateCheck=dshUpdateCheck,
                        remoteHost=remoteHost.saved,remote=remoteHost.status,remoteBusy=remoteHost.busy,
                        remoteMessage=remoteHost.message,remoteError=remoteHost.error,
                        remotePendingFingerprint=remoteHost.pendingFingerprint,
                        remotePendingHost=remoteHost.pendingHost,
                        remoteProfiles=remoteHost.profiles,
                        remoteActiveProfileId=remoteHost.activeProfileId,
                        remoteSourceProfileId=remoteHost.sourceProfileId,
                        remoteStage=remoteHost.stage,
                        remoteCompletedStages=remoteHost.completedStages,
                        remoteFailure=remoteHost.failure,
                        remoteAttemptSucceeded=remoteHost.attemptSucceeded,
                        remoteLocalPort=remoteHost.localPort,
                        remoteAttemptConfig=remoteHost.attemptConfig,
                        remoteAttemptReceipt=remoteHost.attemptReceipt,
                        remoteAttemptProfileId=remoteHost.attemptProfileId,
                        remoteCancellableId=remoteHost.cancellableAttemptId,
                        cookieReady=manager.cookieReady(),
                        chatNotifications=chatStatus,
                        deviceCondition=deviceCondition,
                        onboarding=null),
                    callbacks = TanukiUiCallbacks(
                        command = { command ->
                            pendingFailureRetry = null
                            if (command == "RESUME_UPDATE" && stoppedDshRequest()) Unit
                            else if (ComponentChange.parse(command) != null) confirmation = command
                            else when (command) {
                                "START", "HEALTH", "BACKGROUND", "TOOLS" -> action(command)
                                "CANCEL" -> manager.cancelOperation(displayedBatch)
                                "INIT", "BASE", "DSH_INSTALL", "STOP", "RESTART", "SLIM", "EXPORT", "BACKUP", "RESTORE", "RESUME_UPDATE", "CACHE",
                                "RECOVERY_TRIAL", "RECOVERY_SAFE" -> confirmation = command
                                else -> command.removePrefix("RETRY_OPERATION/").takeIf { command.startsWith("RETRY_OPERATION/") }
                                    ?.toLongOrNull()?.let(manager::retryOperation)
                            }
                        },
                        retryFailure = { retry ->
                            when (retry.command) {
                                "START", "HEALTH", "BACKGROUND", "TOOLS" -> action(retry.command, retry.version)
                                else -> { pendingFailureRetry = retry; confirmation = retry.command }
                            }
                        },
                        install = { release -> selected = release; confirmation = "UPDATE" },
                        checkUpdates = updates::check,
                        backgroundProbeHint = manager::backgroundProbeHint,
                        environmentStopped = { manager.backends.stopped },
                        normalModeHint = manager::normalModeHint,
                        checkDshUpdate = { requestUpdateNotifications(); dshUpdateChecks.startCheck(force = true); updates.onForeground() },
                        importFiles = { importFiles.launch(arrayOf("*/*")) },
                        measureStorage = {
                            storageUsage = "正在统计实际分配空间…"
                            lifecycleScope.launch {
                                storageUsage = withContext(Dispatchers.IO) {
                                    runCatching { measureDirectories() }.getOrElse { "统计失败：${Redact.text(it.message ?: "未知错误")}" }
                                }
                            }
                        },
                        toggleEarlyStart = { enabled ->
                            hub.changeDshLaunch(enabled)
                            manager.event(if (enabled) "打开豆芽时将启动本机 DSH" else "已关闭 DSH 自动启动")
                        },
                        showNotices = {
                            lifecycleScope.launch {
                                runCatching { withContext(Dispatchers.IO) { assets.open("THIRD_PARTY_NOTICES").bufferedReader().use { it.readText() } } }
                                    .onSuccess { notices = it }.onFailure(manager::fail)
                            }
                        },
                        updateWebView = ::openWebViewUpdater,
                        webViewSettings = ::openWebViewSettings,
                        appSettings = ::openAppSettings,
                        notifications = {
                            if (android.os.Build.VERSION.SDK_INT >= 33 && applicationInfo.targetSdkVersion >= 33) notifications.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                            else openAppSettings()
                        },
                        selectSource = { component, id ->
                            if (controls.canSelect(component, components)) runCatching { manager.components.selectSource(component,id) }.onFailure(manager::fail)
                        },
                        selectVersion = { component, version ->
                            if (controls.canSelect(component, components)) runCatching { manager.components.selectVersion(component,version) }.onFailure(manager::fail)
                        },
                        testSources = { if (controls.canSelect(it, components)) manager.components.testSources(it) },
                        prepareSources = { if (controls.canSelect(it, components)) manager.components.prepareSources(it) },
                        cancelSourceTests={manager.components.sourceTests.getValue(it).cancel()},
                        selectNpmSource={id->runCatching { manager.npmSources.select(id) }.onFailure(manager::fail)},
                        prepareNpmSources=manager.npmSources::prepare,
                        testNpmSources=manager.npmSources::test,
                        cancelNpmSourceTests=manager.npmSources.speed::cancel,
                        refreshWorkspaceStorage=manager::refreshWorkspaceStorage,
                        saveWorkspaceCapacity={limit -> withContext(Dispatchers.IO) { manager.configureWorkspaceCapacity(limit) }},
                        reinstallDsh = { release -> selected=release;confirmation="DSH_REINSTALL" },
                        repairDshProgram = { release -> selected=release;confirmation="DSH_REPAIR_PROGRAM" },
                        uninstallDsh = { release -> selected=release;confirmation="DSH_UNINSTALL" },
                        cacheDsh = { release -> selected=release;confirmation="DSH_STAGE" },
                        loadInstalledDsh = { manager.components.installedDshDetails() },
                        switchInstalledDsh = { version -> action("DSH_SWITCH", version) },
                        maintenanceHints = manager::maintenanceHints,
                        uninstallInstalledDsh = { version -> action("DSH_UNINSTALL", version) },
                        setFullscreen = dshWindowMode::setFullscreen,
                        openBrowser = {
                            (application as TanukiApp).hideBrowserOverlay()
                            if (agentBrowser != null) (application as TanukiApp).startBrowserBackground()
                            else {
                                pendingBrowserBackground = true
                                browserRequest().start()
                            }
                        },
                        checkAppUpdates = appUpdates::check,
                        downloadAppUpdate = appUpdates::download,
                        installAppUpdate = ::confirmApplicationUpdate,
                        allowAppUpdate = ::allowApplicationUpdate,
                        cancelAppUpdate = appUpdates::cancel,
                        agentControls = { includeService ->
                            com.tanuki.ui.UpdateAgentControls(agents, agentLeases,
                                includeService && s.service == ServiceState.RUNNING,
                                onStopService = { confirmation = "STOP" })
                        },
                        cancelTransfer = { manager.fileTransfers.cancel(it) },
                        testRemoteHost = manager.remoteHost::testReceipt,
                        connectRemoteHost = manager.remoteHost::connect,
                        confirmRemoteAttempt = manager.remoteHost::confirmAttempt,
                        cancelRemoteAttempt = manager.remoteHost::cancelAttempt,
                        disconnectRemoteHost = manager.remoteHost::disconnect,
                        stopManagedRemote = manager.remoteHost::stopManagedRemote,
                        forgetRemoteHost = manager.remoteHost.forgetAction(remoteHost),
                        forgetChangedHostKey = manager.remoteHost::forgetChangedHostKey,
                        saveRemoteProfile = manager.remoteHost::saveProfile,
                        deleteRemoteProfile = manager.remoteHost::deleteProfile,
                        connectRemoteProfile = manager.remoteHost::connectProfile,
                        setDeviceConditionEnabled = deviceConditions::setEnabled,
                        setLowBatteryThreshold = deviceConditions::setLowBatteryThreshold,
                        dshVisible = ::setDshTabVisible,
                        chatNotifications = { chatNotifyDialog = true },
                        toggleChatNotifications = { enabled ->
                            ChatNotificationPreferences.setEnabled(this@MainActivity, enabled)
                            (application as TanukiApp).chatNotifications.refresh()
                        },
                        // 独立 Activity 由系统负责进入/返回，不加 Compose 页面或窗口自定义转场。
                        openSessionManager = { startActivity(DshSessionManagerActivity.intent(this@MainActivity)) },
                        onboardingContinue = onboarding::advance,
                        onboardingBack = onboarding::back,
                        onboardingSkip = onboarding::skip,
                        onboardingPrepare = prepareLocal,
                        onboardingCancelPrepare = { manager.cancelOperation(displayedBatch) },
                        onboardingRefreshDevice = onboarding::refreshDevice,
                        onboardingComplete = { finish ->
                            val current = manager.state.value
                            val canOpenChat = current.remote.usingPhone && manager.cookieReady() &&
                                localPreparationAction(current, manager.components.state.value,
                                    manager.requiredTools.value) == LocalPreparationAction.OPEN_CHAT
                            if (finish != OnboardingFinish.FIRST_MESSAGE || canOpenChat) {
                                if (finish != OnboardingFinish.REMOTE) onboarding.complete()
                                when (finish) {
                                    OnboardingFinish.FIRST_MESSAGE -> pendingPage = PageDestination.CHAT
                                    OnboardingFinish.REMOTE -> pendingPage = PageDestination.REMOTE
                                    OnboardingFinish.HOME -> pendingPage = PageDestination.WORKSPACE
                                }
                            } else manager.event("助手连接尚未就绪，请先完成当前准备或启动，再进入对话")
                        },
                        onboardingOpen = { onboarding.open(); pendingPage = PageDestination.CHAT },
                        onboardingDismissBanner = onboarding::dismissBanner,
                        // 只有新连接通过身份验证或用户进入已连接的主机才结束引导。打开、测试和取消都保留原步骤。
                        computerVerified = { if (onboarding.state.open) onboarding.complete() }
                    ),
                    nativeDshPage = { modifier, navigate ->
                        ChatSurface(
                            this@MainActivity, nativeClient, nativeController, nativeComposer,
                            approvalController, agents, modifier, forwardIme = true, retained = workbench, hostView = hostView,
                            host = if (s.remote.connected || sshOnly) s.remote.host else "本机",
                            online = endpointReady, sshOnly = sshOnly,
                            installed = components.dshInstalled && agentReady, busy = s.operationActive, agentReady = agentReady,
                            onNavigate = navigate, onBrowser = ::requestBrowserOverlay,
                            beforeBrowser = {
                                val current = agents.browserWindow()
                                browserRequest().awaitBrowserAction({ nativeController.selectionGeneration }) {
                                    activityResumed && !isFinishing && !isDestroyed && current()
                                }
                            },
                            hub = hub,
                            overview = hub.frame(s, onboardingPresentation.open, onboardingPresentation.device.usableStorageBytes,
                                checkedPreparation(s, components, tools, baseStatus).name) +
                                ("dshNeedsRepair" to (connectionId == null && components.needsDshRepair)) +
                                ("ubuntuIncomplete" to (connectionId == null && components.incompleteUbuntu)) +
                                ("npmMissing" to (connectionId == null && components.npmMissing)) +
                                ("baseReady" to components.verifiedFor(s, tools, baseStatus)) +
                                ("deviceAbi" to onboardingPresentation.device.primaryAbi) +
                                ("deviceMemory" to onboardingPresentation.device.totalMemoryBytes) +
                                ("deviceSdk" to onboardingPresentation.device.sdkInt) +
                                ("arm64" to onboardingPresentation.device.supportsArm64) +
                                ("guideStep" to onboardingPresentation.step.name) + ("dshChecking" to checkingLatest) +
                                ("appVersion" to BuildConfig.VERSION_NAME) +
                                ("appUpdateVersion" to apkUpdateCheck.candidate?.versionName.orEmpty()),
                            onHubCommand = { method ->
                                when (method) {
                                    "hubGuide" -> onboarding.open()
                                    "hubNext" -> onboarding.advance()
                                    "hubBack" -> onboarding.back()
                                    "hubSkip" -> onboarding.skip()
                                    "hubDone" -> onboarding.complete()
                                    "hubRemote" -> pendingPage = PageDestination.REMOTE
                                    "hubPrepare" -> prepareLocal()
                                    "hubInstallDsh" -> if (agentReady && !s.operationActive && s.remote.usingPhone) {
                                        if (components.needsDshRepair) navigate("maintenance")
                                        else if (!components.dshInstalled) confirmation = "DSH_INSTALL"
                                    }
                                    "hubCheck" -> updates.onForeground()
                                    "hubStop" -> confirmation = "STOP"
                                }
                            },
                            onLink = { url ->
                                // 聊天中的链接来自模型或工具，不能据此签发第三方授权上下文。
                                require(OriginPolicy.browserPage(url, manager.origin))
                                require(!com.tanuki.web.DshOAuth.requiresPrivateTab(java.net.URI(url)))
                                check(agentBrowser?.newTab(url) != null)
                                requestBrowserPage()
                            },
                            onHosts = { pendingPage = PageDestination.REMOTE },
                            onStart = {
                                if (!s.operationActive && !sshOnly && !s.remote.connected) {
                                    if (!agentReady) confirmation = "INIT"
                                    else if (components.needsDshRepair) navigate("maintenance")
                                    else if (components.dshInstalled) action("START")
                                    else confirmation = "DSH_INSTALL"
                                }
                            }
                        )
                    },
                    pendingPage = pendingPage,
                    onPageOpened = { if (pendingPage == it) pendingPage = null },
                    browserControl = browserControl,
                    filesPage = { modifier, bottomInset ->
                        val descriptor = externalDescriptor
                        val externalDocument = descriptor?.let { current ->
                            remember(current.uri, current.displayName, current.mimeType, current.bytes, current.persistedRead, current.openToken) {
                                ContentDocument.create(this@MainActivity, current)
                            }
                        }
                        WorkspaceFilesPage(workspaceFiles, onClosePage = { pendingPage = PageDestination.CHAT },
                            onImport = { importFiles.launch(arrayOf("*/*")) },
                            onOpenExternal = { openExternalDocument.launch(arrayOf("*/*")) },
                            externalDocument = externalDocument,
                            onCloseExternal = { externalDescriptor = null },
                            onCopyExternalToWorkspace = { copyExternalToWorkspace(descriptor) },
                            onExportExternal = { document ->
                                if (pendingFileExport == null && pendingDocumentExport == null) {
                                    pendingDocumentExport = document
                                    exportSingleFile.launch(document.displayName)
                                }
                            },
                            onReselectExternal = { openExternalDocument.launch(arrayOf("*/*")) },
                            onExport = { confirmation = "EXPORT" }, modifier = modifier, bottomInset = bottomInset,
                            runtimeRunning = s.service in setOf(ServiceState.STARTING, ServiceState.RUNNING, ServiceState.STOPPING),
                            localClients = agentLeases > 0,
                            environmentBusy = environmentBlocksFileWrites(s, updates.hasActiveOperation),
                            onStop = { confirmation = "STOP" },
                            fullscreen = fileViewerFullscreen,
                            onFullscreen = { fileViewerFullscreen = it },
                            phoneStorageGranted = phoneStorageGranted,
                            onRequestStoragePermission = ::requestPhoneStoragePermission,
                            onOpenFreeSpace = ::openStorageSpaceSettings,
                            phoneWriteAllowed = phoneWriteAllowed,
                            phoneWritingAvailable = phoneStorageGranted && s.service == ServiceState.RUNNING,
                            onRequestPhoneWrite = ::grantPhoneWriteForCurrentRun,
                            onRevokePhoneWrite = { manager.phoneFiles.setWriteAllowed(false) },
                            transfers = manager.fileTransfers.state,
                            onCancelTransfer = { manager.fileTransfers.cancel(it) },
                            importEvent = importEvent,
                            phoneMoveGranted = phoneFileWriteGranted,
                            onRequestPhoneMovePermission = ::requestPhoneMovePermission,
                            onTransferToWorkspace = { sources, target, mode, decisions, phase ->
                                manager.fileTransfers.track(if (mode == WorkspaceTransferMode.MOVE) "移动到工作区" else "复制到工作区") { id ->
                                    workspaceFiles.inLocation(FileLocation.PHONE).transferToWorkspace(
                                        sources, target, mode, decisions, onPhase = phase,
                                    ) { received, total -> manager.fileTransfers.update(id, received, total) }
                                }
                            },
                            previewMaxDimension = deviceCondition.previewMaxDimension,
                            previewMaxPixels = deviceCondition.previewMaxPixels,
                            onExportFile = { files, path, name ->
                                if (pendingFileExport == null) { pendingFileExport = files to path; exportSingleFile.launch(name) }
                            })
                    },
                    agentBrowserPage = { modifier, browserFullscreen, onBrowserFullscreen, onOpenSettings, bottomInset ->
                        // 保存的导航状态可以直接恢复到本页，不一定调用 navigate。
                        LaunchedEffect(Unit) { browserRequest().start() }
                        agentBrowser?.let { AgentBrowserPage(it, modifier, browserUnavailable,
                            onShowOverlay = ::requestBrowserOverlay,
                            onHideOverlay = { (application as TanukiApp).hideBrowserOverlay() }, openRequest = browserReset,
                            fullscreen = browserFullscreen, onFullscreen = onBrowserFullscreen,
                            onSettings = onOpenSettings, bottomInset = bottomInset, onClosePage = { pendingPage = PageDestination.CHAT }) }
                            ?: Column(modifier.padding(16.dp).verticalScroll(rememberScrollState())) {
                                TextButton(onClick = { pendingPage = PageDestination.CHAT }) { Text("返回聊天") }
                                Spacer(Modifier.height(16.dp))
                                Text("浏览器", style = MaterialTheme.typography.titleLarge)
                                Spacer(Modifier.height(12.dp))
                                Text(browserUnavailable ?: "正在准备浏览器…")
                                if (browserUnavailable != null) TextButton(onClick = ::openWebViewUpdater) { Text("更新浏览器内核") }
                                if (onOpenSettings != null) TextButton(onClick = onOpenSettings) { Text("设置") }
                            }
                    }
                )
                val chatTarget = pendingChatSession
                var nativeChatRequest by remember(nativeClient) { mutableStateOf<String?>(null) }
                LaunchedEffect(chatTarget, notificationHost, endpointReady, nativeClient, nativeChatRequest, nativeState.selectedId,
                    nativeState.loading, nativeState.unavailableReason, nativeState.error) {
                    val target = chatTarget?.sessionId ?: run { nativeChatRequest = null; return@LaunchedEffect }
                    if (chatTarget.hostId != notificationHost || sshOnly) {
                        pendingChatSession = null
                        android.widget.Toast.makeText(this@MainActivity, "请连接发出通知的主机后再打开对话", android.widget.Toast.LENGTH_SHORT).show()
                        return@LaunchedEffect
                    }
                    if (!endpointReady || nativeEndpointProvider() == null) {
                        // 为冷启动留出时间。就绪或切换主机时会取消此等待，不能跨主机重放通知。
                        kotlinx.coroutines.delay(30_000)
                        if (pendingChatSession == chatTarget) {
                            pendingChatSession = null
                            android.widget.Toast.makeText(this@MainActivity, "对话连接尚未就绪，请稍后从会话列表打开", android.widget.Toast.LENGTH_SHORT).show()
                        }
                        return@LaunchedEffect
                    }
                    when (ChatNotificationTargetPolicy.decide(
                        target = target,
                        nativeSelectedId = nativeState.selectedId,
                        nativeLoading = nativeState.loading,
                        nativeUnavailable = nativeState.unavailableReason != null || nativeState.error != null,
                        nativeRequestIssued = nativeChatRequest == target
                    )) {
                        ChatNotificationDecision.REQUEST_NATIVE -> {
                            nativeChatRequest = target
                            agents.select(null)
                            nativeController.openSession(target)
                        }
                        ChatNotificationDecision.WAIT_FOR_NATIVE -> Unit
                        ChatNotificationDecision.CONSUMED -> pendingChatSession = null
                        ChatNotificationDecision.FAILED -> {
                            pendingChatSession = null
                            android.widget.Toast.makeText(this@MainActivity, "未能打开对话，请从会话列表重试", android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                if (chatNotifyDialog) AlertDialog(onDismissRequest = { chatNotifyDialog = false },
                    title = { Text("对话通知权限") },
                    text = {
                        Column {
                            Text(chatStatus.summaryText())
                            Spacer(Modifier.height(8.dp))
                            Text("用于提醒回复完成、待确认、出错和待授权，不含对话内容。\n拒绝后仍可对话，但不会收到提醒；可在系统设置的“豆芽 → 通知”中开启。", style = MaterialTheme.typography.bodySmall)
                            Row {
                                if (android.os.Build.VERSION.SDK_INT >= 33 && !chatStatus.permission.runtimeGranted) {
                                    TextButton(onClick = { chatNotifyDialog = false; requestChatNotificationPermission() }) { Text("允许通知") }
                                }
                                TextButton(onClick = { openChatChannelSettings() }) { Text("对话提醒设置") }
                            }
                        }
                    },
                    confirmButton = { TextButton(onClick = { chatNotifyDialog = false; openChatNotificationSettings() }) { Text("系统通知设置") } },
                    dismissButton = { TextButton(onClick = { chatNotifyDialog = false }) { Text("关闭") } })
                if (overlayPermissionPrompt) AlertDialog(onDismissRequest = { overlayPermissionPrompt = false },
                    title = { Text("允许浏览器悬浮窗") },
                    text = { Text("需要在系统设置允许「显示在其他应用上层」。授权后，浏览器可停留在其他应用上方；拖动顶部移动，拖动右下角调整大小。只显示本应用的网页，不读取其他应用内容。可以随时关闭窗口或撤销系统授权。") },
                    confirmButton = { TextButton(onClick = {
                        overlayPermissionPrompt = false
                        runCatching { overlayPermission.launch(Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))) }
                            .onFailure { agentBrowser?.notify("无法打开系统悬浮窗设置，请从应用管理的特殊访问权限进入") }
                    }) { Text("前往系统设置") } },
                    dismissButton = { TextButton(onClick = { overlayPermissionPrompt = false }) { Text("暂不开启") } })
                notices?.let { content ->
                    AlertDialog(onDismissRequest = { notices = null }, title = { Text("许可与组件来源") },
                        text = { Text(content, Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()), style = MaterialTheme.typography.bodySmall) },
                        confirmButton = { TextButton(onClick = { notices = null }) { Text("关闭") } })
                }
                confirmation?.let { command ->
                    // 重试或旧的安装确认也要看当前清单。仅打开维护页，不能把安装确认当作替换授权。
                    if (command == "DSH_INSTALL" && components.needsDshRepair) {
                        LaunchedEffect(command, connectionId) {
                            pendingFailureRetry = null
                            confirmation = null
                            if (s.remote.usingPhone) pendingPage = PageDestination.MAINTENANCE
                        }
                        return@let
                    }
                    // 对话框打开时就绑定这一次运行，等待确认期间的新会话不受旧请求影响。
                    val stopRequest = remember(command) { if (command == "STOP") manager.stopServiceIntent() else null }
                    val retry = pendingFailureRetry?.takeIf { it.command == command }
                    val change = remember(command, retry) {
                        ComponentChange.parse(command, retry?.version, retry?.backendId)?.bind(componentBackend, components)
                    }
                    val refusal = change?.refusal(componentBackend, s, components)
                    AlertDialog(onDismissRequest = { confirmation = null; pendingFailureRetry = null }, title = { Text(confirmationTitle(command)) },
                        text = { Text(refusal ?: confirmationMessage(command, selected, change?.version ?: retry?.version)) },
                        confirmButton = {
                            TextButton(enabled = refusal == null, onClick = {
                                if (change != null) action(command, change.version, backendId = change.backendId)
                                else when (command) {
                                    "STOP" -> startForegroundService(requireNotNull(stopRequest))
                                    "INIT", "BASE", "DSH_INSTALL", "SLIM" -> action(command, retry?.version)
                                    "DSH_UNINSTALL" -> action(command, pendingFailureRetry?.takeIf { it.command == command }?.version ?: selected?.version)
                                    "DSH_SWITCH" -> action(command, pendingFailureRetry?.takeIf { it.command == command }?.version)
                                    "DSH_REINSTALL" -> selected?.let { updates.install(it,true) }
                                    "DSH_STAGE" -> selected?.let(updates::stage)
                                    "DSH_REPAIR_PROGRAM" -> selected?.let(updates::repairProgram)
                                    "RESTART" -> lifecycleScope.launch {
                                        if (stoppedDshRequest()) return@launch
                                        try { manager.stop(); action("START") }
                                        catch (cancelled: CancellationException) { throw cancelled }
                                        catch (error: Throwable) { manager.fail(error) }
                                    }
                                    "RECOVERY_TRIAL", "RECOVERY_SAFE" -> action(command)
                                    "UPDATE" -> selected?.let(updates::install)
                                    "RESTORE" -> updates.restore()
                                    "RESUME_UPDATE" -> if (!stoppedDshRequest()) updates.resumeInterrupted()
                                    "EXPORT" -> exportProject.launch("${getString(R.string.app_name)}-projects.zip")
                                    "BACKUP" -> lifecycleScope.launch(Dispatchers.IO) {
                                        try {
                                            manager.fileTransfers.track("创建应用私有数据快照") {
                                                manager.mutation.withLock {
                                                    check(!manager.hasLiveChild && manager.state.value.service in setOf(ServiceState.STOPPED, ServiceState.FAILED, ServiceState.INTERRUPTED)) { "请先停止 DSH" }
                                                    manager.backends.changes.withDataFiles { DataSnapshots.create(manager.paths) }
                                                    manager.event("应用私有数据快照完成")
                                                }
                                            }
                                        } catch (cancelled: CancellationException) { throw cancelled }
                                        catch (error: Exception) { manager.fail(error) }
                                    }
                                    "CACHE" -> lifecycleScope.launch(Dispatchers.IO) {
                                        try {
                                            manager.fileTransfers.track("清理下载缓存") {
                                                manager.mutation.withLock {
                                                    manager.requireLocalAgentsIdle()
                                                    manager.backends.changes.withDataFiles {
                                                        RuntimeManager.deleteTree(manager.paths.downloads)
                                                        check(manager.paths.downloads.mkdirs() || manager.paths.downloads.isDirectory) { "无法重建下载缓存目录" }
                                                    }
                                                    manager.event("下载缓存已清除")
                                                }
                                            }
                                        } catch (cancelled: CancellationException) { throw cancelled }
                                        catch (error: Exception) { manager.fail(error) }
                                    }
                                }
                                confirmation = null
                                pendingFailureRetry = null
                            }) { Text(if (command in setOf("INIT", "BASE")) "确认来源并下载" else "确认") }
                        },
                        dismissButton = { TextButton(onClick = { confirmation = null; pendingFailureRetry = null }) { Text("取消") } })
                }
            }
        }
        // The active background document retains a measured viewport for RPC, not a second
        // full-screen drawing pass behind every native/DSH frame. Inactive tabs are detached.
        val content = findViewById<android.view.ViewGroup>(android.R.id.content)
        val background = android.widget.FrameLayout(this).apply {
            visibility = android.view.View.INVISIBLE
            clipChildren = true; clipToPadding = true
            importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            descendantFocusability = android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS
        }
        content.addView(background, 0, android.view.ViewGroup.LayoutParams(-1, -1))
        browserBackgroundHost = background; agentBrowser?.attachBackgroundHost(background)
    }

    private fun confirmationTitle(command: String): String = when (command) {
        "INIT", "BASE" -> "准备基础环境"
        "DSH_INSTALL" -> "安装 DeepSeek Harness"
        "STOP" -> "停止 DSH"
        "RESTART" -> "重启服务"
        "RECOVERY_TRIAL" -> "尝试恢复正常模式"
        "RECOVERY_SAFE" -> "退出试用并回到安全模式"
        "UPDATE" -> "安装所选 DSH 版本"
        "DSH_UNINSTALL" -> "卸载 DSH 程序"
        "DSH_SWITCH" -> "切换已安装 DSH 版本"
        "DSH_REINSTALL" -> "重新安装当前 DSH"
        "DSH_STAGE" -> "安装 DSH 备用程序"
        "DSH_REPAIR_PROGRAM" -> "仅修复同版程序"
        "UBUNTU_INSTALL" -> "安装精简 Ubuntu"
        "UBUNTU_REINSTALL" -> "重新安装 Ubuntu"
        "UBUNTU_UNINSTALL" -> "卸载 Ubuntu 镜像"
        "NODE_INSTALL" -> "安装 Node.js"
        "NODE_REINSTALL" -> "重新安装 Node.js"
        "NODE_UNINSTALL" -> "卸载 Node.js"
        "RESTORE" -> "恢复数据快照"
        "RESUME_UPDATE" -> "检查当前版本"
        "SLIM" -> "整理 Ubuntu 安装缓存"
        "EXPORT" -> "导出项目"
        "BACKUP" -> "备份私有数据"
        "CACHE" -> "清除下载缓存"
        else -> "确认操作"
    }

    private fun confirmationMessage(command: String, release: Release?, targetVersion: String? = null): String = when (command) {
        "STOP" -> "将中断本次 DSH 任务，操作不会自动重放。其他 Agent、终端和下载可继续运行。"
        "DSH_INSTALL" -> "从 npm 获取官方 DSH 最新版，校验后安装并启动。"
        "INIT", "BASE" -> "下载所选 Ubuntu Base ${manager.components.selected(RuntimeComponent.UBUNTU).version} ARM64 精简镜像，不含桌面。${if(command=="INIT") "随后安装 Node.js、npm、Python、Git 和编译工具。Agent 可在下一步选装。" else "本次只验证 App 内 Linux 启动。"}\n\nUbuntu 下载源：${manager.components.sourceFor(RuntimeComponent.UBUNTU).title}；Node.js 下载源：${manager.components.sourceFor(RuntimeComponent.NODE).title}。每个版本使用对应官方 SHA-256 校验。建议预留 4 GB 空间；模型上下文会发送至你选择的服务商。"
        "UBUNTU_INSTALL", "UBUNTU_REINSTALL" -> "下载 Ubuntu Base ${targetVersion ?: manager.components.selected(RuntimeComponent.UBUNTU).version} ARM64，来源：${manager.components.sourceFor(RuntimeComponent.UBUNTU).title}。验证该镜像对应的官方 SHA-256 后安装基础工具。${if(command=="UBUNTU_REINSTALL") "Ubuntu 内自行安装的软件与系统修改会被替换。" else ""}\n\n独立 Node.js、DSH 引擎、配置、会话与项目保留；失败时恢复原 Ubuntu。请先停止 DSH。"
        "UBUNTU_UNINSTALL" -> "移除 Ubuntu 镜像及其中安装的软件。Node.js 将迁移并保留在独立目录；DSH 程序、配置、会话、快照和项目保留。重新安装 Ubuntu 后才能再次运行 DSH。请先停止服务。"
        "NODE_INSTALL", "NODE_REINSTALL" -> "下载 Node.js ${targetVersion ?: manager.components.selected(RuntimeComponent.NODE).version} ARM64，来源：${manager.components.sourceFor(RuntimeComponent.NODE).title}。${if (command == "NODE_REINSTALL") "将替换 Node.js 目录，请先备份自行安装的全局工具。" else ""}校验压缩包后检查 Node.js 和 npm。保留项目、配置和会话。请先停止正在使用环境的程序。"
        "NODE_UNINSTALL" -> "只移除 Node.js 与 pnpm 工具层，保留 Ubuntu、DSH 程序、配置、会话与项目。重新安装 Node.js 后才能再次运行 DSH。请先停止服务。"
        "DSH_UNINSTALL" -> "卸载 DSH ${targetVersion ?: release?.version ?: ""} 的备用程序目录，保留配置、会话、插件、Skill、项目、数据快照和其他已安装版本。当前使用版本不能卸载；卸载失败会回滚并保留原程序。请先停止服务。"
        "DSH_SWITCH" -> "切换到已安装 DSH ${targetVersion ?: "所选版本"}；执行兼容性检查并保留切换前快照。请先停止服务。"
        "DSH_STAGE" -> "在隔离目录检查官方 DSH ${release?.version ?: "所选版本"}，同版入口缺失时会修复程序。当前版本和会话保持原样。"
        "DSH_REPAIR_PROGRAM" -> "仅下载并替换 DSH ${release?.version ?: ""} 程序。保留恢复进度和用户数据，完成后仍须启动检查。"
        "DSH_REINSTALL" -> "先下载并检查 DSH ${release?.version ?: ""}，通过后替换程序并启动验证。保留配置、会话、插件和项目。请先停止服务。"
        "EXPORT" -> "导出工作区文件，默认排除常见凭据文件。运行中可以导出；发现文件在读取期间变化时会提示重试。整个工作区不是同一时刻的快照，仍需检查源文件中的敏感内容。"
        "CACHE" -> "只删除下载压缩包和未完成下载，不删除环境或项目。"
        "RECOVERY_TRIAL" -> "将停止当前服务并通过你的插件与配置启动正常模式；2 分钟内再次失败会自动回到安全模式。不会删除项目、会话、程序或配置。"
        "RECOVERY_SAFE" -> "将退出正常模式试用并重新用最小救援配置启动；不加载你的插件与配置，项目、会话、程序和配置均保留。"
        "UPDATE" -> "安装官方 DSH ${release?.version ?: "所选版本"}，先进行候选启动检查、备份，再切换。请先停止服务。检查不使用正式模型凭据，正式服务保留官方调度设置。"
        "BACKUP" -> "请先停止本机任务。快照保存在应用内，包含 Linux 主目录、CLI 安装与登录信息及 DSH 数据。手机独立账号、CLI 对话列表、项目和基础环境不在快照内。"
        "RESTORE" -> "将覆盖本机 Linux 主目录、CLI 安装与登录信息及 DSH 数据。手机独立账号、CLI 对话列表、项目和基础环境保留。请先停止本机任务。"
        "RESUME_UPDATE" -> "检查当前已切换版本并保留现有数据与官方调度设置。失败时保留恢复入口，不自动回滚项目。"
        "SLIM" -> "启用后续安装的精简策略并清理 apt 下载缓存，保留已安装工具、版权文件、会话和项目。请先停止 DSH。"
        else -> "可能中断正在运行的任务。无法可靠判断所有 Agent 子任务状态，停止后不会自动重放操作。"
    }

    private suspend fun measureDirectories(): String {
        val lines=mutableListOf<String>()
        val directories=listOf(
            "Linux 环境" to manager.paths.runtime, "DSH 程序" to manager.paths.engines,
            "配置、会话和扩展" to manager.paths.data, "工作区" to manager.backends.current.workspace.projectsRoot(),
            "下载缓存" to manager.paths.downloads, "私有备份" to manager.paths.backups, "日志" to manager.paths.logs
        )
        for((name,path) in directories) {
            val use=DirectoryUsage.measure(path, linkedFilesRoot=manager.paths.base)
            lines+="$name：${use.allocatedBytes / (1024 * 1024)} MiB${when { use.incompleteReason != null -> "（${use.incompleteReason}）"; use.unreadableEntries > 0 -> "（有 ${use.unreadableEntries} 项无法读取）"; else -> "" }}"
        }
        return lines.joinToString("\n")
    }

    private fun ensureWebViewUpdateIdle(): Boolean {
        val busy = manager.hasActiveOperation || updates.hasActiveOperation || manager.state.value.service !in setOf(ServiceState.STOPPED, ServiceState.FAILED, ServiceState.INTERRUPTED)
        if (busy) android.widget.Toast.makeText(this, "请先完成操作并停止 DSH，再更新 WebView", android.widget.Toast.LENGTH_LONG).show()
        return !busy
    }
    private fun openWebViewUpdater() {
        if (!ensureWebViewUpdateIdle()) return
        val provider = android.webkit.WebView.getCurrentWebViewPackage()?.packageName ?: "com.google.android.webview"
        if (!provider.startsWith("com.google.android.webview")) { openWebViewSettings(); return }
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=com.google.android.webview"))) }
            .recoverCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=com.google.android.webview"))) }
            .onFailure { android.widget.Toast.makeText(this, "未找到可用商店，请使用设备官方渠道更新系统 WebView", android.widget.Toast.LENGTH_LONG).show() }
    }
    private fun openWebViewSettings() {
        if (!ensureWebViewUpdateIdle()) return
        runCatching { startActivity(Intent("android.settings.WEBVIEW_SETTINGS")) }
            .recoverCatching {
                val provider = android.webkit.WebView.getCurrentWebViewPackage()?.packageName ?: "com.google.android.webview"
                startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$provider")))
            }.onFailure { manager.event("无法打开系统 WebView 设置，请从系统应用管理进入") }
    }
    /** 聊天链接先复核会话再 join。仅在第一次真正需要浏览器时启动，并允许失败后重试。 */
    private fun browserRequest(): Job {
        browserStartup?.let {
            if (!it.isCompleted || agentBrowser?.state?.value?.closed == false) return it
        }
        return lifecycleScope.launch(start = CoroutineStart.LAZY) { prepareBrowser() }
            .also { browserStartup = it }
    }

    private suspend fun prepareBrowser() {
        val app = application as TanukiApp
        val controller = try {
            app.acquireBrowser { !isDestroyed && !isFinishing } ?: return
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            browserUnavailable = "内置浏览器未能启动。请更新 Android System WebView 和 Chrome，再重新打开豆芽。"
            return
        }
        bindBrowser(controller)
    }
    private fun bindBrowser(controller: AgentBrowserController) {
        if (isFinishing || isDestroyed || controller === agentBrowser) return
        val app = application as TanukiApp
        browserUnavailable = null
        // 新 Activity 可能先于读取完成，旧 Activity 也可能在读取中旋转。只接管一次普通页面状态。
        val saved = pendingBrowserState
        pendingBrowserState = null
        if (saved != null && !saved.isEmpty && !controller.state.value.privatePage) {
            runCatching { controller.restoreState(saved) }.onFailure { controller.notify("无法恢复上次页面") }
        }
        browserBackgroundHost?.let(controller::attachBackgroundHost)
        agentBrowser = controller
        if (pendingBrowserBackground) {
            pendingBrowserBackground = false
            app.startBrowserBackground()
        }
        if (controller.library.temporary) browserUnavailable = BrowserLibrary.TEMPORARY_NOTICE + "本次浏览记录和书签仅临时保存。"

    }
    private fun requestBrowserOverlay() {
        if (agentBrowser == null) {
            android.widget.Toast.makeText(this, browserUnavailable ?: "浏览器暂不可用，请先检查 WebView", android.widget.Toast.LENGTH_LONG).show()
            return
        }
        if (android.provider.Settings.canDrawOverlays(this)) (application as TanukiApp).showBrowserOverlay()
        else overlayPermissionPrompt = true
    }
    private fun requestBrowserPage() {
        browserReset++
        pendingPage = PageDestination.BROWSER
    }
    private fun consumeBrowserIntent(value: Intent?) {
        if (value?.getBooleanExtra(com.tanuki.browser.BrowserService.OPEN_BROWSER, false) == true) {
            value.removeExtra(com.tanuki.browser.BrowserService.OPEN_BROWSER)
            requestBrowserPage()
            (application as TanukiApp).hideBrowserOverlay()
        }
    }
    /** 只接受 content://；权限持久化结果写入描述，供界面提示进程重建后的可恢复性。 */
    private fun openExternal(uri: Uri) {
        if (!ExternalDocumentPolicy.isAcceptedUri(uri.toString())) {
            manager.event(ExternalDocumentPolicy.INVALID_URI_MESSAGE)
            return
        }
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val persisted = ExternalDocumentAccess.persistReadPermission(this@MainActivity, uri)
                val descriptor = ExternalDocumentAccess.descriptor(this@MainActivity, uri, persisted)
                    .copy(openToken = externalOpenSequence.incrementAndGet())
                withContext(Dispatchers.Main) {
                    externalDescriptor = descriptor
                    pendingPage = PageDestination.FILES
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val message = ExternalDocumentAccess.failure(error).message ?: "无法打开此文件"
                withContext(Dispatchers.Main) { manager.event(message) }
            }
        }
    }

    /** 进程重建后从 Activity 状态恢复同一 URI；实际读取仍会重新校验权限。 */
    private fun restoreExternalDocument(state: Bundle?) {
        if (state == null) return
        state.getString("workspaceImportId")?.let { id ->
            val project = state.getString("workspaceImportProject")
            if (project != null) importEvent = WorkspaceImportEvent(id, project, state.getInt("workspaceImportCount"))
        }
        val saved = ExternalDocumentSaveState.restore(
            uri = state.getString("externalUri"),
            name = state.getString("externalName"),
            mime = state.getString("externalMime"),
            bytes = state.getLong("externalBytes", ExternalDocumentPolicy.UNKNOWN_SIZE),
            persisted = state.getBoolean("externalPersisted", false),
            openToken = state.getLong("externalOpenToken", 0),
            consumedRequest = state.getString("externalConsumedRequest"),
        )
        externalConsumedRequest = saved.consumedRequest
        val descriptor = saved.descriptor ?: return
        externalDescriptor = descriptor
        // 恢复后下一次 increment 必须大于已恢复 token，避免首次重选复用同一个 key。
        externalOpenSequence.set(
            ExternalDocumentPolicy.restoredTokenSequence(externalOpenSequence.get(), descriptor.openToken)
        )
        pendingPage = PageDestination.FILES
    }

    /** 只消费尚未处理过的启动 Intent；重建时保留当前选择和关闭状态。 */
    private fun consumeExternalDocumentIntent(value: Intent?, restored: Boolean) {
        val action = value?.action ?: return
        val uri = when (action) {
            Intent.ACTION_VIEW -> value.data
            Intent.ACTION_SEND -> if (android.os.Build.VERSION.SDK_INT >= 33) {
                value.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                value.getParcelableExtra(Intent.EXTRA_STREAM)
            }
            else -> null
        } ?: return
        val request = ExternalDocumentPolicy.requestId(action, uri.toString(), uri.toString())
        if (!ExternalDocumentPolicy.shouldConsume(restored, externalConsumedRequest, request)) return
        externalConsumedRequest = request
        openExternal(uri)
    }

    /**
     * 显式复制回退：沿用现有导入校验（512 MiB、容量预算、临时目录回滚），
     * 默认不触发；只有用户在不支持直开或权限失效时点击才执行。
     */
    private fun copyExternalToWorkspace(descriptor: ExternalDocumentDescriptor?) {
        if (descriptor == null) return
        val uri = Uri.parse(descriptor.uri)
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                manager.fileTransfers.track("复制到工作区", descriptor.bytes, kind = com.tanuki.runtime.FileTransferKind.IMPORT) { id ->
                    val name = ExternalDocumentPolicy.sanitizeDisplayName(descriptor.displayName)
                    val destination = manager.mutation.withLock {
                        manager.workspaceStorage.importFiles(
                            names = listOf(name),
                            expectedSizes = listOf(descriptor.bytes.takeIf { it >= 0 }),
                            onProgress = { received -> manager.fileTransfers.update(id, received, descriptor.bytes) },
                        ) { _ ->
                            contentResolver.openInputStream(uri) ?: throw java.io.FileNotFoundException("无法读取所选文件")
                        }
                    }
                    publishImported(destination, 1)
                    manager.event("已复制到工作区「${destination.name}」；可在文件页打开")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                manager.fail(error)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        startOnOpen(intent)
        consumeBrowserIntent(intent)
        consumeChatIntent(intent)
        consumeUpdateIntent(intent)
        if (manager.hosts.tasks.notification(intent)) pendingPage = PageDestination.CHAT
        consumeExternalDocumentIntent(intent, restored = false)
    }
    private fun allowApplicationUpdate() {
        if (!activityResumed || !appUpdates.installAllowed()) return
        runCatching {
            startActivity(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
        }.onFailure { appUpdates.installerFailed() }
    }

    private fun confirmApplicationUpdate(asset: com.tanuki.update.AppUpdateAsset, visible: () -> Boolean) {
        if (!visible() || appUpdates.state.value.candidate != asset) return
        if (!activityResumed || !appUpdates.installAllowed()) {
            android.widget.Toast.makeText(this, "请先结束本机任务，安装包已保留", android.widget.Toast.LENGTH_LONG).show()
            return
        }
        if (!ApkInstallAccess.allowed(this)) {
            appUpdates.installerFailed()
            return
        }
        // 点击前页面已说明覆盖范围。校验完成只打开系统安装确认页，不在恢复前台时自动操作。
        appUpdates.prepareInstall { installer ->
            if (!visible() || !activityResumed || isFinishing || isDestroyed || !appUpdates.installAllowed()) false
            else runCatching {
                check(ApkInstallAccess.allowed(this))
                startActivity(installer)
                true
            }.getOrElse { appUpdates.installerFailed(); false }
        }
    }

    private fun openAppSettings() { startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }

    /** 空间不足时优先打开系统存储管理；没有对应页面再退回应用信息，用户仍可清理缓存。 */
    private fun openStorageSpaceSettings() {
        val candidates = listOf(
            Intent(android.provider.Settings.ACTION_INTERNAL_STORAGE_SETTINGS),
            Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")),
        )
        for (intent in candidates) {
            try { startActivity(intent); return } catch (_: Exception) { continue }
        }
    }

    /** 只在 Activity 前台且 DSH 标签实际显示时抑制对应会话的通知。 */
    private fun applyChatForeground() {
        (application as TanukiApp).chatNotifications.setAppForeground(activityResumed && dshTabVisible)
    }

    private fun setDshTabVisible(visible: Boolean) {
        dshTabVisible = visible
        applyChatForeground()
    }

    private fun requestChatNotificationPermission() {
        if (android.os.Build.VERSION.SDK_INT >= 33 && applicationInfo.targetSdkVersion >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            chatNotificationsPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        } else openChatNotificationSettings()
    }

    private fun openChatNotificationSettings() {
        val notifier = ChatNotifier(this)
        val candidates = listOf(notifier.notificationSettingsIntent(), notifier.appNotificationSettingsIntent(),
            Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        for (candidate in candidates) {
            try { startActivity(candidate); return }
            catch (_: android.content.ActivityNotFoundException) { }
            catch (_: SecurityException) { }
        }
        android.widget.Toast.makeText(this, "无法打开系统通知设置，请从系统应用管理进入", android.widget.Toast.LENGTH_LONG).show()
    }

    private fun openChatChannelSettings() {
        val notifier = ChatNotifier(this)
        runCatching { startActivity(notifier.notificationSettingsIntent()) }
            .onFailure { openChatNotificationSettings() }
    }

    private fun consumeChatIntent(value: Intent?) {
        val sessionId = value?.getStringExtra(ChatNotifier.EXTRA_SESSION_ID) ?: return
        value.removeExtra(ChatNotifier.EXTRA_SESSION_ID)
        pendingChatSession = ChatNotificationRouting.resolve(value.action, value.dataString, sessionId) ?: return
        pendingPage = PageDestination.CHAT
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        importEvent?.let { event ->
            outState.putString("workspaceImportId", event.id)
            outState.putString("workspaceImportProject", event.projectName)
            outState.putInt("workspaceImportCount", event.fileCount)
        }
        val browser = agentBrowser
        val browserState = if (browser != null) Bundle().also(browser::saveState) else pendingBrowserState
        if (browserState != null && !browserState.isEmpty) outState.putBundle("agentBrowser", browserState)
        if (pendingPage == PageDestination.BROWSER) outState.putBoolean("pendingBrowserPage", true)
        if (pendingBrowserBackground) outState.putBoolean("pendingBrowserBackground", true)
        // 关闭查看器后 descriptor 为空，已消费请求仍必须保存，避免恢复时重放旧 Intent。
        ExternalDocumentSaveState(externalDescriptor, externalConsumedRequest).entries().forEach { (key, value) ->
            when (value) {
                is String -> outState.putString(key, value)
                is Long -> outState.putLong(key, value)
                is Boolean -> outState.putBoolean(key, value)
            }
        }
    }
    override fun onPause() {
        (application as TanukiApp).updates.onBackground()
        activityResumed = false
        applyChatForeground()
        agentBrowser?.setVisible(false)
        foregroundChecks?.cancel()
        foregroundChecks = null
        super.onPause()
    }
    override fun onDestroy() {
        browserStartup?.cancel()
        browserBackgroundHost?.let { agentBrowser?.detachBackgroundHost(it) }
        browserBackgroundHost = null
        // The application and foreground browser service own tabs/RPC, not this Activity.
        super.onDestroy()
    }

    private suspend fun importProjectFiles(uris: List<Uri>, transferId: Long) {
        val destination = manager.mutation.withLock {
            // 先只读元数据（名称/大小），拿到真实总量后再开始复制；查询失败按未知大小处理。
            val selected = uris.mapIndexed { index, uri ->
                currentCoroutineContext().ensureActive()
                var name: String? = null
                var size: Long? = null
                runCatching {
                    contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            if (nameIndex >= 0 && !cursor.isNull(nameIndex)) name = cursor.getString(nameIndex)
                            val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                            if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) size = cursor.getLong(sizeIndex)
                        }
                    }
                }
                name to size
            }
            val total = com.tanuki.storage.ImportProgress.totalBytes(selected.map { it.second })
            // 总量确定后立即更新一次：进度条从不定进度切到真实百分比，避免长时间显示未知。
            manager.fileTransfers.update(transferId, 0, total)
            manager.workspaceStorage.importFiles(
                selected.mapIndexed { index, item -> item.first ?: "file-$index" },
                expectedSizes = selected.map { it.second },
                onProgress = { received -> manager.fileTransfers.update(transferId, received, total) },
            ) { index -> contentResolver.openInputStream(uris[index]) ?: error("无法打开所选文件") }
        }
        publishImported(destination, uris.size)
        manager.event("已导入 ${uris.size} 个文件到「${destination.name}」")
    }

    /** 投递一次性导入事件；文件页据此刷新并显示“已导入 N 个文件到目录 / 打开”。 */
    private suspend fun publishImported(destination: java.io.File, fileCount: Int) {
        withContext(NonCancellable + Dispatchers.Main) {
            importEvent = WorkspaceImportEvent(java.util.UUID.randomUUID().toString(), destination.name, fileCount)
            pendingPage = PageDestination.FILES
        }
    }
    private suspend fun exportProjects(uri: Uri, transferId: Long) = manager.mutation.withLock {
        val request = WorkspaceTicket(manager.workspaceStorage.workspace, WorkspaceUse.EXPORT)
        request.checkAccess()
        val projects = request.workspace.pinRoot()
        contentResolver.openOutputStream(uri, "w")!!.use { output ->
            request.checkAccess()
            com.tanuki.storage.ProjectArchive.write(projects.checkCurrent(), manager.paths.base, output) { manager.fileTransfers.update(transferId, it) }
        }
        manager.event("项目导出完成，不含 DSH 私有数据")
    }
}
