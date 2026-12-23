package com.tanuki

import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo

/** 从真实聊天抽屉进入原生页面。宽屏布局中抽屉已常显，直接选取入口。 */
internal fun openFromChatDrawer(destination: String, nodes: () -> List<AccessibilityNodeInfo>) {
    fun AccessibilityNodeInfo.matches(label: String): Boolean = isVisibleToUser &&
        (text?.toString()?.trim() == label || contentDescription?.toString()?.trim() == label ||
            (Build.VERSION.SDK_INT >= 28 && tooltipText?.toString()?.trim() == label))

    fun tap(target: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = target
        while (current != null && !current.isClickable) current = current.parent
        return current?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
    }

    var skipped = false
    var opened = false
    var picked = false
    val deadline = SystemClock.elapsedRealtime() + 12_000
    val ready = when (destination) {
        "浏览器" -> "网址输入框"
        "文件" -> "文件操作"
        "设置", "工作台" -> destination
        else -> error("未知抽屉入口 $destination")
    }
    while (SystemClock.elapsedRealtime() < deadline) {
        val visible = nodes()
        // 新安装会先打开引导。通过用户入口进入聊天，不写入测试专用完成标记。
        val later = visible.firstOrNull { it.matches("稍后设置") }
        if (!skipped && !opened && later != null) {
            skipped = tap(later)
            SystemClock.sleep(100)
            continue
        }
        if (picked && visible.any { it.matches(ready) } && visible.any { it.matches("返回聊天") }) return
        val menu = visible.firstOrNull { it.matches("对话列表") }
        if (!picked && !opened && menu != null) {
            opened = tap(menu)
        } else if (!picked) {
            val item = visible.firstOrNull { it.matches(destination) }
            if (item != null) picked = tap(item)
        }
        SystemClock.sleep(50)
    }
    error("无法从对话列表打开$destination，已展开=$opened，已选择=$picked")
}
