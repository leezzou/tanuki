// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.tasks

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.tanuki.MainActivity
import kotlinx.coroutines.flow.StateFlow

private const val CHANNEL = "task-watch"
private const val NOTICE = 5700
private const val START = "com.tanuki.action.START_TASK_WATCH"
private const val STOP = "com.tanuki.action.STOP_TASK_WATCH"
private const val TICKET = "com.tanuki.tasks.watch"
private val controller = TaskWatchPolicy(now = SystemClock::elapsedRealtime)
private val main by lazy { Handler(Looper.getMainLooper()) }

private fun permitted(context: Context): Boolean = runCatching {
    val manager = context.getSystemService(NotificationManager::class.java)
    val sdk = Build.VERSION.SDK_INT
    watchAllowed(
        sdk,
        granted = sdk < 33 || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED,
        app = manager.areNotificationsEnabled(),
        channel = manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE,
    )
}.getOrDefault(false)

/** 主线程入口。调用方只在用户主动打开开关时调用 start，联网范围由任务中心自行管理。 */
internal object TaskWatch {
    val state: StateFlow<TaskWatchState> = controller.state

    fun refresh(context: Context): TaskWatchState {
        check(Looper.myLooper() === Looper.getMainLooper())
        controller.refresh(permitted(context))
        return state.value
    }

    fun start(activity: Activity): Boolean {
        refresh(activity)
        val visible = !activity.isFinishing && !activity.isDestroyed && activity.hasWindowFocus() &&
            (activity as? LifecycleOwner)?.lifecycle?.currentState == Lifecycle.State.RESUMED
        return controller.start(visible) { key ->
            // 仅可见界面提交普通启动请求，服务校验本次意向后立即升前台。
            // 快速关闭时迟到的请求可直接退出，无需先发布已被撤回的前台通知。
            val request = Intent(activity, TaskWatchService::class.java)
                .setAction(START).putExtra(TICKET, key)
            activity.startService(request) != null &&
                main.postDelayed({ controller.expire(key) }, TaskWatchPolicy.START_LIMIT_MS)
        }
    }

    fun stop(context: Context) {
        check(Looper.myLooper() === Looper.getMainLooper())
        controller.stop()
        refresh(context)
    }
}

/** 仅维持明确许可的前台生命周期。没有网络、自动重启、启动偏好、唤醒锁或其他服务依赖。 */
class TaskWatchService : Service() {
    private var owner: String? = null
    private var lastStart = 0
    private var registered = false
    private var stopAction: PendingIntent? = null
    private var foreground = false

    private val changes = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val key = owner ?: return
            if (!controller.owns(key)) return
            if (intent.action == STOP) {
                if (intent.getPackage() != packageName) return
                val supplied = runCatching { intent.getStringExtra(TICKET) }.getOrNull()
                controller.stopFromNotification(supplied)
            } else {
                // 只重新查询系统状态，不以广播内容替代权限结果。
                TaskWatch.refresh(this@TaskWatchService)
            }
        }
    }

    // Android 8 没有通知开关变更广播。仅在进程运行且设备清醒时复核，绝不重新启动服务。
    private val legacyCheck = object : Runnable {
        override fun run() {
            if (controller.owns(owner) && TaskWatch.refresh(this@TaskWatchService).active) {
                main.postDelayed(this, 60_000L)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStart = startId
        val key = runCatching {
            intent?.takeIf { it.action == START && it.component == ComponentName(this, TaskWatchService::class.java) }
                ?.getStringExtra(TICKET)
        }.getOrNull()
        if (key == null || !controller.accepts(key)) {
            if (!controller.owns(owner)) stopSelfResult(startId)
            return START_NOT_STICKY
        }
        owner = key
        try {
            check(permitted(this))
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "后台接收电脑任务", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "显示后台接收状态，可随时停用"
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(false)
                    lockscreenVisibility = Notification.VISIBILITY_SECRET
                }
            )
            check(permitted(this))
            val filter = IntentFilter(STOP).apply {
                if (Build.VERSION.SDK_INT >= 28) {
                    addAction(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED)
                    addAction(NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED)
                }
            }
            ContextCompat.registerReceiver(this, changes, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            registered = true
            val notice = notification(key)
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTICE, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else startForeground(NOTICE, notice)
            foreground = true
            if (Build.VERSION.SDK_INT < 28) main.postDelayed(legacyCheck, 60_000L)
            if (!controller.attach(key, permitted(this)) { finishRun(key) }) finishRun(key)
        } catch (_: RuntimeException) {
            controller.fail(key, permitted(this))
            finishRun(key)
        }
        return START_NOT_STICKY
    }

    private fun notification(key: String): Notification {
        val open = Intent(this, MainActivity::class.java)
            .setPackage(packageName)
            .setAction(TaskAlerts.OPEN_TASK_CENTER)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val content = PendingIntent.getActivity(
            this, NOTICE, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        // 停用只交给当前进程中本次服务的私有接收器。旧通知不会拉起另一个服务。
        val stop = PendingIntent.getBroadcast(
            this, NOTICE + 1, Intent(STOP).setPackage(packageName).putExtra(TICKET, key),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_ONE_SHOT,
        )
        stopAction = stop
        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle("已开启电脑任务后台接收")
            .setContentText("打开任务中心查看")
            .setContentIntent(content)
            .setDeleteIntent(stop)
            .setOngoing(true)
            .setShowWhen(false)
            .setLocalOnly(true)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_SECRET)
            .setCategory(Notification.CATEGORY_SERVICE)
            .addAction(Notification.Action.Builder(null, "停用后台接收", stop).build())
        if (Build.VERSION.SDK_INT >= 29) builder.setAllowSystemGeneratedContextualActions(false)
        if (Build.VERSION.SDK_INT >= 31) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return builder.build()
    }

    private fun finishRun(key: String) {
        if (owner != key) return
        owner = null
        detach()
        stopSelfResult(lastStart)
    }

    private fun detach() {
        main.removeCallbacks(legacyCheck)
        if (registered) runCatching { unregisterReceiver(changes) }
        registered = false
        runCatching { stopAction?.cancel() }
        stopAction = null
        if (foreground) runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        foreground = false
    }

    override fun onDestroy() {
        val key = owner
        owner = null
        detach()
        controller.destroyed(key)
        super.onDestroy()
    }
}
