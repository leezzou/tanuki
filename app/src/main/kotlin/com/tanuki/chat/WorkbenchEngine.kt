package com.tanuki.chat

import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel

/** Compose 可先释放外层持有者。等画面和平台通道都解绑后再销毁 FlutterJNI。仅主线程使用。 */
internal class WorkbenchLifetime(private val destroy: () -> Unit) : AutoCloseable {
    private var closing = false
    private var bindings = 0

    fun acquire(): AutoCloseable {
        check(!closing)
        bindings++
        var released = false
        return AutoCloseable {
            if (!released) {
                released = true
                bindings--
                if (closing && bindings == 0) destroy()
            }
        }
    }

    override fun close() {
        if (closing) return
        closing = true
        if (bindings == 0) destroy()
    }
}

/**
 * 仅保留同一主机的 Flutter 导航栈。离开聊天页时视图、权限、工具通道和返回处理器仍由页面释放。
 * 不在 Application 缓存引擎，SSH 连接变化、切换主机、关闭窗口时都销毁旧实例。
 */
internal class WorkbenchEngine(activity: ComponentActivity) {
    private val instance = lazy(LazyThreadSafetyMode.NONE) { FlutterEngine(activity, null, false) }
    val engine by instance
    var ready by mutableStateOf(false)
    val channel by lazy(LazyThreadSafetyMode.NONE) {
        MethodChannel(engine.dartExecutor.binaryMessenger, "tanuki/chat")
    }

    private val lifetime = WorkbenchLifetime {
        if (instance.isInitialized()) {
            engine.lifecycleChannel.appIsDetached()
            engine.destroy()
        }
    }
    fun acquire() = lifetime.acquire()
    fun close() = lifetime.close()
}

@Composable
internal fun rememberWorkbenchEngine(activity: ComponentActivity, agents: AgentPool, endpoint: Any?): WorkbenchEngine {
    // 手机本地服务重启时保留设置位置。电脑连接重新认证后禁止复用原页面。
    val holder = remember(activity, agents, if (agents.remote) endpoint else null) { WorkbenchEngine(activity) }
    DisposableEffect(holder) { onDispose { holder.close() } }
    return holder
}
