package com.tanuki.runtime

import android.app.*
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
import com.tanuki.MainActivity
import com.tanuki.TanukiApp
import com.tanuki.R
import com.tanuki.ui.label
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine

internal const val STOP_REQUEST_GENERATION = "runtime-stop-generation"

class RuntimeService : Service() {
    private val manager get() = (application as TanukiApp).runtime
    private val appUpdates get() = (application as TanukiApp).appUpdates
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var wake: PowerManager.WakeLock? = null
    private var wakeRenewal: Job? = null
    private val starts = kotlinx.coroutines.flow.MutableStateFlow(0)
    private var owner = -1L
    private var idleExit=false
    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("runtime", "本机开发环境", NotificationManager.IMPORTANCE_LOW))
        startForeground(1, notification("准备运行环境"))
        owner = manager.foregroundAttached()
        scope.launch {
            var notifiedAt = 0L
            combine(manager.state, manager.fileTransfers.state, appUpdates.state, manager.localAgentCounts,
                manager.control.backgroundState) { snapshot, transfers, apk, _, _ -> Triple(snapshot, transfers, apk) }
                .combine(starts) { snapshot, startId -> snapshot to startId }
                .collectLatest { (packet, startId) ->
                val (s, transfers, apk) = packet
                val now = android.os.SystemClock.elapsedRealtime()
                if ((!s.operationActive && !apk.busy) || now - notifiedAt >= 500) {
                    getSystemService(NotificationManager::class.java).notify(1, notification(when {
                        s.operationActive -> s.stage
                        apk.busy -> apk.message
                        transfers.isNotEmpty() -> transfers.first().label
                        watchingClients() && s.service != ServiceState.RUNNING -> "本机终端和工具 · ${manager.localAgentCount} 个进程"
                        else -> buildString {
                            append("环境 ${s.environment.label} · 服务 ${s.service.label}")
                            when (s.recovery.mode) {
                                RecoveryMode.SAFE -> append(" · 安全模式")
                                RecoveryMode.PROBATION -> append(" · 正常模式试用")
                                RecoveryMode.NORMAL -> Unit
                            }
                            if (manager.hasPendingAutoRestart) append(" · 等待自动重启")
                        }
                    }, s, transfers, apk))
                    notifiedAt = now
                }
                val policy = retention(s)
                if (policy.keepAwake) keepAwake() else releaseWake()
                if (startId > 0 && policy.idle) {
                    delay(500)
                    while (startId == starts.value && retention(manager.state.value).idle &&
                        (manager.hasActiveOperation || (application as TanukiApp).updates.hasActiveOperation ||
                            appUpdates.hasActiveOperation)) delay(100)
                    if (startId == starts.value && retention(manager.state.value).idle && stopSelfResult(startId)) {
                        idleExit = true
                        stopForeground(STOP_FOREGROUND_REMOVE)
                    }
                }
            }
        }
    }
    private fun notification(text: String, snapshot: Snapshot = manager.state.value,
        transfers: List<FileTransferProgress> = manager.fileTransfers.state.value,
        apk: com.tanuki.update.AppUpdateState = appUpdates.state.value): Notification {
        val target = Intent(this, MainActivity::class.java)
        if (apk.busy && !snapshot.operationActive) target.action = com.tanuki.update.UpdateNotifier.OPEN_APP_UPDATE
        val content = PendingIntent.getActivity(this, 0, target, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val action = if (apk.busy && !snapshot.operationActive) "查看应用更新" else "返回豆芽"
        val active = snapshot.operationActive || apk.busy || transfers.isNotEmpty()
        val first = transfers.firstOrNull()
        val fraction = if (snapshot.operationActive) snapshot.measuredFraction()
            else if (apk.busy) {
                if (apk.total > 0 && apk.phase == com.tanuki.update.AppUpdatePhase.DOWNLOADING) (apk.received.toDouble() / apk.total).toFloat().coerceIn(0f, 1f) else null
            }
            else first?.takeIf { it.total > 0 }?.let { (it.received.toDouble() / it.total).toFloat().coerceIn(0f, 1f) }
        val timing = if (snapshot.operationActive) snapshot.timing else if (apk.busy) OperationTiming(startedAtMillis = apk.startedAt) else first?.timing ?: OperationTiming()
        return Notification.Builder(this, "runtime")
            .setSmallIcon(if (active) android.R.drawable.stat_sys_download else android.R.drawable.stat_sys_download_done)
            .setContentTitle(getString(R.string.app_name) + if (active) " · 正在处理" else " 本机服务")
            .setContentText(text).setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(content).setOngoing(true).setOnlyAlertOnce(true)
            .apply {
                if (active) {
                    setProgress(100, fraction?.let { (it * 100).toInt() } ?: 0, fraction == null)
                    if (timing.startedAtMillis > 0) {
                        setWhen(System.currentTimeMillis() - (android.os.SystemClock.elapsedRealtime() - timing.startedAtMillis).coerceAtLeast(0))
                        setUsesChronometer(true)
                    }
                }
            }.addAction(Notification.Action.Builder(null, action, content).build()).build()
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (idleExit) {
            startForeground(1, notification("准备运行环境"))
            idleExit = false
        }
        starts.value = startId
        when (intent?.action) {
            "INIT" -> manager.initialize()
            "RUNTIME_REPAIR" -> manager.backends.current.repair()
            "CLIENTS" -> Unit
            "DSH_INSTALL" -> manager.installDsh()
            "BASE" -> manager.initialize(true)
            "START", "START_EARLY" -> {
                if (intent.hasExtra(START_REQUEST_GENERATION)) {
                    manager.start(early = intent.action == "START_EARLY",
                        expectedGeneration = intent.getLongExtra(START_REQUEST_GENERATION, -1L))
                } else manager.event("启动请求缺少运行身份，已忽略；请从界面重新启动")
            }
            "HEALTH" -> manager.healthCheck()
            "TOOLS" -> manager.installRequiredTools()
            "BACKGROUND" -> manager.backgroundProbe()
            "SLIM" -> manager.slimUbuntu()
            "UBUNTU_INSTALL" -> installComponent(RuntimeComponent.UBUNTU, false, intent)
            "UBUNTU_REINSTALL" -> installComponent(RuntimeComponent.UBUNTU, true, intent)
            "UBUNTU_UNINSTALL" -> manager.backends.current.uninstall()
            "NODE_INSTALL" -> installComponent(RuntimeComponent.NODE, false, intent)
            "NODE_REINSTALL" -> installComponent(RuntimeComponent.NODE, true, intent)
            "NODE_UNINSTALL" -> manager.components.uninstall(RuntimeComponent.NODE)
            "DSH_UNINSTALL" -> manager.components.uninstallDsh(intent.getStringExtra("version"))
            "DSH_SWITCH" -> manager.components.switchDsh(intent.getStringExtra("version"))
            "RECOVERY_TRIAL" -> scope.launch {
                try { manager.tryNormalMode() }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Throwable) { manager.fail(error) }
            }
            "RECOVERY_SAFE" -> scope.launch {
                try { manager.returnToSafeMode() }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Throwable) { manager.fail(error) }
            }
            "STOP" -> {
                // 旧通知没有代次，不能把它当作用户对当前 DSH 的停止确认。
                val generation = intent.getLongExtra(STOP_REQUEST_GENERATION, -1L)
                if (generation >= 0) manager.scope.launch {
                    try { manager.stopServiceRequest(generation) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (error: Throwable) { manager.fail(error) }
                }
            }
        }
        return START_NOT_STICKY
    }
    private fun installComponent(component: RuntimeComponent, force: Boolean, intent: Intent) {
        try { manager.components.install(component, force, intent.getStringExtra("version")) }
        catch (error: Exception) { manager.fail(error, "component-${component.name.lowercase()}") }
    }
    private fun watchingClients() = manager.control.background && manager.localAgentCount > 0
    private fun retention(s: Snapshot) = runtimeRetention(
        s.service, s.operationActive || appUpdates.state.value.busy || manager.fileTransfers.state.value.isNotEmpty(),
        watchingClients(), manager.hasPendingAutoRestart,
    )
    private fun keepAwake() {
        if (wakeRenewal?.isActive == true) return
        val lease = wake ?: getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Tanuki:runtime")
            .apply { setReferenceCounted(false) }.also { wake = it }
        wakeRenewal = scope.launch {
            while (isActive) {
                // Renew independently of state changes; a lost owner still releases within two minutes.
                lease.acquire(120_000L)
                delay(90_000L)
            }
        }
    }
    private fun releaseWake() {
        wakeRenewal?.cancel(); wakeRenewal = null
        wake?.let { if (it.isHeld) it.release() }; wake = null
    }
    override fun onDestroy() {
        releaseWake();scope.cancel()
        // 安装、更新、终端及 Agent 都有独立的生命周期，服务替换不代表用户取消。
        manager.foregroundDetached(owner, idleExit)
        super.onDestroy()
    }
    override fun onBind(intent: Intent?): IBinder? = null
}
