package com.tanuki.chat

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.system.Os
import androidx.activity.ComponentActivity
import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.runtime.*
import com.tanuki.web.DshConnectionState
import com.tanuki.web.DshTransport
import io.flutter.plugin.common.MethodCall
import java.io.Closeable
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test

/** 空安装目录、内存凭据、仅回环 HTTP。经 Flutter 使用的同一宿主方法读取、选择和撤销。 */
class ModelCatalogDeviceTest {
    private val codex = AgentProgram.CODEX
    private val claude = AgentProgram.CLAUDE
    private val first = "fixture+one"
    private val second = "fixture/two"
    private val manual = "fixture/manual"
    private val firstPage = """{"data":[{"id":"$first"}],"has_more":true,"last_id":"$first"}"""
    private val firstPath = "/proxy/v1/models"
    private val secondPath = "$firstPath?after=fixture%2Bone"

    @Test fun beforeInstallSelectionAndAgentScopes() = isolated {
        check(rows().isEmpty())
        val models = exchange({ preview("new", draft()) }) {
            page(firstPath, firstPage)
            page(secondPath, """{"data":[{"id":"$first"},{"id":"$second"},{"id":"$key"}],"has_more":false}""")
        }
        check(models is List<*> && models == listOf(first, second) && rows().isEmpty())
        val id = addManaged(models.map { it as String })
        check(saved(id, codex) == listOf(first, second, manual))
        check(saved(id, claude) == listOf(first))
        bind(id, codex, second)
        bind(id, claude, first)
        val original = binding(codex)
        val shared = binding(claude)
        check(original.id == id && original.model == second)
        check(shared.id == id && shared.model == first)
        verify(original)
        verify(shared)
        check(runCatching { bind(id, claude, second) }.exceptionOrNull() is IllegalArgumentException)
        check(binding(claude) == shared)

        // 同时存在一个可用的第二渠道。暂停后既不能沿旧选择发起请求，也不能改用该渠道。
        val alternate = draft() + mapOf(
            "name" to "另一个临时渠道", "visible" to listOf(codex.name),
            "apiKey" to "unused-" + UUID.randomUUID(), "model" to "other", "models" to listOf("other")
        )
        save(alternate)
        val other = rows().single { it["id"] != id }
        check(saved(other["id"] as String, codex) == listOf("other"))
        check(binding(codex) == original)
        enable(id, false)
        check(runCatching { original.authorize(profiles) }.exceptionOrNull() is IllegalStateException)
        check(runCatching { fresh(codex) }.exceptionOrNull() is IllegalStateException)
        check(runCatching { saved(id, codex) }.exceptionOrNull() is IllegalArgumentException)
        enable(id, true)
        check(binding(codex) == original && binding(claude) == shared)
        check(fresh(codex).pick == AgentModelChoice(id, original.revision, second))
    }

    @Test fun partialAndCancelledRefreshPreserveDraftAndBillingChoice() = isolated {
        val id = addManaged()
        bind(id, codex, second)
        val selected = binding(codex)
        val before = rows()
        val edit = draft() + mapOf(
            "id" to id, "apiKey" to "", "model" to first, "models" to listOf(first, second, manual),
            "agents" to listOf(codex.name)
        )
        val partial = exchange({ preview("partial", edit) }) {
            page(firstPath, firstPage)
            page(secondPath, """{"error":"$key"}""", 403)
        }
        check(partial == mapOf("models" to listOf(first), "complete" to false))
        check(rows() == before && binding(codex) == selected)
        val cancelled = exchange({ preview("cancel", edit) }) { pending ->
            page(firstPath, firstPage)
            page(secondPath, null) {
                call("hubCancelModels", mapOf("lookup" to "cancel"))
                // 服务端暂不写响应也不主动断开连接。请求本身必须能完成取消回执。
                withTimeout(5000) { pending.await() }
            }
        }
        check(cancelled == mapOf("cancelled" to true))
        check(rows() == before && binding(codex) == selected)
        check(saved(id, codex) == listOf(first, second, manual))
        verify(selected)
        // 获取不完整时，原票据仍可手动追加模型。旧窗口后续再提交不能覆盖新保存的编辑。
        val revised = listOf(first, second, manual, "fixture/extra")
        val ticket = before.single().getValue("editRevision")
        save(edit + mapOf("revision" to ticket, "models" to revised))
        check(runCatching { save(edit + ("revision" to ticket)) }.exceptionOrNull() is IllegalArgumentException)
        check(saved(id, codex) == revised && binding(codex) == selected)
        check(saved(id, claude) == listOf(first))
    }

