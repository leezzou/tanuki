package com.tanuki.chat

import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import com.tanuki.web.DshOAuth
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/** 登录由系统浏览器在当前任务内显示，页面不进入普通 WebView、豆芽浏览历史、AI 标签列表或调试接口。 */
internal object AccountBrowser {
    const val SESSION = "android.support.customtabs.extra.SESSION"
    private const val SERVICE = "android.support.customtabs.action.CustomTabsService"

    /** 只接收已由本机账号流程校验过的官方入口，不允许聊天链接复用。 */
    internal fun intent(url: String, provider: String?, plan:PlanAuthorization?=null): Intent {
        require(url == CODEX_DEVICE_URL || DshOAuth.isAuthorization(url) || url == PLAN_USAGE || url==plan?.url)
        return Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
            if (provider != null) {
                require(provider.isNotBlank())
                setPackage(provider)
                // Custom Tabs 公共协议要求无预热会话时仍显式提供空 Binder。
                putExtras(Bundle().apply { putBinder(SESSION, null) })
                putExtra("android.support.customtabs.extra.TITLE_VISIBILITY", 1)
                putExtra("android.support.customtabs.extra.SHARE_MENU_ITEM", false)
            } else {
                // 只在用户明确选择外部浏览器后进入；防止其他应用的深链接接管。
                selector = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_BROWSER)
            }
        }
    }

    /** 只探测通用网页的默认浏览器，不把带参数的授权地址发给候选应用。 */
    @Suppress("DEPRECATION")
    private fun provider(pm: PackageManager): String? {
        val generic = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.invalid/"))
            .addCategory(Intent.CATEGORY_BROWSABLE)
        val preferred = pm.resolveActivity(generic, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
        val browsers = pm.queryIntentActivities(generic, PackageManager.MATCH_DEFAULT_ONLY)
            .map { it.activityInfo.packageName }.distinct()
        val selected = preferred?.takeIf { it in browsers } ?: browsers.singleOrNull() ?: return null
        return selected.takeIf { pm.resolveService(Intent(SERVICE).setPackage(it), 0) != null }
    }

    suspend fun open(
        activity: ComponentActivity,
        url: String,
        external: Boolean = false,
        plan: PlanAuthorization? = null,
        current: () -> Boolean
    ) = withContext(Dispatchers.Main.immediate) {
        fun available() = !activity.isFinishing && !activity.isDestroyed &&
            activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && current()
        check(available())
        if (!external) {
            val selected = provider(activity.packageManager)
            if (selected != null && runCatching { activity.startActivity(intent(url, selected,plan)) }.isSuccess) {
                return@withContext
            }
            check(confirmExternal(activity))
        }
        check(available())
        activity.startActivity(intent(url, null,plan))
    }

    private suspend fun confirmExternal(activity: ComponentActivity): Boolean =
        suspendCancellableCoroutine { result ->
            val dialog = AlertDialog.Builder(activity)
                .setTitle("无法在应用内打开授权页")
                .setMessage("当前默认浏览器不支持应用内标签页。要改用外部浏览器登录吗？")
                .setPositiveButton("打开浏览器") { _, _ -> if (result.isActive) result.resume(true) }
                .setNegativeButton("取消", null)
                .setOnDismissListener { if (result.isActive) result.resume(false) }
                .show()
            result.invokeOnCancellation { activity.runOnUiThread { dialog.dismiss() } }
        }
}
