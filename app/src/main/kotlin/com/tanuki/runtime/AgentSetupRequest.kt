package com.tanuki.runtime

import android.content.Context
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.GZIPOutputStream

/** 只传递两个经过顺序校验的版本号，禁止 URL、包名与命令进入远端参数。 */
internal data class AgentUpgrade(val from: String, val target: String) {
    init {
        require(valid(from) && valid(target))
        val parts = from.split('.').zip(target.split('.'))
        val first = requireNotNull(parts.firstOrNull { (a, b) -> a != b })
        require(first.first.toInt() < first.second.toInt())
    }
    companion object {
        private val version = Regex("""(?:0|[1-9]\d{0,5})(?:\.(?:0|[1-9]\d{0,5})){2}""")
        fun valid(value: String) = version.matches(value)
    }
}

internal fun AgentProgram.bin(home: String): String? = if (this == AgentProgram.CUSTOM) null
    else "$home/.local/share/douya-cli/$name/current/node_modules/.bin"

/** 只组合固定资产。压缩数据和脚本以进程为界按需缓存，不含会话、命令参数或授权信息。 */
internal class BundledCliScripts(private val read: (String) -> ByteArray) {
    val bridge by lazy { read("cli/bridge.cjs").decodeToString() }
    val setup by lazy { read("cli/setup.cjs").decodeToString() }
    private val gateway by lazy { read("cli/model-gateway.cjs").decodeToString() }
    private val withTools by lazy {
        val schema = Base64.getEncoder().encodeToString(read("tools/douya-mcp.mjs"))
        val local = read("cli/local-tools.cjs").decodeToString()
        compile("$gateway\nconst douyaToolSource='$schema';\n$local\n$bridge")
    }

    private val sshChannel by lazy { read("cli/ssh-channel.cjs").decodeToString() }
    val sshInventory = lazy { checked(compile("$sshChannel\n$setup") + "(require,module);") }
    val sshBridge = lazy { checked(compile("$gateway\n$sshChannel\n$bridge") + "(require,module);") }

    val basic = lazy { checked(compile("$gateway\n\n$bridge") + "(require,module);") }
    val tools = lazy { checked("$withTools(require,module);") }
    val install = lazy { checked(compile(setup) + "(require,module);") }
    val login = lazy {
        val code = read("cli/codex-login.cjs").decodeToString()
        checked(compile("$setup\n$code") + "(require,module);")
    }
    // 两种探测入口分别使用 CommonJS 和 ES 模块，只编译同一份完整桥，绝不调用。
    val probe by lazy { checked("$withTools;") }

    private fun compile(source: String): String {
        val bytes = source.toByteArray()
        val output = ByteArrayOutputStream()
        GZIPOutputStream(output).use { it.write(bytes) }
        val payload = Base64.getEncoder().encodeToString(output.toByteArray())
        val zlib = "(typeof require==='function'?require('zlib'):process.getBuiltinModule('zlib'))"
        return "new Function('require','module'," +
            "$zlib.gunzipSync(Buffer.from('$payload','base64'),{maxOutputLength:" + bytes.size + "}).toString('utf8'))"
    }

    private fun checked(argument: String): String {
        check(argument.toByteArray().size < 125_000) { "本机桥超过单参数长度限制" }
        return argument
    }
}

// 设备码登录也使用 CHECK，但其 localOnly 为真，必须先排除带登录逻辑的脚本。
internal fun agentCommandKind(action: String, localOnly: Boolean): CommandKind = when {
    localOnly -> CommandKind.CLIENT
    action.isEmpty() -> CommandKind.BRIDGE
    action == "INVENTORY" || action == "CHECK" -> CommandKind.INVENTORY
    action == "UPDATES" -> CommandKind.ONLINE_INVENTORY
    else -> CommandKind.CLIENT
}

internal class LocalNpmUnavailable : IllegalStateException("本机 npm 需要修复")

/** 与内置安装器的发行清单对应。查询、登录和直接下载归档的程序都不要求 npm。 */
internal fun requiresNpm(program: AgentProgram, action: String) =
    (action == "INSTALL" || action == "UPDATE") && when (program) {
        AgentProgram.CODEX, AgentProgram.CLAUDE, AgentProgram.GEMINI,
        AgentProgram.OPENCODE, AgentProgram.QWEN -> true
        AgentProgram.ANTIGRAVITY, AgentProgram.GOOSE, AgentProgram.PI, AgentProgram.CUSTOM -> false
    }