    @Test fun revokeSavedChannelBeforeNextPage() = isolated {
        // 未设置固定模型集合的渠道才应从供应商获取更多模型。
        save((draft() - "models") + mapOf("model" to first, "visible" to listOf(codex.name)))
        val id = rows().single()["id"] as String
        val rejected = exchange({ runCatching { saved(id, codex) }.exceptionOrNull() }) {
            page(firstPath, firstPage) { enable(id, false) }
        }
        check(rejected is IllegalArgumentException)
        check(rows().single()["enabled"] == false)
        // 解除暂停后再次请求，在最后一页回执前撤权也不能交付结果。
        enable(id, true)
        val late = exchange({ runCatching { saved(id, codex) }.exceptionOrNull() }) {
            page(firstPath, firstPage)
            page(secondPath, """{"data":[{"id":"$second"}],"has_more":false}""") { enable(id, false) }
        }
        check(late is IllegalArgumentException && rows().single()["enabled"] == false)
    }

    private inner class Fixture(private val pool: AgentPool, private val hub: WorkspaceHub) : Closeable {
        val profiles get() = pool.accounts
        val key = "catalog-" + UUID.randomUUID()
        private val listener = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 6000 }
        override fun close() = listener.close()

        suspend fun verify(binding: ChannelBinding) {
            val route = binding.authorize(profiles)
            check(!route.has("apiKey") && !route.has("baseUrl"))
            val grant = checkNotNull(KeyPort.passes.redeem(route.getString("ticket")))
            check(grant.checked().getString("apiKey") == key)
        }

        fun draft(): Frame = mapOf(
            "name" to "临时模型目录", "provider" to "openai",
            "baseUrl" to "http://127.0.0.1:${listener.localPort}/proxy/v1", "apiKey" to key,
            "model" to "", "models" to emptyList<String>(), "agents" to emptyList<String>()
        )

        suspend fun call(method: String, args: Frame): Any? = withContext(Dispatchers.Main.immediate) {
            hub.handle(MethodCall(method, args + ("scope" to pool.scopeId)), null,
                { error("不能触发环境操作") }, { false }, { false })
        }

        suspend fun preview(lookup: String, edit: Frame) =
            call("hubModels", mapOf("lookup" to lookup, "profile" to edit))

        suspend fun rows() = withContext(agentStorageIo) { profiles.list() }.also {
            check(key !in it.toString() && it.none { row -> "apiKey" in row })
        }

        suspend fun save(data: Frame) {
            check(call("hubSave", mapOf("profile" to data, "useDsh" to false)) == "ok")
        }

        suspend fun addManaged(discovered: List<String> = listOf(first, second)): String {
            save(draft() + mapOf(
                "visible" to listOf(codex.name, claude.name),
                "modelAccess" to mapOf(claude.name to listOf(first)),
                "model" to discovered.first(), "models" to discovered + manual
            ))
            return rows().single()["id"] as String
        }

        private suspend fun args(id: String, program: AgentProgram) = mapOf(
            "profileId" to id, "program" to program.name,
            "revision" to rows().single { it["id"] == id }["revision"]
        )

        suspend fun saved(id: String, program: AgentProgram) = call("hubSavedModels", args(id, program))
        suspend fun bind(id: String, program: AgentProgram, model: String) =
            call("hubBindAgent", args(id, program) + ("model" to model))

