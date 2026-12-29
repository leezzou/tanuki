package com.tanuki.chat

import android.system.Os
import android.system.OsConstants
import com.tanuki.agents.DeviceTools
import com.tanuki.agents.LocalExtensions
import com.tanuki.runtime.AgentProgram
import com.tanuki.runtime.CommandKind
import com.tanuki.runtime.GuestCommand
import com.tanuki.runtime.RuntimeManager
import com.tanuki.runtime.SecretVault
import com.tanuki.runtime.usingPhone
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/** 每次调用只建立一个合成项目、一个文件、逐轮临时授权。既不提供手机工具，也不允许浏览、创建。 */
internal class ProjectEditFixture(
    private val runtime: RuntimeManager, vault: SecretVault, private val program: AgentProgram,
    private val stage: (String) -> Unit, private val readTwice: Boolean = false
) {
    companion object {
        const val TASK = "Fix the arithmetic bug in sum.js using only the two workspace tools. " +
            "First call workspace_read with action read and path sum.js. Then call workspace_write " +
            "with action propose_edit, path sum.js, expectedVersion from that read, and the complete " +
            "corrected text. Replace only the minus operator with plus. Preserve all other characters. " +
            "Never use a shell, list files, or create a file. After pending_review, stop and reply PENDING_REVIEW."
        const val FILE = "sum.js"
        const val BEFORE = "const sum = (a, b) => a - b;"
        const val AFTER = "const sum = (a, b) => a + b;"
        const val OTHER = "const sum = (x, y) => x + y;"
        val names = listOf("workspace_read", "workspace_write")
    }

    private val library = LocalExtensions(runtime, vault)
    private val edits get() = library.projectTools
    private val directory = File(runtime.paths.workspaces, "Fixture-" + UUID.randomUUID())
    private val code = File(directory, FILE)
    private val thread = UUID.randomUUID().toString()
    private val generation = runtime.backends.workspaceGeneration.value
    private var inode: Long? = null
    private var approvals: Job? = null
    private val reads = if (readTwice) 2 else 1
    private var turns = 0
    private var prompts = 0
    @Volatile private var version: String? = null
    @Volatile private var candidate: String? = null
    @Volatile private var returned = 0
    @Volatile private var handled = 0

    private fun sameHost() = runtime.state.value.remote.usingPhone && !runtime.backends.stopped &&
        runtime.backends.workspaceGeneration.value == generation && !runtime.backends.current.getCapabilities().privileged

    private fun unchangedDirectory(): Boolean {
        val stat = Os.lstat(directory.path)
        return inode != null && stat.st_ino == inode && OsConstants.S_ISDIR(stat.st_mode) &&
            directory.canonicalFile.parentFile == runtime.paths.workspaces.canonicalFile
    }

    private fun contents(): String {
        check(unchangedDirectory())
        val stat = Os.lstat(code.path)
        check(OsConstants.S_ISREG(stat.st_mode) && stat.st_nlink.toLong() == 1L && stat.st_size in 1L..128L)
        return code.readText()
    }

    suspend fun setup(scope: CoroutineScope): DeviceTools {
        check(sameHost() && directory.mkdir())
        inode = Os.lstat(directory.path).st_ino
        check(unchangedDirectory() && code.createNewFile())
        code.writeText(BEFORE)
        library.manage("hubExtLocalProject", mapOf(
            "program" to program.name, "revision" to 0L, "project" to directory.name
        ))
        val disabled = object : DeviceTools {
            override fun names() = emptySet<String>()
            override suspend fun invoke(name: String, method: String, params: JSONObject, active: () -> Boolean): JSONObject =
                error("未授权其他工具")
        }
        val bound = checkNotNull(library.bind(program, thread, disabled, ::sameHost))
        approvals = scope.launch {
            library.approvals.state.collect { cards ->
                val card = cards[thread] ?: return@collect
                val id = card.getValue("request") as String
                check(!library.approvals.decide("wrong", id, true))
                val allow = ++prompts == turns && prompts <= reads && card["title"] == "读取项目文件" &&
                    card["target"] == directory.name + "/" + FILE && sameHost() && contents() == BEFORE
                check(library.approvals.decide(thread, id, allow))
                check(allow && !library.approvals.decide(thread, id, true))
            }
        }
        return object : DeviceTools by bound {
            override fun beginTurn() = bound.beginTurn().also {
                check(it == Companion.names.toSet() && ++turns <= reads)
                if (turns == 2) check(handled == 1 && returned == 1 && contents() == BEFORE)
            }
            override suspend fun invoke(
                name: String, method: String, params: JSONObject, active: () -> Boolean
            ): JSONObject {
                val index = handled
                check(index == returned && index <= reads && turns == minOf(index + 1, reads))
                val tool = if (index == reads) 1 else 0
                check(name == Companion.names[tool])
                validate(tool, method, params)
                val reply = bound.invoke(name, method, params, active)
                check(reply.optBoolean("ok") && contents() == BEFORE)
                val result = reply.getJSONObject("result")
                if (tool == 0) {
                    version = result.getString("version").also { check(it != version && it.matches(Regex("[a-f0-9]{32}"))) }
                } else {
                    candidate = params.getString("text")
                    val draft = checkNotNull(edits.state.value[thread])
                    check(edits.blocked(thread, draft.id) != null && runtime.localAgentCount > 0)
                }
                checkResult(tool, result)
                handled++
                stage("tool-$handled")
                return reply
            }
        }
    }

    private fun validate(index: Int, action: String, params: JSONObject) {
        check(params.opt("path") == FILE)
        when (index) {
            0 -> check(action == "read" && params.length() == 1)
            1 -> {
                check(action == "propose_edit" && params.length() == 3)
                check(version != null && params.opt("expectedVersion") == version)
                check(params.opt("text") == AFTER || params.opt("text") == AFTER + "\n")
            }
            else -> error("未授权其他调用")
        }
    }

    /** 只检查模型原始参数的副本，实际调用仍经官方 CLI 和本机桥传递。 */
    fun validateCall(index: Int, raw: String) {
        check(raw.length <= 1024)
        val copy = JSONObject(raw)
        validate(index, copy.remove("action") as String, copy)
    }

    private fun checkResult(index: Int, result: JSONObject) {
        check(result.opt("project") == directory.name && result.opt("path") == FILE)
        check(result.length() == 5)
        if (index == 0) {
            check(version != null && result.opt("version") == version && result.opt("text") == BEFORE)
            check(result.optInt("bytes") == BEFORE.toByteArray().size)
        } else {
            check(result.opt("status") == "pending_review" && result.opt("applied") == false)
            check(result.optInt("bytes") == checkNotNull(candidate).toByteArray().size)
        }
    }

    /** 只从下一次模型请求取结果。Codex 会在 MCP JSON 前加一段计时信息，不能用宿主记录代替。 */
    fun upstream(index: Int, value: Any): JSONObject {
        check(index == returned && handled == index + 1)
        val result = toolReceipt(value,"project")
        checkResult(if (index == reads) 1 else 0, result)
        returned++
        stage("upstream-$returned")
        return result
    }

    suspend fun review(outcome: String) {
        approvals?.cancelAndJoin()
        check(prompts == reads && turns == reads && returned == reads + 1 && handled == returned)
        check(library.approvals.state.value.isEmpty())
        val draft = checkNotNull(edits.state.value[thread])
        val selected = library.projects.current(program.name)
        fun active() = sameHost() && library.projects.current(program.name) == selected &&
            selected.name == directory.name && draft.thread == thread && draft.program == program.name
        check(active() && draft.project == directory.name && draft.path == FILE)
        check(contents() == BEFORE && draft.original == BEFORE && draft.text == candidate)
        check(edits.blocked(thread, draft.id) == null)
        check(edits.commit("wrong", draft.id, ::active) == "draft_expired")
        stage("review")
        val expected = when (outcome) {
            "apply" -> {
                check(edits.commit(thread, draft.id, ::active) == "applied")
                draft.text
            }
            "conflict" -> {
                code.writeText(OTHER)
                check(edits.commit(thread, draft.id, ::active) == "project_changed")
                OTHER
            }
            "dismiss" -> { check(edits.dismiss(thread, draft.id)); BEFORE }
            else -> error("未知审批动作")
        }
        check(edits.state.value.isEmpty() && contents() == expected)
        check(edits.commit(thread, draft.id, ::active) == "draft_expired" && contents() == expected)
        check(directory.list()?.toList() == listOf(FILE))
    }

    /** 固定命令只核对审批后的文件。可执行路径、选项和匹配文本均为测试常量，不执行模型代码。 */
    suspend fun verifyAppliedFile() {
        check(sameHost() && runtime.localAgentCount == 0 && !runtime.hasLiveChild)
        check(readTwice && contents() == candidate && contents() in setOf(AFTER, AFTER + "\n"))
        val result = runtime.backends.current.execute(GuestCommand(
            runtime.paths.root, listOf("/usr/bin/grep", "-Fxc", "--", AFTER, "/workspaces/${directory.name}/$FILE"),
            runtime.paths.home, File(runtime.paths.runtime, "cli-data"), runtime.paths.workspaces, runtime.paths.engines,
            kind = CommandKind.CLIENT
        ))
        check(result.exitCode == 0 && result.stdout.trim() == "1" && sameHost() && contents() == candidate)
        stage("fixed-check-confirmed")
    }

    suspend fun cleanup() {
        approvals?.cancelAndJoin()
        edits.revoke(thread)
        if (inode == null || !sameHost() || runtime.localAgentCount != 0 || runtime.hasLiveChild) return
        check(unchangedDirectory())
        if (code.exists() && contents() in listOf(BEFORE, AFTER, AFTER + "\n", OTHER)) check(code.delete())
        check(directory.delete())
    }
}

