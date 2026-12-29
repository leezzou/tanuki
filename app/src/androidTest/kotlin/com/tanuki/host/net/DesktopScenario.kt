// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.host.net

import java.io.DataInputStream
import com.tanuki.chat.tasks
import com.tanuki.chat.TeamHistory
import com.tanuki.chat.TeamEntry
import com.tanuki.chat.resolveDesktop
import com.tanuki.runtime.SecretVault
import com.tanuki.chat.TeamControl
import com.tanuki.chat.teamPort
import com.tanuki.chat.teamPeer
import com.tanuki.tasks.TaskBook
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.*
import org.json.JSONObject

/** 仅供受控模拟器和 JVM 回环。两个端口分别是真实的 Node HTTPS 服务和独立 SQLite 目录。 */
internal suspend fun exerciseDesktops(
    port: Int, native: Boolean, createVault: (() -> HostVault)? = null, cache: java.io.File? = null,
    historyVault: (() -> SecretVault)? = null,
    stage: (String) -> Unit,
) = coroutineScope {
    val memory = object : HostVault {
        var rows = emptyList<HostCredential>()
        override suspend fun read() = rows
        override suspend fun replaceAddress(expected: HostCredential, address: DesktopAddress) {
            write(rows.withVerifiedAddress(expected, address))
        }
        override suspend fun write(all: List<HostCredential>) { rows = all.toList() }
    }
    fun vault(): HostVault = createVault?.invoke() ?: memory
    val prefs = object : DesktopPreferences {
        val seen = mutableMapOf<String, Long>()
        var changes = 0
        val pausedIds = mutableSetOf<String>()
        override fun paused(id: String) = id in pausedIds
        override fun pause(id: String, value: Boolean) {
            if (value) pausedIds.add(id) else pausedIds.remove(id)
        }
        override fun unread(host: DesktopHost, row: DesktopSession) =
            row.seq > (seen[host.device.deviceId + row.id] ?: 0L)
        override fun read(host: DesktopHost, row: DesktopSession) {
            seen[host.device.deviceId + row.id] = row.seq
        }
        override fun update(host: DesktopHost, old: DesktopSession?, row: DesktopSession) { changes++ }
    }
    val tls = TlsHostWire()
    val wire = object : HostWire by tls {
        var dropReplyFor = ""
        var interrupted = false
        override suspend fun request(device: HostCredential, call: HostCall): JSONObject {
            val drop = call.method == "session.events" && dropReplyFor.isNotBlank() && call.sessionId == dropReplyFor
            val result = tls.request(device,call)
            if (drop) {
                // 真实 HTTPS 服务已产生结果，模拟把这一次响应丢在返回途中。
                dropReplyFor = ""
                interrupted = true
                throw HostFailure("offline")
            }
            return result
        }
    }
    var owner = DesktopNetwork(this, wire, vault(), prefs) {}
    suspend fun control(action: String) = withContext(Dispatchers.IO) {
        Socket().use { socket ->
            socket.soTimeout = 72_000
            socket.connect(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127,0,0,1)), port), 4_000)
            socket.getOutputStream().write((action + "\n").toByteArray(Charsets.US_ASCII))
            val input = DataInputStream(socket.getInputStream())
            val line = StringBuilder()
            while (true) {
                val b = input.readUnsignedByte()
                if (b == 10) break
                check(b in 32..126 && line.length < 2048)
                line.append(b.toChar())
            }
            JSONObject(line.toString())
        }
    }
    suspend fun until(label: String, condition: () -> Boolean) {
        stage(label)
        check(withTimeoutOrNull(59_000) {
            while (!condition()) {
                check(owner.all.none { it.phase == "blocked" })
                delay(25)
            }
            true
        } == true)
    }
    fun DesktopHost.op(name: String, vararg extra: Pair<String, Any?>): DesktopFrame {
        val view = panel().filterKeys { it in setOf("id","ticket","session","task","agent","seq") }
        return view + mapOf(*extra) + ("op" to name)
    }
    fun DesktopHost.act(name: String, vararg extra: Pair<String, Any?>) = owner.action(op(name, *extra))
    fun DesktopHost.events() = (panel()["messages"] as Map<*, *>)["events"] as List<*>
    fun DesktopHost.text() = events().filterIsInstance<Map<*, *>>().filter { it["type"] == "delta" }
        .joinToString("") { it["text"] as String }
    suspend fun create(host: DesktopHost) {
        owner.show(host.anchor, create = true)
        host.act("create", "program" to "CODEX")
        until("create") { host.current != null && host.panel()["busy"] == false && host.panel()["loaded"] == true }
        check(host.current?.agent == "CODEX" && host.sessions.size == 1)
    }
    try {
        owner.awaitReady()
        stage("pair")
        val links = control("begin").getJSONArray("data")
        val first = HostInvitation.parse(links.getString(0))
        val second = HostInvitation.parse(links.getString(1))
        for (invite in listOf(first,second)) {
            owner.pair(invite, "Android fixture").join()
            check(owner.links.value.problem.isEmpty())
        }
        until("connect") { owner.all.size == 2 && owner.all.all { it.connected() } }
        val (a,b) = owner.all
        for (host in listOf(a,b)) {
            val latency = checkNotNull(host.connectMs)
            check(latency >= 0 && host.panel()["connectMs"] == latency)
            check(owner.links.value.paired.single { it.anchor == host.anchor }.connectMs == latency)
        }
        stage("timing-verified")
        check(a.name == "Lab A" && b.name == "Lab B" && a.key != b.key)
        check(a.device.cwd != b.device.cwd && a.device.hostId != b.device.hostId)
        check(a.device.deviceId != b.device.deviceId && a.anchor != b.anchor)
        check(a.fileLimits?.maxChunk == 65536 && b.fileLimits == null)
        stage("reject-wrong-address")
        val routeB = owner.links.value.paired.single { it.anchor == b.anchor }
        val ticketBefore = b.ticket
        owner.relocate(routeB,DesktopAddress.parse(a.device.endpoint)) { true }.join()
        check(owner.links.value.problem == desktopProblem("identity"))
        check(b.connected() && b.ticket == ticketBefore && b.device.endpoint == routeB.endpoint)
        check(a.connected() && a.device.deviceId != b.device.deviceId)
        val inspect = HostCall("files.list", JSONObject().put("workspaceId", a.device.workspaceId).put("path",""))
        val files = a.fileCall(inspect).getJSONArray("entries")
        val names = (0 until files.length()).map { files.getJSONObject(it).getString("name") }
        check("A.txt" in names && "B.txt" !in names)
        check(runCatching { b.fileCall(inspect) }.isFailure)
        check(runCatching { wire.request(b.device, inspect) }.exceptionOrNull().let { it is HostFailure && it.code == "forbidden" })
        stage("two-files")
        create(a)
        check(a.panel()["terminal"] == true && b.panel()["terminal"] == false)
        check(runCatching { b.openTerminal(b.ticket) }.isFailure)
        val api = a.openTerminal(a.ticket)
        check(api.list().isEmpty())
        val row = api.create(80,24)
        check(row.state == "pending")
        check(control("allow-echo").getString("data") == "echo")
        check(runCatching { api.close(row) }.exceptionOrNull().let { it is HostFailure && it.code == "stale" })
        val ready = api.list().single()
        check(ready.same(row) && ready.state == "running")
        val attached = api.attach(ready)
        val resized = api.resize(attached,91,31)
        val firstInput = PtyProtocol.inputs("一").single()
        val written = api.write(resized,firstInput)
        check(written.ack == 2L)
        val firstOutput = api.read(written,0)
        check(firstOutput.text == "已收一" && !firstOutput.lost && !firstOutput.more)
        val another = api.attach(written)
        check(runCatching { api.write(written,firstInput) }.exceptionOrNull().let {
            it is HostFailure && it.code == "stale"
        })
        val tail = api.read(another,0)
        check(tail.text == firstOutput.text && tail.next == firstOutput.next)
        api.close(another)
        check(control("echo-done").getString("data") == "closed")
        stage("terminal-epoch")
        val one = checkNotNull(a.current).id
        val openFiles = a.op("files")
        val project = a.openFiles(openFiles)
        check(project.valid && project.host === a)
        val temp = withContext(Dispatchers.IO) {
            if (cache != null) java.nio.file.Files.createTempDirectory(cache.toPath(),"file-handoff-").toFile()
            else java.nio.file.Files.createTempDirectory("file-handoff-").toFile()
        }
        val transfer = DesktopFileTransfer(a.device.workspaceId,a.device.permissions,checkNotNull(a.fileLimits),
            { withContext(this@coroutineScope.coroutineContext.minusKey(Job)) { project.valid } },call = a::fileCall)
        try {
            val name = "cross-device.txt"
            val content = "project-A\n".repeat(16_001).toByteArray()
            val progress = mutableListOf<FileProgress>()
            suspend fun upload() {
                val input = content.inputStream()
                transfer.upload("",name,content.size.toLong(),temp,{ input.read(it) },{ progress.add(it) })
            }
            check(transfer.canUpload)
            upload()
            check(runCatching { upload() }.isFailure)
            val received = transfer.list("").entries.single { it.name == name }
            check(received.size == content.size.toLong())
            var ok = false
            transfer.download("",received,temp,{ progress.add(it) }) { file ->
                check(file.readBytes().contentEquals(content))
                ok = true
            }
            check(ok && progress.count { it.phase == FilePhase.DOWNLOAD } >= 4)
            check(withContext(Dispatchers.IO) { temp.list()?.isEmpty() == true })
            stage("files-roundtrip")
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { check(temp.deleteRecursively()) }
        }
        check(runCatching { b.openFiles(openFiles) }.isFailure)
        check(runCatching { a.openFiles(openFiles + ("session" to "other")) }.isFailure)
        val send = a.op("send","text" to "alpha-1")
        owner.action(send)
        check(runCatching { owner.action(send) }.isFailure)
        until("waiting") { a.current?.approval?.id == "a-1" && a.panel()["loaded"] == true }
        val permission = a.op("approve","approval" to "a-1")
        create(b)
        val two = checkNotNull(b.current).id
        check(!project.valid && runCatching { a.openFiles(openFiles) }.isFailure)
        check(runCatching { transfer.list("") }.isFailure)
        check(runCatching { b.openFiles(b.op("files")) }.isFailure)
        check(runCatching { b.openFiles() }.isFailure)
        check(runCatching { owner.action(permission) }.isFailure)
        check(runCatching { owner.show(b.anchor, one) }.isFailure)
        b.act("send","text" to "bravo-1")
        until("both-active") { b.current?.active == true && b.panel()["busy"] != true }
        check(a.current?.approval?.id == "a-1" && a.current?.task != b.current?.task)
        val book = TaskBook()
        fun allTasks() = book.refresh(owner.all.flatMap { it.tasks() })
        val running = allTasks()
        check(running.rows.size == 2 && running.rows.first().state == "waiting")
        val pending = running.rows.first()
        check(pending.lane.scope.host == a.key.id && pending.lane.scope.session == one)
        check(pending.lane.pulse?.mark == "a-1")
        check(running.rows.last().lane.scope.host == b.key.id && running.rows.last().state == "running")
        stage("two-tasks")
        owner.show(a.anchor, one)
        until("return") { a.panel()["loaded"] == true }
        check(runCatching { owner.action(permission) }.isFailure)
        a.act("approve","approval" to "a-1")
        until("answer") { a.current?.status == "running" && a.panel()["busy"] != true }
        owner.pause(b.anchor)
        check(!b.connected() && a.connected())
        check(control("release").getString("data") == "released")
        until("finish-a") { a.current?.status == "completed" && a.panel()["loaded"] == true }
        check(a.text() == "alpha-reply-1")
        stage("restart-address")
        val newPort = control("restart-b").getInt("data")
        val originalIdentity = b.device
        owner.relocate(routeB,DesktopAddress.parse("127.0.0.1:$newPort")) { true }.join()
        check(owner.links.value.problem.isEmpty() && b.device.port == newPort)
        check(b.device.atAddress(DesktopAddress.parse(routeB.endpoint)).sameBinding(originalIdentity))
        check(!b.connected() && prefs.paused(b.device.deviceId) && a.connected())
        check(b.sessions.single().id == two && b.current?.task != null)
        val latest = allTasks()
        check(latest.pick(pending.key) == null && latest.rows.single { it.lane.scope.host == a.key.id }.state == "completed")
        check(!latest.rows.single { it.lane.scope.host == b.key.id }.lane.online)
        owner.observe(false)
        owner.observe(true)
        until("keep-paused") { a.connected() && !b.connected() && b.phase == "paused" }
        owner.show(a.anchor,one)
        until("catch-up-a") { a.panel()["loaded"] == true }
        check(a.events().filterIsInstance<Map<*,*>>().count { it["type"] == "approval.result" } == 1)
        check(runCatching { owner.action(send) }.isFailure)
        check(b.phase == "paused" && prefs.paused(b.device.deviceId))
        owner.show(b.anchor,two)
        b.act("refresh")
        check(!prefs.paused(b.device.deviceId))
        until("resume-b") { b.connected() && b.current?.status == "completed" }
        check(prefs.unread(b, checkNotNull(b.current)))
        owner.show(b.anchor,two)
        until("catch-up") { b.panel()["loaded"] == true }
        check(b.text() == "bravo-reply-1")
        b.act("read")
        check(!prefs.unread(b, checkNotNull(b.current)))
        stage("drop-a")
        check(control("stop-a").getString("data") == "stopped")
        until("lost-a") { !a.connected() }
        check(a.connectMs == null && b.connectMs != null)
        check(owner.links.value.paired.single { it.anchor == a.anchor }.connectMs == null)
        check(b.connected() && b.selected())
        // 让协作将第二轮交给非前台电脑。断开的 A 不能收到消息，B 只接收一次。
        owner.leave()
        check(!b.selected())
        wire.dropReplyFor = two
        val group = TeamControl(this, {
            owner.all.flatMap { host -> host.sessions.map { host.teamPort(it) } }
        }, {})
        owner.teamBusy = { host,row -> group.occupied(host.teamPeer(row)) }
        val peer = b.teamPeer(b.sessions.single())
        check(peer.available)
        group.action(mapOf("op" to "preview","revision" to 0, "goal" to "bravo-2",
            "phase" to "work","picks" to listOf(mapOf("id" to peer.id)))) { error("preview") }
        val review = group.frame()["preview"] as Map<*,*>
        val confirm = mapOf("op" to "confirm","token" to review["token"],"independent" to emptyList<String>())
        group.action(confirm) { error("confirm") }
        check(runCatching { group.action(confirm) {} }.isFailure)
        until("team-read-interrupted") {
            group.refresh()
            wire.interrupted && (group.frame()["retryableReads"] as List<*>).size == 1
        }
        check(group.active && group.occupied(peer))
        b.pause()
        b.resume()
        until("team-background") {
            group.refresh()
            !group.active
        }
        check(!b.selected() && prefs.unread(b,b.sessions.single()))
        val round = (group.frame()["phases"] as List<*>).single() as Map<*,*>
        val result = (round["entries"] as List<*>).single() as Map<*,*>
        check(result["id"] == peer.id && result["state"] == "done" && result["answer"] == "bravo-reply-2")
        check(!group.occupied(peer))
        owner.show(b.anchor,two)
        stage("team-result")
        until("second-b") {
            b.current?.status == "completed" && b.panel()["loaded"] == true &&
                b.events().size >= 6 && b.panel()["busy"] == false
        }
        check(b.text() == "bravo-reply-1bravo-reply-2")
        check(b.events().filterIsInstance<Map<*, *>>().map { it["id"] }.distinct().size == b.events().size)
        check(b.events().none { "alpha-" in it.toString() })
        if (native) check(b.current?.model == "gpt-5.4")
        val snapshot = checkNotNull(group.checkpoint())
        val receipt = snapshot.phases.single().entries.single()
        check(receipt.session == two && receipt.turn == b.current?.task)
        check(receipt.resolveDesktop(owner).state == "done")
        val memoryBook = object : SecretVault {
            val values = mutableMapOf<String, String>()
            override fun get(name: String) = values[name]
            override fun put(name: String, value: String) { values[name] = value }
            override fun remove(name: String) { values.remove(name) }
        }
        fun teamStore() = TeamHistory(this, historyVault ?: { memoryBook }, { error("协作索引写入失败") })
        fun locate(row: TeamEntry) = row.resolveDesktop(owner)
        val oldBook = teamStore()
        oldBook.open()
        oldBook.observe(group.revision, group::checkpoint)
        oldBook.open()
        val beforeBook = oldBook.frame(::locate)
        check("bravo-" !in beforeBook.toString() && "Lab B" in beforeBook.toString())
        val oldAddress = mapOf("roomId" to snapshot.id, "runId" to receipt.runId,
            "historyRevision" to beforeBook.getValue("historyRevision"))
        check(oldBook.destination(oldAddress,::locate) == receipt)
        val previous = b.op("send","text" to "bravo-3")
        stage("recreate")
        val before = b.events()
        owner.close()
        owner = DesktopNetwork(this, wire, vault(), prefs) {}
        owner.awaitReady()
        val next = owner.all.single { it.name == "Lab B" }
        check(next.device.port == newPort && next.device.sameBinding(b.device))
        until("restore-b") { next.connected() && next.sessions.singleOrNull()?.id == two }
        check(next.connectMs != null)
        stage("timing-restored")
        val restoredBook = teamStore()
        restoredBook.open()
        check(runCatching { restoredBook.destination(oldAddress, ::locate) }.isFailure)
        val afterBook = restoredBook.frame(::locate)
        val currentAddress = oldAddress + ("historyRevision" to afterBook.getValue("historyRevision"))
        check(restoredBook.destination(currentAddress, ::locate) == receipt)
        check(receipt.copy(generation = java.util.UUID.randomUUID().toString()).resolveDesktop(owner).state == "revoked")
        check(!receipt.copy(turn = java.util.UUID.randomUUID().toString()).resolveDesktop(owner).canOpen)
        stage("team-index-restored")
        owner.show(next.anchor,two)
        check(runCatching { owner.action(previous) }.isFailure)
        until("restore-history") { next.panel()["loaded"] == true }
        check(next.events() == before && prefs.changes > 5)
        fun care() = next.panel()["care"] as Map<*,*>
        check(care()["archive"] == true)
        val stopped = checkNotNull(next.current)
        val args = arrayOf<Pair<String,Any?>>("item" to two,"program" to "CODEX","expected" to stopped.seq)
        next.act("draft","text" to "unsent")
        check((care()["live"] as List<*>).isEmpty())
        check(runCatching {
            next.act("care","nonce" to care()["nonce"],"action" to "archive",*args)
        }.isFailure)
        next.act("draft","text" to "")
        val archive = next.op("care","nonce" to care()["nonce"],"action" to "archive",*args)
        owner.action(archive)
        until("archived") { care()["busy"] == false && next.sessions.isEmpty() }
        check(care()["problem"] == "" && (care()["saved"] as List<*>).size == 1)
        check(!locate(receipt).canOpen && runCatching { restoredBook.destination(currentAddress, ::locate) }.isFailure)
        check(runCatching { owner.action(archive) }.isFailure)
        next.act("care","nonce" to care()["nonce"],"action" to "restore",*args)
        until("restored") { care()["busy"] == false && next.sessions.singleOrNull()?.id == two }
        check((care()["saved"] as List<*>).isEmpty())
        owner.show(next.anchor,two)
        until("archived-history") { next.panel()["loaded"] == true }
        check(next.events() == before)
        check(allTasks().rows.any { it.lane.scope.host == next.key.id && it.state == "completed" })
        stage("archive-verified")
        check(restoredBook.destination(currentAddress, ::locate) == receipt)
        owner.remove(next.anchor, revoke = true).join()
        check(owner.current == null && owner.all.size == 1 && vault().read().single().hostId == first.hostId)
        check(!locate(receipt).canOpen && runCatching { restoredBook.destination(currentAddress, ::locate) }.isFailure)
        check("Lab B" !in restoredBook.frame(::locate).toString())
        restoredBook.forget(currentAddress - "runId")
        val emptyBook = teamStore()
        emptyBook.open()
        check((emptyBook.frame(::locate)["history"] as List<*>).isEmpty())
        stage("team-index-forgotten")
        val error = runCatching { wire.request(next.device, HostCall("host.info")) }.exceptionOrNull()
        check(error is HostFailure && error.code == "forbidden")
        check(control("check").getString("data") == "checked")
        stage(if (native) "desktop-codex-ok" else "desktop-ok")
    } finally { owner.close() }
}
