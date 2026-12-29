// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.tasks

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import com.tanuki.MainActivity
import com.tanuki.TanukiApp
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.*
import org.junit.Test
import org.junit.Assume.assumeTrue

/** 使用合成目录与独立的通知设置文件。只在专用测试机上验证真实 Android 服务与系统通知。 */
class TaskCenterDeviceTest {
    @Test fun watchStopAndRouteAnApproval() {
        val runner = InstrumentationRegistry.getInstrumentation()
        val context = runner.targetContext
        assumeTrue(InstrumentationRegistry.getArguments().getString("taskTest") == "isolated")
        check(context.packageName == "com.tanuki.modern.rewrite.workspacecheck")
        val runtime = (context.applicationContext as TanukiApp).runtime
        check(!runtime.hasLiveChild)
        val notifications = context.getSystemService(NotificationManager::class.java)
        // Android 可能用同一渠道再显示系统自动分组的摘要，不能将它计成第二次投递或替用户删除。
        fun active(channel: String) = notifications.activeNotifications.filter {
            it.notification.channelId == channel && (it.notification.flags and Notification.FLAG_GROUP_SUMMARY) == 0
        }
        fun cards() = active("task-center")
        fun services() = active("task-watch")
        check(cards().isEmpty() && services().isEmpty() && !TaskWatch.state.value.active)
        val temp = Files.createTempDirectory(context.cacheDir.toPath(),"task-center-").toFile()
        val local = object : ContextWrapper(context) {
            override fun getApplicationContext() = this
            override fun getNoBackupFilesDir(): File = temp
        }
        val activity = runner.startActivitySync(Intent(context,MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            runBlocking {
                withContext(Dispatchers.Main) {
                    suspend fun until(label: String, check: () -> Boolean) {
                        require(withTimeoutOrNull(20_000) { while (!check()) delay(85); true } == true) { label }
                    }
                    until("应用前台") { activity.hasWindowFocus() }
                    val key = AlertScope("host-fixture","CODEX","session-fixture")
                    var pulse = TaskPulse("request-fixture","running",10)
                    var listening = false
                    val center = TaskCenter(local,scope,{
                        listOf(TaskLane(key,"epoch-a","desktop-fixture","Codex","title-fixture",true,true,false,pulse))
                    }, { listening = it })
                    center.visible(true)
                    center.refresh()
                    fun row() = (center.state.value["items"] as? List<*>)?.singleOrNull() as? Map<*,*>
                    until("任务入口") { row()?.get("state") == "running" && center.state.value["available"] == true }
                    check(listening && center.state.value["system"] == true)
                    val initial = checkNotNull(row()?.get("key"))
                    val watch = mapOf("op" to "watch","value" to true)
                    center.action(activity,watch) { error("后台不选择对话") }
                    until("开启后台订阅") { TaskWatch.state.value.active && services().size == 1 }
                    val foreground = services().single().notification
                    check((foreground.flags and Notification.FLAG_FOREGROUND_SERVICE) != 0)
                    center.visible(false)
                    pulse = TaskPulse(pulse.id,"waiting",20,"step-fixture")
                    center.changed()
                    until("真实待确认通知") { cards().size == 1 }
                    val notice = cards().single()
                    check(notice.tag == "task-center")
                    val card = notice.notification
                    check(card.visibility == Notification.VISIBILITY_SECRET)
                    check(card.extras.getString(Notification.EXTRA_TITLE) == "有任务需要确认")
                    check(card.extras.getString(Notification.EXTRA_TEXT) == "打开任务中心查看")
                    check(card.contentIntent.creatorPackage == context.packageName && card.actions.isNullOrEmpty())
                    repeat(5) { center.changed(); delay(110) }
                    val refreshed = cards().single()
                    check(refreshed.key == notice.key && refreshed.postTime == notice.postTime)
                    check(row()?.get("state") == "waiting")
                    val active = checkNotNull(row()?.get("key"))
                    check(initial != active)
                    check(runCatching { center.action(activity,mapOf("op" to "open","key" to initial)) {} }.isFailure)
                    val status = runtime.hosts.tasks.state.value["open"]
                    card.contentIntent.send()
                    until("通知打开真实聊天界面") {
                        val current = runtime.hosts.tasks.state.value["open"]
                        current is String && current.isNotEmpty() && current != status ||
                            activity.intent?.action == TaskAlerts.OPEN_TASK_CENTER && activity.hasWindowFocus()
                    }
                    check(center.notification(activity.intent))
                    until("原设备和审批的定位") { row()?.get("highlight") == true }
                    var located = 0
                    center.action(activity,mapOf("op" to "open","key" to active)) {
                        check(it.scope == key && it.pulse == pulse)
                        located++
                    }
                    until("打开后清除通知") { cards().isEmpty() }
                    check(located == 1 && row()?.get("state") == "waiting")
                    center.action(activity,mapOf("op" to "mode","key" to active,"level" to "agent","value" to "off")) {}
                    pulse = TaskPulse(pulse.id,"waiting",30,"next-fixture")
                    center.changed()
                    until("助手静音") { row()?.get("effective") == "off" && row()?.get("key") != active }
                    delay(650)
                    check(cards().isEmpty())
                    foreground.actions.single().actionIntent.send()
                    until("系统常驻通知可直接停止订阅") {
                        !TaskWatch.state.value.active && !listening && services().isEmpty()
                    }
                    check(!TaskWatch.state.value.starting)
                    withContext(Dispatchers.IO) {
                        val file = File(temp,"task-trail.v1")
                        check(file.length() > 0 && !file.readBytes().toString(Charsets.ISO_8859_1).contains("fixture"))
                    }
                }
            }
        } finally {
            runner.runOnMainSync {
                TaskWatch.stop(context)
                scope.cancel()
                activity.finish()
            }
            runBlocking { scope.coroutineContext.job.join() }
            cards().forEach { notifications.cancel(it.tag,it.id) }
            check(temp.deleteRecursively())
        }
    }
}