/** 解包官方 CLI 的 MCP 计时和文本包装，验收方还需逐字段校验唯一回包。 */
internal fun toolReceipt(value: Any, field: String, gemini: Boolean = false): JSONObject {
    val items = mutableListOf<JSONObject>()
    fun unpack(input: Any, depth: Int) {
        check(depth <= 7)
        when (input) {
            is String -> {
                check(input.length <= 8192)
                // Gemini CLI 给 MCP 文本加整段不可信内容边界。仅在检验受控页面时按原格式读出唯一对象。
                if (gemini && input.startsWith("<untrusted_context>\n")) {
                    val suffix = "\n</untrusted_context>"
                    check(input.endsWith(suffix))
                    val payload = input.removePrefix("<untrusted_context>\n").removeSuffix(suffix)
                    check('<' !in payload && payload.startsWith("{") && payload.endsWith("}"))
                    unpack(payload, depth + 1)
                    return
                }
                val start = input.indexOfFirst { it == '{' || it == '[' }
                if (start < 0) {
                    check(input.length <= 256)
                    return
                }
                check(start <= 256)
                val reader = JSONTokener(input.substring(start))
                val child = reader.nextValue()
                check(!reader.more() || reader.nextClean().code == 0)
                unpack(child,depth + 1)
            }
            is JSONArray -> {
                check(input.length() in 1..4)
                for (i in 0 until input.length()) unpack(input.get(i),depth + 1)
            }
            is JSONObject -> when {
                input.has(field) -> items.add(input)
                input.optString("type") in setOf("text","input_text") -> unpack(input.get("text"), depth + 1)
                input.has("content") -> unpack(input.get("content"), depth + 1)
                gemini && input.length() == 1 && input.has("output") -> unpack(input.get("output"),depth + 1)
                gemini && input.length() == 1 && input.has("result") -> unpack(input.get("result"),depth + 1)
                else -> error("工具回包结构不符")
            }
            else -> error("工具回包类型不符")
        }
    }
    unpack(value,0)
    return items.single()
}