/** 仅接受 APK 内置的安装程序。SSH 命令中无用户输入、工作区路径或凭据。 */
class AgentSetupRequest private constructor(
    val program: AgentProgram,
    private val action: String,
    private val source: String,
    private val localOnly: Boolean = false,
    private val local: Lazy<String>? = null,
    private val upgrade: AgentUpgrade? = null,
    private val ssh: Lazy<String>? = null
) {
    internal val kind get() = agentCommandKind(action, localOnly)
    internal val chatBridge: Boolean get() = kind == CommandKind.BRIDGE
    internal val needsNpm get() = requiresNpm(program,action)

    internal fun localArgs() = if (action == "PTY") ptyArgs(source, program.name)
        else listOf("/opt/node/bin/node", "-e", checkNotNull(local).value, "--") + arguments()
    private fun arguments() = when (action) {
        "" -> listOf(program.name)
        "INVENTORY" -> listOf(action)
        "UPDATES" -> if (program == AgentProgram.CUSTOM) listOf(action) else listOf(action, program.name)
        "UPDATE" -> requireNotNull(upgrade).let { listOf(action, program.name, it.from, it.target) }
        else -> listOf(action, program.name)
    }

    internal fun remoteCommand(): String {
        require(!localOnly)
        val quoted = (ssh?.value ?: source).replace("'", "'\\''")
        // 专用桥从空白环境启动，杜绝 SSH 登录环境中的个人授权、代理口令或 Node 预加载项。
        val clean = if (ssh == null) "" else "/usr/bin/env -i HOME=\"\$HOME\" PATH=\"\$PATH\" LANG=C.UTF-8 "
        return "${sshSearchPath()} && " +
            "if command -v node >/dev/null 2>&1; then exec ${clean}node -e '$quoted' -- ${arguments().joinToString(" ")}; " +
            "else printf 'START\\nNO_NODE\\n'; fi"
    }

    companion object {
        private var cache: BundledCliScripts? = null

        // 不保存 Context。只有这里能为启动请求提供资产，SSH 只在需要专用渠道时加载独立的压缩桥。
        @Synchronized private fun scripts(context: Context): BundledCliScripts {
            cache?.let { return it }
            val assets = context.applicationContext.assets
            return BundledCliScripts { path -> assets.open(path).use { it.readBytes() } }.also { cache = it }
        }

        internal fun bridgeProbe(context: Context): String = scripts(context).probe

        internal fun launch(context: Context, program: AgentProgram): AgentSetupRequest {
            val scripts = scripts(context)
            val local = if (program in com.tanuki.agents.DeviceToolPolicy.supported) scripts.tools else scripts.basic
            return AgentSetupRequest(program, "", scripts.bridge, local = local,
                ssh = scripts.sshBridge.takeIf { program.requiresModelChannel })
        }

        internal fun login(context: Context, program: AgentProgram): AgentSetupRequest {
            require(program.allowsLoginTerminal)
            return AgentSetupRequest(program, "PTY", ptySource(context), localOnly = true)
        }

        private fun ptySource(context: Context) =
            context.assets.open("cli/guest_pty.py").bufferedReader().use { it.readText() }

        private fun ptyArgs(source: String, program: String) =
            listOf("/usr/bin/python3", "-I", "-u", "-c", source, program)

        internal fun terminalArgs(context: Context) = ptyArgs(ptySource(context), "SHELL")

        internal fun codexLogin(context: Context): AgentSetupRequest {
            return AgentSetupRequest(AgentProgram.CODEX, "CHECK", "", localOnly = true, local = scripts(context).login)
        }

        internal fun inventory(context: Context, online: Boolean = false, only: AgentProgram? = null): AgentSetupRequest {
            require(only == null || (online && only != AgentProgram.CUSTOM))
            val scripts = scripts(context)
            // 不将任何程序的私有目录加入 PATH。这里只使用公共的安装检查租约。
            return AgentSetupRequest(only ?: AgentProgram.CUSTOM, if (online) "UPDATES" else "INVENTORY",
                scripts.setup, local = scripts.install, ssh = scripts.sshInventory)
        }

        internal fun update(context: Context, program: AgentProgram, upgrade: AgentUpgrade): AgentSetupRequest {
            require(program != AgentProgram.CUSTOM)
            val scripts = scripts(context)
            return AgentSetupRequest(program, "UPDATE", scripts.setup, local = scripts.install, upgrade = upgrade)
        }

        internal fun load(context: Context, program: AgentProgram, install: Boolean): AgentSetupRequest {
            require(!install || program != AgentProgram.CUSTOM)
            val scripts = scripts(context)
            return AgentSetupRequest(program, if (install) "INSTALL" else "CHECK",
                scripts.setup, local = scripts.install)
        }
    }
}
