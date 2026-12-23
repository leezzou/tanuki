package com.tanuki.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.tanuki.runtime.DshRemoteServer
import com.tanuki.ui.design.TanukiButton
import java.net.URI
import kotlinx.coroutines.CancellationException

/** 仅点开后才访问用户选定的服务。账号登录、主机信任和隧道都由 Remote 的网页客户端完成。 */
@Composable
internal fun DshRemoteCard(enabled: Boolean) {
    var open by remember { mutableStateOf(false) }
    var server by remember { mutableStateOf(DshRemoteServer.CHINA) }
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = MaterialTheme.shapes.extraLarge,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(horizontal = 20.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("DSH Remote", style = MaterialTheme.typography.titleMedium)
            Text(
                "电脑无需公网 IP。先在电脑的 DSH 插件管理中安装 ds-harness-remote，重启并登录。这里用同一账号打开远程工作区。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DshRemoteServer.entries.forEach { option ->
                    FilterChip(
                        selected = option == server,
                        onClick = { server = option },
                        label = { Text(option.label + "服务") }
                    )
                }
            }
            Text(server.host, style = MaterialTheme.typography.labelMedium)
            TanukiButton(onClick = { open = true }, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
                Text("打开远程工作区")
            }
            Text(
                "使用独立网页，不会切换当前聊天主机。登录状态保留在此设备，退出账号请在 Remote 中操作。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
    if (open) RemoteWindow(server, onClose = { open = false })
}

@Composable
private fun RemoteWindow(server: DshRemoteServer, onClose: () -> Unit) {
    val context = LocalContext.current
    val canEmbed = remember { WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) }
    var site by remember { mutableStateOf(server.host) }
    var message by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(canEmbed) }
    var loginOptions by remember { mutableStateOf(false) }
    var webView by remember { mutableStateOf<WebView?>(null) }

    fun openExternal() {
        // 只传公开首页，绝不把当前网页地址、换票参数、Cookie 或 SSH 信息交给外部程序。
        runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(server.web)).addCategory(Intent.CATEGORY_BROWSABLE))
        }.onFailure { message = "没有可处理此地址的浏览器。" }
    }

    Dialog(
        onDismissRequest = { if (loginOptions) loginOptions = false else onClose() },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnClickOutside = false,
            decorFitsSystemWindows = false,
            securePolicy = SecureFlagPolicy.SecureOn
        )
    ) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = onClose) { Text("关闭") }
                    Text(site, modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
                    if (canEmbed) {
                        TextButton(onClick = { loginOptions = !loginOptions }) { Text("登录") }
                    }
                    TextButton(onClick = ::openExternal) { Text("浏览器") }
                }
                if (!canEmbed) {
                    Text("当前 WebView 无法隔离远程账号，请使用浏览器打开。", Modifier.padding(16.dp))
                } else {
                    if (loginOptions) {
                        LoginOptions(server) { url ->
                            loginOptions = false
                            webView?.loadUrl(url)
                        }
                    }
                    if (message.isNotBlank()) {
                        Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(message, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = { message = ""; webView?.loadUrl(server.web) }) { Text("返回首页") }
                        }
                    }
                    if (loading) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    AndroidView(
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        factory = { owner ->
                            isolatedRemoteView(
                                owner, server,
                                onReady = { webView = it; it.loadUrl(server.web) },
                                onVisit = { host -> site = host; loading = true; message = "" },
                                onFinished = { loading = false },
                                onError = { loading = false; message = it }
                            )
                        },
                        onReset = null,
                        onRelease = { view ->
                            webView = null
                            view.stopLoading()
                            view.webViewClient = WebViewClient()
                            view.destroy()
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun LoginOptions(server: DshRemoteServer, onChoose: (String) -> Unit) {
    var choices by remember(server) { mutableStateOf<List<DshRemoteServer.Provider>?>(null) }
    LaunchedEffect(server) {
        choices = try {
            server.providers()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptyList()
        }
    }
    Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
        Text("如果登录提供方限制内嵌网页，请改用浏览器。", style = MaterialTheme.typography.bodySmall)
        val options = choices
        when {
            options == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            options.isEmpty() -> Text("未获取到快捷登录方式，请在网页中登录。", style = MaterialTheme.typography.bodySmall)
            else -> Row(Modifier.horizontalScroll(rememberScrollState())) {
                options.forEach { choice -> TextButton(onClick = { onChoose(choice.url) }) { Text(choice.name) } }
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
private fun isolatedRemoteView(
    context: Context,
    server: DshRemoteServer,
    onReady: (WebView) -> Unit,
    onVisit: (String) -> Unit,
    onFinished: () -> Unit,
    onError: (String) -> Unit
): WebView {
    val view = WebView(context)
    // 独立账号资料，不注册 JS 桥、文件选择器或 AI 浏览器连接。
    val isolated = runCatching {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            WebViewCompat.setProfile(view, "tanuki-remote-web-${server.name.lowercase()}-v1")
            WebViewCompat.getProfile(view).cookieManager.setAcceptThirdPartyCookies(view, false)
            true
        } else false
    }.getOrDefault(false)
    if (!isolated) {
        // 系统组件在选择入口后可能发生变化，不在共享资料中加载登录页。
        onError("当前系统不支持独立登录资料，请改用浏览器。")
        return view
    }
    view.settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = true
        allowFileAccess = false
        allowContentAccess = false
        @Suppress("DEPRECATION") allowFileAccessFromFileURLs = false
        @Suppress("DEPRECATION") allowUniversalAccessFromFileURLs = false
        mediaPlaybackRequiresUserGesture = true
        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        setGeolocationEnabled(false)
        javaScriptCanOpenWindowsAutomatically = false
    }
    view.webViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            if (!request.isForMainFrame) return request.url.scheme != "https"
            if (server.allowMainFrame(request.url.toString())) return false
            onError("已阻止离开 Remote。若无法登录，可使用浏览器。")
            return true
        }

        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
            if (!server.allowMainFrame(url)) {
                view.stopLoading()
                onError("无法确认页面来源，已停止加载。")
            } else {
                onVisit(URI(url).host)
            }
        }

        override fun onPageFinished(view: WebView, url: String) = onFinished()

        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: android.net.http.SslError) {
            handler.cancel()
            onError("无法验证网站证书，已停止加载。")
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame) onError("远程工作区加载失败，请检查网络或改用浏览器。")
        }
    }
    onReady(view)
    return view
}
