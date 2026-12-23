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

    fun read(context: Context): EngineLaunchMode = runCatching {
        EngineLaunchMode.restore(context.getSharedPreferences(NAME, Context.MODE_PRIVATE).getString(KEY, null))
    }.getOrDefault(EngineLaunchMode.default)

    fun select(context: Context, mode: EngineLaunchMode) {
        context.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit().putString(KEY, mode.name).apply()
    }

    fun restriction(context: Context, mode: EngineLaunchMode): String? =
        LaunchEnvironment(Build.VERSION.SDK_INT, context.applicationInfo.targetSdkVersion).restriction(mode)

    internal fun report(message: String) {
        lastLaunch.value = message
    }
}
