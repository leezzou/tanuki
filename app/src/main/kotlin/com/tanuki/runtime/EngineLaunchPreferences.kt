package com.tanuki.runtime

import android.content.Context
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class LaunchChoice(val id: String?, val automatic: Boolean?, val uncertain: Boolean = false) {
    val manual get() = id != null && automatic != true

    fun picker(options: List<BackendProbe>, rootAllowed: Boolean, work: RuntimeWriter?): RuntimePicker {
        val result = runtimePicker(options,id,manual,rootAllowed,work)
        return if (uncertain) result.copy(decision = result.decision.copy(active = null,activeVerified = false)) else result
    }
}

internal class LaunchSaveFailed(val uncertain: Boolean) : IllegalStateException(
    if (uncertain) "无法确认运行方式是否已保存，请检查存储空间并重新选择。"
    else "无法保存运行方式，已恢复原设置。"
)

/** SharedPreferences 在落盘前已经修改内存。写入结束前仍发布旧值，读取无需等待磁盘。 */
internal class LaunchChoiceStore {
    private class View(val pinned: LaunchChoice? = null)
    @Volatile private var view = View()

    fun read(load: () -> LaunchChoice): LaunchChoice {
        while (true) {
            val before = view
            before.pinned?.let { return it }
            val current = load()
            if (before === view) return current
        }
    }

    @Synchronized fun publish(next: LaunchChoice, load: () -> LaunchChoice, commit: (LaunchChoice) -> Boolean) {
        require(next.id?.isNotBlank() == true && next.automatic != null && !next.uncertain)
        val previous = read(load)
        view = View(previous)
        fun saved(choice: LaunchChoice) = try { commit(choice) && load() == choice } catch (_: Exception) { false }
        if (saved(next)) {
            view = View()
            return
        }
        val restored = saved(previous.copy(uncertain = false))
        view = View(if (restored) null else previous.copy(uncertain = true))
        throw LaunchSaveFailed(!restored)
    }
}

/** 只保存用户所选方式。诊断仅驻内存，不保留命令行、进程日志或连接信息。 */
object EngineLaunchPreferences {
    private const val NAME = "tanuki-engine-launch"
    private const val KEY = "preferred"
    private val lastLaunch = MutableStateFlow("")
    val status = lastLaunch.asStateFlow()

    private val choices = LaunchChoiceStore()
    private fun load(context: Context): LaunchChoice {
        val both = context.getSharedPreferences(NAME,Context.MODE_PRIVATE).all
        return LaunchChoice(both[KEY] as? String,both["automatic"] as? Boolean)
    }
    internal fun snapshot(context: Context) = choices.read { load(context) }
    internal fun preferredId(context: Context) = snapshot(context).id
    internal fun manual(context: Context) = snapshot(context).manual
    fun read(context: Context) = EngineLaunchMode.restore(preferredId(context))

    internal fun store(context: Context, id: String, automatic: Boolean) {
        choices.publish(LaunchChoice(id,automatic),{ load(context) }) { target ->
            val prefs = context.getSharedPreferences(NAME,Context.MODE_PRIVATE)
            val edit = prefs.edit()
            if (target.id == null) edit.remove(KEY) else edit.putString(KEY,target.id)
            if (target.automatic == null) edit.remove("automatic") else edit.putBoolean("automatic",target.automatic)
            // 重试相同值也要求实际提交，不能把内存中未落盘的相同选项当作成功。
            edit.putLong("choiceSerial",prefs.getLong("choiceSerial",0L) + 1).commit()
        }
    }

    fun select(context: Context, mode: EngineLaunchMode) = store(context, mode.name, false)

    internal fun recommend(context: Context, mode: EngineLaunchMode) = store(context,mode.name,true)

    fun restriction(context: Context, mode: EngineLaunchMode): String? =
        LaunchEnvironment(Build.VERSION.SDK_INT, context.applicationInfo.targetSdkVersion).restriction(mode)

    internal fun report(message: String) {
        lastLaunch.value = message
    }
}
