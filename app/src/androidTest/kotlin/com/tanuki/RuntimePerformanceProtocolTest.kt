package com.tanuki

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** 只检查合成数值、取样完整性与设备条件，绝不启动运行环境或请求 Root。 */
class RuntimePerformanceProtocolTest {
    private fun record(): JSONObject = JSONObject().apply {
        put("shell",0.75).put("shellHot",0.5).put("files",8).put("git",11).put("npm",30)
        put("guestMs",65.34).put("nodeUserUs",34567).put("nodeSystemUs",2345).put("nodePeakKiB",123)
    }

    @Test fun requireIsolatedArm64DebugEmulator() {
        fun allows(fixture: String? = "isolated", pkg: String = "com.tanuki.modern.rewrite.workspacecheck",
                   debug: Boolean = true, type: String = "userdebug", hardware: String = "ranchu",
                   abi: String? = "arm64-v8a") = benchmarkDevice(fixture,pkg,debug,type,hardware,abi)
        assertTrue(allows())
        assertTrue(allows(hardware = "goldfish"))
        assertFalse(allows(fixture = null))
        assertFalse(allows(pkg = "com.tanuki.modern.rewrite"))
        assertFalse(allows(pkg = "other.rewrite.workspacecheck"))
        assertFalse(allows(debug = false))
        assertFalse(allows(type = "user"))
        assertFalse(allows(hardware = "physical"))
        assertFalse(allows(abi = "x86_64"))
        assertFalse(allows(abi = null))
    }

    @Test fun rejectsOutputThatIsNotTheCompleteNumericProtocol() {
        for (invalid in listOf(
            record().apply { remove("npm") }, record().put("extra","synthetic"), record().put("shell","1"),
            record().put("guestMs",-1), record().put("nodeSystemUs",1.5), record().put("nodeUserUs",true),
            record().put("nodePeakKiB",0), record().put("nodePeakKiB",1_000_000_000_000L)
        )) {
            assertTrue(runCatching { BenchmarkSample.parse(invalid.toString()) }.isFailure)
        }
        assertTrue(runCatching { BenchmarkSample.parse(" ".repeat(1025)) }.isFailure)
    }

    @Test fun onlyCompleteThreeRoundMediansRetainUnknownMemory() {
        fun row(start: Int, total: Int, peak: Int?) = BenchmarkSample.parse(
            record().put("nodePeakKiB",peak ?: JSONObject.NULL).toString()
        ) + mapOf("startMs" to start,"totalMs" to total)
        val rows = listOf(row(3,44,3),row(1,99,1),row(2,20,2))
        assertEquals(2,BenchmarkSample.median(rows)["startMs"])
        assertEquals(44,BenchmarkSample.median(rows)["totalMs"])
        assertEquals(2,BenchmarkSample.median(rows)["nodePeakKiB"]!!.toInt())
        assertNull(BenchmarkSample.median(rows.take(2) + row(3,4,null))["nodePeakKiB"])
        assertTrue(runCatching { BenchmarkSample.median(rows.take(2)) }.isFailure)
        assertTrue(runCatching { BenchmarkSample.median(rows.take(2) + (rows.last() - "npm")) }.isFailure)
    }
}
