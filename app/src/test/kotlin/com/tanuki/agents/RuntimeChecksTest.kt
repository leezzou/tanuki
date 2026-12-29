package com.tanuki.agents

import com.tanuki.runtime.AgentProgram
import com.tanuki.runtime.CommandResult
import com.tanuki.runtime.SelectedLaunch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RuntimeChecksTest {
    @Test fun offUntilExplicitlyEnabledAndBoundToOneNonRootGeneration() {
        for (program in DeviceToolPolicy.supported) assertEquals("off", DeviceToolPolicy.initial(program,"runtime"))
        assertEquals(listOf("off","confirm"),DeviceToolPolicy.modes["runtime"])
        assertFalse("runtime_check" in DeviceToolPolicy.offered("control","view","confirm"))
        assertNull(RuntimeChecks.permit(SelectedLaunch("test",true,true,5),5,false))
        assertNull(RuntimeChecks.permit(SelectedLaunch("test",false,true,4),5,false))
        assertNull(RuntimeChecks.permit(SelectedLaunch("test",false,true,5),5,true))
        val ticket = SelectedLaunch("test",false,true,5)
        assertSame(ticket, RuntimeChecks.permit(ticket,5,false))
    }

    @Test fun unknownMethodAndExtraFieldsAreRejectedBeforeApproval() = runBlocking {
        for ((method,params) in listOf(
            "list" to JSONObject(), "node -v" to JSONObject(), "git_version " to JSONObject(),
            "python_version" to JSONObject().put("args", "-c"),
            "node_version" to JSONObject().put("command", JSONObject.NULL)
        )) {
            val reply = RuntimeChecks.run(method,params,{ true },{ error("不应弹窗") },{ error("不应执行") })
            assertEquals("invalid_request", reply.getJSONObject("error").getString("code"))
        }
    }

    @Test fun refusalStopOrAuthorizationChangePreventsLaunchingAndReturningLateData() = runBlocking {
        var calls = 0
        var valid = true
        suspend fun request(decide: () -> Boolean) = RuntimeChecks.run("node_version",JSONObject(),{ valid },
            { decide() },{ calls++; valid = false; CommandResult(0,"v22.0.0","") })
        assertEquals("user_denied",request { false }.getJSONObject("error").getString("code"))
        assertEquals("tool_disabled",request { valid = false; true }.getJSONObject("error").getString("code"))
        assertEquals("tool_disabled",request { error("不应弹窗") }.getJSONObject("error").getString("code"))
        assertEquals(0,calls)
        valid = true
        val reply = request { true }
        assertEquals(1,calls)
        assertEquals("tool_disabled",reply.getJSONObject("error").getString("code"))
        assertFalse(reply.toString().contains("v22.0.0"))
    }

    @Test fun onlyFixedArgumentsAndSingleVersionReachEitherSide() = runBlocking {
        val checks = listOf(
            Triple("node_version",listOf("/opt/node/bin/node","--version"),"v22.21.0"),
            Triple("python_version",listOf("/usr/bin/python3","-I","-S","--version"),"Python 3.12.3"),
            Triple("git_version",listOf("/usr/bin/git","--version"),"git version 2.43.0")
        )
        for ((method,args,text) in checks) {
            var approved = 0
            val reply = RuntimeChecks.run(method,JSONObject(),{ true },{ check ->
                assertEquals(args,check.args)
                approved++
                true
            }) { check ->
                assertEquals(1,approved)
                assertEquals(args,check.args)
                CommandResult(0,text+"\n","不可回传")
            }
            assertTrue(reply.getBoolean("ok"))
            assertEquals(text.substringAfterLast(" "),reply.getJSONObject("result").getString("version"))
            assertEquals(method.substringBefore('_'),reply.getJSONObject("result").getString("program"))
            assertFalse(reply.toString().contains("不可回传"))
        }
    }

    @Test fun malformedOutputOrFailureNeverForwardsRawProcessData() = runBlocking {
        for (response in listOf(CommandResult(0,"v10.2.4\n私密",""),CommandResult(2,"v10.2.4","私密"),
            CommandResult(0,"v10.2.4-私密",""),CommandResult(0,"v10.2.4\n\n",""),
            CommandResult(0,"Python 3.12.3",""),CommandResult(0,"v123456.2.4",""))) {
            val reply = RuntimeChecks.run("node_version",JSONObject(),{ true },{ true }) { response }
            assertEquals("runtime_check_failed",reply.getJSONObject("error").getString("code"))
            assertFalse(reply.toString().contains("私密"))
        }
        val failure = RuntimeChecks.run("node_version",JSONObject(),{ true },{ true }) { error("私密") }
        assertEquals("runtime_check_failed",failure.getJSONObject("error").getString("code"))
        assertFalse(failure.toString().contains("私密"))
    }

    @Test(expected = CancellationException::class) fun preservesCancellation() {
        runBlocking { RuntimeChecks.run("node_version",JSONObject(),{ true },{ true }) { throw CancellationException() } }
    }
}
