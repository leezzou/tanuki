package com.tanuki.relay

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.InputMethodManager
import androidx.test.platform.app.InstrumentationRegistry
import com.tanuki.runtime.AndroidKeystoreVault
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.KeyStore
import java.util.ArrayDeque
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test

/** 独立运行 scripts/test-desktop-device.py --ui 或 --resume-ui。仅面向无用户数据、已解锁的 Android 10+ 调试模拟器。 */
class DesktopScreenDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext.applicationContext as Application
    private val automation by lazy { instrumentation.uiAutomation }
    private fun stage(value: String) {
        instrumentation.sendStatus(2,Bundle().apply { putString("desktopStage",value) })
    }

    /** 仅允许本轮夹具的单一内网地址。转发端必须先接受 32 字节临时能力，不能控制网关。 */
    private class Fixture(val port: Int, val gatewayPort: Int, val capability: ByteArray) {
        init {
            require(port in 49152..65535 && gatewayPort in 1..65535 && capability.size == 32)
        }
        val address = "192.168.20.17:$gatewayPort"
        fun socket(): Socket = object : Socket(Proxy.NO_PROXY) {
            override fun connect(endpoint: SocketAddress, timeout: Int) {
                require(endpoint == desktopAddress(this@Fixture.address))
                super.connect(InetSocketAddress("127.0.0.1",this@Fixture.port),timeout)
                soTimeout = 12000
                getOutputStream().apply { write(capability); write(1); flush() }
                check(getInputStream().read() == 1)
            }
        }
    }

    /** 先绑定临时库，再让页面执行正常的 onCreate。Intent 没有密钥、网络地址或测试开关。 */
    private class Screen(val id: String, val hosts: DesktopHosts) : Application.ActivityLifecycleCallbacks {
        @Volatile var target: RelayActivity? = null
        @Volatile var resumed = false
        @Volatile var destroyed = false

        override fun onActivityPreCreated(activity: Activity, state: Bundle?) {
            if (activity !is RelayActivity || activity.intent.getStringExtra("pairedComputer") != id) return
            check(target == null && state == null)
            activity.desktopHostsForTest = hosts
            target = activity
        }
        override fun onActivityResumed(activity: Activity) { if (activity === target) resumed = true }
        override fun onActivityPaused(activity: Activity) { if (activity === target) resumed = false }
        override fun onActivityDestroyed(activity: Activity) { if (activity === target) destroyed = true }
        override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
    }

    /** 不截图、不导出无障碍树、不操作剪贴板。只查询当前测试页内可见的普通控件。 */
    private fun nodes(screen: Screen): List<AccessibilityNodeInfo> {
        if (!screen.resumed || screen.destroyed) return emptyList()
        var ownsWindow = false
        instrumentation.runOnMainSync { ownsWindow = screen.target?.hasWindowFocus() == true }
        if (!ownsWindow) return emptyList()
        val root = automation.rootInActiveWindow ?: return emptyList()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        val visible = mutableListOf<AccessibilityNodeInfo>()
        queue.add(root)
        var count = 0
        while (queue.isNotEmpty()) {
            check(++count <= 384)
            val node = queue.removeFirst()
            if (node.packageName?.toString() != app.packageName || node.isPassword || node.windowId != root.windowId) continue
            if (node.isVisibleToUser) visible.add(node)
            for (index in 0 until node.childCount) node.getChild(index)?.let(queue::add)
        }
        return if (screen.resumed) visible else emptyList()
    }

    // Flutter 在 Android 9 及以上把 IconButton 的说明放在独立的 tooltipText 中。
    private fun AccessibilityNodeInfo.labels() = sequenceOf(
        text,contentDescription,hintText,if (Build.VERSION.SDK_INT >= 28) tooltipText else null
    )
        .filterNotNull().flatMap { it.toString().splitToSequence('\n',',','，') }.map(String::trim)
    private fun List<AccessibilityNodeInfo>.has(label: String) = any { label in it.labels() }
    private fun List<AccessibilityNodeInfo>.field() = singleOrNull { it.isEditable && it.isEnabled }
    private fun AccessibilityNodeInfo.canType() =
        actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }
    private fun List<AccessibilityNodeInfo>.button(label: String): AccessibilityNodeInfo? {
        for (node in asReversed()) {
            if (label !in node.labels()) continue
            var parent: AccessibilityNodeInfo? = node
            while (parent != null && parent in this) {
                if (parent.isEnabled && parent.isClickable) return parent
                parent = parent.parent
            }
        }
        return null
    }

    private fun waitUntil(timeout: Long = 15000, condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + timeout
        while (SystemClock.elapsedRealtime() < end) {
            if (condition()) return
            SystemClock.sleep(90)
        }
        error("电脑对话未在限定时间内进入预期状态")
    }

    private inner class Page(private val screen: Screen, private val agent: String) {
        fun await(timeout: Long = 15000, ready: List<AccessibilityNodeInfo>.() -> Boolean) {
            waitUntil(timeout) {
                check(!screen.destroyed)
                val view = nodes(screen)
                view.isNotEmpty() && view.ready()
            }
        }

        private fun picker(ready: List<AccessibilityNodeInfo>.() -> Boolean) {
            // 小屏或大字号下目录与启动按钮可能位于列表末尾。仅滚动选择页，不重发点击。
            var next = SystemClock.elapsedRealtime() + 500
            await {
                val found = ready()
                if (!found && SystemClock.elapsedRealtime() >= next) {
                    firstOrNull { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                    next = SystemClock.elapsedRealtime() + 500
                }
                found
            }
        }

        fun tap(label: String, timeout: Long = 15000, confirm: Boolean = false) {
            var control: AccessibilityNodeInfo? = null
            val find: List<AccessibilityNodeInfo>.() -> Boolean = {
                control = if (!confirm || has("取消")) button(label) else null
                control != null
            }
            if (label == "开始对话") picker(find) else await(timeout,find)
            // 操作异步回执迟到时也不重按，防止重复发送或重复授权。
            check(screen.resumed && control!!.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        }

        private fun type(label: String, text: String) {
            var control: AccessibilityNodeInfo? = null
            await {
                control = field()
                control != null && has(label)
            }
            // 当前 Flutter 仅为已聚焦的可写输入框注册 onSetText，聚焦后重新取得节点。
            if (!control!!.canType()) {
                check(screen.resumed && control!!.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                await {
                    control = field()
                    control?.canType() == true
                }
            }
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,text)
            }
            check(screen.resumed && control!!.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,args))
            await { field()?.labels()?.contains(text) == true }
            // 只向当前测试窗口请求收起键盘。不要用全局返回键，避免误断开会话。
            instrumentation.runOnMainSync {
                val activity = screen.target ?: return@runOnMainSync
                if (screen.resumed && activity.hasWindowFocus()) {
                    activity.getSystemService(InputMethodManager::class.java)
                        ?.hideSoftInputFromWindow(activity.window.decorView.windowToken,0)
                }
            }
        }

        fun start() {
            val name = if (agent == "Codex") "codex" else "claude"
            tap("选择 $agent",45000)
            picker { has("项目目录") && has("~") && field() != null }
            type("项目目录","/tmp/workspace")
            stage(name + "selected")
            tap("开始对话")
            await(90000) { field() != null && has("给 $agent 发消息") }
            stage(name + "opened")
            send("hello")
            stage(name + "sent")
            await { idle() && any { node -> node.labels().any { "Hello agent." in it } } }
        }

        fun resumePrevious() {
            await(45000) {
                has("上次的 $agent 会话") && has("/tmp/workspace") && button("继续上次会话") != null &&
                    !has("选择 $agent") && field() == null
            }
            stage("offered")
            tap("继续上次会话")
            // 只查询当前会话中可见的合成数据。小屏先检查末轮，再向上寻找第一轮。
            val missing = mutableSetOf("hello", "Hello agent.", "ask", "hold")
            var scrollAt = SystemClock.elapsedRealtime() + 600
            await(45000) {
                if (!has("给 $agent 发消息") || !has("/tmp/workspace") || !idle()) return@await false
                check(!has("Resumed agent.") && !has("继续上次会话"))
                for (node in this) for (label in node.labels()) missing.remove(label)
                if (missing.isNotEmpty() && SystemClock.elapsedRealtime() >= scrollAt) {
                    firstOrNull { node -> node.isScrollable && node.actionList.any {
                        it.id == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                    }}?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
                    scrollAt = SystemClock.elapsedRealtime() + 500
                }
                missing.isEmpty()
            }
            stage("history")
            send("resume")
            await(45000) {
                idle() && has("/tmp/workspace") && has("resume") &&
                    any { node -> node.labels().any { "Resumed agent." in it } }
            }
            stage("continued")
        }

        fun send(text: String) {
            type("给 $agent 发消息",text)
            tap("发送")
        }

        fun List<AccessibilityNodeInfo>.idle() =
            field() != null && !has("停止生成") && !has("允许一次") && !has("拒绝")
    }

    private fun open(hosts: DesktopHosts, id: String, agent: String, block: Page.() -> Unit) {
        val screen = Screen(id,hosts)
        app.registerActivityLifecycleCallbacks(screen)
        try {
            val intent = Intent(app,RelayActivity::class.java).putExtra("pairedComputer",id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            val activity = instrumentation.startActivitySync(intent)
            check(activity === screen.target && screen.target?.desktopHostsForTest === hosts)
            Page(screen,agent).block()
            waitUntil { screen.destroyed }
        } finally {
            app.unregisterActivityLifecycleCallbacks(screen)
            if (!screen.destroyed) instrumentation.runOnMainSync { screen.target?.finish() }
        }
    }

    @Test fun pairedComputerNativeScreens(): Unit = runBlocking(Dispatchers.IO) {
        val args = InstrumentationRegistry.getArguments()
        val run = args.getString("desktopRun").orEmpty()
        val program = args.getString("desktopProgram")
        val resume = program == "resume-ui"
        assumeTrue(args.getString("douyaFixture") == "isolated" && (program == "ui" || resume))
        check(Build.VERSION.SDK_INT >= 29 && run.matches(Regex("[0-9a-f]{32}")))
        check(app.packageName == "com.tanuki.modern.rewrite.workspacecheck" &&
            app.javaClass.name == "com.tanuki.TanukiApp" && (app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0)
        val path = File(app.cacheDir,"douya-desktop-$run.json")
        check(Files.isRegularFile(path.toPath(),NOFOLLOW_LINKS) && path.length() in 1..8192)
        val input = PairJson.parse(path.readText(),8192)
        check(input.text("run") == run && input.number("v") == 1L)
        check(path.delete())
        val fixture = Fixture(input.getInt("port"),input.getInt("gatewayPort"),decodeBytes(input.text("cap")))
        val alias = "douya.test.desktop.ui.$run"
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        check(!keys.containsAlias(alias))
        val directory = Files.createTempDirectory(app.cacheDir.toPath(),"desktop-ui-").toFile()
        fun disk() = DesktopDisk({ directory }) { AndroidKeystoreVault(it,alias) }
        fun hosts() = DesktopHosts(disk(),fixture::socket)
        try {
            val original = input.text("link")
            val local = "&a=127.0.0.1:${fixture.gatewayPort}"
            check(original.endsWith(local))
            val code = original.removeSuffix(local) + "&a=" + fixture.address
            val entry = checkNotNull(DesktopLink.parse(code)).use { link ->
                check(link.name == "DouyaFixture" && link.addresses == listOf(fixture.address) && !link.hasRelay)
                check(hosts().list().isEmpty())
                hosts().pair(link).also { check(it.id == "desktop:${link.fingerprint}") }
            }
            check(keys.containsAlias(alias) && hosts().list().single().id == entry.id)
            // 只读本次生成的临时密文。移除配对前核实主动结束已清掉会话归属，避免清空配对导致假通过。
            fun bookmark(): DesktopAgentBookmark? {
                val row = PairJson.parse(checkNotNull(disk().read()),300000).objectAt(entry.id)
                if (!row.has("resume")) return null
                return DesktopAgentBookmark.fromJson(row.objectAt("resume").objectAt("value")).also {
                    it.requirePair(entry.id,row.text("revision"))
                }
            }
            stage("paired")
            // 在 Flutter 创建前启用界面语义。配对后全部操作都经过真实页面按钮。
            checkNotNull(automation.serviceInfo)
            open(hosts(),entry.id,"Codex") {
                start()
                stage("codex")
                tap("结束会话")
                tap("结束会话",confirm = true)
            }
            stage("ended")
            check(hosts().list().single().id == entry.id)
            if (resume) check(bookmark() == null)
            open(hosts(),entry.id,"Claude Code") {
                await(45000) { has("选择 Claude Code") }
                stage("reconnected")
                start()
                stage("claude")
                send("ask")
                await {
                    button("拒绝") != null && button("允许一次") != null &&
                        any { node -> node.labels().any { "/tmp/workspace/demo.kt" in it } }
                }
                stage("approval")
                tap("允许一次")
                await { idle() }
                stage("allowed")
                send("hold")
                await { button("停止生成") != null }
                stage("stopping")
                tap("停止生成")
                await { idle() }
                stage("cancelled")
                tap("断开连接")
                tap("断开",confirm = true)
            }
            stage("disconnected")
            if (resume) {
                val first = checkNotNull(bookmark())
                check(first.agent == DesktopAgent.CLAUDE && first.cwd == "/tmp/workspace" && first.submissions.size == 3)
                stage("saved")
                // 必须销毁旧页面，再用同一配对身份和重新读取的临时库创建页面。不会将历史或实例传给界面。
                open(hosts(),entry.id,"Claude Code") {
                    resumePrevious()
                    val next = checkNotNull(bookmark())
                    check(next.instance == first.instance && next.key == first.key && next.cwd == first.cwd &&
                        next.agent == first.agent && next.pairingRevision == first.pairingRevision &&
                        next.submissions.size == 4 && next.submissions.take(3) == first.submissions)
                    tap("结束会话")
                    tap("结束会话",confirm = true)
                }
                check(bookmark() == null)
                stage("finished")
            }
            val service = hosts()
            check(service.list().single().id == entry.id)
            service.forget(entry.id)
            check(hosts().list().isEmpty())
            stage("forgotten")
        } finally {
            fixture.capability.fill(0)
            // 只清理由本次运行创建且名称匹配的临时密文和测试密钥。
            if (keys.containsAlias(alias)) keys.deleteEntry(alias)
            check(!keys.containsAlias(alias))
            for (item in directory.listFiles().orEmpty()) {
                check(item.name == "desktop-pairs.v1" ||
                    (item.name.startsWith("desktop-") && item.name.endsWith(".tmp")))
                check(item.delete())
            }
            check(directory.delete())
            stage("clean")
        }
    }
}
