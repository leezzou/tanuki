// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.chat

import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.TanukiApp
import com.tanuki.runtime.AgentProgram
import com.tanuki.runtime.RuntimeManager
import com.tanuki.runtime.SecretVault
import com.tanuki.runtime.operationActive
import com.tanuki.runtime.usingPhone
import java.io.DataInputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test

/** 在独立验证包中把实际 Node 资产、一次性授权、Android 本地端口和 Go 转换器串起来。 */
class RebuiltBudgetDeviceTest {
    @Test fun protectedGeminiRequest(): Unit = runBlocking(Dispatchers.IO) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("budgetFixture") == "isolated")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "com.tanuki.modern.rewrite.workspacecheck")
        val runtime = (context.applicationContext as TanukiApp).runtime
        check(runtime.awaitInitialized())
        com.tanuki.lockIdleFixture(runtime)
        try {
            runtime.requireLocalAgentsIdle()
            check(!runtime.hasLiveChild && !runtime.state.value.operationActive && runtime.state.value.remote.usingPhone)
            val tmp = runtime.paths.guestTmp.toPath()
            check(!Files.isSymbolicLink(tmp))
            val dir = Files.createTempDirectory(Files.createDirectories(tmp), "limit-").toFile()
            try {
                context.assets.open("cli/model-gateway.cjs").use { File(dir, "gateway.cjs").writeBytes(it.readBytes()) }
                File(dir, "exercise.cjs").writeText(script)
                ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { run(runtime, dir, it) }
            } finally { RuntimeManager.deleteTree(dir) }
        } finally { runtime.mutation.unlock() }
    }

    private suspend fun run(runtime: RuntimeManager, dir: File, server: ServerSocket) = coroutineScope {
        val vault = object : SecretVault {
            val fields = mutableMapOf<String, String>()
            override fun put(name: String, value: String) { fields[name] = value }
            override fun get(name: String) = fields[name]
            override fun remove(name: String) { fields.remove(name) }
        }
        val model = "fixture-model"
        val store = AccountProfiles(vault)
        val id = store.saveFromEditor(mapOf(
            "name" to "预算测试", "provider" to "deepseek", "apiKey" to "fixture-only",
            "baseUrl" to "http://127.0.0.1:${server.localPort}/v1", "model" to model,
            "models" to listOf(model), "agents" to listOf("GEMINI")
        ), false)
        val row = store.get(id)
        val read = store.specs.read(row, model, "fixture")
        store.specs.set(row, model, "fixture", ChannelAccess.editRevision(row),
            read["specRevision"] as String, mapOf("outputCap" to 256))
        val binding = checkNotNull(store.binding(AgentProgram.GEMINI))
        val guest = runtime.launcher.start(runtime.paths.root,
            listOf("/opt/node/bin/node", "/tmp/${dir.name}/exercise.cjs"))
        try {
            // 三次各用独立票据。前两条必须在本机失败，只有第三条可到达回环。
            val grants = JSONArray()
            repeat(3) { grants.put(KeyPort.passes.issue(binding, row, store, null, null)) }
            guest.process.outputStream.use { it.write(grants.toString().toByteArray()) }
            val single = async(Dispatchers.IO) {
                server.soTimeout = 17_000
                server.accept().use { connection ->
                    connection.soTimeout = 4_000
                    val source = DataInputStream(connection.getInputStream())
                    val headers = StringBuilder()
                    while (!headers.endsWith("\r\n\r\n")) {
                        check(headers.length < 8192)
                        headers.append(source.readUnsignedByte().toChar())
                    }
                    check(headers.startsWith("POST /v1/chat/completions HTTP/1.1\r\n"))
                    val length = headers.lines().single { it.startsWith("Content-Length:") }.substringAfter(':').trim().toInt()
                    check(length in 1..8192)
                    val raw = ByteArray(length).also(source::readFully).toString(Charsets.UTF_8)
                    val request = JSONObject(raw)
                    check(request.getInt("max_tokens") == 256 && request.getString("model") == model)
                    check("accepted" in raw && "denied" !in raw && "think=" !in raw && "thinkingBudget" !in raw)
                    connection.getOutputStream().write("HTTP/1.1 429 Too Many Requests\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                }
            }
            check(guest.process.waitFor(22, TimeUnit.SECONDS)) { "预算检查运行超时" }
            check(guest.process.exitValue() == 0) { "预算检查进程状态 ${guest.process.exitValue()}" }
            single.await()
            server.soTimeout = 250
            try {
                server.accept().use { error("冲突请求不应出站") }
            } catch (_: SocketTimeoutException) { }
            val report = store.usageSummary(id, row.getString("revision"), ChannelAccess.editRevision(row), 1)
            check(report["requests"] == 1L)
        } finally {
            if (guest.process.isAlive) guest.stop()
            check(!guest.process.isAlive)
        }
    }

    private val script = """
        'use strict';
        const gateway=require('./gateway.cjs'),http=require('node:http'),fs=require('node:fs');
        const model='fixture-model',token=require('node:crypto').randomUUID();
        (async()=>{
          const list=JSON.parse(fs.readFileSync(0,'utf8')),issues=[];
          const server=http.createServer((req,res)=>gateway.handle({req,res,model,token,live:()=>true,
            authorize:async()=>list.shift(),onModelIncomplete:name=>issues.push(name),onDenied:()=>process.exit(2)}));
          server.listen(0,'127.0.0.1');
          await require('node:events').once(server,'listening');
          const url='http://127.0.0.1:'+server.address().port+'/v1beta/models/'+model+':generateContent';
          for(const budget of [1024,256,128]) {
            const reply=await fetch(url,{method:'POST',headers:{'x-goog-api-key':token,'content-type':'application/json'},
              body:JSON.stringify({contents:[{role:'user',parts:[{text:budget<256?'accepted':'denied'}]}],
                generationConfig:{maxOutputTokens:4096,thinkingConfig:{thinkingBudget:budget}}})});
            await reply.text();
            if(reply.status!==(budget<256?429:422))process.exit((budget<256?40:20)+Math.floor(reply.status/100));
          }
          if(list.length || issues.join(',')!=='outputCap,outputCap')process.exit(4);
          server.close();
          server.closeAllConnections();
        })().catch(()=>process.exit(5));
    """.trimIndent()
}
