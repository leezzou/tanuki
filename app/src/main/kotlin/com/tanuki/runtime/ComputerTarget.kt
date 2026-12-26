package com.tanuki.runtime

/** 只读取常用 SSH 地址中的字段。不执行命令、读取配置文件或接受链接中的凭据。 */
internal class ComputerTarget private constructor(val host: String, val port: Int, val user: String?) {
    val address: String
        get() {
            val name = if (':' in host) "[$host]" else host
            return if (port == 22) name else "$name:$port"
        }

    fun config(account: String, auth: RemoteAuthType, password: String, key: String, passphrase: String): RemoteHostConfig {
        require(user == null || user == account.trim())
        return RemoteHostConfig(host = host, sshPort = port, user = account.trim(), auth = auth,
            password = if (auth == RemoteAuthType.PASSWORD) password else "",
            privateKey = if (auth == RemoteAuthType.PRIVATE_KEY) key else "",
            passphrase = if (auth == RemoteAuthType.PRIVATE_KEY) passphrase else "", sshOnly = true)
    }

    companion object {
        private val username = Regex("[a-zA-Z0-9._][a-zA-Z0-9._-]{0,63}")
        private val portNumber = Regex("[0-9]{1,5}")
        // 明文输入只接收地址、用户名和端口的编辑中间态。配对链接、URI 密码及命令参数不进入草稿。
        // 这里不是连接校验，提交时仍必须通过 parse。
        private val addressDraft = Regex(
            """(?:ssh +(?:-p +[0-9]{1,5} +)?|ssh://)?(?:[a-zA-Z0-9._-]+@)?[a-zA-Z0-9.:\[\]_-]*(?: +-p?(?: +[0-9]{1,5})?)?"""
        )

        internal fun acceptsDraft(value: String): Boolean {
            if (value.length > 384) return false
            val raw = value.trim(' ', '\r', '\n')
            if (raw == "ssh:/") return true
            if (!addressDraft.matches(raw)) return false
            // 端口以外的冒号只用于 IPv6，避免保存还没输入 @ 的 URI 密码片段。
            val endpoint = raw.removePrefix("ssh://").substringAfterLast(' ').substringAfter('@')
            return ':' !in endpoint || endpoint.substringAfterLast(':').all { it in '0'..'9' } ||
                endpoint.all { it in "0123456789abcdefABCDEF:.[]" }
        }

        fun parse(source: String): ComputerTarget? {
            if (source.length > 384) return null
            var endpoint = source.trim(' ', '\r', '\n')
            if (endpoint.any { it.isISOControl() }) return null
            var port: String? = null
            if (endpoint.startsWith("ssh ")) {
                val args = endpoint.split(Regex(" +")).drop(1)
                endpoint = when {
                    args.size == 1 -> args.first()
                    args.size == 3 && args[0] == "-p" -> { port = args[1]; args[2] }
                    args.size == 3 && args[1] == "-p" -> { port = args[2]; args[0] }
                    else -> return null
                }
            } else if (endpoint.startsWith("ssh://")) endpoint = endpoint.removePrefix("ssh://")
            if (endpoint.any { it.isWhitespace() }) return null
            val user = if ('@' in endpoint) endpoint.substringBefore('@') else null
            if (user != null && !username.matches(user)) return null
            var raw = endpoint.substringAfter('@')
            if (raw.startsWith("[")) {
                val end = raw.indexOf(']')
                if (end < 0) return null
                if (end < raw.lastIndex) {
                    if (port != null || raw[end+1] != ':') return null
                    port = raw.substring(end+2)
                    raw = raw.substring(0,end+1)
                }
            } else if (raw.count { it == ':' } == 1) {
                if (port != null) return null
                port = raw.substringAfter(':')
                raw = raw.substringBefore(':')
            }
            val host = RemoteHostAddress.normalize(raw) ?: return null
            if (':' in host && runCatching { java.net.InetAddress.getByName(host) }.isFailure) return null
            val number = if (port == null) 22 else if (portNumber.matches(port)) port.toInt() else return null
            return if (number in 1..65535) ComputerTarget(host,number,user) else null
        }
    }
}
