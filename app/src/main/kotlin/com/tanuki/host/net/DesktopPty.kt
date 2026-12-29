// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.host.net

import org.json.JSONObject

/** 不向终端页面开放原始主机请求，也不向界面暴露配对凭据。 */
internal class DesktopPty(
    val cwd: String,
    private val workspace: String,
    private val current: () -> Boolean,
    private val rpc: suspend (HostCall) -> JSONObject,
) {
    fun valid() = current()
    private suspend fun perform(method: String, vararg fields: Pair<String, Any>): PtyReceipt {
        hostCheck(valid(),"stale")
        val params = JSONObject().put("workspaceId",workspace)
        fields.forEach { (name,value) -> params.put(name,value) }
        val call = HostCall("terminal.$method",params)
        val result = rpc(call)
        hostCheck(valid(),"stale")
        return PtyProtocol.decode(call,result)
    }

    suspend fun list() = (perform("list") as PtyListing).terminals

    suspend fun create(cols: Int, rows: Int) =
        perform("request","cols" to cols,"rows" to rows) as PtySnapshot

    suspend fun attach(row: PtySnapshot) = (perform("attach","terminalId" to row.id,
        "expectedEpoch" to row.epoch) as PtySnapshot).also { validHost(it.same(row)) }

    suspend fun read(row: PtySnapshot, after: Long) = (perform("read","terminalId" to row.id,
        "epoch" to row.epoch,"after" to after,"waitMs" to 12000) as PtyPage).also {
            validHost(it.snapshot.same(row))
        }

    suspend fun write(row: PtySnapshot, data: String) = (perform("write","terminalId" to row.id,
        "epoch" to row.epoch,"inputSeq" to row.ack + 1,"data" to data) as PtySnapshot).also {
            validHost(it.same(row))
        }

    suspend fun resize(row: PtySnapshot, cols: Int, rows: Int) = (perform("resize","terminalId" to row.id,
        "epoch" to row.epoch,"inputSeq" to row.ack + 1,"cols" to cols,"rows" to rows) as PtySnapshot).also {
            validHost(it.same(row))
        }

    suspend fun close(row: PtySnapshot) {
        val receipt = perform("close","terminalId" to row.id,"epoch" to row.epoch) as PtySnapshot
        validHost(receipt.same(row))
    }
}
