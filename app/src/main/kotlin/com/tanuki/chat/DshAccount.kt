package com.tanuki.chat

import androidx.activity.ComponentActivity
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

/** 授权和回调由本机 DSH 持有。Flutter 只收到状态，授权地址只交给应用内系统授权页。 */
internal class DshAccount(private val transport: DshTransport, private val runtime: RuntimeManager, activity: ComponentActivity) {
    private fun current(): Pair<String, Long>? {
        val generation = runtime.startRequestGeneration()
        val origin = runtime.origin
        val state = runtime.state.value
        return if (!state.remote.usingPhone || state.service != ServiceState.RUNNING || state.recovery.mode != RecoveryMode.NORMAL ||
            !runtime.cookieReady() || origin == null || generation != runtime.startRequestGeneration()) null
        else origin to generation
    }

    private val login = LocalDshSignIn(transport::call, ::current) { url ->
        val target = checkNotNull(current())
        AccountBrowser.open(activity, url) { current() == target }
    }

    suspend fun state(): Frame = login.state()
    suspend fun start(): Frame = login.start()
    suspend fun cancel(): Frame = login.cancel()
}

internal class LocalDshSignIn(
    private val call: suspend (String, JSONObject) -> Any?,
    private val local: () -> Pair<String, Long>?,
    private val openBrowser: suspend (String) -> Unit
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
    private var initialized: Pair<String, Long>? = null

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
                mine = null
                return mapOf("status" to name)
            }
            suspend fun signedIn(): Frame {
                val loggedIn=status("signedIn")
                if (initialized==target) return loggedIn
                try {
                    check(local()==target)
                    // 仅让官方接口判断能否初始化，已有供应商 Key 或有效默认值由 DSH 自行保留。
                    call("models/initializeDefaultModel", JSONObject())
                    check(local()==target)
                    initialized=target
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) {
                    check(local()==target)
                    return loggedIn + ("modelIssue" to "已登录，模型尚未就绪，请刷新模型")
                }
                return loggedIn
            }
            var view = request("getState")
            if (view.getString("status") == "credential-stored") return@withLock signedIn()
            initialized=null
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
            } else if (action == Action.CANCEL && phase in active && phase != "committing" && mine != null) {
                view = request("cancelSignIn", JSONObject().put("attemptId", mine!!.id))
            }
            if (view.getString("status") == "credential-stored") return@withLock signedIn()
            val attempt = view.optJSONObject("attempt") ?: return@withLock status("ready")
            // 只允许当前窗口取消自己创建、仍在相同本机进程中且尚未提交的尝试。
            if (attempt.optString("id") != mine?.id) mine = null
            val current = attempt.getString("phase")
            fun pending(): Frame = mapOf("status" to "pending", "canCancel" to (mine != null && current != "committing"))
            when (current) {
                "cancelled" -> status("ready")
                "initializing", "exchanging", "committing" -> pending()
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
                    pending()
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
