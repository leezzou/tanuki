package com.tanuki.runtime

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.URI
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/** 官方网页客户端负责密钥、授权、主机发现与端到端隧道。此列表不接收任意配对 URL。 */
internal enum class DshRemoteServer(val label: String, val host: String) {
    CHINA("国内", "dsh.r2049.cn"),
    GLOBAL("国际", "ds-harness-remote.com");

    val web: String get() = "https://$host/app"

    data class Provider(val name: String, val url: String)

    suspend fun providers(): List<Provider> = withContext(Dispatchers.IO) {
        val connection = URL("https://$host/api/v1/auth/oauth/providers").openConnection() as HttpsURLConnection
        try {
            connection.connectTimeout = 8_000
            connection.readTimeout = 8_000
            connection.useCaches = false
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Cache-Control", "no-store")
            check(connection.responseCode == 200)
            val bytes = ByteArray(65537)
            var count = 0
            connection.inputStream.use {
                while (count < bytes.size) {
                    val read = it.read(bytes, count, bytes.size - count)
                    if (read < 0) break
                    count += read
                }
            }
            check(count < bytes.size)
            parseProviders(String(bytes, 0, count, Charsets.UTF_8))
        } finally {
            connection.disconnect()
        }
    }

    /** 按服务端声明顺序接入，不拼接提供商 ID，不接收跨域地址或嵌套跳转参数。 */
    internal fun parseProviders(raw: String): List<Provider> {
        val entries = JSONObject(raw).getJSONArray("items")
        return (0 until minOf(entries.length(), 32)).mapNotNull { index ->
            val item = entries.optJSONObject(index) ?: return@mapNotNull null
            val name = item.optString("displayName").trim()
            val path = item.optString("startUrl")
            if (name.length !in 1..32 || !labelPattern.matches(name) || !loginPath.matches(path)) null
            else Provider(name, "https://$host$path?return_to=%2Fapp")
        }.distinctBy { it.url }
    }

    fun allowMainFrame(value: String): Boolean {
        val uri = runCatching { URI(value) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", true) || uri.rawUserInfo != null || uri.port !in setOf(-1, 443)) return false
        val target = uri.host?.lowercase() ?: return false
        if (target != host) return target in loginHosts
        // 设备配对票据属于原生客户端。受支持的普通网页和登录页都不需要这一入口。
        val path = runCatching { URI(null, null, uri.path, null).normalize().path }.getOrNull() ?: return false
        return path.trimStart('/').substringBefore('/') != "pair"
    }

    companion object {
        private val labelPattern = Regex("[\\p{L}\\p{N} +_.-]+")
        private val loginPath = Regex("/api/v1/auth/oauth/(?:[A-Za-z0-9_-]{1,64}/)?start")
        private val loginHosts = setOf(
            "github.com", "accounts.google.com", "www.zhihu.com", "oauth.zhihu.com",
            "graph.qq.com", "graph.z.qq.com", "xui.ptlogin2.qq.com", "ssl.ptlogin2.qq.com"
        )
    }
}
