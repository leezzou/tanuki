// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.host.net

import java.nio.ByteBuffer
import java.util.Base64
import org.json.JSONObject

/** 原配对范围保持只读。临时许可仅绑定到刚完成核对的连接对象，不发送也不落盘。 */
internal class PtyPermit private constructor(
    private val owner: HostCredential,
    val temporary: Boolean,
) {
    fun belongsTo(endpoint: HostCredential) = owner === endpoint

    fun bind(call: HostCall): HostCall {
        hostCheck(call.method.startsWith("terminal."),"forbidden")
        return HostCall(call.method,call.params,call.agentId,call.sessionId,call.taskId,call.seq,call.id,this)
    }

    companion object {
        fun from(owner: HostCredential, info: JSONObject): PtyPermit? {
            val entries = info.optJSONArray("capabilities") ?: return null
            if (info.opt("terminal") != true ||
                (0 until entries.length()).none { entries.opt(it) == "terminal" }) return null
            val temporary = "terminal" !in owner.permissions
            if (temporary) {
                if (info.opt("terminalDeviceId") != owner.deviceId) return null
                try {
                    owner.checkInfo(info)
                } catch (_: HostFailure) {
                    return null
                }
            } else if (info.has("terminalDeviceId")) return null
            return PtyPermit(owner,temporary)
        }
    }
}

internal fun JSONObject.canOpenTerminal(owner: HostCredential): Boolean = PtyPermit.from(owner,this) != null

internal sealed interface PtyReceipt
internal class PtyListing(val terminals: List<PtySnapshot>) : PtyReceipt
internal class PtySnapshot(
    val id: String, val state: String, val cols: Int, val rows: Int, val epoch: Long,
    val ack: Long, val floor: Long, val latest: Long, val created: Long, val updated: Long,
) : PtyReceipt {
    val readable get() = state == "running" || state == "exited"
    fun same(other: PtySnapshot) = id == other.id && created == other.created
    override fun toString() = "PtySnapshot($state)"
}
internal class PtyPage(
    val snapshot: PtySnapshot, val text: String, val next: Long, val more: Boolean, val lost: Boolean,
) : PtyReceipt {
    override fun toString() = "PtyPage(next=$next,more=$more,lost=$lost)"
}

/** 仅允许当前配对工作区的七种操作。输入、输出和审批编号不进入异常或调试记录。 */
internal object PtyProtocol {
    private val fields = mapOf(
        "terminal.list" to setOf("workspaceId"),
        "terminal.request" to setOf("workspaceId","cols","rows"),
        "terminal.attach" to setOf("workspaceId","terminalId","expectedEpoch"),
        "terminal.read" to setOf("workspaceId","terminalId","epoch","after","waitMs"),
        "terminal.write" to setOf("workspaceId","terminalId","epoch","inputSeq","data"),
        "terminal.resize" to setOf("workspaceId","terminalId","epoch","inputSeq","cols","rows"),
        "terminal.close" to setOf("workspaceId","terminalId","epoch"),
    )
    private val states = setOf("pending","running","denied","expired","exited","closed","failed")
    private const val INPUT = 8192

    fun validate(device: HostCredential, method: String, args: JSONObject, permit: PtyPermit? = null) {
        hostCheck("terminal" in device.permissions || permit?.belongsTo(device) == true,"forbidden")
        hostCheck(args.opt("workspaceId") == device.workspaceId,"forbidden")
        val expected = fields[method] ?: throw HostFailure("invalid_request")
        val names = args.keys().asSequence().toSet()
        hostCheck(names == expected || method == "terminal.read" && names == expected - "waitMs","invalid_request")
        try {
            for (key in names) when (key) {
                "workspaceId" -> Unit
                "terminalId" -> validHost(hostIdPattern.matches(args.atom(key)))
                "data" -> validHost(bytes(args,key,INPUT).isNotEmpty())
                "cols" -> validHost(args.number(key,500) >= 10)
                "rows" -> validHost(args.number(key,250) >= 3)
                "inputSeq" -> validHost(args.number(key,100000) > 0)
                "waitMs" -> args.number(key,20000)
                else -> args.number(key)
            }
        } catch (_: Exception) { throw HostFailure("invalid_request") }
    }

    private fun bytes(row: JSONObject, key: String, limit: Int): String {
        val raw = row.opt(key) as? String ?: throw HostFailure("protocol")
        validHost(raw.length <= ((limit + 2) / 3) * 4)
        try {
            val data = Base64.getDecoder().decode(raw)
            validHost(data.size <= limit && Base64.getEncoder().encodeToString(data) == raw)
            return Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString()
        } catch (_: Exception) { throw HostFailure("protocol") }
    }

    fun inputs(text: String): List<String> {
        hostCheck(text.length in 1..262144 && Charsets.UTF_8.newEncoder().canEncode(text),"invalid_request")
        val all = text.toByteArray()
        hostCheck(all.size <= 262144,"capacity")
        return buildList {
            var start = 0
            while (start < all.size) {
                var end = minOf(start + INPUT,all.size)
                while (end < all.size && (all[end].toInt() and 192) == 128) end--
                add(Base64.getEncoder().encodeToString(all.copyOfRange(start,end)))
                start = end
            }
        }
    }

    private fun snapshot(row: JSONObject): PtySnapshot {
        val id = row.atom("terminalId")
        val state = row.atom("state")
        validHost(hostIdPattern.matches(id) && state in states && row.atom("code",true).length <= 64)
        val item = PtySnapshot(id,state,row.number("cols",500).toInt(),row.number("rows",250).toInt(),
            row.number("epoch"),row.number("ack",100000),row.number("floor"),row.number("latest"),
            row.number("createdAt"),row.number("updatedAt"))
        validHost(item.cols >= 10 && item.rows >= 3 && item.latest >= item.floor &&
            item.latest - item.floor <= 2048 && item.epoch >= 0 &&
            (state != "pending" || item.epoch == 0L && item.latest == 0L && item.ack == 0L))
        return item
    }

    fun decode(call: HostCall, value: JSONObject): PtyReceipt {
        val args = call.params
        if (call.method == "terminal.list") {
            val items = value.rows("terminals",128).map(::snapshot)
            validHost(items.map { it.id }.distinct().size == items.size)
            return PtyListing(items)
        }
        val item = snapshot(value)
        if (call.method != "terminal.request") validHost(item.id == args.opt("terminalId"))
        if (args.has("epoch")) validHost(item.epoch == args.number("epoch"))
        when (call.method) {
            "terminal.request" -> validHost(item.state == "pending" && item.cols.toLong() == args.number("cols") &&
                item.rows.toLong() == args.number("rows"))
            "terminal.attach" -> validHost(item.readable && item.epoch == args.number("expectedEpoch") + 1)
            "terminal.close" -> validHost(!item.readable && item.state != "pending")
            "terminal.write","terminal.resize" -> {
                validHost(item.ack == args.number("inputSeq"))
                if (call.method.endsWith("resize")) validHost(item.cols.toLong() == args.number("cols") &&
                    item.rows.toLong() == args.number("rows"))
            }
            "terminal.read" -> {
                val after = args.number("after")
                val lost = value.flag("lost")
                val more = value.flag("more")
                val next = value.number("next",item.latest)
                val from = maxOf(after,item.floor)
                validHost(item.readable && next >= from && (next < item.latest) == more && lost == (after < item.floor))
                val text = bytes(value,"data",65536)
                validHost((next > from) == text.isNotEmpty() && (!more || next > from))
                return PtyPage(item,text,next,more,lost)
            }
            else -> throw HostFailure("protocol")
        }
        return item
    }
}
