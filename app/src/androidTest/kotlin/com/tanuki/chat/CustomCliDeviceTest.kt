package com.tanuki.chat

import android.content.ContextWrapper
import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.TanukiApp
import com.tanuki.runtime.*
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.TRUNCATE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.security.KeyStore
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.junit.Assume.assumeTrue
import org.junit.Test

/** 只向本用例创建的目录追加启动计数。多轮历史和环境变量在客体内做等值断言，无网络调用。 */
internal object SyntheticCustomCli {
    const val MODEL = "fixture-custom"

    fun body(project: String, version: String): String {
        require(project.matches(Regex("[A-Za-z0-9_-]+")) && version in listOf("A", "B"))
        val source = """
            import os, sys, json
            version = '$version'
            folder = os.open('$project', os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
            fd = os.open(version + '-runs', os.O_WRONLY | os.O_APPEND | os.O_CREAT | os.O_NOFOLLOW, 0o600, dir_fd=folder)
            os.write(fd, b'+')
            os.close(fd)
            os.close(folder)
            assert os.environ['DOUYA_MODEL'] == '$MODEL' and os.environ['DOUYA_PROVIDER'] == 'openai'
            lines = sys.stdin.read().splitlines()
            question = lines[-1]
            index = ['one', 'two', '继续'].index(question)
            assert version == 'A' or index == 0
            assert len(lines) == (4 if index else 1)
            history = json.loads(lines[1]) if index else []
            assert [(r['role'], r['text']) for r in history] == [
                ('user', 'one'), ('assistant', 'A-one'), ('user', 'two'), ('assistant', 'A-two')
            ][:2*index]
            sys.stdout.write(version + '-' + question)
        """.trimIndent() + "\n"
        return if (version == "A") source + "#" + "x".repeat(65535 - source.toByteArray().size) else source
    }
}

