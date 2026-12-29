// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.tasks

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.AtomicFile
import com.tanuki.MainActivity
import java.io.DataInputStream
import java.io.File
import java.io.FileNotFoundException

internal class AndroidTaskAlertDevice(private val app: Context) : TaskAlertDevice {
    private val file by lazy { File(app.noBackupFilesDir, "task-alerts.v1") }
    private val storage by lazy { AtomicFile(file) }
    private val manager by lazy { app.getSystemService(NotificationManager::class.java) }

    override fun load(): ByteArray? = try {
        storage.openRead().use { input ->
            val size = input.channel.size()
            check(size in 1L..ALERT_BYTES_LIMIT.toLong())
            ByteArray(size.toInt()).also {
                DataInputStream(input).readFully(it)
                check(input.read() == -1)
            }
        }
    } catch (e: FileNotFoundException) {
        // 不把已有但无法读取的偏好当作首次使用，避免覆盖静默策略。
        if (file.exists() || File(file.path + ".bak").exists()) throw e
        null
    }

    override fun save(bytes: ByteArray) {
        val output = storage.startWrite()
        try {
            output.write(bytes)
            output.fd.sync()
            storage.finishWrite(output)
        } catch (e: Exception) {
            storage.failWrite(output)
            throw e
        }
    }

    override fun enabled(): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return false
        return manager.areNotificationsEnabled() &&
            manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    private fun destination() = Intent(app, MainActivity::class.java)
        .setPackage(app.packageName)
        .setAction(TaskAlerts.OPEN_TASK_CENTER)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

    // 固定组件和操作，杜绝用会话、链接、分享附件或审批参数充当定位依据。
    override fun ticket(intent: Intent): String? {
        if (intent.action != TaskAlerts.OPEN_TASK_CENTER || intent.component != ComponentName(app, MainActivity::class.java) ||
            intent.getPackage() != app.packageName || intent.data != null || intent.type != null ||
            intent.clipData != null || intent.selector != null || intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0 ||
            intent.extras?.keySet() != setOf(TICKET)
        ) return null
        return intent.getStringExtra(TICKET)
    }

    override fun post(notice: TaskAlertNotice) {
        val title = when (notice.state) {
            "waiting" -> "有任务需要确认"
            "completed" -> "任务已完成"
            "failed" -> "任务未能完成"
            "interrupted" -> "任务已中断"
            else -> return
        }
        // 低 targetSdk 下也先检查授权，未获准时不创建渠道，更不请求系统权限。
        check(enabled())
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "任务提醒", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "需要确认或任务结束时提醒"
                lockscreenVisibility = Notification.VISIBILITY_SECRET
            }
        )
        check(enabled())
        val click = PendingIntent.getActivity(
            app, BASE + notice.slot, destination().putExtra(TICKET, notice.ticket),
            FLAGS or PendingIntent.FLAG_CANCEL_CURRENT,
        )
        val builder = Notification.Builder(app, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(title)
            .setContentText("打开任务中心查看")
            .setCategory(Notification.CATEGORY_STATUS)
            .setVisibility(Notification.VISIBILITY_SECRET)
            .setLocalOnly(true)
            .setAutoCancel(true)
            .setContentIntent(click)
        if (Build.VERSION.SDK_INT >= 29) builder.setAllowSystemGeneratedContextualActions(false)
        manager.notify(CHANNEL, BASE + notice.slot, builder.build())
    }

    override fun cancel(slot: Int) {
        manager.cancel(CHANNEL, BASE + slot)
        PendingIntent.getActivity(app, BASE + slot, destination(), FLAGS or PendingIntent.FLAG_NO_CREATE)?.cancel()
    }

    private companion object {
        const val CHANNEL = "task-center"
        const val TICKET = "com.tanuki.tasks.ticket"
        const val BASE = 5600
        const val FLAGS = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT
    }
}
