package com.tanuki.chat

import com.tanuki.runtime.AgentPipe
import java.io.InputStream
import java.net.URI
import java.net.URLDecoder
import kotlinx.coroutines.*

/** 仅从本机受管登录进程接收一次 OAuth 请求。授权结果由 Codex 自己的回环服务接收。 */
internal fun isCodexAuthorization(raw: String): Boolean = runCatching {
    if (raw.length !in 1..8192 || raw.any { it.code !in 33..126 }) return false
    val uri = URI(raw)
    if (uri.scheme != "https" || uri.rawAuthority != "auth.openai.com" ||
        uri.rawPath != "/oauth/authorize" || uri.rawFragment != null) return false
    val fields = mutableMapOf<String, String>()
    for (item in uri.rawQuery.split('&')) {
        val key = URLDecoder.decode(item.substringBefore('='), "UTF-8")
        val value = URLDecoder.decode(item.substringAfter('=', ""), "UTF-8")
        if (fields.put(key, value) != null || value.any { it.isISOControl() }) return false
    }
    fields["redirect_uri"] in setOf("http://localhost:1455/auth/callback", "http://127.0.0.1:1455/auth/callback") &&
        fields["client_id"] == "app_EMoamEEZ73f0CkXaXp7hrann" && fields["response_type"] == "code" &&
        fields["code_challenge_method"] == "S256" && !fields["code_challenge"].isNullOrBlank() &&
        !fields["state"].isNullOrBlank()
}.getOrDefault(false)

internal suspend fun authenticateCodex(open: suspend () -> AgentPipe, launchBrowser: (String) -> Unit) =
    withContext(Dispatchers.IO) {
        val pipe = open()
        val closer = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { pipe.close() }
        }
        try {
            readCodexLogin(pipe.input) { url -> withContext(Dispatchers.Main.immediate) { launchBrowser(url) } }
        } catch (e: Exception) {
            // 主动取消或超时关闭管道时，阻塞读取可能先收到 EOF。保留原取消原因。
            currentCoroutineContext().ensureActive()
            throw e
        } finally { closer.cancel() }
    }

internal suspend fun readCodexLogin(input: InputStream, launchBrowser: suspend (String) -> Unit) {
    val stream = input.buffered()
    fun line(): String {
        val text = StringBuilder()
        repeat(8200) {
            val byte = stream.read()
            if (byte == 10) return text.toString()
            require(byte in 32..126)
            text.append(byte.toChar())
        }
        error("登录响应过长")
    }
    check(line() == "START" && line() == "INSTALLED")
    val result = line()
    if (result == "SUCCESS") return
    require(result.startsWith("OPEN "))
    val url = result.removePrefix("OPEN ")
    require(isCodexAuthorization(url))
    launchBrowser(url)
    check(line() == "SUCCESS")
}
