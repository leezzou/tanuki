// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.tasks

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.AtomicFile
import com.tanuki.runtime.Redact
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 仅订阅目录变化。任务定位只能回到原会话，不把通知、历史记录或 UI 参数当作执行授权。 */
internal class TaskCenter(
    context: Context,
    private val scope: CoroutineScope,
    private val lanes: () -> List<TaskLane>,
    private val observe: (Boolean) -> Unit,
) {
    private val app = context.applicationContext
    private val alerts = TaskAlerts(app,scope)
    private val ledger by lazy { AtomicFile(File(app.noBackupFilesDir,"task-trail.v1")) }
    private val changes = Channel<Unit>(Channel.CONFLATED)
    private val writes = Channel<ByteArray>(Channel.CONFLATED)
    private val mutable = MutableStateFlow<Map<String,Any?>>(emptyMap())
    val state = mutable.asStateFlow()
    private lateinit var book: TaskBook
    private var warning = ""
    private val forgotten = mutableSetOf<String>()
    private var visible = false
    private var stop: Job? = null
    private var target: TaskAlertTarget? = null
    private var open = ""
    private var targetId = ""
    private var enabled = false

    private val prepared = scope.launch {
        alerts.prepare()
        enabled = withContext(Dispatchers.IO) { alerts.enabled() }
        book = try {
            withContext(Dispatchers.IO) {
                val bytes = try {
                    ledger.openRead().use { input ->
                        require(input.channel.size() in 1..TaskBook.MAX_BYTES.toLong())
                        input.readBytes()
                    }
                } catch (_: FileNotFoundException) { null }
                TaskBook.restore(bytes)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            warning = "任务记录暂时无法读取，只显示本次运行的状态"
            TaskBook()
        }
        if (forgotten.isNotEmpty()) {
            forgotten.forEach(book::forget)
            forgotten.clear()
            save()
        }
        changed()
    }

    init {
        scope.launch {
            prepared.join()
            for (signal in changes) {
                delay(90)
                update()
            }
        }
        scope.launch {
            for (bytes in writes) {
                val ok = withContext(Dispatchers.IO) {
                    runCatching {
                        val output = ledger.startWrite()
                        try {
                            output.write(bytes)
                            ledger.finishWrite(output)
                        } catch (e: Exception) {
                            ledger.failWrite(output)
                            throw e
                        }
                    }.isSuccess
                }
                if (!ok) {
                    warning = "任务记录未能保存，请检查手机可用空间"
                    changed()
                }
            }
        }
        scope.launch {
            var watching = false
            TaskWatch.state.collect { watch ->
                if (watch.active != watching) {
                    watching = watch.active
                    if (!visible) {
                        stop?.cancel()
                        observe(watching)
                    }
                }
                changed()
            }
        }
    }

    private fun save() {
        if (warning.isEmpty()) writes.trySend(book.bytes())
    }

    fun changed() { changes.trySend(Unit) }

    fun forget(hostId: String) {
        alerts.forget(hostId)
        if (::book.isInitialized) {
            book.forget(hostId)
            save()
        } else forgotten += hostId
        changed()
    }

    fun refresh() {
        TaskWatch.refresh(app)
        scope.launch {
            prepared.join()
            enabled = withContext(Dispatchers.IO) { alerts.enabled() }
            changed()
        }
    }

    fun visible(value: Boolean) {
        visible = value
        stop?.cancel()
        if (value) {
            observe(true)
        } else if (!TaskWatch.state.value.active) {
            // 进入相册、系统设置及旋转屏幕时保留短暂连接，不取消执行端的任何任务。
            stop = scope.launch {
                delay(20_000)
                if (!visible && !TaskWatch.state.value.active) observe(false)
            }
        }
    }

    fun notification(intent: Intent?): Boolean {
        if (intent?.action != TaskAlerts.OPEN_TASK_CENTER) return false
        scope.launch {
            prepared.join()
            target = alerts.consume(intent)
            open = UUID.randomUUID().toString()
            targetId = open
            changed()
        }
        return true
    }

    /** 只为原生 DSH 通知读取范围。设置尚在恢复时不按默认值放行，失败沿用静默策略。 */
    suspend fun dshMode(host: String, session: String): String {
        prepared.join()
        return if (prepared.isCancelled) "quiet" else alerts.effective(dshAlertScope(host, session))
    }

    private fun update(): TaskPage {
        val current = lanes()
        val page = book.refresh(current)
        // 重试可能直接完成且更换任务号。即使记录已恢复、没有新增事件，也要核对旧待确认卡。
        alerts.reconcileWaiting(current)
        if (page.dirty) save()
        for (change in page.changes) {
            val now = change.now
            val lane = change.lane
            alerts.alert(lane.scope,now.id,now.state,now.mark.ifEmpty { now.state },
                visible,change.initial || lane.silent)
        }
        val watch = TaskWatch.state.value
        val memo = mutableMapOf<String,String>()
        fun display(text: String) = memo.getOrPut(text) {
            Redact.text(text.take(512)).filterNot { it.isISOControl() }.take(120)
        }
        fun mode(text: String) = if (text == "quiet") "off" else text
        val settings = mutableMapOf<AlertScope,String>()
        fun choice(key: AlertScope) = settings.getOrPut(key) { mode(alerts.mode(key)) }
        val items = page.rows.map { row ->
            val lane = row.lane
            val key = lane.scope
            val chosen = !row.historical && lane.pulse?.let { target?.matches(key,it.id) } == true
            mapOf(
                "key" to row.key, "host" to key.host, "device" to display(lane.device), "agent" to display(lane.agent),
                "title" to display(lane.title), "state" to row.state, "time" to row.time,
                "detail" to if (row.historical) "" else display(lane.detail),
                "canOpen" to (lane.online && lane.canOpen), "online" to lane.online,
                "unread" to (!row.historical && lane.unread), "highlight" to chosen,
                "mode" to choice(key), "effective" to mode(alerts.effective(key)),
                "agentMode" to choice(key.copy(session = "")), "hostMode" to choice(AlertScope(key.host)),
            )
        }.sortedByDescending { it["highlight"] == true }
        mutable.value = mapOf(
            "items" to items, "system" to enabled, "watch" to watch.active, "starting" to watch.starting,
            "available" to watch.available, "problem" to watch.problem.ifEmpty { warning }, "open" to open,
        )
        return page
    }

    suspend fun action(
        activity: Activity, args: Map<*,*>, locate: suspend (TaskLane) -> Unit,
    ) {
        prepared.join()
        fun pick() = checkNotNull(update().pick(args["key"] as? String ?: ""))
        when (args["op"]) {
            "shown" -> {
                if (open == args["id"]) {
                    open = ""
                }
            }
            "dismiss" -> if (targetId == args["id"]) target = null
            "open" -> {
                val row = pick()
                val lane = row.lane
                check(lane.canOpen && lane.online)
                val expected = targetId
                locate(lane)
                if (expected == targetId) target = null
                if (!row.historical) lane.pulse?.let { alerts.clear(lane.scope,it.id) }
            }
            "mode" -> {
                val lane = pick().lane
                val key = when (args["level"]) {
                    "host" -> AlertScope(lane.scope.host)
                    "agent" -> lane.scope.copy(session = "")
                    "session" -> lane.scope
                    else -> error("无效的通知范围")
                }
                val value = args["value"] as? String
                val mode = when (value) {
                    "off" -> "quiet"
                    "inherit","attention","results" -> value
                    else -> error("无效的通知方式")
                }
                alerts.setMode(key,mode)
                check(alerts.mode(key) == mode)
            }
            "system" -> {
                check(visible && !activity.isFinishing)
                activity.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE,app.packageName))
            }
            "watch" -> {
                check(visible && !activity.isFinishing)
                when (args["value"]) {
                    true -> check(TaskWatch.start(activity))
                    false -> TaskWatch.stop(app)
                    else -> error("无效的后台设置")
                }
            }
            else -> error("无效的任务操作")
        }
        changed()
    }
}
