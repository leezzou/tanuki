// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.host.net

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun desktopNetwork(context: Context, scope: CoroutineScope, changed: () -> Unit): DesktopNetwork {
    val app = context.applicationContext
    return DesktopNetwork(scope, TlsHostWire(), EncryptedHostVault(app), DesktopSettings(app), changed)
}

/** 这里只保存已读序号与是否暂停。凭据只允许由 HostVault 读写。 */
internal class DesktopSettings(private val context: Context) : DesktopPreferences {
    private lateinit var settings: SharedPreferences
    override suspend fun prepare() {
        settings = withContext(Dispatchers.IO) {
            context.getSharedPreferences("desktop-read-state", Context.MODE_PRIVATE).also { it.all }
        }
    }

    private fun marker(host: DesktopHost, row: DesktopSession) = "${host.device.deviceId}/read/${row.id}"
    override fun unread(host: DesktopHost, row: DesktopSession) =
        row.seq > settings.getLong(marker(host, row), 0L)

    override fun read(host: DesktopHost, row: DesktopSession) {
        if (unread(host, row)) settings.edit().putLong(marker(host, row), row.seq).apply()
    }

    override fun paused(id: String) = settings.getBoolean("$id/paused", false)
    override fun pause(id: String, value: Boolean) { settings.edit().putBoolean("$id/paused", value).apply() }
    override fun forget(id: String) {
        val editor = settings.edit()
        settings.all.keys.filter { it.startsWith("$id/") }.forEach { editor.remove(it) }
        editor.apply()
    }
}
