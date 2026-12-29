// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.host.net

import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DesktopPtyProtocolTest {
    private val device = HostWireFixture.credential(permissions = listOf("chat","terminal"))
    private val id = HostWireFixture.SESSION
    private fun args() = JSONObject().put("workspaceId",device.workspaceId)
    private fun op() = args().put("terminalId",id).put("epoch",1)
    private fun row() = JSONObject().put("terminalId",id).put("state","running").put("epoch",1)
        .put("code","").put("cols",80).put("rows",26).put("floor",0).put("latest",2)
        .put("ack",1).put("createdAt",42).put("updatedAt",50)
    private fun send(method:String, data:JSONObject, owner:HostCredential = device) =
        HostProtocol.request(owner,HostCall("terminal.$method",data))
    private fun encode(text: String) = Base64.getEncoder().encodeToString(text.toByteArray())
    private fun failed(block: () -> Unit) = assertThrows(HostFailure::class.java) { block() }

    @Test fun terminalGrantAndCapabilityMustBothComeFromTheDesk() {
        val info = JSONObject().put("capabilities",JSONArray().put("terminal"))
        assertFalse(info.canOpenTerminal(device))
        info.put("terminal",true)
        assertTrue(info.canOpenTerminal(device))
        assertFalse(info.canOpenTerminal(HostWireFixture.credential()))
        assertFalse(JSONObject().put("terminal",true).canOpenTerminal(device))
        assertEquals("forbidden", failed { send("list",args(),HostWireFixture.credential()) }.code)
    }
    @Test fun liveTerminalGrantMatchesTheCurrentPairAndNeverChangesWhatWasSaved() {
        val owner = HostWireFixture.credential(agents = listOf("CODEX"))
        val info = HostWireFixture.paired().put("terminal",true)
            .put("terminalDeviceId",owner.deviceId).put("capabilities",JSONArray().put("chat").put("terminal"))
        val permit = requireNotNull(PtyPermit.from(owner,info))
        assertTrue(permit.temporary)
        assertEquals(listOf("chat"),owner.permissions)
        val call = permit.bind(HostCall("terminal.list",args()))
        val sent = HostProtocol.request(owner,call)
        assertFalse(sent.bytes.toString(Charsets.UTF_8).contains(owner.deviceId))
        assertEquals("forbidden",failed { send("list",args(),owner) }.code)
        assertEquals("forbidden",failed { HostProtocol.request(
            HostWireFixture.credential(agents=listOf("CODEX")),call) }.code)
        assertEquals("forbidden",failed { permit.bind(HostCall("agents.request")) }.code)
        for (field in listOf("terminalDeviceId","hostId","workspaceId","revision","cwd","platform")) {
            assertFalse(field,JSONObject(info.toString()).put(field,id).canOpenTerminal(owner))
        }
        assertFalse(JSONObject(info.toString()).put("permissions",JSONArray().put("chat").put("install"))
            .canOpenTerminal(owner))
        assertFalse(JSONObject(info.toString()).put("terminal",false).canOpenTerminal(owner))
        assertFalse(JSONObject(info.toString()).put("capabilities",JSONArray()).canOpenTerminal(owner))
        assertFalse(info.canOpenTerminal(device))
    }
    @Test fun framesAndDimensionsStayInsideThePairedWorkspace() {
        send("list",args())
        send("request",args().put("cols",80).put("rows",24))
        send("attach",args().put("terminalId",id).put("expectedEpoch",0))
        send("read",op().put("after",0).put("waitMs",16000))
        send("write",op().put("inputSeq",2).put("data",encode("字\r")))
        send("resize",op().put("inputSeq",3).put("cols",80).put("rows",45))
        send("close",op())
        failed { send("request",args().put("cols",80).put("rows",24).put("command","x")) }
        failed { send("list",args().put("workspaceId","other")) }
        failed { send("read",op().put("after",-1)) }
        failed { send("write",op().put("inputSeq",1).put("data","/w==")) }
        failed { send("resize",op().put("inputSeq",2).put("cols",501).put("rows",24)) }
        failed { send("write",op().put("inputSeq",1).put("data",encode("长".repeat(2800)))) }
        failed { HostProtocol.request(device,HostCall("terminal.list",args(),agentId="CODEX")) }
        failed { send("open",args()) }
    }
    @Test fun checkAcksAndGapBeforeDisplayingOrWriting() {
        val call = HostCall("terminal.read",op().put("after",0))
        val valid = row().put("floor",1).put("lost",true).put("next",2).put("more",false)
            .put("data",encode("尾部"))
        val page = PtyProtocol.decode(call,valid) as PtyPage
        assertEquals("尾部",page.text)
        assertTrue(page.lost)
        assertFalse(page.toString().contains("尾部"))
        failed { PtyProtocol.decode(call,valid.put("lost",false)) }
        valid.put("lost",true)
        failed { PtyProtocol.decode(call,valid.put("epoch",2)) }
        failed { PtyProtocol.decode(call,valid.put("epoch",1).put("next",3)) }
        val write = HostCall("terminal.write",op().put("inputSeq",1).put("data",encode("字")))
        val accepted = PtyProtocol.decode(write,row()) as PtySnapshot
        assertEquals(1L,accepted.ack)
        failed { PtyProtocol.decode(write,row().put("ack",0)) }
        failed { PtyProtocol.decode(write,row().put("terminalId",HostWireFixture.DEVICE)) }
        failed { PtyProtocol.decode(HostCall("terminal.list",args()),
            JSONObject().put("terminals",JSONArray().put(row()).put(row()))) }
    }
    @Test fun longInputSplitsOnCodePointBoundaries() {
        val text = "x".repeat(8190) + "\uD83C\uDF31".repeat(3200) + "字\u0000\r"
        val chunks = PtyProtocol.inputs(text)
        assertEquals(text,chunks.joinToString("") { String(Base64.getDecoder().decode(it)) })
        assertTrue(chunks.all { Base64.getDecoder().decode(it).size in 1..8192 })
        failed { PtyProtocol.inputs("\uD800") }
    }
}
