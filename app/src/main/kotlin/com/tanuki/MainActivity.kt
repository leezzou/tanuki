package com.tanuki

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.webkit.CookieManager
import android.webkit.ValueCallback
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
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
import com.tanuki.browser.BrowserIntegration
import com.tanuki.ui.AgentBrowserPage
import com.tanuki.ui.BrowserControlUiState
import com.tanuki.ui.DshApprovalController
import com.tanuki.ui.DshComposerController
import com.tanuki.ui.DshComposerSendRecorder
import com.tanuki.ui.DshNativeController
import com.tanuki.chat.AgentPool
import com.tanuki.chat.ChatSurface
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
import com.tanuki.onboarding.OnboardingController
import com.tanuki.onboarding.OnboardingFinish
import com.tanuki.onboarding.OnboardingPermissionAction
import com.tanuki.onboarding.OnboardingPermissionNeed
import com.tanuki.onboarding.OnboardingPermissions
import com.tanuki.update.Release
import com.tanuki.web.ChatNotificationDecision
import com.tanuki.web.ChatNotificationRoute
import com.tanuki.web.ChatNotificationRoutePolicy
import com.tanuki.web.ChatNotificationTargetPolicy
import com.tanuki.web.DshEndpoint
import com.tanuki.web.DshAdminTransportAdapter
import com.tanuki.web.DshSessionAdminClient
import com.tanuki.web.DshComposerClient
import com.tanuki.web.DshNativeClient
import com.tanuki.web.DshNativeComposerRemote
import com.tanuki.web.DshUiMode
import com.tanuki.web.DshWebView
import com.tanuki.web.DshFileChooser
import com.tanuki.web.OriginPolicy
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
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
    private lateinit var browser: DshWebView
    private val dshWindowMode by lazy { com.tanuki.ui.DshWindowMode(window) }
    private var agentBrowser: AgentBrowserController? = null
    private var browserBackgroundHost: android.widget.FrameLayout? = null
    private var browserUnavailable by mutableStateOf<String?>(null)
    private var overlayPermissionPrompt by mutableStateOf(false)
    private var browserOpenRequest by mutableIntStateOf(0)
    private var dshOpenRequest by mutableIntStateOf(0)
    private var remoteOpenRequest by mutableIntStateOf(0)
    private var pendingChatSession by mutableStateOf<String?>(null)
    private var activityResumed = false
    private var dshTabVisible = false
    private val overlayPermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (android.provider.Settings.canDrawOverlays(this)) (application as TanukiApp).showBrowserOverlay()
        else {
            agentBrowser?.notify("尚未允许悬浮窗；完整浏览器仍可正常使用")
            android.widget.Toast.makeText(this, "尚未允许悬浮窗；完整浏览器仍可正常使用", android.widget.Toast.LENGTH_LONG).show()
        }
    }
    private val workspaceFiles by lazy {
        WorkspaceFileManager(manager.paths, manager.mutation, {
            check(!environmentBlocksFileWrites(manager.state.value, updates.hasActiveOperation)) {
                "环境操作正在进行，文件可继续浏览；请等待操作完成后再写入。"
            }
            check(!manager.hasLiveChild && manager.state.value.service in setOf(ServiceState.STOPPED, ServiceState.FAILED, ServiceState.INTERRUPTED)) {
                "请先停止 DSH，再管理文件；避免与 Agent 同时修改文件。"
            }
        }, manager.workspaceStorage, phoneRoots = { PhoneStorageAccess.roots(this) }, requirePhoneWrite = {
            check(PhoneStorageAccess.isWriteGranted(this)) { "手机存储写权限已撤销，源文件未删除" }
        })
    }
    private var fileViewerFullscreen by mutableStateOf(false)
    // 外部 content:// 文档只在 Activity 状态中保存描述；进程重建后按描述重新申请读取。
    private var externalDescriptor by mutableStateOf<ExternalDocumentDescriptor?>(null)
    private var externalConsumedRequest: String? = null
    private val externalOpenSequence = AtomicLong(0)
    private var filesOpenRequest by mutableIntStateOf(0)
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
    override fun onResume() {
        super.onResume()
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
    private var filesCallback: ValueCallback<Array<Uri>>? = null
    private var pendingDownload: String? = null
    private var pendingBlob: File? = null
    private val chooser = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        finishDshFiles(result.resultCode, result.data)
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
    private val downloadFile = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val url = pendingDownload; val blob = pendingBlob; pendingDownload = null; pendingBlob = null
        if (uri == null) blob?.delete()
        else if (blob != null) lifecycleScope.launch(Dispatchers.IO) {
            try {
                manager.fileTransfers.track("保存网页 Blob 文件", blob.length()) { id ->
                    contentResolver.openOutputStream(uri, "w")!!.use { out ->
                        blob.inputStream().use { manager.fileTransfers.copy(it, out, id, blob.length()) }
                    }
                }
                manager.event("官方 Blob 文件导出完成")
            } catch (cancelled: CancellationException) {
                // 取消会留下本次 CreateDocument 的空/截断目标，必须清理；失败时提示用户检查。
                val cleaned = discardIncompleteExport(uri)
                withContext(NonCancellable + Dispatchers.Main) {
                    android.widget.Toast.makeText(this@MainActivity, ExportCleanup.cancelledNotice(cleaned),
                        android.widget.Toast.LENGTH_LONG).show()
                }
                throw cancelled
            }
            catch (t: Exception) { discardIncompleteExport(uri); manager.fail(t) } finally { blob.delete() }
        } else if (url != null) {
            if (!manager.cookieReady()) {
                discardIncompleteExport(uri)
                manager.event("管理页 Cookie 隔离未就绪，已取消下载；请重启应用")
            } else {
                val cookie = CookieManager.getInstance().getCookie(url)
                lifecycleScope.launch(Dispatchers.IO) {
                    try { saveDownload(url, uri, cookie) }
                    catch (cancelled: CancellationException) {
                        val cleaned = discardIncompleteExport(uri)
                        withContext(NonCancellable + Dispatchers.Main) {
                            android.widget.Toast.makeText(this@MainActivity, ExportCleanup.cancelledNotice(cleaned),
                                android.widget.Toast.LENGTH_LONG).show()
                        }
                        throw cancelled
                    }
                    catch (error: Exception) { discardIncompleteExport(uri); manager.fail(error) }
                }
            }
        } else {
            discardIncompleteExport(uri)
            manager.fail(IllegalStateException("下载因页面或 Activity 重建而中断，请重新保存文件"))
            android.widget.Toast.makeText(this, "下载已中断，请重新保存文件", android.widget.Toast.LENGTH_LONG).show()
        }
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

    fun action(name: String, version: String? = null, requestNotifications: Boolean = true) {
        if (requestNotifications && (name in setOf("INIT", "START", "BASE", "HEALTH", "BACKGROUND", "SLIM", "RECOVERY_TRIAL", "RECOVERY_SAFE") || name.startsWith("UBUNTU_") || name.startsWith("NODE_") || name in setOf("DSH_UNINSTALL","DSH_SWITCH")) && android.os.Build.VERSION.SDK_INT >= 33 && applicationInfo.targetSdkVersion >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            notifications.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
        val request = if (name == "START") manager.startServiceIntent() else Intent(this, RuntimeService::class.java).setAction(name)
        startForegroundService(request.apply { version?.let { putExtra("version",it) } })
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 首帧前提前拉起：只走既有前台服务 START 链路，条件和幂等由 RuntimeManager 判定。
        // 仅 Launcher 冷启动触发；仪器测试/通知/内部显式启动不会意外拉起。
        manager.requestEarlyStart(
            getSharedPreferences("runtime", MODE_PRIVATE)
                .getBoolean(EarlyRuntimeStart.PREFERENCE, true) &&
                EarlyRuntimeStart.launchedFromLauncher(
                    intent?.action,
                    intent?.categories?.contains(Intent.CATEGORY_LAUNCHER) == true,
                )
        )
        // 系统栏占位始终交给Compose，避免全屏往返后窗口与页面重复避让。
        WindowCompat.setDecorFitsSystemWindows(window, false)
        consumeBrowserIntent(intent)
        consumeChatIntent(intent)
        restoreExternalDocument(savedInstanceState)
        consumeExternalDocumentIntent(intent, restored = savedInstanceState != null)
        browser = DshWebView(this, manager,
            chooser = ::chooseDshFiles,
            download = { url, name ->
                if (pendingDownload == null && pendingBlob == null) { pendingDownload = url; downloadFile.launch(name) }
                else manager.event("请先完成当前文件保存")
            },
            blobDownload = { file, name ->
                if (pendingDownload == null && pendingBlob == null) { pendingBlob = file; downloadFile.launch(name) }
                else { file.delete(); manager.event("请先完成当前文件保存") }
            }, openPage = ::openDshPage)
        savedInstanceState?.getBundle("web")?.let(browser::restore)
        browser.checkSupport()
        runCatching {
            (application as TanukiApp).acquireBrowser()
        }.onSuccess { controller ->
            agentBrowser = controller
            savedInstanceState?.getBundle("agentBrowser")?.let(controller::restoreState)
            lifecycleScope.launch(Dispatchers.IO) {
                runCatching { BrowserIntegration.publish(this@MainActivity, manager.paths, controller.connection) }
                    .onFailure { withContext(Dispatchers.Main) { browserUnavailable = "Agent 连接准备失败，普通浏览仍可用；请检查同名 Skill 或重新打开应用。" } }
            }
        }.onFailure { browserUnavailable = "受控浏览器需要支持独立资料的新版 WebView，请从设置更新内核。" }
        setContent {
            TanukiTheme {
                val s by manager.state.collectAsState()
                val versions by updates.releases.collectAsState()
                val components by manager.components.state.collectAsState()
                val workspaceStorage by manager.workspaceStorage.state.collectAsState()
                val ubuntuSpeed by manager.components.sourceTests.getValue(RuntimeComponent.UBUNTU).state.collectAsState()
                val nodeSpeed by manager.components.sourceTests.getValue(RuntimeComponent.NODE).state.collectAsState()
                val npmSelection by manager.npmSources.state.collectAsState()
                val npmSpeed by manager.npmSources.speed.state.collectAsState()
                val npmSources=remember(npmSelection.version) { manager.npmSources.sources(npmSelection.version) }
                val tools by manager.requiredTools.collectAsState()
                // 传输进度由进度条自行 collect，不能在这里 collect：否则每个分块都会重组整页。
                val phoneWriteAllowed by manager.phoneFiles.writeAllowed.collectAsState()
                val appUpdate by appUpdates.state.collectAsState()
                val apkUpdateCheck by apkUpdateChecks.state.collectAsState()
                val dshUpdateCheck by dshUpdateChecks.state.collectAsState()
                val remoteHost by manager.remoteHost.ui.collectAsState()
                val deviceCondition by deviceConditions.state.collectAsState()
                val chatStatus by (application as TanukiApp).chatNotifications.status.collectAsState()
                val nodeRequirement=remember(s.dsh,components.dshInstalled) { manager.components.dshNodeRequirement(s.dsh).orEmpty() }
                val ubuntuSources=remember(components.selectedUbuntuVersion) { manager.components.sources(RuntimeComponent.UBUNTU) }
                val nodeSources=remember(components.selectedNodeVersion) { manager.components.sources(RuntimeComponent.NODE) }
                val webSupport by browser.support.collectAsState()
                var legacyShim by remember { mutableStateOf(getSharedPreferences("web", MODE_PRIVATE).getBoolean("legacyPromise", true)) }
                var blobExport by remember { mutableStateOf(getSharedPreferences("web", MODE_PRIVATE).getBoolean("blobExport", true)) }
                var earlyStart by remember { mutableStateOf(getSharedPreferences("runtime", MODE_PRIVATE).getBoolean(EarlyRuntimeStart.PREFERENCE, true)) }
                var nativeUiMode by remember {
                    mutableStateOf(
                        DshUiMode.parse(
                            getSharedPreferences(DshUiMode.PREFERENCE_FILE, MODE_PRIVATE)
                                .getString(DshUiMode.PREFERENCE_KEY, DshUiMode.NATIVE.storageValue)
                        )
                    )
                }
                // 首次启动引导：升级安装不算新用户，避免更新后被整套引导拦住。
                val upgradedInstall = remember {
                    runCatching {
                        val info = packageManager.getPackageInfo(packageName, 0)
                        info.lastUpdateTime - info.firstInstallTime > 60_000L
                    }.getOrDefault(false)
                }
                // 首次启动引导：在首帧前读取本地记录，只有首次启动或未完成首次流程会自动展开；
                // 跳过和版本提示只留在首页提示条，不重复整套引导。
                val onboarding = remember {
                    OnboardingController(applicationContext, BuildConfig.VERSION_NAME, upgradedInstall)
                }
                val onboardingPresentation = onboarding.presentation(nativeUiMode.isNative)
                var nativeFallback by remember { mutableStateOf<String?>(null) }
                var nativeChatRequest by remember { mutableStateOf<String?>(null) }
                val connectionId = s.remote.agentConnectionId
                val sshOnly = connectionId != null && !s.remote.connected
                val agentReady = connectionId != null || (components.ubuntuInstalled && components.nodeInstalled)
                val agents = remember(connectionId, s.remote.cookieScope, agentReady) {
                    AgentPool(manager, connectionId)
                }
                DisposableEffect(agents) { onDispose { agents.close() } }
                val endpointReady = !sshOnly && manager.cookieReady() &&
                    (s.remote.connected || (s.service == ServiceState.RUNNING && s.recovery.mode == RecoveryMode.NORMAL))
                val origin = manager.origin
                val launchUrl = manager.authenticatedUrl
                // 绑定本次连接，避免在切换主机后把旧会话的回调发送到新端点。
                val nativeEndpointProvider: () -> DshEndpoint? = remember(
                    endpointReady, origin, launchUrl, s.remote.cookieScope, connectionId
                ) {
                    val scope = s.remote.cookieScope
                    val fixed = if (endpointReady && origin != null && launchUrl != null) DshEndpoint(origin, launchUrl) else null
                    val provider = {
                        fixed?.takeIf {
                            manager.cookieReady() && manager.origin == it.origin && manager.authenticatedUrl == it.launchUrl &&
                                manager.state.value.remote.let { remote -> remote.cookieScope == scope && remote.agentConnectionId == connectionId }
                        }
                    }
                    provider
                }
                val nativeClient = remember(nativeEndpointProvider) { DshNativeClient(endpointProvider = nativeEndpointProvider) }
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
                val approvalController = remember(nativeClient) {
                    DshApprovalController(
                        endpointProvider = nativeEndpointProvider,
                        scope = lifecycleScope,
                        toolLookup = { sessionId, callId -> nativeController.tool(sessionId, callId) }
                    )
                }
                val composerRecorder = remember(nativeClient) {
                    DshComposerSendRecorder(DshNativeComposerRemote(nativeClient))
                }
                val nativeComposer = remember(nativeClient) {
                    DshComposerController(
                        client = DshComposerClient(composerRecorder),
                        drafts = if (s.remote.connected) com.tanuki.ui.MemoryDshDraftStore() else SharedPreferencesDshDraftStore(this@MainActivity),
                        scope = lifecycleScope,
                        onSent = nativeController::onPromptAccepted
                    )
                }
                val nativeState by nativeController.state.collectAsState()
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
                LaunchedEffect(nativeClient) { nativeFallback = null }
                LaunchedEffect(nativeClient, nativeUiMode, nativeFallback) {
                    if (nativeUiMode.isNative && endpointReady && nativeFallback == null) {
                        approvalController.start()
                        nativeController.refresh()
                    } else {
                        approvalController.close()
                        nativeController.clear()
                    }
                }
                fun setNativePreference(enabled: Boolean) {
                    val mode = if (enabled) DshUiMode.NATIVE else DshUiMode.OFFICIAL
                    nativeUiMode = mode
                    nativeFallback = null
                    getSharedPreferences(DshUiMode.PREFERENCE_FILE, MODE_PRIVATE).edit()
                        .putString(DshUiMode.PREFERENCE_KEY, mode.storageValue).apply()
                }
                var storageUsage by remember { mutableStateOf("点击统计各目录的实际占用") }
                var notices by remember { mutableStateOf<String?>(null) }
                var confirmation by remember { mutableStateOf<String?>(null) }
                var pendingFailureRetry by remember { mutableStateOf<FailureRetry?>(null) }
                var chatNotifyDialog by remember { mutableStateOf(false) }
                var selected by remember { mutableStateOf<Release?>(null) }
                val deviceInfo = remember { manager.deviceInfo() }
                val backgroundResult by produceState<String?>(null, s.stage) {
                    value = withContext(Dispatchers.IO) { manager.paths.read("background-diagnostics.json") }
                }
                val freeBytes by produceState(0L) {
                    while (true) {
                        value = withContext(Dispatchers.IO) { manager.paths.base.usableSpace }
                        delay(5_000)
                    }
                }
                val dark = com.tanuki.ui.design.TanukiDesign.tokens.isDark
                val colors = MaterialTheme.colorScheme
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
                LaunchedEffect(dark, colors.background, colors.surface) {
                    window.statusBarColor = colors.background.toArgb()
                    window.navigationBarColor = colors.background.toArgb()
                    WindowCompat.getInsetsController(window, window.decorView).apply {
                        isAppearanceLightStatusBars = !dark
                        isAppearanceLightNavigationBars = !dark
                    }
                }
                TanukiUi(
                    model = TanukiUiModel(s, webSupport, versions, emptyList(), storageUsage, deviceInfo,
                        backgroundResult, legacyShim, blobExport, BuildConfig.VERSION_NAME, freeBytes,liveLogs=manager.log.recent,
                        earlyStart=earlyStart,
                        components=components,ubuntuSources=ubuntuSources,nodeSources=nodeSources,
                        ubuntuSpeed=ubuntuSpeed,nodeSpeed=nodeSpeed,nodeRequirement=nodeRequirement,workspaceStorage=workspaceStorage,
                        tools=tools,npmSelection=npmSelection,npmSources=npmSources,npmSpeed=npmSpeed,transfers=manager.fileTransfers.state,
                        appUpdate=appUpdate,appInstallAllowed=appUpdates.installAllowed(),fileFullscreen=fileViewerFullscreen,
                        apkUpdateCheck=apkUpdateCheck,dshUpdateCheck=dshUpdateCheck,
                        remoteHost=remoteHost.saved,remote=remoteHost.status,remoteBusy=remoteHost.busy,
                        remoteMessage=remoteHost.message,remoteError=remoteHost.error,
                        remotePendingFingerprint=remoteHost.pendingFingerprint,
                        remotePendingHost=remoteHost.pendingHost,
                        remoteProfiles=remoteHost.profiles,
                        remoteActiveProfileId=remoteHost.activeProfileId,
                        remoteStage=remoteHost.stage,
                        remoteCompletedStages=remoteHost.completedStages,
                        remoteFailure=remoteHost.failure,
                        remoteAttemptSucceeded=remoteHost.attemptSucceeded,
                        remoteLocalPort=remoteHost.localPort,
                        remoteAttemptConfig=remoteHost.attemptConfig,
                        remoteAttemptProfileId=remoteHost.attemptProfileId,
                        cookieReady=manager.cookieReady(),
                        chatNotifications=chatStatus,
                        nativeDshPreferred=nativeUiMode.isNative,nativeDshFallback=nativeFallback,
                        deviceCondition=deviceCondition,
                        onboarding=onboardingPresentation),
                    callbacks = TanukiUiCallbacks(
                        command = { command ->
                            pendingFailureRetry = null
                            when (command) {
                                "START", "HEALTH", "BACKGROUND", "TOOLS" -> action(command)
                                "CANCEL" -> { manager.cancel(); updates.cancel() }
                                "UBUNTU_INSTALL", "UBUNTU_REINSTALL", "UBUNTU_UNINSTALL", "NODE_INSTALL", "NODE_REINSTALL", "NODE_UNINSTALL",
                                "INIT", "BASE", "STOP", "RESTART", "SLIM", "WEBVIEW_CHECK", "RECONNECT", "EXPORT", "BACKUP", "RESTORE", "RESUME_UPDATE", "CACHE",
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
                        checkDshUpdate = { requestUpdateNotifications(); dshUpdateChecks.startCheck(force = true) },
                        importFiles = { importFiles.launch(arrayOf("*/*")) },
                        measureStorage = {
                            storageUsage = "正在统计实际分配空间…"
                            lifecycleScope.launch {
                                storageUsage = withContext(Dispatchers.IO) {
                                    runCatching { measureDirectories() }.getOrElse { "统计失败：${Redact.text(it.message ?: "未知错误")}" }
                                }
                            }
                        },
                        toggleLegacy = { enabled ->
                            legacyShim = enabled
                            getSharedPreferences("web", MODE_PRIVATE).edit().putBoolean("legacyPromise", enabled).apply()
                        },
                        toggleBlob = { enabled ->
                            blobExport = enabled
                            getSharedPreferences("web", MODE_PRIVATE).edit().putBoolean("blobExport", enabled).apply()
                        },
                        toggleEarlyStart = { enabled ->
                            earlyStart = enabled
                            getSharedPreferences("runtime", MODE_PRIVATE).edit().putBoolean(EarlyRuntimeStart.PREFERENCE, enabled).apply()
                            manager.event(if (enabled) "已开启：下次启动应用时自动运行上次正常停止的 DSH" else "已关闭：启动应用后需手动运行 DSH")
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
                        connectDsh = { browser.connect() },
                        selectSource = { component,id -> runCatching { manager.components.selectSource(component,id) }.onFailure(manager::fail) },
                        selectVersion={ component,version->runCatching { manager.components.selectVersion(component,version) }.onFailure(manager::fail) },
                        testSources=manager.components::testSources,
                        prepareSources=manager.components::prepareSources,
                        cancelSourceTests={manager.components.sourceTests.getValue(it).cancel()},
                        selectNpmSource={id->runCatching { manager.npmSources.select(id) }.onFailure(manager::fail)},
                        prepareNpmSources=manager.npmSources::prepare,
                        testNpmSources=manager.npmSources::test,
                        cancelNpmSourceTests=manager.npmSources.speed::cancel,
                        refreshWorkspaceStorage=manager::refreshWorkspaceStorage,
                        saveWorkspaceCapacity={limit -> withContext(Dispatchers.IO) { manager.configureWorkspaceCapacity(limit) }},
                        reinstallDsh = { release -> selected=release;confirmation="DSH_REINSTALL" },
                        uninstallDsh = { release -> selected=release;confirmation="DSH_UNINSTALL" },
                        cacheDsh = { release -> selected=release;confirmation="DSH_STAGE" },
                        loadInstalledDsh = { manager.components.installedDshDetails() },
                        switchInstalledDsh = { version -> action("DSH_SWITCH", version) },
                        uninstallInstalledDsh = { version -> action("DSH_UNINSTALL", version) },
                        setFullscreen = dshWindowMode::setFullscreen,
                        openBrowser = {
                            (application as TanukiApp).hideBrowserOverlay()
                            (application as TanukiApp).startBrowserBackground()
                        },
                        toggleBrowserControl = {
                            agentBrowser?.let { controller ->
                                val state = controller.state.value
                                if (!state.closed && !state.rendererFailed && !state.privatePage) {
                                    if (state.authorizedClient != null) controller.takeControl() else controller.grantConnection()
                                }
                            }
                        },
                        openBrowserOverlay = ::requestBrowserOverlay,
                        checkAppUpdates = { requestUpdateNotifications(); appUpdates.check() },
                        downloadAppUpdate = appUpdates::download,
                        installAppUpdate = ::confirmApplicationUpdate,
                        cancelAppUpdate = appUpdates::cancel,
                        cancelTransfer = { manager.fileTransfers.cancel(it) },
                        testRemoteHost = manager.remoteHost::test,
                        connectRemoteHost = manager.remoteHost::connect,
                        confirmRemoteHostKey = manager.remoteHost::confirmHostKey,
                        cancelRemoteHostKey = manager.remoteHost::cancelHostKey,
                        disconnectRemoteHost = manager.remoteHost::disconnect,
                        stopManagedRemote = manager.remoteHost::stopManagedRemote,
                        forgetRemoteHost = manager.remoteHost::forget,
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
                        toggleNativeDsh = ::setNativePreference,
                        // 独立 Activity 由系统负责进入/返回，不加 Compose 页面或窗口自定义转场。
                        openSessionManager = { startActivity(DshSessionManagerActivity.intent(this@MainActivity)) },
                        retryNativeDsh = {
                            nativeFallback = null
                            if (nativeUiMode.isNative && s.service == ServiceState.RUNNING) nativeController.refresh()
                        },
                        onboardingContinue = onboarding::advance,
                        onboardingBack = onboarding::back,
                        onboardingSkip = onboarding::skip,
                        onboardingPrepare = prepare@ {
                            if (manager.hasActiveOperation || updates.hasActiveOperation || appUpdates.hasActiveOperation) return@prepare
                            val command = when (localPreparationAction(manager.state.value, manager.components.state.value, manager.requiredTools.value)) {
                                LocalPreparationAction.BUSY -> return@prepare
                                LocalPreparationAction.OPEN_CHAT -> { dshOpenRequest += 1; return@prepare }
                                LocalPreparationAction.RECOVERY -> { confirmation = "RESUME_UPDATE"; return@prepare }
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
                        },
                        onboardingCancelPrepare = { manager.cancel(); updates.cancel() },
                        onboardingRefreshDevice = onboarding::refreshDevice,
                        onboardingSelectInterface = ::setNativePreference,
                        onboardingComplete = { finish ->
                            val current = manager.state.value
                            val canOpenChat = (current.remote.connected && manager.cookieReady()) ||
                                localPreparationAction(current, manager.components.state.value,
                                    manager.requiredTools.value) == LocalPreparationAction.OPEN_CHAT
                            if (finish != OnboardingFinish.FIRST_MESSAGE || canOpenChat) {
                                onboarding.complete()
                                when (finish) {
                                    OnboardingFinish.FIRST_MESSAGE -> dshOpenRequest += 1
                                    OnboardingFinish.REMOTE -> remoteOpenRequest += 1
                                    OnboardingFinish.HOME -> Unit
                                }
                            } else manager.event("助手连接尚未就绪，请先完成当前准备或启动，再进入对话")
                        },
                        onboardingOpen = { onboarding.open() },
                        onboardingDismissBanner = onboarding::dismissBanner,
                        onboardingDismissUpgrade = onboarding::dismissUpgradeNotice
                    ),
                    browserView = browser.view,
                    nativeDshPage = { modifier, openOfficial ->
                        ChatSurface(
                            this@MainActivity, nativeClient, nativeController, nativeComposer,
                            approvalController, agents, modifier,
                            host = if (s.remote.connected || sshOnly) s.remote.host else "本机",
                            online = endpointReady, sshOnly = sshOnly,
                            installed = s.environment == EnvironmentState.READY, busy = s.operationActive, agentReady = agentReady,
                            onBrowser = ::requestBrowserOverlay,
                            onLink = { url ->
                                require(OriginPolicy.browserPage(url, manager.origin))
                                if (com.tanuki.web.DshOAuth.requiresPrivateTab(java.net.URI(url))) {
                                    android.widget.Toast.makeText(this@MainActivity, "请从 DSH 官方页面发起登录", android.widget.Toast.LENGTH_LONG).show()
                                } else {
                                    check(agentBrowser?.newTab(url) != null)
                                    browserOpenRequest++
                                }
                            },
                            onHosts = { remoteOpenRequest++ },
                            onOfficial = openOfficial,
                            onStart = {
                                if (!s.operationActive && !sshOnly && !s.remote.connected) {
                                    if (s.environment == EnvironmentState.READY) action("START") else confirmation = "INIT"
                                }
                            }
                        )
                    },
                    browserOpenRequest = browserOpenRequest,
                    dshOpenRequest = dshOpenRequest,
                    filesOpenRequest = filesOpenRequest,
                    remoteOpenRequest = remoteOpenRequest,
                    browserControl = browserControl,
                    filesPage = { modifier, bottomInset ->
                        val descriptor = externalDescriptor
                        val externalDocument = descriptor?.let { current ->
                            remember(current.uri, current.displayName, current.mimeType, current.bytes, current.persistedRead, current.openToken) {
                                ContentDocument.create(this@MainActivity, current)
                            }
                        }
                        WorkspaceFilesPage(workspaceFiles,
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
                        agentBrowser?.let { AgentBrowserPage(it, modifier, browserUnavailable,
                            onShowOverlay = ::requestBrowserOverlay,
                            onHideOverlay = { (application as TanukiApp).hideBrowserOverlay() }, openRequest = browserOpenRequest,
                            fullscreen = browserFullscreen, onFullscreen = onBrowserFullscreen,
                            onSettings = onOpenSettings, bottomInset = bottomInset,
                            // 完整工作区使用中央按钮，独立小窗仍保留本地控制入口。
                            showControlBar = onOpenSettings == null) }
                            ?: Column(modifier) {
                                Text(browserUnavailable ?: "浏览器暂不可用")
                                if (onOpenSettings != null) TextButton(onClick = onOpenSettings) { Text("设置") }
                            }
                    }
                )
                val chatNotificationRoute = ChatNotificationRoutePolicy.route(
                    nativeUiMode,
                    endpointReady,
                    nativeFallback,
                    s.web == WebState.CONNECTED
                )
                val chatTarget = pendingChatSession
                val chatDecision = chatTarget?.let { target ->
                    ChatNotificationTargetPolicy.decide(
                        target = target,
                        route = chatNotificationRoute,
                        nativeSelectedId = nativeState.selectedId,
                        nativeLoading = nativeState.loading,
                        nativeUnavailable = nativeState.unavailableReason != null,
                        nativeRequestIssued = nativeChatRequest == target
                    )
                }
                LaunchedEffect(chatTarget, chatDecision, chatNotificationRoute, nativeState.selectedId,
                    nativeState.loading, nativeState.unavailableReason, s.web) {
                    val target = chatTarget ?: run { nativeChatRequest = null; return@LaunchedEffect }
                    when (chatDecision) {
                        ChatNotificationDecision.REQUEST_NATIVE -> {
                            // 原生目标未确认前保留 pending；列表失败回退官方时仍可转交。
                            if (nativeChatRequest != target) {
                                nativeChatRequest = target
                                agents.select(null)
                                nativeController.openSession(target)
                            }
                        }
                        ChatNotificationDecision.CONSUMED -> {
                            pendingChatSession = null
                            nativeChatRequest = null
                        }
                        ChatNotificationDecision.WAIT_FOR_FALLBACK -> {
                            nativeFallback = nativeState.unavailableReason?.let(Redact::text)
                        }
                        ChatNotificationDecision.WAIT_FOR_WEB -> Unit
                        ChatNotificationDecision.OPEN_OFFICIAL -> {
                            nativeChatRequest = null
                            consumeChatSessionWhenReady(s.web)
                        }
                        null -> Unit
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
                    AlertDialog(onDismissRequest = { confirmation = null; pendingFailureRetry = null }, title = { Text(confirmationTitle(command)) },
                        text = { Text(confirmationMessage(command, selected, pendingFailureRetry?.takeIf { it.command == command }?.version)) },
                        confirmButton = {
                            TextButton(onClick = {
                                when (command) {
                                    "INIT", "BASE", "STOP", "SLIM", "UBUNTU_INSTALL", "UBUNTU_REINSTALL", "UBUNTU_UNINSTALL", "NODE_INSTALL", "NODE_REINSTALL", "NODE_UNINSTALL" -> action(command, pendingFailureRetry?.takeIf { it.command == command }?.version)
                                    "DSH_UNINSTALL" -> action(command, pendingFailureRetry?.takeIf { it.command == command }?.version ?: selected?.version)
                                    "DSH_SWITCH" -> action(command, pendingFailureRetry?.takeIf { it.command == command }?.version)
                                    "DSH_REINSTALL" -> selected?.let { updates.install(it,true) }
                                    "DSH_STAGE" -> selected?.let(updates::stage)
                                    "RESTART" -> lifecycleScope.launch {
                                        try { manager.stop(); action("START") }
                                        catch (cancelled: CancellationException) { throw cancelled }
                                        catch (error: Throwable) { manager.fail(error) }
                                    }
                                    "RECOVERY_TRIAL", "RECOVERY_SAFE" -> action(command)
                                    "RECONNECT" -> if (browser.needsRecreation || s.web == WebState.RENDER_ERROR) recreate() else browser.connect(true)
                                    "WEBVIEW_CHECK" -> if (browser.needsRecreation) recreate() else browser.checkSupport(true)
                                    "UPDATE" -> selected?.let(updates::install)
                                    "RESTORE" -> updates.restore()
                                    "RESUME_UPDATE" -> updates.resumeInterrupted()
                                    "EXPORT" -> exportProject.launch("${getString(R.string.app_name)}-projects.zip")
                                    "BACKUP" -> lifecycleScope.launch(Dispatchers.IO) {
                                        try {
                                            manager.fileTransfers.track("创建应用私有数据快照") {
                                                manager.mutation.withLock {
                                                    check(!manager.hasLiveChild && manager.state.value.service in setOf(ServiceState.STOPPED, ServiceState.FAILED, ServiceState.INTERRUPTED)) { "请先停止 DSH" }
                                                    DataSnapshots.create(manager.paths); manager.event("应用私有数据快照完成")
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
                                                    RuntimeManager.deleteTree(manager.paths.downloads)
                                                    manager.paths.downloads.mkdirs(); manager.event("下载缓存已清除")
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
        "INIT", "BASE" -> "准备精简运行环境"
        "STOP" -> "停止服务"
        "RESTART" -> "重启服务"
        "RECOVERY_TRIAL" -> "尝试恢复正常模式"
        "RECOVERY_SAFE" -> "退出试用并回到安全模式"
        "UPDATE" -> "安装所选 DSH 版本"
        "DSH_UNINSTALL" -> "卸载 DSH 程序"
        "DSH_SWITCH" -> "切换已安装 DSH 版本"
        "DSH_REINSTALL" -> "重新安装当前 DSH"
        "DSH_STAGE" -> "安装 DSH 备用程序"
        "UBUNTU_INSTALL" -> "安装精简 Ubuntu"
        "UBUNTU_REINSTALL" -> "重新安装 Ubuntu"
        "UBUNTU_UNINSTALL" -> "卸载 Ubuntu 镜像"
        "NODE_INSTALL" -> "安装 Node.js"
        "NODE_REINSTALL" -> "重新安装 Node.js"
        "NODE_UNINSTALL" -> "卸载 Node.js"
        "RESTORE" -> "恢复数据快照"
        "RESUME_UPDATE" -> "检查当前版本"
        "SLIM" -> "整理 Ubuntu 安装缓存"
        "WEBVIEW_CHECK" -> "重新检测 WebView"
        "RECONNECT" -> "重新加载官方网页"
        "EXPORT" -> "导出项目"
        "BACKUP" -> "备份私有数据"
        "CACHE" -> "清除下载缓存"
        else -> "确认操作"
    }

    private fun confirmationMessage(command: String, release: Release?, targetVersion: String? = null): String = when (command) {
        "INIT", "BASE" -> "下载所选 Ubuntu Base ${manager.components.selected(RuntimeComponent.UBUNTU).version} ARM64 精简镜像，不含桌面。${if(command=="INIT") "随后安装所选 Node.js ${manager.components.selected(RuntimeComponent.NODE).version} 与官方 DSH ${RuntimeManager.DSH}，仅添加必要工具。" else "本次只验证 App 内 Linux 启动。"}\n\nUbuntu 下载源：${manager.components.sourceFor(RuntimeComponent.UBUNTU).title}；Node.js 下载源：${manager.components.sourceFor(RuntimeComponent.NODE).title}。每个版本使用对应官方 SHA-256 校验。建议预留 4 GB 空间；模型上下文会发送至你选择的服务商。"
        "UBUNTU_INSTALL", "UBUNTU_REINSTALL" -> "下载 Ubuntu Base ${targetVersion ?: manager.components.selected(RuntimeComponent.UBUNTU).version} ARM64，来源：${manager.components.sourceFor(RuntimeComponent.UBUNTU).title}。验证该镜像对应的官方 SHA-256 后安装基础工具。${if(command=="UBUNTU_REINSTALL") "Ubuntu 内自行安装的软件与系统修改会被替换。" else ""}\n\n独立 Node.js、DSH 引擎、配置、会话与项目保留；失败时恢复原 Ubuntu。请先停止 DSH。"
        "UBUNTU_UNINSTALL" -> "移除 Ubuntu 镜像及其中安装的软件。Node.js 将迁移并保留在独立目录；DSH 程序、配置、会话、快照和项目保留。重新安装 Ubuntu 后才能再次运行 DSH。请先停止服务。"
        "NODE_INSTALL", "NODE_REINSTALL" -> "下载 Node.js ${targetVersion ?: manager.components.selected(RuntimeComponent.NODE).version} ARM64，来源：${manager.components.sourceFor(RuntimeComponent.NODE).title}。验证该版本压缩包、pnpm 和 DSH 的兼容性后再替换；失败时保留当前 Node。Ubuntu、DSH 程序、配置、会话与项目保留。请先停止服务。"
        "NODE_UNINSTALL" -> "只移除 Node.js 与 pnpm 工具层，保留 Ubuntu、DSH 程序、配置、会话与项目。重新安装 Node.js 后才能再次运行 DSH。请先停止服务。"
        "DSH_UNINSTALL" -> "卸载 DSH ${targetVersion ?: release?.version ?: ""} 的备用程序目录，保留配置、会话、插件、Skill、项目、数据快照和其他已安装版本。当前使用版本不能卸载；卸载失败会回滚并保留原程序。请先停止服务。"
        "DSH_SWITCH" -> "切换到已安装 DSH ${targetVersion ?: "所选版本"}；执行兼容性检查并保留切换前快照。请先停止服务。"
        "DSH_STAGE" -> "下载并安装官方 DSH ${release?.version ?: "所选版本"} 程序，使用隔离目录检查启动；不打开正式会话，不更改当前版本或数据。较旧版本可先安装为备用，再恢复匹配的数据快照。请先停止服务。"
        "DSH_REINSTALL" -> "移除并重新安装当前 DSH ${release?.version ?: ""} 的官方程序与依赖。配置、会话、插件和项目保留；若下载失败，引擎会保持待安装，可重试。请先停止服务。"
        "EXPORT" -> "导出工作区文件，默认排除常见凭据文件。运行中可以导出；发现文件在读取期间变化时会提示重试。整个工作区不是同一时刻的快照，仍需检查源文件中的敏感内容。"
        "CACHE" -> "只删除下载压缩包和未完成下载，不删除环境或项目。"
        "RECOVERY_TRIAL" -> "将停止当前服务并通过你的插件与配置启动正常模式；2 分钟内再次失败会自动回到安全模式。不会删除项目、会话、程序或配置。"
        "RECOVERY_SAFE" -> "将退出正常模式试用并重新用最小救援配置启动；不加载你的插件与配置，项目、会话、程序和配置均保留。"
        "UPDATE" -> "安装官方 DSH ${release?.version ?: "所选版本"}，先进行候选启动检查、备份，再切换。请先停止服务。检查不使用正式模型凭据，正式服务保留官方调度设置。"
        "BACKUP" -> "请先停止服务。快照包含私有凭据与会话，仅保存在 App 内；卸载会丢失，不能作为跨设备备份。"
        "RESTORE" -> "请先停止服务。恢复会覆盖快照之后的会话与配置；项目代码不回滚。"
        "RESUME_UPDATE" -> "检查当前已切换版本并保留现有数据与官方调度设置。失败时保留恢复入口，不自动回滚项目。"
        "SLIM" -> "启用后续安装的精简策略并清理 apt 下载缓存，保留已安装工具、版权文件、会话和项目。请先停止 DSH。"
        "WEBVIEW_CHECK" -> "重新检测会重新加载网页，可能丢失尚未保存的草稿；本机 DSH 任务继续由服务管理。"
        "RECONNECT" -> "重新连接会加载网页，可能丢失尚未保存的草稿；本机 DSH 任务继续由服务管理。"
        else -> "可能中断正在运行的任务。无法可靠判断所有 Agent 子任务状态，停止后不会自动重放操作。"
    }

    private suspend fun measureDirectories(): String {
        val lines=mutableListOf<String>()
        val directories=listOf(
            "Linux 环境" to manager.paths.runtime, "DSH 程序" to manager.paths.engines,
            "配置、会话和扩展" to manager.paths.data, "工作区" to manager.paths.workspaces,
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
    private fun openDshPage(url: String) {
        if (!OriginPolicy.browserPage(url, manager.origin)) return
        val controller = agentBrowser
        val runtime = manager
        val opened = if (controller == null) false else if (com.tanuki.web.DshOAuth.isAuthorization(url)) {
            val origin = runtime.origin; val identity = runtime.authenticatedUrl
            origin != null && identity != null && controller.openDshAuthorization(url, origin, identity) {
                runtime.origin to runtime.authenticatedUrl
            }
        } else controller.newTab(url) != null
        if (!opened) {
            android.widget.Toast.makeText(this, controller?.state?.value?.notice ?: browserUnavailable ?: "浏览器暂不可用，请先检查 WebView", android.widget.Toast.LENGTH_LONG).show()
            return
        }
        if (android.provider.Settings.canDrawOverlays(this)) (application as TanukiApp).showBrowserOverlay()
        else {
            // Keep a usable login tab even if the user declines the OS overlay permission.
            browserOpenRequest++
            overlayPermissionPrompt = true
        }
    }
    private fun requestBrowserOverlay() {
        if (agentBrowser == null) {
            android.widget.Toast.makeText(this, browserUnavailable ?: "浏览器暂不可用，请先检查 WebView", android.widget.Toast.LENGTH_LONG).show()
            return
        }
        if (android.provider.Settings.canDrawOverlays(this)) (application as TanukiApp).showBrowserOverlay()
        else overlayPermissionPrompt = true
    }
    private fun consumeBrowserIntent(value: Intent?) {
        if (value?.getBooleanExtra(com.tanuki.browser.BrowserService.OPEN_BROWSER, false) == true) {
            value.removeExtra(com.tanuki.browser.BrowserService.OPEN_BROWSER)
            browserOpenRequest++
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
                    filesOpenRequest++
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
        filesOpenRequest++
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
        consumeBrowserIntent(intent)
        consumeChatIntent(intent)
        consumeExternalDocumentIntent(intent, restored = false)
    }
    private fun confirmApplicationUpdate() {
        if (!appUpdates.installAllowed()) {
            android.widget.Toast.makeText(this, "请先停止 DSH，并等待环境与文件任务结束", android.widget.Toast.LENGTH_LONG).show()
            return
        }
        if (android.os.Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
            android.app.AlertDialog.Builder(this).setTitle("允许安装豆芽更新")
                .setMessage("需要在系统设置中允许此应用安装更新。授权后请返回应用，再次点击安装；不会自动安装或清除数据。")
                .setNegativeButton("取消", null).setPositiveButton("前往设置") { _, _ ->
                    runCatching { startActivity(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))) }
                        .onFailure { appUpdates.installerFailed() }
                }.show()
            return
        }
        android.app.AlertDialog.Builder(this).setTitle("覆盖更新豆芽？")
            .setMessage("已核对同包名、同签名和更高版本。Ubuntu、Node.js、DSH 与项目会保留；请勿卸载旧应用。下一步仍需在 Android 安装器中确认。")
            .setNegativeButton("取消", null).setPositiveButton("继续安装") { _, _ ->
                appUpdates.prepareInstall { installer ->
                    if (!isFinishing && !isDestroyed) runCatching {
                        check(appUpdates.installAllowed())
                        startActivity(installer)
                    }.onFailure { appUpdates.installerFailed() }
                }
            }.show()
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
        if (sessionId.isBlank() || sessionId.length > 128 || !sessionId.all { it.code in 0x21..0x7e }) return
        pendingChatSession = sessionId
        dshOpenRequest += 1
    }

    private fun consumeChatSessionWhenReady(web: WebState) {
        val sessionId = pendingChatSession ?: return
        if (web != WebState.CONNECTED) return
        pendingChatSession = null
        // 页面连通时侧栏可能收起/还没渲染；脚本会展开侧栏与工作区分组，并在实际选中后返回 true。
        lifecycleScope.launch {
            repeat(15) {
                val opened = CompletableDeferred<Boolean>()
                browser.openSession(sessionId) { opened.complete(it) }
                if (withTimeoutOrNull(1200) { opened.await() } == true) return@launch
                delay(300)
            }
            if (!isFinishing && !isDestroyed) {
                android.widget.Toast.makeText(this@MainActivity,
                    "无法定位该会话，请在 DSH 侧栏手动打开；任务本身未受影响", android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        importEvent?.let { event ->
            outState.putString("workspaceImportId", event.id)
            outState.putString("workspaceImportProject", event.projectName)
            outState.putInt("workspaceImportCount", event.fileCount)
        }
        val b = Bundle(); browser.save(b); outState.putBundle("web", b)
        agentBrowser?.let { controller -> val state = Bundle(); controller.saveState(state); outState.putBundle("agentBrowser", state) }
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
        activityResumed = false
        applyChatForeground()
        agentBrowser?.setVisible(false)
        super.onPause()
    }
    override fun onDestroy() {
        val callback = filesCallback
        filesCallback = null
        callback?.onReceiveValue(null)
        browserBackgroundHost?.let { agentBrowser?.detachBackgroundHost(it) }
        browserBackgroundHost = null
        // The application and foreground browser service own tabs/RPC, not this Activity.
        browser.destroy()
        super.onDestroy()
    }

    private fun chooseDshFiles(intent: Intent, callback: ValueCallback<Array<Uri>>) {
        // 上一个系统选择器尚未返回时，拒绝新请求，避免旧结果串到新网页。
        if (filesCallback != null) { callback.onReceiveValue(null); return }
        filesCallback = callback
        try { chooser.launch(intent) }
        catch (_: android.content.ActivityNotFoundException) { cancelDshFiles() }
        catch (_: SecurityException) { cancelDshFiles() }
    }

    private fun finishDshFiles(resultCode: Int, data: Intent?) {
        val callback = filesCallback
        filesCallback = null
        val uris = runCatching { DshFileChooser.result(resultCode, data) }.getOrNull()
        if (resultCode == RESULT_OK && (callback == null || uris == null)) {
            android.widget.Toast.makeText(this, "未能取得附件，页面可能已重建，请重新选择文件", android.widget.Toast.LENGTH_LONG).show()
        }
        callback?.onReceiveValue(uris)
    }

    private fun cancelDshFiles() {
        val callback = filesCallback
        filesCallback = null
        callback?.onReceiveValue(null)
        android.widget.Toast.makeText(this, "无法打开系统文件选择器，请稍后重试", android.widget.Toast.LENGTH_LONG).show()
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
            filesOpenRequest++
        }
    }
    private suspend fun exportProjects(uri: Uri, transferId: Long) = manager.mutation.withLock {
        contentResolver.openOutputStream(uri, "w")!!.use { output ->
            com.tanuki.storage.ProjectArchive.write(manager.paths.workspaces, manager.paths.base, output) { manager.fileTransfers.update(transferId, it) }
        }
        manager.event("项目导出完成，不含 DSH 私有数据")
    }
    private suspend fun saveDownload(url: String, uri: Uri, cookie: String?) = manager.fileTransfers.track("下载网页文件") { id ->
        require(OriginPolicy.sameOrigin(url, manager.origin)) { "下载服务来源已变更" }
        val c = URL(url).openConnection() as HttpURLConnection
        c.instanceFollowRedirects = false; c.connectTimeout = 15000; c.readTimeout = 30000
        c.setRequestProperty("Accept-Encoding", "identity")
        cookie?.let { c.setRequestProperty("Cookie", it) }
        try {
            check(c.responseCode == 200) { "下载失败 HTTP ${c.responseCode}" }
            val total = if (c.contentEncoding.isNullOrBlank() || c.contentEncoding == "identity") c.contentLengthLong else -1L
            manager.fileTransfers.update(id, 0, total)
            contentResolver.openOutputStream(uri, "w")!!.use { out ->
                c.inputStream.use { manager.fileTransfers.copy(it, out, id, total) }
            }
            manager.event("官方文件下载完成")
        } finally { c.disconnect() }
    }
}
