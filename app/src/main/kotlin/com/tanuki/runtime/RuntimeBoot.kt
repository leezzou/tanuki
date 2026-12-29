package com.tanuki.runtime

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.tanuki.TanukiApp
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal const val BOOT_CHECK = "douya-runtime-boot-check"
private const val GENERATION = "generation"
private const val BOOT_NUMBER = "bootNumber"

/** 广播只提交一次本地任务。Worker 复核授权并执行，系统延后时不借用前台服务绕过限制。 */
class RuntimeBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val app = context.applicationContext as? TanukiApp ?: return
        val runtime = app.runtime
        val control = runtime.control
        val generation = control.bootGeneration
        if (!control.bootAllowed(generation)) return
        val pending = goAsync()
        runtime.scope.launch {
            try {
                if (!control.bootAllowed(generation)) return@launch
                val work = OneTimeWorkRequestBuilder<RuntimeBootWorker>()
                    .setInputData(workDataOf(GENERATION to generation, BOOT_NUMBER to runtime.backends.bootCount))
                    .build()
                WorkManager.getInstance(app).enqueueUniqueWork(BOOT_CHECK, ExistingWorkPolicy.REPLACE, work)
                    .result.get(3, TimeUnit.SECONDS)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { control.recordBoot(generation, BootResult(BootStatus.SCHEDULE_FAILED)) }
        }.invokeOnCompletion { pending.finish() }
    }
}

class RuntimeBootWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val control = (applicationContext as? TanukiApp)?.runtime?.control ?: return Result.success()
        val generation = inputData.getLong(GENERATION, -1L)
        if (runAttemptCount > 0) control.recordBoot(generation, BootResult(BootStatus.INTERRUPTED))
        else control.runBootCheck(generation, inputData.getInt(BOOT_NUMBER, -1))
        return Result.success()
    }
}
