package com.tanuki.runtime

import android.content.Context
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 只保存用户所选方式。诊断仅驻内存，不保留命令行、进程日志或连接信息。 */
object EngineLaunchPreferences {
    private const val NAME = "tanuki-engine-launch"
    private const val KEY = "preferred"
    private val lastLaunch = MutableStateFlow("")
    val status = lastLaunch.asStateFlow()

    internal fun preferredId(context: Context): String? = runCatching {
        context.getSharedPreferences(NAME, Context.MODE_PRIVATE).getString(KEY,null)
    }.getOrNull()

    fun read(context: Context) = EngineLaunchMode.restore(preferredId(context))

    internal fun store(context: Context, id: String, automatic: Boolean) {
        // 从 IO 调度器同步提交，设置返回成功时，进程即使立即退出也能恢复原选择。
        check(context.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit().putString(KEY, id)
            .putBoolean("automatic", automatic).commit()) { "无法保存运行方式" }
    }

    fun select(context: Context, mode: EngineLaunchMode) = store(context, mode.name, false)

    internal fun manual(context: Context) = context.getSharedPreferences(NAME, Context.MODE_PRIVATE)
        .let { it.contains(KEY) && !it.getBoolean("automatic", false) }

    internal fun recommend(context: Context, mode: EngineLaunchMode) = store(context,mode.name,true)

    fun restriction(context: Context, mode: EngineLaunchMode): String? =
        LaunchEnvironment(Build.VERSION.SDK_INT, context.applicationInfo.targetSdkVersion).restriction(mode)

    internal fun report(message: String) {
        lastLaunch.value = message
    }
}
