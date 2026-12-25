package com.tanuki.device

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 本机操控不会因已启用系统无障碍而自动开始，目标和时限也不持久化。 */
class PhoneControlActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var status: TextView
    private lateinit var target: Spinner
    private lateinit var source: Spinner
    private lateinit var enable: Button
    private lateinit var launch: Button
    private lateinit var details: TextView
    private var apps: List<Pair<String, String>> = emptyList()
    private var selected: String? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val pad = (resources.displayMetrics.density * 20).toInt()
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        setContentView(ScrollView(this).apply { addView(body) })
        fun text(value: String, size: Float = 15f) = TextView(this).apply {
            text = value
            textSize = size
            setPadding(0, pad / 2, 0, pad / 2)
            body.addView(this)
        }
        fun button(title: String, action: () -> Unit) = Button(this).apply {
            text = title
            filterTouchesWhenObscured = true
            setOnClickListener { action() }
            body.addView(this)
        }

        text("手机协助", 25f).setTypeface(null, Typeface.BOLD)
        text("仅协助一个前台应用，最长 5 分钟。每次读取可见文字或点击都由你确认。文字会返回所选客户端，使用助手时可能发给模型。请避开敏感页面。")
        status = text("")
        button("打开系统无障碍设置") {
            runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                .onFailure { status.text = "请从系统设置中打开无障碍服务。" }
        }
        text("接入来源", 17f)
        source = Spinner(this).apply {
            adapter = ArrayAdapter(this@PhoneControlActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf("本机助手", "ADB shell", "Shizuku · rish"))
            body.addView(this)
        }
        text("目标应用", 17f)
        target = Spinner(this).apply { body.addView(this) }
        enable = button("授权 5 分钟") { confirm() }.apply { isEnabled = false }
        button("立即停止") {
            PhoneControlService.connected?.stopControl()
            update()
        }
        details = text("", 14f).apply { setTextIsSelectable(true) }
        launch = button("打开目标应用") {
            selected?.let { packageManager.getLaunchIntentForPackage(it) }?.let {
                runCatching { startActivity(it) }.onFailure { status.text = "无法打开目标应用，请重新选择。" }
            }
        }
        button("返回工作台") { finish() }
        scope.launch {
            apps = withContext(Dispatchers.IO) {
                val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                @Suppress("DEPRECATION")
                packageManager.queryIntentActivities(intent, 0).mapNotNull {
                    val pkg = it.activityInfo.packageName
                    val label = it.loadLabel(packageManager).toString().replace(Regex("[\\p{Cc}\\p{Cf}]"), "").take(80)
                    if (PhoneControlPolicy.targetAllowed(pkg, label, packageName)) pkg to label else null
                }.distinctBy { it.first }.sortedBy { it.second }
            }
            target.adapter = ArrayAdapter(this@PhoneControlActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf("请选择一个应用") + apps.map { "${it.second} · ${it.first}" })
            update()
        }
    }

    override fun onResume() { super.onResume(); update() }
    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    private fun update() {
        val control = PhoneControlService.connected
        val active = control?.isActive() == true
        status.text = when {
            active -> "协助已开启。点击顶部的停止按钮可随时撤销。"
            control == null -> "未连接。请先在系统无障碍设置中启用豆芽 · 手机协助。"
            else -> "服务已连接，尚未授权操控。"
        }
        enable.isEnabled = control != null && apps.isNotEmpty() && !active
        source.isEnabled = !active
        target.isEnabled = !active
        launch.visibility = if (active && selected != null) View.VISIBLE else View.GONE
        if (!active) { selected = null; details.text = "" }
    }

    private fun confirm() {
        val control = PhoneControlService.connected ?: return update()
        val (pkg, label) = apps.getOrNull(target.selectedItemPosition - 1)
            ?: run { status.text = "请选择要协助的应用。"; return }
        val mode = source.selectedItemPosition
        val title = source.selectedItem.toString()
        val dialog = AlertDialog.Builder(this).setTitle("允许 $title 协助？")
            .setMessage("$label\n$pkg\n\n任何能使用此本机连接的进程均可发起请求。请在手机上逐次核对，拒绝涉及登录、付款和隐私的操作。")
            .setNegativeButton("取消", null).setPositiveButton("限时授权") { _, _ ->
                scope.launch {
                    enable.isEnabled = false
                    try {
                        val address = control.begin(pkg, label, mode != 0)
                        selected = pkg
                        update()
                        val base = "CLASSPATH=${applicationInfo.sourceDir} app_process /system/bin com.tanuki.device.PhoneControlCli $address"
                        val command = when (mode) {
                            1 -> "adb shell '$base screen'"
                            2 -> "rish -c '$base screen'"
                            else -> "node /opt/tanuki-phone/phone-control.mjs screen"
                        }
                        details.text = if (mode == 0) {
                            "先在「设置 → Agent 工具权限」启用手机协助，再打开目标应用。每次请求都会显示助手名称，请逐次确认。"
                        } else "请先打开目标应用，再发起读取。\n\n$command\n\n点击时把 screen 换成 click 和本次返回的节点 id。授权结束后命令失效。" +
                            if (mode != 0) "\n只接收设备 shell 身份。需自行启用 ADB 或配置 Shizuku 的 rish，应用不会自动提权。" else ""
                    } catch (_: Exception) {
                        update()
                        status.text = if (mode == 0) "未授权。请切回这台手机，并确认未在安装或修复环境。" else "当前系统无法启动协助。"
                    }
                }
            }.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).filterTouchesWhenObscured = true
    }
}
