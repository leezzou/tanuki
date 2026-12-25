package com.tanuki

import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.agents.McpLink
import com.tanuki.runtime.*
import com.tanuki.tools.LocalTerminal
import com.tanuki.tools.TerminalFeed
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** 测试只面向有 Ubuntu、无用户数据的 ARM64 调试设备。每次创建独立临时项目并按原值恢复偏好。 */
class RuntimeBackendDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val manager get() = (context.applicationContext as TanukiApp).runtime
    private val owner get() = manager.backends

    private fun checked(block: suspend () -> Unit): Unit = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("douyaFixture") == "isolated")
        check(context.packageName.endsWith(".rewrite.workspacecheck"))
        check(manager.awaitInitialized() && manager.components.baseReady() && !manager.hasLiveChild)
        val selected = owner.current.id
        val manual = EngineLaunchPreferences.manual(context)
        val mapping = owner.project
        val stopped = owner.stopped
        if (stopped) owner.current.start()
        try {
            withTimeout(300_000) { block() }
        } finally {
            withContext(NonCancellable) {
                withTimeout(16_000) { while (manager.localAgentCount != 0) delay(50) }
                if (owner.project != mapping) owner.current.mount(RuntimeMount(mapping))
                if (owner.current.id != selected) owner.select(selected)
                if (!manual) EngineLaunchPreferences.recommend(context,EngineLaunchMode.valueOf(selected))
                if (stopped && !owner.stopped) owner.current.stop()
                if (!stopped && owner.stopped) owner.current.start()
                owner.requireIdle()
            }
        }
    }

    private suspend fun rejected(block: suspend () -> Unit) {
        try { block(); fail("占用中的环境不应允许变更") }
        catch (_: IllegalStateException) { }
    }

    /** 只在 su 明确不可用的隔离 AVD 中模拟先前允许。实际执行 APK 的管理组件，确认撤权后不重试。 */
    @Test fun rootUnavailableAndRevoked() = checked {
        check(android.os.Build.TYPE == "userdebug" && !RootPermission.canAsk(context))
        check(!owner.rootAccess.allowed)
        check(File(context.applicationInfo.nativeLibraryDir, RootLaunch.TOOL).canExecute())
        assertTrue(owner.backends.none { it.getCapabilities().privileged })
        val regular = owner.current.id
        for (id in listOf(RootLaunch.CONTAINER, RootLaunch.COMPAT)) {
            assertFalse(owner.find(id).probe().available)
            rejected { owner.select(id) }
        }
        val denied = manager.control.handle("root", null, true)
        assertEquals("DENIED", denied["rootStatus"])
        assertEquals(regular, owner.current.id)
        assertEquals("DENIED", manager.control.handle("read", null, null)["rootStatus"])
        assertEquals("DENIED", manager.control.handle("sample", null, null)["rootStatus"])
        owner.rootAccess.complete(RootKernel(8179))
        try {
            assertEquals(listOf(RootLaunch.COMPAT), owner.backends.filter { it.getCapabilities().privileged }.map { it.id })
            assertFalse(owner.find(RootLaunch.COMPAT).healthCheck())
            assertEquals(RootSession.Status.REVOKED, owner.rootAccess.status)
            assertTrue(owner.backends.none { it.getCapabilities().privileged })
            assertFalse(owner.find(RootLaunch.COMPAT).probe().available)
            assertTrue(owner.current.healthCheck())
            assertEquals(regular, owner.current.id)
            assertEquals(RootSession.Status.REVOKED, owner.rootAccess.status)
        } finally { owner.rootAccess.disable() }
    }

    @Test fun lifecycleAndExclusion() = checked {
        val folder = File(manager.paths.workspaces,"douya-test-${UUID.randomUUID()}")
        check(folder.mkdir())
        val marker = File(folder,"marker")
        val mark = UUID.randomUUID().toString()
        marker.writeText(mark)
        try {
            owner.inspect()
            val options = owner.results
            assertEquals(3,options.filter { !it.privileged && it.available && it.elapsedMillis != null }.size)
            Log.i("DOUYA_BENCH","probes=" + options.joinToString { "${it.id}=${it.elapsedMillis}" })
            assertNotNull(owner.recommended)
            val transfer = manager.fileTransfers.begin("合成文件传输")
            try { rejected { owner.select("DIRECT") } } finally { manager.fileTransfers.finish(transfer) }
            owner.current.attach().use {
                rejected { owner.select("DIRECT") }
                rejected { owner.current.stop() }
            }
            for (backend in owner.backends.filter { !it.getCapabilities().privileged }) {
                owner.select(backend.id)
                assertSame(backend,owner.current)
                owner.current.mount(RuntimeMount(folder.name))
                val code = "process.stdout.write(require('node:fs').readFileSync('/mnt/project/marker','utf8'))"
                assertEquals(mark, owner.current.execute(command(code), 15_000).stdout.trim())
                owner.current.stop()
                assertTrue(owner.stopped)
                rejected { owner.current.openPty().close() }
                rejected { owner.current.execute(command("process.exit(0)"),5000) }
                owner.current.start()
                assertFalse(owner.stopped)
                owner.current.restart()
                assertEquals(mark,marker.readText())
                owner.current.mount(RuntimeMount(null))
                assertTrue(owner.current.healthCheck())
            }
            val sample = owner.current.getMetrics(refreshStorage = true)
            check((sample.storageBytes ?: 0) > 0 && sample.memoryBytes > 0 && sample.freeBytes > 0)
            Log.i("DOUYA_BENCH","bytes=${sample.storageBytes} available=${sample.freeBytes} online=${sample.online}")
        } finally {
            marker.delete()
            folder.delete()
        }
    }

    /** 截获 APK 生成的真实请求。对 Root 仅核对装载器选择，不授权、不创建进程。 */
    @Test fun mcpUsesSelectedBridgeAndNoDshBindings() = checked {
        class Recorded(val command: GuestCommand) : RuntimeException()
        val asset = context.assets.open("cli/mcp-session.cjs").use { it.readBytes() }
        check(asset.isNotEmpty() && asset.size < 125_000)
        val ids = EngineLaunchMode.entries.map { it.name } + listOf(RootLaunch.COMPAT, RootLaunch.CONTAINER)
        for (id in ids) {
            val backend = owner.find(id) as LinuxBackend
            val capture = object : RuntimeBackend by backend {
                override fun spawn(command: GuestCommand): Child = throw Recorded(command)
            }
            val request = assertThrows(Recorded::class.java) { manager.launcher.extension(capture) }.command
            assertEquals(id, CommandKind.BRIDGE, request.kind)
            assertSame(id, backend, backend.loader(request))
            assertSame(id, owner.compatible, backend.loader(request.copy(kind = CommandKind.CLIENT)))
            assertEquals(listOf("/opt/node/bin/node", "-e"), request.args.take(2))
            assertEquals(3, request.args.size)
            assertTrue(asset.contentEquals(request.args.last().toByteArray()))
            assertEquals(File(manager.paths.runtime,"cli-data"), request.guestData)
            assertEquals(manager.paths.workspaces, request.projects)
            assertFalse(request.phoneFiles)
            assertNull(request.startupTools)
            assertNull(request.startupConfig)
            assertNull(request.managed)
        }
    }

    /** 运行 APK 内适配器与合成 stdio 服务，从真实子进程核对映射并验证会话租约。 */
    @Test fun mcpStdioSeesOnlyTheConfiguredAliasAndHoldsTheLease() = checked {
        check(!owner.rootAccess.allowed)
        val folder = File(manager.paths.workspaces,"douya-mcp-${UUID.randomUUID()}")
        check(folder.mkdir())
        val marker = File(folder,"marker")
        val token = UUID.randomUUID().toString()
        try {
            marker.writeText(token)
            val fixture = """
                const fs=require('node:fs');
                const lines=require('node:readline').createInterface({input:process.stdin});
                lines.on('line',line=>{
                  const {id,method}=JSON.parse(line);
                  if(id==null)return;
                  let result;
                  if(method==='initialize')result={protocolVersion:'2025-06-18',capabilities:{tools:{}}};
                  if(method==='tools/list')result={tools:[{name:'marker',inputSchema:{type:'object'}}]};
                  if(method==='tools/call'){
                    const pass=process.cwd()==='/workspaces' &&
                      !process.env.TANUKI_PHONE_FILES && !process.env.DSH_HOME &&
                      fs.readFileSync('/mnt/project/marker','utf8')==='$token';
                    result={content:[{type:'text',text:pass?'ok':'failed'}]};
                  }
                  process.stdout.write(JSON.stringify({jsonrpc:'2.0',id,result})+'\n');
                });
            """.trimIndent()
            val server = JSONObject().put("transport","stdio").put("command","/opt/node/bin/node")
                .put("args",JSONArray(listOf("-e",fixture))).toString()
            for (backend in owner.backends.filter { !it.getCapabilities().privileged }) {
                owner.select(backend.id)
                owner.current.mount(RuntimeMount(folder.name))
                val client = McpLink(manager.openExtension())
                try {
                    val tools = client.open(server) { true }.getJSONArray("tools")
                    assertEquals("marker",tools.getJSONObject(0).getString("name"))
                    assertEquals(1,manager.localAgentCount)
                    rejected { owner.current.mount(RuntimeMount(null)) }
                    rejected { owner.current.stop() }
                    rejected { owner.select(if (backend.id == "DIRECT") "PROOT" else "DIRECT") }
                    assertSame(backend,owner.current)
                    val answer = client.call("marker",JSONObject()) { true }
                    assertEquals(backend.id,"ok",answer.getJSONArray("content").getJSONObject(0).getString("text"))
                } finally {
                    withContext(NonCancellable) {
                        client.finish()
                        withTimeout(12_000) { while (manager.localAgentCount > 0) delay(30) }
                    }
                }
                owner.current.mount(RuntimeMount(null))
            }
        } finally {
            marker.delete()
            folder.delete()
        }
    }

    private fun command(script: String) = with(manager.paths) {
        GuestCommand(root, listOf("/opt/node/bin/node","-e",script),home, File(runtime,"cli-data"),
            workspaces, engines, kind = CommandKind.BRIDGE)
    }

    /** 所有模式同一 JS 程序和本地离线小包。网络、仓库缓存、外部项目都不参与比较。 */
    @Test fun commandBenchmarks() = checked {
        val code = """
            const fs=require('node:fs'), cp=require('node:child_process');
            const dir=fs.mkdtempSync('/workspaces/.douya-check-');
            const env={PATH:process.env.PATH,HOME:dir,LANG:'C.UTF-8',TMPDIR:'/tmp',GIT_CONFIG_NOSYSTEM:'1'};
            function run(bin,args){
              const result=cp.spawnSync(bin,args,{cwd:dir,env,stdio:'pipe',timeout:30000});
              if (result.status!==0) throw Error(bin+' status '+result.status);
            }
            const summary={};
            function bench(name,operation){
              let before=performance.now();
              operation();
              summary[name]=Math.round(10*(performance.now()-before))/10;
            }
            try {
              bench('shell',()=>run('/bin/sh',['-c','test -c /dev/null']));
              bench('files',()=>{
                for(let i=0;i<128;i++) fs.writeFileSync(dir+'/'+i,'abc'.repeat(128),{flag:'wx'});
                for(let i=0;i<128;i++) if(fs.readFileSync(dir+'/'+i).length!==384) throw Error('read');
              });
              bench('git',()=>{
                run('/usr/bin/git',['init','-q']);
                run('/usr/bin/git',['add','--all']);
                run('/usr/bin/git',['status','--porcelain']);
              });
              const pkg={name:'douya-fixture',version:'1.0.0'};
              fs.mkdirSync(dir+'/dep');
              fs.writeFileSync(dir+'/dep/package.json',JSON.stringify(pkg));
              fs.writeFileSync(dir+'/package.json',JSON.stringify({name:'sample',version:'1.0.0'}));
              bench('npm',()=>run('/opt/node/bin/npm',['install','--no-fund','--no-audit','--ignore-scripts','--offline','./dep']));
              console.log(JSON.stringify(summary));
            } finally { fs.rmSync(dir,{force:true,recursive:true}) }
        """.trimIndent()
        for (backend in owner.backends.filter { !it.getCapabilities().privileged }) {
            owner.select(backend.id)
            repeat(3) { n ->
                val before = System.nanoTime()
                val result = backend.execute(command(code),65_000)
                val total = (System.nanoTime()-before)/1_000_000
                assertEquals(backend.id,0,result.exitCode)
                val values = org.json.JSONObject(result.stdout)
                val numbers = listOf("shell","files","git","npm").map { values.getDouble(it) }
                Log.i("DOUYA_BENCH","run=$n engine=${backend.id} total=$total shell/files/git/npm=$numbers")
            }
        }
    }

    private suspend fun until(feed: TerminalFeed, token: String, max: Int = 16_384): String = withTimeout(15_000) {
        val data = StringBuilder()
        while (data.indexOf(token, (data.length-token.length-32768).coerceAtLeast(0)) < 0) {
            val event = feed.receive()
            check(event["type"] == "output") { "终端在完成之前已关闭" }
            data.append(event["data"])
            check(data.length <= max)
        }
        data.toString()
    }

    @Test fun independentTerminalAndLargeOutput() = checked {
        for (backend in owner.backends.filter { !it.getCapabilities().privileged }) {
            owner.select(backend.id)
            exerciseTerminal(backend)
        }
    }

    private suspend fun exerciseTerminal(backend: RuntimeBackend) {
        val before = System.nanoTime()
        val tab: LocalTerminal = manager.terminals.create(83,29)
        try {
            val feed = tab.attach()
            check(feed.receive()["type"] == "snapshot")
            tab.write(feed, "stty -echo; stty size; pwd; printf '\\036ok\\036'\n")
            val hello = until(feed,"\u001eok\u001e")
            val initial = (System.nanoTime()-before)/1_000_000
            check("29 83" in hello && "/workspaces" in hello)
            rejected { owner.select(if(backend.id=="DIRECT") "PROOT" else "DIRECT") }
            rejected { owner.current.stop() }
            assertEquals(backend.id,owner.current.id)
            val stat = owner.current.getMetrics(refreshStorage = backend.id == "PROOT")
            if (backend.id == "PROOT") check((stat.storageBytes ?: 0) > 0) { "活动终端不能阻止统计环境占用" }
            check(stat.processes > 0 && (stat.residentBytes ?: 0L) > 0L)
            tab.resize(feed,95,31)
            tab.write(feed,"stty size; printf '\\036resize\\036'\n")
            check("31 95" in until(feed,"\u001eresize\u001e"))
            val times = (1..30).map {
                val then = System.nanoTime()
                tab.write(feed,"printf '\\036pong\\036'\n")
                until(feed,"\u001epong\u001e")
                (System.nanoTime()-then)/1000
            }.sorted()
            val large = System.nanoTime()
            tab.write(feed,"python3 -I -c \"print('z'*1048576)\"; printf '\\036end\\036'\n")
            val text = until(feed,"\u001eend\u001e",1_050_000)
            val elapsed = (System.nanoTime()-large)/1_000_000
            assertEquals(1_048_576,text.count { it == 'z' })
            Log.i("DOUYA_BENCH","engine=${backend.id} pty=${backend.getCapabilities().terminalEngine} " +
                "openMs=$initial medianUs=${(times[14]+times[15])/2} p95Us=${times[28]} MiBms=$elapsed rss=${stat.residentBytes}")
            val again = tab.attach()
            assertTrue((again.receive()["screen"] as String).contains("\u001eend\u001e"))
            tab.write(again,"exit 7\n")
            withTimeout(10_000) { while (tab.info()["state"] == "running") delay(10) }
            assertEquals(7,tab.info()["exitCode"])
        } finally {
            manager.terminals.close(tab.id)
            withTimeout(12_000) { while (manager.localAgentCount > 0) delay(30) }
        }
    }
}