        suspend fun binding(program: AgentProgram) = withContext(agentStorageIo) { checkNotNull(profiles.binding(program)) }
        suspend fun fresh(program: AgentProgram) = withContext(agentStorageIo) { profiles.freshSelection(program) }
        suspend fun enable(id: String, enabled: Boolean) {
            call("hubAccess", mapOf("profileId" to id, "access" to mapOf("enabled" to enabled),
                "revision" to rows().single { it["id"] == id }["editRevision"]))
        }

        suspend fun exchange(request: suspend () -> Any?, script: suspend (Deferred<Any?>) -> Unit) = coroutineScope {
            val pending = async(Dispatchers.Main.immediate) { request() }
            script(pending)
            pending.await()
        }

        // 精确核对路径和唯一凭据，错误时不在断言中打印任何 HTTP 头或正文。
        suspend fun page(path: String, body: String?, code: Int = 200, received: suspend () -> Unit = {}) {
            listener.accept().use { socket ->
                socket.soTimeout = 4000
                val input = socket.getInputStream().buffered()
                var remaining = 16 * 1024
                fun readLine() = buildString {
                    while (true) {
                        check(remaining-- > 0)
                        val next = input.read()
                        if (next == 10) break
                        if (next != 13) {
                            check(next in 32..126 || next == 9)
                            append(next.toChar())
                        }
                    }
                }
                check(readLine() == "GET $path HTTP/1.1")
                val auth = mutableListOf<String>()
                var count = 0
                while (true) {
                    val line = readLine()
                    if (line.isEmpty()) break
                    check(++count <= 64 && line.length <= 8192)
                    if (line.substringBefore(':').equals("Authorization", true)) auth.add(line.substringAfter(':').trim())
                }
                check(auth == listOf("Bearer $key"))
                received()
                if (body == null) return
                val data = body.toByteArray()
                val status = if (code == 200) "OK" else "Forbidden"
                val header = "HTTP/1.1 $code $status\r\nContent-Type: application/json\r\n" +
                    "Content-Length: ${data.size}\r\nConnection: close\r\n\r\n"
                socket.getOutputStream().apply { write(header.toByteArray()); write(data); flush() }
            }
        }

