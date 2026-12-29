// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.host.net

import java.io.Closeable
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class PairedDesktop(
    val anchor: String, val label: String, val platform: String, val phase: String, val problem: String,
    val workspace: String, val endpoint: String, val fingerprint: String, val agents: List<String>,
    val running: Int, val attention: Int, val permissions: List<String>, val connectMs: Long? = null,
    val savedRoutes: List<String> = emptyList(),
) {
    override fun toString() = "PairedDesktop($platform,$phase)"
}

internal data class DesktopLinks(
    val loading: Boolean = true, val editing: Boolean = false, val problem: String = "",
    val paired: List<PairedDesktop> = emptyList(),
)

internal interface DesktopPreferences : DesktopObserver {
    suspend fun prepare() = Unit
    fun paused(id: String): Boolean = false
    fun pause(id: String, value: Boolean) = Unit
    fun forget(id: String) = Unit
    object None : DesktopPreferences
}

/** 与应用同寿命。配对变更串行提交，任务和断线恢复各自独立，撤销与暂时断开语义不同。 */
internal class DesktopNetwork(
    parent: CoroutineScope, private val wire: HostWire, private val vault: HostVault,
    private val preferences: DesktopPreferences = DesktopPreferences.None,
    private val changed: () -> Unit,
) : Closeable {
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext.job))
    private val devices = linkedMapOf<String, DesktopHost>()
    private val lock = Mutex()
    private val checking = mutableSetOf<DesktopHost>()
    private fun savedRoutes(device: HostCredential) = (vault as? DesktopRouteVault)?.savedRoutes(device).orEmpty()
    private val mutableLinks = MutableStateFlow(DesktopLinks())
    val links = mutableLinks.asStateFlow()
    val all get() = devices.values.toList()
    var current: DesktopHost? = null
        private set
    private var ready = false
    private var editing = false
    private var issue = ""
    private var storageFailure = false
    private var observing = true
    // 附近发现只属于发起时的页面，切换后再返回同一台设备也不复用旧结果。
    @Volatile var nearbyVisit = Any()
        private set
    var onRemoved: (String) -> Unit = {}
    var teamBusy: (DesktopHost,DesktopSession) -> Boolean = { _,_ -> false }

    /** 退到后台时只停止订阅。用户暂停的设备不会因切换前后台而重连。 */
    fun observe(enabled: Boolean) {
        if (observing == enabled) return
        observing = enabled
        if (!enabled) nearbyVisit = Any()
        for (host in all) {
            if (host.phase == "blocked") continue
            if (!enabled) host.pause()
            else if (!preferences.paused(host.device.deviceId)) host.resume()
        }
    }
    val canEdit get() = scope.isActive && ready && !storageFailure && !editing
    private val restore = scope.launch { restore() }

    private fun add(device: HostCredential): DesktopHost {
        check(device.hostId !in devices && devices.values.none { it.device.deviceId == device.deviceId })
        val host = DesktopHost(scope, device, wire, { current === it }, ::publish, preferences)
        host.teamBusy = { row -> teamBusy(host,row) }
        devices[device.hostId] = host
        if (observing && !preferences.paused(device.deviceId)) host.resume()
        return host
    }

    private fun publish() {
        if (!scope.isActive) return
        val items = devices.values.map { host ->
            val d = host.device
            PairedDesktop(host.anchor, host.name, d.platform, host.phase, host.problem, d.cwd, d.endpoint, d.fingerprint,
                d.agents, host.sessions.count { it.active }, host.sessions.count { it.approval != null }, d.permissions, host.connectMs,
                savedRoutes(d))
        }
        mutableLinks.value = DesktopLinks(!ready, editing, issue, items)
        changed()
    }

    private suspend fun restore() = lock.withLock {
        try {
            preferences.prepare()
            val stored = vault.read()
            validHost(stored.size <= 16 && stored.distinctBy { it.hostId }.size == stored.size &&
                stored.distinctBy { it.deviceId }.size == stored.size)
            stored.forEach(::add)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // 保存失败不能当成空设备库，更不能用下一次配对覆盖旧档。
            storageFailure = true
            issue = "已有配对记录暂时无法读取，请解锁手机后重新打开应用"
        } finally {
            ready = true
            publish()
        }
    }

    suspend fun awaitReady() { restore.join() }

    private fun edit(start: CoroutineStart = CoroutineStart.DEFAULT, action: suspend () -> Unit): Job {
        check(scope.isActive && !editing && ready && !storageFailure)
        editing = true
        issue = ""
        publish()
        return scope.launch(start = start) {
            try {
                lock.withLock { action() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                issue = desktopProblem((e as? HostFailure)?.code ?: "storage")
            } finally {
                editing = false
                publish()
            }
        }
    }

    fun pair(invite: HostInvitation, phoneName: String): Job = edit {
        if (invite.hostId in devices) {
            issue = desktopProblem("duplicate")
            return@edit
        }
        if (devices.size >= 16) throw HostFailure("capacity")
        val device = wire.pair(invite, phoneName)
        validHost(device.hostId == invite.hostId && device.address == invite.address &&
            device.port == invite.port && device.fingerprint == invite.fingerprint &&
            devices.values.none { it.device.deviceId == device.deviceId })
        try {
            vault.write(devices.values.map { it.device } + device)
        } catch (e: Exception) {
            // 只回滚这次刚授予的新设备，不能撤掉旧连接。
            val revoked = withContext(NonCancellable) {
                withTimeoutOrNull(4500) {
                    runCatching { wire.request(device, HostCall("host.revoke")).flag("revoked") }.getOrNull()
                }
            }
            if (revoked != true) issue = "配对未保存，请在电脑端撤销刚添加的手机"
            else issue = desktopProblem("storage")
            if (e is CancellationException) throw e
            return@edit
        }
        add(device)
    }

    fun byAnchor(anchor: String): DesktopHost = checkNotNull(devices.values.singleOrNull { it.anchor == anchor })

    /** 只从本机当前电脑解析操作票据，界面不能传入新地址或新授权。 */
    fun recoveryTarget(args: Map<*, *>): PairedDesktop {
        val host = checkNotNull(current)
        check(canEdit && args["op"] == "recover" && host.key.id == args["id"] && host.ticket == args["ticket"])
        return links.value.paired.single { it.anchor == host.anchor }
    }

    private fun originalHost(snapshot: PairedDesktop): DesktopHost {
        val host = devices.values.singleOrNull { it.anchor == snapshot.anchor } ?: throw HostFailure("stale")
        val device = host.device
        hostCheck(device.endpoint == snapshot.endpoint && device.fingerprint == snapshot.fingerprint &&
            device.cwd == snapshot.workspace && device.agents == snapshot.agents && device.platform == snapshot.platform &&
            device.permissions == snapshot.permissions && snapshot.savedRoutes == savedRoutes(device), "stale")
        return host
    }

    /** 仅取同一已配对电脑的新路由。二维码中的邀请不会被兑换或保存。 */
    fun recoveryAddress(snapshot: PairedDesktop, invitation: HostInvitation): DesktopAddress =
        DesktopAddress.verified(originalHost(snapshot).device, invitation)

    // 在界面所属的串行上下文复核。即使切走后又回到同一个会话，也不能沿用旧检查结果。
    private fun routeOwner(host: DesktopHost): () -> Boolean {
        val visit = nearbyVisit
        val device = host.device
        val epoch = host.connectionEpoch
        val session = host.current?.id
        val activeSession = current?.current?.id
        val activeTicket = current?.takeIf { it.connected() }?.ticket
        val saved = savedRoutes(device)
        return {
            scope.isActive && observing && nearbyVisit === visit && devices[device.hostId] === host &&
                host.device === device && host.connectionEpoch == epoch && host.current?.id == session &&
                current?.current?.id == activeSession && current?.takeIf { it.connected() }?.ticket == activeTicket &&
                savedRoutes(device) == saved
        }
    }

    /** 不进入连接循环或编辑事务。只由发起检查的界面显示结果，不影响连接问题和状态。 */
    suspend fun checkRoute(snapshot: PairedDesktop, address: DesktopAddress): DesktopRouteCheck? {
        if (!canEdit || !observing || !address.canCheck) return null
        val host = try { originalHost(snapshot) } catch (_: HostFailure) { return null }
        if (!checking.add(host)) return null
        return try {
            val current = routeOwner(host)
            val result = wire.checkDesktopRoute(host.device.atAddress(address))
            currentCoroutineContext().ensureActive()
            result.takeIf { canEdit && current() }
        } finally {
            checking.remove(host)
        }
    }

    fun relocate(
        snapshot: PairedDesktop, address: DesktopAddress, rememberPrevious: Boolean = false,
        foreground: () -> Boolean,
    ): Job {
        val visit = nearbyVisit
        return edit {
            val host = originalHost(snapshot)
            val device = host.device
            val current = routeOwner(host)
            hostCheck(foreground() && visit === nearbyVisit && current(), "stale")
            if (rememberPrevious) {
                val source = DesktopAddress.parse(device.endpoint)
                hostCheck(vault is DesktopRouteVault && source.canRemember && !source.matchesEndpoint(address.text) &&
                    snapshot.savedRoutes.size < MAX_SAVED_ROUTES && snapshot.savedRoutes.none(source::matchesEndpoint), "conflict")
            }
            host.relocate(address, { observing && !preferences.paused(device.deviceId) }, owner = { foreground() && current() }) {
                if (rememberPrevious) (vault as DesktopRouteVault).rememberAndReplace(device, address)
                else vault.replaceAddress(device, address)
            }
        }
    }

    fun forgetRoute(snapshot: PairedDesktop, address: DesktopAddress): Job = edit {
        val host = originalHost(snapshot)
        hostCheck(address.text in snapshot.savedRoutes, "stale")
        (vault as? DesktopRouteVault ?: throw HostFailure("unsupported")).forgetRoute(host.device, address)
    }

    fun canFindNearby(snapshot: PairedDesktop): Boolean {
        if (!canEdit || !observing || wire !is NearbyWire || vault !is NearbyVault) return false
        val host = try { originalHost(snapshot) } catch (_: HostFailure) { return false }
        return host.phase == "offline" && !preferences.paused(host.device.deviceId)
    }

    fun nearbyOwner(snapshot: PairedDesktop): () -> Boolean {
        val host = originalHost(snapshot)
        val screen = nearbyVisit
        val outage = host.offlineVisit
        return { nearbyVisit === screen && host.offlineVisit === outage }
    }

    fun recoverNearby(permit: NearbyPermit): Job {
        val snapshot = permit.previous
        check(canFindNearby(snapshot))
        permit.claim()
        // 弹层可能立即关闭。先进入带 finally 的作用域，取消才不会把编辑状态永久留在忙碌中。
        return edit(CoroutineStart.UNDISPATCHED) {
            val host = originalHost(snapshot)
            val device = host.device
            hostCheck(observing && !preferences.paused(device.deviceId), "stale")
            host.relocate(permit.address, { observing && !preferences.paused(device.deviceId) }, permit) {
                (vault as NearbyVault).replaceNearby(device, permit)
            }
        }
    }

    fun pause(anchor: String) {
        val host = byAnchor(anchor)
        preferences.pause(host.device.deviceId, true)
        host.pause()
    }

    fun resume(anchor: String) {
        val host = byAnchor(anchor)
        preferences.pause(host.device.deviceId, false)
        host.resume()
    }

    fun show(anchor: String, session: String? = null, create: Boolean = false) {
        val host = byAnchor(anchor)
        require(session == null || !create && host.sessions.any { it.id == session })
        nearbyVisit = Any()
        if (current !== host) current?.leave()
        current = host
        host.focus(session, create)
        publish()
    }

    fun leave() {
        val old = current ?: return
        nearbyVisit = Any()
        current = null
        old.leave()
        publish()
    }

    fun remove(anchor: String, revoke: Boolean): Job = edit {
        val host = byAnchor(anchor)
        val device = host.device
        if (revoke) {
            try {
                validHost(wire.request(device, HostCall("host.revoke")).flag("revoked"))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                issue = "没能确认电脑已撤销授权。记录仍在，请重试或在电脑端撤销"
                return@edit
            }
            host.pause()
        }
        vault.write(devices.values.filter { it !== host }.map { it.device })
        if (host === current) {
            nearbyVisit = Any()
            current = null
        }
        devices.remove(device.hostId)
        host.close()
        onRemoved(host.key.id)
        preferences.forget(device.deviceId)
    }

    fun action(args: Map<*, *>) {
        val host = checkNotNull(current)
        check(host.key.id == args["id"])
        if (args["op"] == "resume" || args["op"] == "refresh" && host.phase == "paused") {
            check(args["ticket"] == host.ticket)
            resume(host.anchor)
        } else host.act(args)
    }

    override fun close() {
        nearbyVisit = Any()
        scope.cancel()
        current = null
        devices.values.forEach { it.close() }
        devices.clear()
    }
}
