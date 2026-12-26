package com.tanuki

import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.agents.LocalExtensions
import com.tanuki.agents.McpLink
import com.tanuki.chat.readProgramInventory
import com.tanuki.chat.readSetup
import com.tanuki.runtime.*
import com.tanuki.tools.LocalTerminal
import com.tanuki.tools.TerminalFeed
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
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
        // 首次使用旧设备夹具可能仍在离线复核工具。保持操作互斥，等自动复核结束再切换。
        withTimeout(75_000) { while (manager.components.verification.status.value == BaseStatus.CHECKING) delay(50) }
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

    /** 已有 Ubuntu 升级时，不装 Agent、不访问软件源，完整复核通过后才保留准备回执。 */
    @Test fun offlineReadinessAfterUpgrade() = checked {
        val verification = manager.components.verification
        withTimeout(12_000) {
            while (manager.hasActiveOperation || verification.status.value == BaseStatus.CHECKING) delay(40)
        }
        verification.invalidate()
        manager.checkExistingBase(retry = true)
        val status = manager.control.handle("read", null, null)
        assertEquals("缺失工具 ${manager.requiredTools.value.missing}", BaseStatus.VERIFIED, verification.status.value)
        assertEquals("VERIFIED", status["baseStatus"])
        verification.invalidate()
        verification.restore(manager.components.toolsMatch())
        assertEquals(BaseStatus.VERIFIED, verification.status.value)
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

    @Test fun automaticRestoresWorkingModeAfterManualRootBecomesUnavailable() = checked {
        check(!owner.rootAccess.allowed)
        val previous = owner.current.id
        try {
            // 仅内存配置，模拟设置页已打开。未确认时不能执行命令、启动 MCP 或获取授权。
            val tools = LocalExtensions(manager, object : SecretVault {
                private var value: String? = null
                override fun get(name: String) = value
                override fun put(name: String, value: String) { this.value = value }
                override fun remove(name: String) { value = null }
            })
            val method = "hubExtLocalServer"
            tools.manage(method, mapOf("op" to "create", "revision" to 0L, "name" to "fixture",
                "agents" to emptyList<String>(), "http" to false, "command" to "/bin/false", "args" to emptyList<String>()))
            suspend fun menu() = tools.manage("hubExtLocalList", emptyMap<String,Any>()) as Map<*,*>
            assertEquals(true, menu()["ready"])
            // 模拟上次手动选择 chroot，本次未获授权。此用例不申请或伪造 Root。
            EngineLaunchPreferences.store(context,RootLaunch.COMPAT,automatic = false)
            val status = owner.rootAccess.status
            assertTrue(owner.picker().fallback)
            val unavailable = menu()
            assertEquals(false, unavailable["ready"])
            assertEquals(false, unavailable["httpReady"])
            assertEquals("selection", unavailable["probeIssue"])
            val response = tools.manage(method, mapOf("op" to "probe", "revision" to 1L, "name" to "fixture")) as Map<*,*>
            assertEquals("selection", response["issue"])
            assertEquals(false, response["ok"])
            assertFalse(manager.hasLiveChild)
            assertEquals(0, manager.localAgentCount)
            assertEquals(status, owner.rootAccess.status)
            // 仅验证离线盘点，不写入程序、提交账号或发起公网请求。
            val denied = runCatching { manager.openAgentInventory(null).close() }.exceptionOrNull()
            assertTrue(denied is AgentBusy)
            assertEquals(LAUNCH_SELECTION_REQUIRED,denied?.message)
            assertEquals(0,manager.localAgentCount)
            assertEquals(status,owner.rootAccess.status)
            val stillOpen = owner.current.attach()
            try {
                val blocked = manager.control.handle("automatic",null,null)
                assertNotNull(blocked["error"])
                assertTrue(owner.picker().fallback)
                assertTrue(EngineLaunchPreferences.manual(context))
            } finally { stillOpen.close() }
            val result = manager.control.handle("automatic",null,null)
            assertNull(result["error"])
            assertNull(result["requested"])
            assertTrue(result["verified"] == true)
            assertEquals(result["recommended"],result["active"])
            assertEquals(status,owner.rootAccess.status)
            assertFalse(EngineLaunchPreferences.manual(context))
            assertEquals(owner.current.id,EngineLaunchPreferences.preferredId(context))
            assertFalse(owner.current.getCapabilities().privileged)
            assertFalse(owner.picker().fallback)
            val resumed = menu()
            assertEquals(true, resumed["ready"])
            assertEquals(true, resumed["httpReady"])
            assertNull(resumed["probeIssue"])
            assertTrue(owner.current.healthCheck())
        } finally {
            owner.select(previous)
        }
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
            val declared = owner.backends.filterNot { it.getCapabilities().privileged }
            for (backend in declared) {
                val caps = backend.getCapabilities()
                assertEquals("终端检测应验证 " + caps.terminalEngine,true,caps.interactive)
                assertTrue(caps.requiredNamespaces.isEmpty())
            }
            assertEquals(true,manager.control.handle("read",null,null)["ptyChecked"])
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
                // 能力测量可由用户在停止时发起，启动前提和后台计时任务不得借用这个入口。
                rejected { manager.launcher.probeBackend(owner.current, startup = DshSessionCheck("0.3.0", null)) }
                rejected { manager.launcher.backgroundCheck(owner.current) {} }
                assertTrue(owner.stopped)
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

    /** 在相同主目录与工具集合下轮换顺序，比较完整清单和单个命令的离线检查。 */
    @Test fun offlineInventoryOnEachLoader() = checked {
        val original = manager.state.value.service
        val modes = listOf("PROOT", "TAWCROOT", "DIRECT")
        var expected: Map<AgentProgram, Map<String, Any?>>? = null
        // 解析完毕即可得到清单。子进程退出和租约观察仍可能要等一个轮询周期，另记等待时间。
        suspend fun <T> read(
            open: suspend () -> AgentPipe, consume: suspend (AgentPipe) -> T
        ): Triple<T, Long, Long> =
            withTimeout(30_000L) {
                val start = System.nanoTime()
                val pipe = open()
                val closer = launch(start = CoroutineStart.UNDISPATCHED) {
                    try { awaitCancellation() } finally { pipe.close() }
                }
                val (result, parsed) = try { consume(pipe) to System.nanoTime() } finally { closer.cancelAndJoin() }
                manager.localAgentCounts.first { it == 0 }
                Triple(result, (parsed - start) / 1000, (System.nanoTime() - parsed) / 1000)
            }
        repeat(modes.size) { round ->
            for (index in modes.indices) {
                val id = modes[(round + index) % modes.size]
                owner.select(id)
                val (rows, inventoryUs, inventoryCloseUs) = read({ manager.openAgentInventory(null) }) {
                    readProgramInventory(it.input)
                }
                assertEquals(AgentProgram.entries.toSet(), rows.keys)
                assertTrue(rows.values.all { it["state"] in setOf("INSTALLED", "AVAILABLE", "MISSING", "UNSUPPORTED") })
                if (expected == null) expected = rows
                assertEquals(id, expected, rows)
                val (status, checkUs, checkCloseUs) = read({
                    manager.openAgentSetup(AgentProgram.CODEX, false, null)
                }) {
                    readSetup(it.input) { error("离线检查不能触发安装") }
                }
                assertEquals(rows.getValue(AgentProgram.CODEX)["state"], status)
                assertEquals(id, owner.current.id)
                assertEquals(original, manager.state.value.service)
                Log.i("DOUYA_BENCH", "engine=$id round=$round inventoryUs=$inventoryUs checkUs=$checkUs " +
                    "inventoryCloseUs=$inventoryCloseUs checkCloseUs=$checkCloseUs")
            }
        }
    }

    /** 各方式共享受管目录与工具检查，但工作区票据仍按运行方式区分。全程不申请 Root。 */
    @Test fun registeredWorkspacesShareStorageButNeverLendTheirTickets() = checked {
        check(!owner.rootAccess.allowed)
        val before = owner.rootAccess.status
        val receipt = manager.components.verification.status.value
        val loaded = (EngineLaunchMode.entries.map { it.name } + listOf(RootLaunch.COMPAT, RootLaunch.CONTAINER))
            .map(owner::find)
        val views = loaded.map { it.workspace }
        assertEquals(loaded.size, views.toSet().size)
        for (backend in loaded) {
            assertSame(owner.workspaceFor(backend), backend.workspace)
            assertSame(manager.paths.workspaces,backend.workspace.projectsRoot())
            assertSame(manager.components.maintenance,backend.maintenance)
            val other = object : RuntimeBackend by backend {}
            assertThrows(IllegalStateException::class.java) { owner.workspaceFor(other) }
            assertThrows(IllegalStateException::class.java) { owner.accessOf(other) }
        }
        var current = views.first()
        val ticket = WorkspaceTicket({ current }, WorkspaceUse.PREVIEW)
        assertTrue(ticket.valid())
        current = views.last()
        assertFalse(ticket.valid())
        assertEquals(receipt,manager.components.verification.status.value)
        assertEquals(before,owner.rootAccess.status)
        assertFalse(manager.hasLiveChild)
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
            val local = if (id == "DIRECT") owner.compatible else backend
            val online = if (backend is PrivilegedBackend) backend else owner.compatible
            assertSame(id, local, backend.loader(request.copy(kind = CommandKind.INVENTORY)))
            assertSame(id, online, backend.loader(request.copy(kind = CommandKind.ONLINE_INVENTORY)))
            assertEquals(listOf("/opt/node/bin/node", "-e"), request.args.take(2))
            assertEquals(3, request.args.size)
            assertTrue(asset.contentEquals(request.args.last().toByteArray()))
            assertEquals(File(manager.paths.runtime,"cli-data"), request.guestData)
            assertEquals(manager.paths.workspaces, request.projects)
            assertFalse(request.phoneFiles)
            assertNull(request.sessionTools)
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

    /** APK、Android 夹具与隔离 ARM64 虚拟机共用。脚本提取点见 scripts/test-root-runtime.py。 */
    @Test fun commandBenchmarks(): Unit = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("douyaFixture") == "isolated")
        val code = """
            const started=performance.now();
            const fs=require('node:fs'), cp=require('node:child_process');
            const dir=fs.mkdtempSync('/workspaces/.douya-check-');
            const identity=fs.lstatSync(dir,{bigint:true});
            const env={PATH:process.env.PATH,HOME:dir,LANG:'C.UTF-8',TMPDIR:'/tmp',
              GIT_CONFIG_NOSYSTEM:'1',npm_config_update_notifier:'false',npm_config_cache:dir+'/.npm'};
            function run(bin,args){
              const result=cp.spawnSync(bin,args,{cwd:dir,env,stdio:'pipe',timeout:30000});
              if (result.status!==0) throw Error(bin+' status '+result.status);
              return result.stdout;
            }
            function ms(elapsed){ return Math.round(elapsed*1000)/1000; }
            function bench(operation){
              const before=performance.now();
              operation();
              return ms(performance.now()-before);
            }
            const summary={};
            try {
              const shell=()=>run('/bin/sh',['-c','test -c /dev/null']);
              summary.shell=bench(shell);
              summary.shellHot=Array.from({length:5},()=>bench(shell)).sort((a,b)=>a-b)[2];
              const bytes=Buffer.from('abc'.repeat(128));
              summary.files=bench(()=>{
                for(let i=0;i<128;i++) fs.writeFileSync(dir+'/'+i,bytes,{flag:'wx'});
                for(let i=0;i<128;i++) if(!fs.readFileSync(dir+'/'+i).equals(bytes)) throw Error('read');
              });
              summary.git=bench(()=>{
                run('/usr/bin/git',['init','-q']);
                run('/usr/bin/git',['add','--all']);
                const content=run('/usr/bin/git',['status','--porcelain','-z']).toString().split('\0');
                if(content.length!==129 || content.pop()!=='') throw Error('git count');
                const staged=new Set(content);
                for(let i=0;i<128;i++) if(!staged.has('A  '+i)) throw Error('git status');
              });
              const pkg={name:'douya-fixture',version:'1.0.0'};
              fs.mkdirSync(dir+'/dep');
              fs.writeFileSync(dir+'/dep/package.json',JSON.stringify(pkg),{flag:'wx'});
              fs.writeFileSync(dir+'/package.json',JSON.stringify({name:'sample',version:'1.0.0'}),{flag:'wx'});
              summary.npm=bench(()=>{
                run('/opt/node/bin/npm',['install','--no-fund','--no-audit','--ignore-scripts','--offline','./dep']);
                const actual=JSON.parse(fs.readFileSync(dir+'/node_modules/douya-fixture/package.json','utf8'));
                if(actual.name!==pkg.name || actual.version!==pkg.version) throw Error('npm package');
              });
            } finally {
              const current=fs.lstatSync(dir,{bigint:true});
              if(!current.isDirectory() || current.dev!==identity.dev || current.ino!==identity.ino) throw Error('workdir');
              fs.rmSync(dir,{recursive:true});
            }
            // CPU 与峰值 RSS 仅为本次主 Node 进程，不能推算整个进程树。
            summary.guestMs=ms(performance.now()-started);
            const cpu=process.cpuUsage();
            summary.nodeUserUs=cpu.user;
            summary.nodeSystemUs=cpu.system;
            summary.nodePeakKiB=null;
            try {
              const peak=process.resourceUsage().maxRSS;
              if(Number.isSafeInteger(peak) && peak>0) summary.nodePeakKiB=peak;
            } catch {}
            console.log(JSON.stringify(summary));
        """.trimIndent()
        val startup = """process.stdout.write('DOUYA_NODE_READY\n')"""
        RuntimePerformance(context,manager).run(command(startup),command(code))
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

    /** 对同一实例先持有终端租约，再执行真正的工作区和 Node 版本检查，不启动 DSH。 */
    @Test fun startupChecksWhileTerminalOpen() = checked {
        val available = owner.options().filter { !it.privileged && it.available }
        check(available.isNotEmpty())
        // 全新夹具可能没有启动过 DSH，仅补 APK 自带的公开文件，不创建服务或发布连接。
        val tools = com.tanuki.storage.PhoneFileIntegration.directory(manager.paths).toPath()
        val client = tools.resolve("tanuki-phone.mjs")
        val newDirectory = Files.notExists(tools, NOFOLLOW_LINKS)
        var copied = false
        if (newDirectory) Files.createDirectory(tools)
        try {
            check(Files.isDirectory(tools, NOFOLLOW_LINKS))
            if (Files.notExists(client, NOFOLLOW_LINKS)) {
                context.assets.open("phone/tanuki-phone.mjs").use { Files.copy(it, client) }
                copied = true
            }
            check(Files.isRegularFile(client, NOFOLLOW_LINKS))
            for (option in available) {
                owner.select(option.id)
                val selected = owner.current
                assertEquals(option.id, selected.id)
                val tab = manager.terminals.create(83, 29)
                try {
                    val feed = tab.attach()
                    check(feed.receive()["type"] == "snapshot")
                    tab.write(feed, "stty -echo; printf '\\036ready\\036'\n")
                    until(feed, "\u001eready\u001e")
                    assertTrue(selected.title, manager.launcher.probeBackend(selected, startup = DshSessionCheck("0.3.0", ">=1.0.0")))
                    val incompatible = runCatching {
                        manager.launcher.probeBackend(selected, startup = DshSessionCheck("0.3.0", "<1.0.0"))
                    }.exceptionOrNull()
                    assertTrue(incompatible is DshPrerequisiteFailure)
                    assertEquals(option.id, owner.current.id)
                    assertTrue(manager.localAgentCount > 0)
                    tab.write(feed, "printf '\\036alive\\036'\n")
                    until(feed, "\u001ealive\u001e")
                } finally {
                    manager.terminals.close(tab.id)
                    withTimeout(16_000) { while (manager.localAgentCount != 0) delay(50) }
                }
            }
        } finally {
            if (copied) Files.deleteIfExists(client)
            if (newDirectory) Files.deleteIfExists(tools)
        }
    }

    /** 截获实际后台自检命令。两类特权后端只检查路由，不请求权限或调用 su。 */
    @Test fun backgroundCheckUsesOnlyTheSelectedLoader() = checked {
        check(!owner.rootAccess.allowed)
        for (id in EngineLaunchMode.entries.map { it.name } + listOf(RootLaunch.COMPAT, RootLaunch.CONTAINER)) {
            val backend = owner.find(id) as LinuxBackend
            var calls = 0
            val capture = object : RuntimeBackend by backend {
                override suspend fun execute(command: GuestCommand, timeoutMs: Long, onLine: (String) -> Unit): CommandResult {
                    calls++
                    assertEquals(90_000L, timeoutMs)
                    assertEquals(CommandKind.DIAGNOSTIC, command.kind)
                    assertSame(id, backend, backend.loader(command))
                    assertFalse(command.kind.mapsProject)
                    assertEquals(File(manager.paths.runtime, "cli-data"), command.guestData)
                    assertFalse(command.phoneFiles)
                    assertNull(command.sessionTools)
                    assertNull(command.managed)
                    assertEquals(listOf("/opt/node/bin/node", "-e"), command.args.take(2))
                    assertTrue(command.args.last().contains("BACKGROUND_PROOF"))
                    return CommandResult(1, "", "")
                }
            }
            assertEquals(1, manager.launcher.backgroundCheck(capture) {}.exitCode)
            assertEquals(1, calls)
        }
        assertFalse(owner.rootAccess.allowed)
    }

    /** 显式指定一种已安装的免 Root 方式，避免普通冒烟套件意外多等一分钟。 */
    @Test fun backgroundCheckUsesRequestedBackend() {
        val id = InstrumentationRegistry.getArguments().getString("backgroundBackend")
        assumeTrue(!id.isNullOrBlank())
        val mode = EngineLaunchMode.valueOf(requireNotNull(id))
        checked {
            owner.select(mode.name)
            val before = System.currentTimeMillis()
            manager.backgroundProbe()
            withTimeout(105_000) { while (manager.hasActiveOperation) delay(100) }
            val proof = JSONObject(checkNotNull(manager.paths.read("background-diagnostics.json")))
            assertTrue(proof.getLong("at") >= before)
            assertEquals(mode.name, proof.getString("backend"))
            assertEquals(60, proof.getInt("count"))
            assertEquals(0, proof.getInt("exit"))
            assertEquals(mode.name, owner.current.id)
            assertEquals(HealthState.HEALTHY, manager.state.value.health)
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
