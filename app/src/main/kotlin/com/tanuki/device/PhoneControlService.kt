package com.tanuki.device

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.tanuki.TanukiApp
import com.tanuki.runtime.RecoveryMode
import com.tanuki.runtime.usingPhone
import com.tanuki.runtime.operationActive
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import org.json.JSONArray
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.util.UUID

/** 默认不检查窗口内容。仅显式授权期间展示停止条，节点操作必须由用户逐次确认。 */
class PhoneControlService : AccessibilityService() {
    companion object {
        @Volatile private var service = WeakReference<PhoneControlService>(null)
        internal val connected: PhoneControlService? get() = service.get()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val runtime get() = (application as TanukiApp).runtime
    private val wm get() = getSystemService(WindowManager::class.java)
    private var monitor: Job? = null
    private var bar: LinearLayout? = null
    private var approval: CompletableDeferred<Boolean>? = null
    @Volatile private var grant: Grant? = null

    private class Grant(val pkg: String, val label: String, val run: Long?, val shell: Boolean) {
        val start = SystemClock.elapsedRealtime()
        lateinit var socket: PhoneControlSocket
        @Volatile var entered = false
        val requests = Mutex()
        @Volatile var last: Screen? = null
        @Volatile var reader: String? = null
    }
    private data class Item(val path: String, val label: String, val type: String, val bounds: Rect,
                            val viewId: String?, val enabled: Boolean, val clickable: Boolean)
    private data class Screen(val timestamp: Long, val window: Int, val items: List<Item>, val refs: Map<String, Int>) {
        fun matches(other: Screen) = window == other.window && items == other.items
    }
    private class Capture(val screen: Screen, val nodes: List<AccessibilityNodeInfo>)

    override fun onServiceConnected() { service = WeakReference(this) }
    override fun onInterrupt() { stopControl() }
    override fun onUnbind(intent: Intent?): Boolean {
        stopControl()
        if (connected === this) service.clear()
        return super.onUnbind(intent)
    }
    override fun onDestroy() {
        stopControl()
        if (connected === this) service.clear()
        scope.cancel()
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val g = grant ?: return
        val pkg = event?.packageName?.toString() ?: return
        if (pkg == g.pkg) g.entered = true
        else if (g.entered && pkg != packageName) stopControl()
    }

    private fun unlocked() = !getSystemService(KeyguardManager::class.java).isKeyguardLocked &&
        getSystemService(PowerManager::class.java).isInteractive

    private fun valid(g: Grant): Boolean {
        if (grant !== g || !unlocked() || SystemClock.elapsedRealtime() - g.start !in 0 until PhoneControlPolicy.GRANT_MS) return false
        if (g.shell) return true
        val state = runtime.state.value
        return state.remote.usingPhone && state.recovery.mode == RecoveryMode.NORMAL && !state.operationActive
    }

    internal fun isActive() = grant != null

    /** 启动后还必须由用户明确打开指定应用。期间不接受其他前台窗口的读屏请求。 */
    internal suspend fun begin(pkg: String, label: String, shell: Boolean): String {
        require(PhoneControlPolicy.targetAllowed(pkg, label, packageName))
        stopControl()
        val g = Grant(pkg, label, runtime.phoneFiles.currentRunId(), shell)
        g.socket = PhoneControlSocket(shell) { ref ->
            handle(g, ref, if (shell) "设备 shell" else "本机命令行") {
                shell || (g.run != null && runtime.phoneFiles.currentRunId() == g.run)
            }
        }
        grant = g
        try {
            check(valid(g))
            showBar(g, null)
            withContext(Dispatchers.IO) {
                // 手机协助本身不启动任何 Agent。旧命令行入口仅附加到已经存在的本机运行实例。
                val legacy = !shell && g.run != null && runCatching {
                    PhoneControlAssets.publish(this@PhoneControlService, runtime.paths, g.socket.address)
                }.isSuccess
                check(valid(g))
                if (shell || legacy) g.socket.start()
            }
            check(valid(g))
            monitor = scope.launch {
                while (valid(g)) {
                    delay(700)
                    if (bar?.isShown != true) break
                    if (g.entered && withContext(Dispatchers.IO) { rootInActiveWindow?.packageName?.toString() } != g.pkg) break
                }
                if (grant === g) stopControl()
            }
            return g.socket.address
        } catch (e: Throwable) {
            if (grant === g) stopControl() else g.socket.close()
            throw e
        }
    }

    internal fun stopControl() {
        val previous = grant
        grant = null
        monitor?.cancel()
        monitor = null
        approval?.complete(false)
        approval = null
        previous?.socket?.close()
        if (previous != null && !previous.shell) {
            runtime.scope.launch { PhoneControlAssets.clear(runtime.paths, previous.socket.address) }
        }
        bar?.let { runCatching { wm.removeViewImmediate(it) } }
        bar = null
    }

    private fun showBar(g: Grant, question: String?) {
        val view = bar ?: LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xff20233b.toInt())
            setPadding(22, 10, 22, 10)
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_SECURE, PixelFormat.TRANSLUCENT
            ).apply { gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL }
            wm.addView(this, params)
            bar = this
        }
        view.removeAllViews()
        view.addView(TextView(this).apply {
            setTextColor(0xffffffff.toInt())
            text = "豆芽 · " + (if (g.shell) "ADB / Shizuku" else "本机助手") + " · " + g.label.take(20) +
                if (question != null) "\n" + question else ""
        })
        val controls = LinearLayout(this)
        fun button(title: String, action: () -> Unit) {
            controls.addView(Button(this).apply {
                text = title
                filterTouchesWhenObscured = true
                setOnClickListener { if (grant === g) action() }
            })
        }
        button("停止协助") { stopControl() }
        if (question != null) {
            val pending = approval
            button("拒绝") { pending?.complete(false) }
            button("允许一次") { pending?.complete(true) }
        }
        view.addView(controls)
    }

    private suspend fun confirm(g: Grant, question: String): Boolean = withContext(Dispatchers.Main.immediate) {
        check(valid(g) && approval == null && bar?.isAttachedToWindow == true)
        val answer = CompletableDeferred<Boolean>()
        approval = answer
        try {
            showBar(g, question)
            withTimeoutOrNull(15000) { answer.await() } == true
        } finally {
            if (approval === answer) {
                approval = null
                if (grant === g) showBar(g, null)
            }
        }
    }

    /** 原生工具不能复用 shell 授权。确认框显示请求方，点击引用只能由同一请求方消费。 */
    internal suspend fun requestFromAgent(
        agent: com.tanuki.runtime.AgentProgram, reference: String?, active: () -> Boolean
    ): JSONObject {
        val current = checkNotNull(grant)
        check(!current.shell && (reference == null || reference.matches(Regex("[a-f0-9]{16}"))))
        return handle(current, reference, agent.title, active)
    }

    private suspend fun handle(g: Grant, ref: String?, source: String, active: () -> Boolean): JSONObject {
        check(g.requests.tryLock())
        try {
            check(valid(g) && active() && (ref == null || source == g.reader))
            return perform(g, ref, source, active)
        } finally {
            g.requests.unlock()
        }
    }

    private suspend fun perform(g: Grant, ref: String?, source: String, active: () -> Boolean): JSONObject {
        check(valid(g) && active())
        val last = g.last
        g.last = null
        val index = if (ref != null) requireNotNull(last?.refs?.get(ref)) else null
        val before = capture(g).screen
        if (index != null) {
            check(last != null && last.matches(before) && before.timestamp - last.timestamp in 0..PhoneControlPolicy.SCREEN_MS)
        }
        val question = if (index == null) "允许读取当前可见文字？" else "允许点击「${before.items[index].label}」？"
        check(active() && confirm(g, "$source · $question") && active())
        val now = capture(g)
        check(valid(g) && active() && before.matches(now.screen))
        if (index == null) {
            val array = JSONArray()
            val refs = mutableMapOf<String, Int>()
            now.screen.items.forEachIndexed { i, item ->
                if (item.label.isNotBlank()) {
                    val row = JSONObject().put("text", item.label.take(256))
                    if (item.clickable) {
                        val key = UUID.randomUUID().toString().replace("-", "").take(16)
                        refs[key] = i
                        row.put("id", key)
                    }
                    array.put(row)
                }
            }
            g.reader = source
            g.last = now.screen.copy(refs = refs)
            withContext(Dispatchers.Main.immediate) { check(valid(g) && active() && bar?.isShown == true) }
            return JSONObject().put("nodes", array)
        }
        val target = now.nodes[index]
        check(before.items[index].clickable)
        return withContext(Dispatchers.Main.immediate) {
            check(valid(g) && active() && bar?.isShown == true && target.refresh())
            check(rootInActiveWindow?.windowId == before.window && target.packageName == g.pkg &&
                target.isVisibleToUser && target.isEnabled && target.isClickable && !target.isPassword && !target.isEditable)
            val item = before.items[index]
            check(label(target) == item.label && target.viewIdResourceName == item.viewId &&
                Rect().apply { target.getBoundsInScreen(this) } == item.bounds)
            check(active() && valid(g))
            JSONObject().put("accepted", target.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        }
    }

    private fun label(node: AccessibilityNodeInfo): String =
        (node.text?.toString()?.takeIf { it.isNotBlank() } ?: node.contentDescription?.toString()).orEmpty().trim()

    private suspend fun capture(g: Grant): Capture = withContext(Dispatchers.IO) {
        check(valid(g))
        val root = checkNotNull(rootInActiveWindow)
        check(PhoneControlPolicy.active(g.start, SystemClock.elapsedRealtime(), unlocked(), root.packageName?.toString(), g.pkg))
        g.entered = true
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        val items = mutableListOf<Item>()
        var count = 0
        fun visit(node: AccessibilityNodeInfo, path: String, depth: Int) {
            check(++count <= PhoneControlPolicy.MAX_NODES && depth <= 24 && valid(g))
            if (!node.isVisibleToUser) return
            check(node.packageName?.toString() == g.pkg && node.windowId == root.windowId)
            // 不接触密码、输入框和被系统标记为敏感的节点内容，拒绝不透明的网页容器。
            check(!node.isPassword && !node.isEditable && node.inputType == 0)
            if (Build.VERSION.SDK_INT >= 34) check(!node.isAccessibilityDataSensitive)
            val type = node.className?.toString().orEmpty()
            check(!type.contains("WebView", ignoreCase = true))
            val text = label(node)
            val fields = listOf(node.text, node.contentDescription, node.hintText, node.viewIdResourceName, type)
            check(fields.all { it == null || it.length <= 1024 && PhoneControlPolicy.allowedPage(it.toString()) })
            val bounds = Rect().apply { node.getBoundsInScreen(this) }
            val clickable = node.isClickable && node.isEnabled && !bounds.isEmpty && PhoneControlPolicy.clickable(text) &&
                listOfNotNull(node.contentDescription, node.hintText)
                    .all { it.isBlank() || PhoneControlPolicy.clickable(it.toString()) }
            nodes.add(node)
            items.add(Item(path, text, type, bounds, node.viewIdResourceName, node.isEnabled, clickable))
            for (i in 0 until node.childCount) visit(checkNotNull(node.getChild(i)), "$path.$i", depth + 1)
        }
        try {
            visit(root, "0", 0)
            check(items.isNotEmpty() && valid(g))
            Capture(Screen(SystemClock.elapsedRealtime(), root.windowId, items, emptyMap()), nodes)
        } catch (e: Exception) {
            withContext(NonCancellable + Dispatchers.Main.immediate) { if (grant === g) stopControl() }
            throw e
        }
    }
}
