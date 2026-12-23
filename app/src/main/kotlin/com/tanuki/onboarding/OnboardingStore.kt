package com.tanuki.onboarding

import android.app.ActivityManager
import android.content.Context
import android.os.Build

/** 独立保存两步引导的当前位置与状态。 */
class OnboardingStore(context: Context) {
    private val prefs = context.getSharedPreferences("douya-onboarding", Context.MODE_PRIVATE)

    fun load(): OnboardingRecord = runCatching {
        OnboardingRecord(
            step = OnboardingStep.valueOf(prefs.getString("step", null).orEmpty()),
            status = OnboardingStatus.valueOf(prefs.getString("status", null).orEmpty())
        )
    }.getOrDefault(OnboardingRecord())

    fun save(record: OnboardingRecord) {
        prefs.edit().putString("step", record.step.name).putString("status", record.status.name).apply()
    }
}

/** 从系统读取真实设备画像；读取失败时用保守值，界面仍会提示不可用而不是崩溃。 */
object OnboardingDevice {
    fun capture(context: Context): DeviceProfile {
        val memory = runCatching {
            val info = ActivityManager.MemoryInfo()
            context.getSystemService(ActivityManager::class.java)?.getMemoryInfo(info)
            info.totalMem
        }.getOrDefault(-1L)
        val storage = runCatching { context.filesDir.usableSpace }.getOrDefault(-1L)
        return DeviceProfile(
            totalMemoryBytes = memory,
            usableStorageBytes = storage,
            supportedAbis = Build.SUPPORTED_ABIS.toList(),
            sdkInt = Build.VERSION.SDK_INT,
        )
    }
}