        fun noExtraPages() {
            listener.soTimeout = 250
            try {
                listener.accept().use { error("出现未授权的后续请求") }
            } catch (_: SocketTimeoutException) { }
        }
    }

    private fun isolated(block: suspend Fixture.() -> Unit): Unit = runBlocking(Dispatchers.IO) {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("douyaFixture") == "isolated" && args.getString("modelCatalog") == "yes")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".rewrite.workspacecheck"))
        val dir = Files.createTempDirectory(context.cacheDir.toPath(), "catalog-").toFile().canonicalFile
        fun identity() = Os.lstat(dir.path).let { it.st_dev to it.st_ino }
        val owned = identity()
        val fixture = EmptyContext(context, dir)
        var runtime: RuntimeManager? = null
        var pool: AgentPool? = null
        try {
            val manager = RuntimeManager(fixture, backgroundRecovery = true)
            runtime = manager
            check(manager.awaitInitialized())
            fun untouched() {
                check(manager.paths.base == dir && !manager.paths.root.exists() && !manager.paths.node.exists())
                check(!manager.components.state.value.dshInstalled && !manager.components.baseReady())
                check(!File(manager.paths.state, "installed.json").exists())
                check(DshVersions.installedVersions(manager.paths.engines).isEmpty())
                check(!File(manager.paths.home, ".local/share/douya-cli").exists())
                check(manager.state.value.service == ServiceState.STOPPED && !manager.hasLiveChild)
                check(fixture.forbidden.get() == 0)
            }
            untouched()
            val store = AgentSessionStore(MemoryVault()) { emptyList() }
            val agents = withContext(Dispatchers.Main.immediate) { AgentPool(manager, null, store = store) }
            pool = agents
            val hub = withContext(Dispatchers.Main.immediate) {
                // 仅提供构造所需的宿主引用，不创建窗口或发起登录。
                WorkspaceHub(manager, agents, fixture, ComponentActivity())
            }
            Fixture(agents, hub).use { test ->
                withTimeout(30_000) { block(test) }
                test.noExtraPages()
            }
            untouched()
        } finally {
            withContext(NonCancellable) {
                withContext(Dispatchers.Main.immediate) { pool?.close() }
                runtime?.scope?.coroutineContext?.get(Job)?.cancelAndJoin()
                check(Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS) && dir.canonicalFile == dir && identity() == owned)
                RuntimeManager.deleteTree(dir)
                check(Files.notExists(dir.toPath(), NOFOLLOW_LINKS))
            }
        }
    }

    private class MemoryVault : SecretVault {
        private val values = ConcurrentHashMap<String, String>()
        override fun get(name: String) = values[name]
        override fun put(name: String, value: String) { values[name] = value }
        override fun remove(name: String) { values.remove(name) }
    }

    private class EmptyContext(base: Context, private val root: File) : ContextWrapper(base), DshTransport {
        private val prefs = ConcurrentHashMap<String, MemoryPreferences>()
        val forbidden = AtomicInteger()
        private fun reject(): Nothing {
            forbidden.incrementAndGet()
            error("目录操作不能启动服务或访问 DSH")
        }
        override fun getApplicationContext(): Context = this
        override fun getFilesDir() = root
        override fun getCacheDir() = File(root, "cache").apply { mkdirs() }
        override fun getNoBackupFilesDir() = File(root, "no-backup").apply { mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            prefs.getOrPut(name) { MemoryPreferences() }
        override fun startService(service: android.content.Intent) = reject()
        override fun startForegroundService(service: android.content.Intent) = reject()
        override val connection = MutableStateFlow(DshConnectionState.DISCONNECTED)
        override suspend fun call(method: String, args: JSONObject) = reject()
        override fun live(sessionId: String) = reject()
        override fun reset() = reject()
    }

    // 与首次安装夹具保持一致，禁止隔离环境触碰宿主的偏好文件。
    private class MemoryPreferences : SharedPreferences {
        @Volatile private var values = emptyMap<String, Any>()
        override fun getAll() = HashMap(values)
        override fun contains(key: String) = key in values
        override fun getBoolean(key: String, defValue: Boolean) = values[key] as? Boolean ?: defValue
        override fun getFloat(key: String, defValue: Float) = values[key] as? Float ?: defValue
        override fun getInt(key: String, defValue: Int) = values[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long) = values[key] as? Long ?: defValue
        override fun getString(key: String, defValue: String?) = values[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, defValues: MutableSet<String>?) =
            (values[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) = Unit
        override fun edit(): SharedPreferences.Editor = Edit()

        private inner class Edit : SharedPreferences.Editor {
            private val changes = mutableMapOf<String, Any?>()
            private var reset = false
            private fun set(key: String, value: Any?): SharedPreferences.Editor {
                changes[key] = value
                return this
            }
            override fun putBoolean(key: String, value: Boolean) = set(key, value)
            override fun putInt(key: String, value: Int) = set(key, value)
            override fun putLong(key: String, value: Long) = set(key, value)
            override fun putFloat(key: String, value: Float) = set(key, value)
            override fun putString(key: String, value: String?) = set(key, value)
            override fun putStringSet(key: String, values: MutableSet<String>?) = set(key, values?.toSet())
            override fun remove(key: String) = set(key, null)
            override fun clear(): SharedPreferences.Editor { reset = true; return this }
            override fun apply() { commit() }
            override fun commit(): Boolean = synchronized(this@MemoryPreferences) {
                val next = if (reset) mutableMapOf() else values.toMutableMap()
                changes.forEach { (key, value) -> if (value == null) next.remove(key) else next[key] = value }
                values = next
                true
            }
        }
    }
}