/** 只在专用空白测试盘启用。使用真实本机后端、JNI、加密密钥和会话管理，不接入现有用户仓。 */
class CustomCliDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext.applicationContext as TanukiApp
    private val runtime get() = app.runtime
    private val started = SystemClock.elapsedRealtime()

    private fun stage(name: String) {
        instrumentation.sendStatus(2, Bundle().apply {
            putString("customCli", "$name ms=" + (SystemClock.elapsedRealtime() - started))
        })
    }

    private suspend fun isolated() {
        check(runtime.awaitInitialized() && runtime.components.baseReady())
        val state = runtime.state.value
        check(!runtime.components.state.value.dshInstalled)
        check(!File(runtime.paths.state, "installed.json").exists())
        check(DshVersions.installedVersions(runtime.paths.engines).isEmpty())
        check(state.remote.usingPhone && !state.remote.connected && state.environment == EnvironmentState.READY)
        check(state.service == ServiceState.STOPPED && !runtime.hasLiveChild && runtime.localAgentCount == 0)
        check(!state.operationActive && !runtime.hasActiveOperation && runtime.terminals.list().isEmpty())
        check(!runtime.backends.stopped && !runtime.backends.current.getCapabilities().privileged)
        val projects = runtime.backends.current.workspace.projectsRoot()
        check(projects == runtime.paths.workspaces && projects.canonicalFile == File(runtime.paths.base.canonicalFile, "workspaces"))
        runtime.backends.requireIdle()
    }

    private class Memory : SecretVault {
        private val data = ConcurrentHashMap<String, String>()
        override fun get(name: String) = data[name]
        override fun put(name: String, value: String) { data[name] = value }
        override fun remove(name: String) { data.remove(name) }
        fun names(prefix: String) = data.keys.filter { it.startsWith(prefix) }
    }

    @Test fun isolatedScriptLifecycle(): Unit = runBlocking(Dispatchers.IO) {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("douyaFixture") == "clean-base" && args.getString("customCli") == "yes")
        check(instrumentation.targetContext.packageName == "com.tanuki.modern.rewrite.workspacecheck")
        isolated()
        stage("selected-" + runtime.backends.current.id)
        val alias = "douya.fixture.cli." + UUID.randomUUID()
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        check(!keys.containsAlias(alias))
        val scratch = Files.createTempDirectory(app.noBackupFilesDir.toPath(), "douya-fixture-").toFile()
        try {
            val project = Files.createTempDirectory(runtime.paths.workspaces.toPath(), "douya-fixture-").toFile()
            try {
                val fixture = Fixture(project, scratch, alias)
                try {
                    withTimeout(240_000) { fixture.exercise(keys) }
                } finally {
                    withContext(NonCancellable) { fixture.close() }
                }
            } finally {
                // 不递归删除，不枚举其他目录，未知文件会使清理失败。
                for (name in listOf("demo.py", "prior.py", "A-runs", "B-runs"))
                    Files.deleteIfExists(File(project, name).toPath())
                Files.delete(project.toPath())
            }
        } finally {
            try {
                if (keys.containsAlias(alias)) keys.deleteEntry(alias)
                check(!keys.containsAlias(alias))
            } finally {
                val root = File(scratch, "cli-private")
                for (suffix in listOf("", ".new", ".bak"))
                    Files.deleteIfExists(File(root, "custom-script-v1$suffix").toPath())
                Files.deleteIfExists(root.toPath())
                Files.delete(scratch.toPath())
            }
        }
        isolated()
        stage("clean")
    }

    private inner class Fixture(val project: File, scratch: File, private val alias: String) {
        private val backend = runtime.backends.current
        private val epoch = runtime.backends.workspaceGeneration.value
        private val workspace = object : RuntimeWorkspace by backend.workspace {
            override fun projects() = listOf(project.name)
        }
        private val files = AgentFiles(object : ContextWrapper(app) {
            override fun getNoBackupFilesDir() = scratch
        })
        private val memory = Memory()
        private val store = AgentSessionStore(memory, memory::names)
        private val choice = run {
            val profiles = AccountProfiles(memory)
            val model = SyntheticCustomCli.MODEL
            val id = profiles.save(mapOf("name" to "合成测试", "provider" to "openai",
                "baseUrl" to "http://127.0.0.1:1/v1", "noAuth" to true, "model" to model,
                "models" to listOf(model), "visible" to listOf("CUSTOM"), "agents" to listOf("CUSTOM")))
            AgentModelChoice(id, profiles.get(id).getString("revision"), model)
        }
        private val code = File(project, "demo.py")
        private val homes = mutableListOf<File>()
        private lateinit var scripts: CustomCli
        private var active: AgentPool? = null
        private val pool get() = checkNotNull(active)
        private var revision = "path"

        private fun current() = runtime.backends.current === backend &&
            runtime.backends.workspaceGeneration.value == epoch && !runtime.backends.stopped

        private suspend fun open() = withContext(Dispatchers.Main) {
            check(active == null && current())
            active = AgentPool(runtime, null, store = store, customFactory = { manager, window, allowed ->
                check(manager === runtime)
                val source = LocalScriptSource {
                    check(current())
                    workspace
                }
                CustomCli(AndroidKeystoreVault(files, alias), { files.names("custom-").isNotEmpty() }, source,
                    { manager.backends.workspaceGeneration.value to window() }, SystemClock::elapsedRealtime,
                    { allowed() && current() }).also { scripts = it }
            }, device = { _, _ -> error("自定义程序不可加载设备工具") })
            pool.changes.first { it > 0 }
        }

        private suspend fun idle(jobs: List<Job>) = withTimeout(30_000) {
            jobs.joinAll()
            runtime.localAgentCounts.first { it == 0 }
            // 客体数量归零早于 watcher 的完成回调。等上一轮真正交还租约再进行下一次写入。
            while (true) {
                try {
                    runtime.changeCustom { Unit }
                    break
                } catch (_: AgentBusy) { delay(25) }
            }
            withContext(agentStorageIo) { Unit }
        }

        private suspend fun shutdown() {
            val jobs = withContext(Dispatchers.Main) {
                val previous = active ?: return@withContext emptyList<Job>()
                active = null
                previous.threads.mapNotNull { it.job }.also { previous.close() }
            }
            idle(jobs)
        }

        suspend fun close() {
            try { shutdown() } finally {
                for (home in homes) {
                    check(home.canonicalFile == home)
                    Files.deleteIfExists(home.toPath())
                }
            }
        }

        private suspend fun action(op: String, vararg fields: Pair<String, String>): Frame = withContext(Dispatchers.Main) {
            check(current())
            pool.customScripts(mapOf("op" to op, "scope" to pool.scopeId, "id" to pool.current?.id.orEmpty(),
                "revision" to revision) + fields)
        }

        private suspend fun change(op: String, vararg fields: Pair<String, String>): Frame {
            val result = action(op, *fields)
            check(result["error"] == null && result["body"] == null && result["ticket"] == null)
            val updated = result["revision"] as String
            check(updated != revision)
            revision = updated
            check(action("state") == result)
            return result
        }

        private suspend fun preview(source: String): String {
            val result = action("preview", "project" to project.name, "path" to code.name)
            val expected = CustomScript(code.name, source.toByteArray())
            check(result["body"] == source && expected.summary().all { (key, value) -> result[key] == value })
            return result["ticket"] as String
        }

        private suspend fun install(source: String): String {
            val ticket = preview(source)
            val saved = change("import", "ticket" to ticket)
            check(saved["enabled"] == true && saved["installed"] == true && saved["kind"] == "python")
            check(action("import", "ticket" to ticket)["error"] != null)
            val copy = scripts.load()
            val script = checkNotNull(copy.script)
            check(script.body == source && script.sha256 == saved["sha256"])
            val ciphertext = checkNotNull(files.getString(files.names("custom-").single()))
            check(!ciphertext.contains(script.encoded) && !ciphertext.contains(source))
            // 与桥的独立 HOME 派生规则一致。只允许清除确认不存在后由本次合成身份创建的空目录。
            val model = choice.model
            val signature = JSONArray(listOf("CUSTOM", "openai", "custom", copy.identity,
                choice.revision + "|" + model, model)).toString()
            val id = MessageDigest.getInstance("SHA-256").digest(signature.toByteArray())
                .joinToString("") { "%02x".format(it) }
            val base = runtime.paths.base
            val root = File(base.canonicalFile, runtime.paths.home.relativeTo(base).path)
            val home = File(root, ".local/share/douya-cli/profiles/$id")
            check(home.canonicalFile == home && Files.notExists(home.toPath(), NOFOLLOW_LINKS))
            homes += home
            return copy.identity
        }

        private fun runs(version: String, expected: Long) {
            val file = File(project, "$version-runs").toPath()
            if (expected == 0L) check(Files.notExists(file, NOFOLLOW_LINKS))
            else check(Files.isRegularFile(file, NOFOLLOW_LINKS) && Files.size(file) == expected)
        }

        private suspend fun connect(restore: String? = null, failure: String? = null): AgentThread =
            withTimeout(50_000) {
                withContext(Dispatchers.Main) {
                    check(current())
                    if (restore == null) pool.start(AgentProgram.CUSTOM, choice = choice, customRevision = revision)
                    else pool.connect(pool.threads.single { it.id == restore })
                    val thread = checkNotNull(pool.current)
                    pool.changes.first { !thread.loading }
                    check(thread === pool.current && thread.program == AgentProgram.CUSTOM)
                    if (failure == null) {
                        check(thread.live && thread.session != null && thread.error.isEmpty())
                        check(thread.channel?.id == choice.id && thread.activeModel == choice.model)
                    } else {
                        // 必须由会话层的具体保护拒绝。PATH 中刚好缺少同名程序不能让用例通过。
                        check(!thread.live && thread.session == null && thread.error == failure)
                    }
                    thread
                }
            }

        private suspend fun archive(thread: AgentThread) {
            val jobs = withContext(Dispatchers.Main) {
                check(!thread.running && pool.current === thread)
                listOfNotNull(thread.job).also { pool.archive(thread) }
            }
            idle(jobs)
        }

        private suspend fun send(thread: AgentThread, version: String, question: String, turn: Int) {
            withTimeout(40_000) {
                withContext(Dispatchers.Main) {
                    check(thread === pool.current && current())
                    thread.models.checkSend(thread.frame().getValue("modelTicket") as String)
                    pool.send(thread, question).join()
                    pool.changes.first { !thread.running }
                    check(thread.live && thread.error.isEmpty() && thread.channelIssue.isEmpty())
                    check(thread.latest == "$version-$question" && thread.history.size == 2 * turn)
                }
            }
            runs(version, turn.toLong())
            check(Files.isDirectory(homes.last().toPath(), NOFOLLOW_LINKS))
        }

        suspend fun exercise(keys: KeyStore) {
            stage("preview")
            open()
            check(action("state") == CustomProgram().summary())
            check(action("projects")["projects"] == listOf(project.name))
            val a = SyntheticCustomCli.body(project.name, "A")
            val b = SyntheticCustomCli.body(project.name, "B")
            Files.write(code.toPath(), a.toByteArray(), CREATE_NEW, WRITE)
            check(code.length() == 65536L)
            val listing = action("list", "project" to project.name, "path" to "")
            check(listing["entries"] == listOf(mapOf("name" to code.name, "folder" to false)))
            val stale = preview(a)
            Files.move(code.toPath(), File(project, "prior.py").toPath())
            Files.write(code.toPath(), a.toByteArray(), CREATE_NEW, WRITE)
            check(action("import", "ticket" to stale)["error"] != null)
            check(action("state") == CustomProgram().summary() && !keys.containsAlias(alias))

            stage("keystore-import")
            val original = install(a)
            check(keys.containsAlias(alias))
            Files.write(code.toPath(), b.toByteArray(), WRITE, TRUNCATE_EXISTING, NOFOLLOW_LINKS)
            val first = connect()
            runs("A", 0)
            runs("B", 0)
            check(action("disable")["error"] == "请先关闭本机自定义 CLI 会话，等待检测或安装结束")
            stage("two-turns")
            send(first, "A", "one", 1)
            send(first, "A", "two", 2)
            archive(first)
            shutdown()

            stage("disable-reload")
            open()
            check(action("state")["revision"] == revision && scripts.load().identity == original)
            val disabled = "自定义 CLI 已停用，请先在助手列表中启用"
            check(change("disable")["enabled"] == false)
            archive(connect(failure = disabled))
            check(change("enable")["enabled"] == true)
            val resumed = connect(first.id)
            withContext(Dispatchers.Main) { check(resumed !== first && resumed.customIdentity == original) }
            send(resumed, "A", "继续", 3)
            archive(resumed)

            stage("replace")
            check(install(b) != original)
            val previous = connect(first.id, "程序已更换，历史仅供查看。请重新选择自定义 CLI")
            withContext(Dispatchers.Main) { check(previous.history.size == 6 && previous.latest == "A-继续") }
            archive(previous)
            val second = connect()
            runs("B", 0)
            send(second, "B", "one", 1)
            archive(second)

            stage("remove-reload")
            val removed = change("remove")
            check(removed["enabled"] == false && removed["installed"] == false)
            shutdown()
            open()
            check(action("state") == removed)
            archive(connect(failure = disabled))
            check(withContext(Dispatchers.Main) {
                pool.threads.single { it.id == second.id }.history.size == 2 &&
                    pool.threads.single { it.id == first.id }.history.size == 6
            })
            stage("corrupt-copy")
            files.putString(files.names("custom-").single(), "fixture-broken")
            check(action("state")["error"] == "无法读取脚本设置，已阻止启动")
            archive(connect(failure = "无法读取自定义 CLI，请检查脚本设置"))
            runs("A", 3)
            runs("B", 1)
            check(current())
            stage("four-turns-no-fallback")
        }
    }
}
