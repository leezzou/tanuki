package com.tanuki.ui

import com.tanuki.ui.design.WorkbenchAccent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal enum class AppearanceMode(val storedValue: String, val title: String) {
    SYSTEM("system", "跟随系统"),
    LIGHT("light", "浅色"),
    DARK("dark", "深色");

    fun isDark(systemDark: Boolean): Boolean = when (this) {
        SYSTEM -> systemDark
        LIGHT -> false
        DARK -> true
    }

    companion object {
        fun fromStoredValue(value: String?): AppearanceMode = entries.firstOrNull { it.storedValue == value } ?: SYSTEM
    }
}

/** 仅保存普通外观偏好，不共享账号或运行环境存储。 */
internal interface AppearancePreferenceStorage {
    fun read(): String?
    fun write(value: String)
}

internal enum class AppearanceSaveError { LOAD, SAVE }

internal enum class WorkbenchText(val percent: Int) {
    SYSTEM(100), LARGE(110), LARGER(120);

    companion object {
        fun fromValue(raw: String?) = entries.find { it.percent.toString() == raw }
    }
}

internal data class AppearancePreferenceState(
    val mode: AppearanceMode = AppearanceMode.SYSTEM,
    val accent: WorkbenchAccent = WorkbenchAccent.SPROUT,
    val text: WorkbenchText = WorkbenchText.SYSTEM,
    val loading: Boolean = true,
    val saving: Boolean = false,
    val error: AppearanceSaveError? = null,
) {
    // 三个偏好合并为一次原子写入，不持久化颜色值、缩放浮点数或任意输入。
    fun storedValue(): String =
        if (accent == WorkbenchAccent.SPROUT && text == WorkbenchText.SYSTEM) mode.storedValue
        else "${mode.storedValue}:${accent.id}:${text.percent}"

    fun frame() = mapOf(
        "appearanceMode" to mode.storedValue, "accent" to accent.id, "textPercent" to text.percent,
        "appearanceBusy" to (loading || saving), "appearanceError" to (error?.name ?: ""),
        "accents" to WorkbenchAccent.choices,
    )

    companion object {
        fun decode(raw: String?): AppearancePreferenceState {
            val fields = raw.orEmpty().split(':', limit = 4)
            return AppearancePreferenceState(
                mode = AppearanceMode.fromStoredValue(fields.first()),
                accent = WorkbenchAccent.fromId(fields.getOrNull(1)) ?: WorkbenchAccent.SPROUT,
                text = WorkbenchText.fromValue(fields.getOrNull(2)) ?: WorkbenchText.SYSTEM,
                loading = false,
            )
        }
    }
}

/** 只有持久化成功才发布生效选择；IO与界面生命周期无关。 */
internal class AppearancePreferenceController(
    private val storage: AppearancePreferenceStorage,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val mutex = Mutex()
    private val mutable = MutableStateFlow(AppearancePreferenceState())
    val state: StateFlow<AppearancePreferenceState> = mutable.asStateFlow()

    suspend fun load() = mutex.withLock {
        // 进入原子读写阶段后完成状态发布，避免取消落在磁盘成功与UI更新之间。
        withContext(io + NonCancellable) {
            mutable.value = mutable.value.copy(loading = true, error = null)
            try {
                mutable.value = AppearancePreferenceState.decode(storage.read())
            } catch (cancelled: CancellationException) {
                mutable.value = mutable.value.copy(loading = false)
                throw cancelled
            } catch (_: Exception) {
                mutable.value = mutable.value.copy(loading = false, error = AppearanceSaveError.LOAD)
            }
        }
    }

    suspend fun select(
        mode: AppearanceMode? = null, accent: WorkbenchAccent? = null, text: WorkbenchText? = null,
    ) = mutex.withLock {
        if (mutable.value.loading || mutable.value.error == AppearanceSaveError.LOAD) return@withLock
        withContext(io + NonCancellable) {
            val previous = mutable.value
            // 在锁内合并本次变更，快速连点不同选项也不会覆盖排队中尚未落盘的选择。
            val next = previous.copy(
                mode = mode ?: previous.mode, accent = accent ?: previous.accent,
                text = text ?: previous.text, saving = false, error = null,
            )
            if (next == previous.copy(error = null)) {
                mutable.value = next
                return@withContext
            }
            mutable.value = previous.copy(saving = true, error = null)
            try {
                storage.write(next.storedValue())
                mutable.value = next
            } catch (cancelled: CancellationException) {
                mutable.value = previous.copy(saving = false)
                throw cancelled
            } catch (_: Exception) {
                mutable.value = previous.copy(saving = false, error = AppearanceSaveError.SAVE)
            }
        }
    }
}
