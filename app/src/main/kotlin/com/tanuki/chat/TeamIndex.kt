// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.chat

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.Base64
import java.util.UUID

private val roomUuid = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
private val roomHost = Regex("phone|[a-f0-9]{64}")
private val roomField = Regex("[A-Za-z0-9._-]{1,128}")
private val roomStates = setOf(
    "queued","sending","running","waiting","stopping","unconfirmed","cancelFailed","released",
    "done","empty","missing","changed","cancelled","left","error","interrupted",
)

// 只保存由豆芽分配的路由标识和枚举。不要把指令、答案、连接地址或模型配置放入索引。
internal data class TeamEntry(
    val runId: String, val host: String, val generation: String, val agent: String, val session: String,
    val turn: String, val role: String, val state: String,
) {
    init {
        require(roomUuid.matches(runId) && roomHost.matches(host) && roomField.matches(session))
        require(generation.isEmpty() || host != "phone" && roomField.matches(generation))
        require(turn.isEmpty() || roomUuid.matches(turn))
        require(agent in setOf("CODEX","CLAUDE","GEMINI","OPENCODE","ANTIGRAVITY","QWEN","GOOSE","PI","CUSTOM"))
        require(role in setOf("none","planner","executor","reviewer") && state in roomStates)
    }
    override fun toString() = "TeamEntry(" + state + ")"
}

internal data class TeamPhase(val phase: String, val time: Long, val entries: List<TeamEntry>) {
    init {
        require(phase in setOf("work","discuss","summary") && time >= 0 && entries.size in 1..5)
    }
    override fun toString() = "TeamPhase(" + entries.size + ")"
}

internal data class TeamRoom(val id: String, val phases: List<TeamPhase>) {
    init {
        require(roomUuid.matches(id) && phases.size in 1..8)
        val ids = phases.flatMap { p -> p.entries.map { it.runId } }
        require(ids.size == ids.distinct().size)
    }
    override fun toString() = "TeamRoom(" + phases.size + ")"
}

internal class TeamIndex(saved: List<TeamRoom>) {
    var rooms = saved.toList()
        private set
    // 旧页面在进程重建后也不能误操作，同一房间内的成员不可由名称定位。
    var revision = UUID.randomUUID().leastSignificantBits ushr 12
        private set
    private val forgotten = mutableSetOf<String>()

    fun update(snapshot: TeamRoom): Boolean {
        if (snapshot.id in forgotten || rooms.firstOrNull() == snapshot) return false
        rooms = (listOf(snapshot) + rooms.filterNot { it.id == snapshot.id }).take(LIMIT)
        revision++
        return true
    }

    private fun original(at: Long, id: String): TeamRoom {
        check(at == revision)
        return rooms.single { it.id == id }
    }

    fun find(at: Long, id: String, run: String) =
        original(at,id).phases.flatMap { it.entries }.single { it.runId == run }

    fun forget(at: Long, id: String) {
        val chosen = original(at,id)
        forgotten.add(id)
        rooms = rooms - chosen
        revision++
    }

    companion object {
        const val LIMIT = 20
        private const val FORMAT = 1
        private const val MAX_CHARS = 640_000

        fun encode(rooms: List<TeamRoom>): String {
            require(rooms.size <= LIMIT && rooms.distinctBy { it.id }.size == rooms.size)
            val raw = ByteArrayOutputStream()
            DataOutputStream(raw).use { out ->
                out.writeByte(FORMAT)
                out.writeByte(rooms.size)
                for (room in rooms) {
                    out.writeUTF(room.id)
                    out.writeByte(room.phases.size)
                    for (phase in room.phases) {
                        out.writeUTF(phase.phase)
                        out.writeLong(phase.time)
                        out.writeByte(phase.entries.size)
                        for (r in phase.entries) {
                            out.writeUTF(r.runId)
                            out.writeUTF(r.host)
                            out.writeUTF(r.generation)
                            out.writeUTF(r.agent)
                            out.writeUTF(r.session)
                            out.writeUTF(r.turn)
                            out.writeUTF(r.role)
                            out.writeUTF(r.state)
                        }
                    }
                }
            }
            return Base64.getEncoder().encodeToString(raw.toByteArray()).also { require(it.length <= MAX_CHARS) }
        }

        fun decode(encoded: String): List<TeamRoom> {
            require(encoded.length in 1..MAX_CHARS)
            val input = DataInputStream(ByteArrayInputStream(Base64.getDecoder().decode(encoded)))
            return input.use { src ->
                require(src.readUnsignedByte() == FORMAT)
                val rows = List(src.readUnsignedByte().also { require(it <= LIMIT) }) {
                    val id = src.readUTF()
                    val phases = List(src.readUnsignedByte().also { require(it in 1..8) }) {
                        val phase = src.readUTF()
                        val time = src.readLong()
                        val entries = List(src.readUnsignedByte().also { require(it in 1..5) }) {
                            TeamEntry(src.readUTF(),src.readUTF(),src.readUTF(),src.readUTF(),
                                src.readUTF(),src.readUTF(),src.readUTF(),src.readUTF())
                        }
                        TeamPhase(phase,time,entries)
                    }
                    TeamRoom(id,phases)
                }
                require(src.read() == -1 && rows.distinctBy { it.id }.size == rows.size)
                rows
            }
        }
    }
}
