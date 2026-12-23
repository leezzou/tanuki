package com.tanuki.chat

import android.content.Intent
import android.net.Uri
import com.tanuki.BuildConfig
import com.tanuki.runtime.*
import com.tanuki.web.DshOAuth
import com.tanuki.web.DshTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.util.Locale
import java.util.TimeZone

/** 授权和回调由本机 DSH 持有。Flutter 只收到状态，授权地址仅交给系统浏览器。 */
internal class DshAccount(private val transport: DshTransport, private val runtime: RuntimeManager) {
    private val login = LocalDshSignIn(transport::call, {
        val generation = runtime.startRequestGeneration()
        val origin = runtime.origin
        val state = runtime.state.value
        if (!state.remote.usingPhone || state.service != ServiceState.RUNNING || state.recovery.mode != RecoveryMode.NORMAL ||
            !runtime.cookieReady() || origin == null || generation != runtime.startRequestGeneration()) null
        else origin to generation
    }) { url ->
        // 仅允许浏览器接收。选择器不携带授权地址，不经过内置网页、普通标签或其它应用的深链接。
        runtime.context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
            selector = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_BROWSER)
        })
    }

    suspend fun state(): Frame = login.state()
    suspend fun start(): Frame = login.start()
    suspend fun cancel(): Frame = login.cancel()
}

internal class LocalDshSignIn(
    private val call: suspend (String, JSONObject) -> Any?,
    private val local: () -> Pair<String, Long>?,
    private val openBrowser: (String) -> Unit
) {
    private companion object {
        // 多窗口共享同一个 DSH 进程。预读和发起必须成对执行，避免加入别的窗口已发起的授权。
        val lock = Mutex()
        val originPattern = Regex("""http://127\.0\.0\.1:([1-9][0-9]{0,4})""")
        val active = setOf("initializing", "waiting-browser", "exchanging", "committing")
    }

    private enum class Action { STATE, START, CANCEL }
    private class Attempt(val target: Pair<String, Long>, val id: String, var opened: Boolean = false)
    private var mine: Attempt? = null

    suspend fun state() = update(Action.STATE)
    suspend fun cancel() = update(Action.CANCEL)
    suspend fun start(): Frame {
        var frame = update(Action.START)
        // 初始响应通常尚未拿到浏览器地址。短暂等待，网络较慢时由界面的状态刷新继续。
        repeat(8) {
            if (frame["status"] != "pending" || lock.withLock { mine?.opened != false }) return frame
            delay(250)
            frame = state()
        }
        return frame
    }

    private suspend fun update(action: Action): Frame = lock.withLock {
        try {
            val target = checkNotNull(local())
            val origin = target.first
            require(originPattern.matchEntire(origin)?.groupValues?.get(1)?.toInt() in 1..65535)
            if (mine?.target != target) mine = null
            suspend fun request(method: String, args: JSONObject = JSONObject()): JSONObject {
                check(local() == target)
                val result = call("account/$method", args) as JSONObject
                check(local() == target)
                return when (result.optString("type")) {
                    "snapshot", "credentials-changed" -> result.getJSONObject("state")
                    else -> result
                }.also { check(it.optString("status") in setOf("signed-out", "credential-stored")) }
            }
            fun status(name: String): Frame {
                if (name != "pending") mine = null
                return mapOf("status" to name)
            }
            var view = request("getState")
            if (view.getString("status") == "credential-stored") return@withLock status("signedIn")
            val previous = if (view.isNull("attempt")) null else view.getJSONObject("attempt")
            val phase = previous?.getString("phase")
            require(phase == null || phase in active || phase in setOf("failed", "expired", "cancelled"))
            if (mine?.id != previous?.optString("id")) mine = null
            if (action == Action.START && phase !in active) {
                val client = JSONObject().put("version", BuildConfig.VERSION_NAME)
                    .put("locale", Locale.getDefault().toLanguageTag())
                    .put("timezoneOffsetSeconds", TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 1000)
                view = request("startSignIn", JSONObject().put("client", client)
                    .put("callbackOrigin", origin).put("loginSource", "web"))
                val created = view.optJSONObject("attempt")
                // 官方接口可能加入已存在的尝试。只有从空闲进入新初始化的请求才能获得取消权。
                if (created?.optString("phase") == "initializing") {
                    val id = created.getString("id")
                    require(id.isNotBlank() && id.length <= 128 && id != previous?.optString("id"))
                    mine = Attempt(target, id)
                }
            } else if (action == Action.CANCEL && phase in active && mine != null) {
                view = request("cancelSignIn", JSONObject().put("attemptId", mine!!.id))
            }
            if (view.getString("status") == "credential-stored") return@withLock status("signedIn")
            val attempt = view.optJSONObject("attempt") ?: return@withLock status("ready")
            when (attempt.getString("phase")) {
                "cancelled" -> status("ready")
                "initializing", "exchanging", "committing" -> status("pending")
                "waiting-browser" -> {
                    val owned = mine
                    if (action != Action.CANCEL && owned != null && owned.id == attempt.getString("id") && !owned.opened) {
                        try {
                            val url = attempt.getString("authorizeUrl")
                            require(validAuthorization(url, origin))
                            check(local() == target)
                            openBrowser(url)
                            owned.opened = true
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) {
                            owned.opened = true
                            request("cancelSignIn", JSONObject().put("attemptId", owned.id))
                            return@withLock status("failed")
                        }
                    }
                    status("pending")
                }
                else -> status("failed")
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { mapOf("status" to "failed") }
    }

    private fun validAuthorization(url: String, origin: String): Boolean {
        if (!DshOAuth.isAuthorization(url)) return false
        // 正式协议在初始化 POST 中传回调，浏览器地址通常只有 authorize_id。
        val query = URI(url).rawQuery ?: return false
        val seen = mutableSetOf<String>()
        for (part in query.split('&')) {
            val name = part.substringBefore('=')
            if (!seen.add(name) || '=' !in part) return false
            val value = URLDecoder.decode(part.substringAfter('='), "UTF-8")
            when (name) {
                "authorize_id" -> if (!value.matches(Regex("[A-Za-z0-9._~-]{1,1024}"))) return false
                "theme" -> if (value !in setOf("dark", "light")) return false
                "redirect_uri" -> if (value != "$origin/oauth/callback") return false
                else -> return false
            }
        }
        return "authorize_id" in seen
    }
}
