// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.host.net

import android.content.ContextWrapper
import android.net.ConnectivityManager
import com.tanuki.chat.AgentFiles
import android.os.Bundle
import com.tanuki.runtime.AndroidKeystoreVault
import java.nio.file.Files
import java.security.KeyStore
import java.util.UUID
import org.junit.Assume.assumeTrue
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Test

/** 仅由测试脚本在无公网、无真实用户数据的 ARM64 模拟器调用。 */
class DesktopHostsDeviceTest {
    @Test fun independentHostsRecoverWithoutResending() {
        val params = InstrumentationRegistry.getArguments()
        assumeTrue("需要专用电脑服务夹具", params.getString("desktopTest") == "yes")
        val runner = InstrumentationRegistry.getInstrumentation()
        val context = runner.targetContext
        check(context.packageName == "com.tanuki.modern.rewrite.workspacecheck")
        check(context.getSystemService(ConnectivityManager::class.java).activeNetwork == null)
        val port = checkNotNull(params.getString("control")?.toIntOrNull()).also { require(it in 1024..65535) }
        // 只创建和清理由这个测试生成的临时目录及 KeyStore 条目。
        val alias = "douya.test.host." + UUID.randomUUID()
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val teamAlias = "douya.test.team." + UUID.randomUUID()
        check(!keys.containsAlias(alias) && !keys.containsAlias(teamAlias))
        val temp = Files.createTempDirectory(context.cacheDir.toPath(), "test-host-vault-").toFile()
        try {
            val vault = { EncryptedHostVault({ temp }) { AndroidKeystoreVault(it, alias) } }
            val teamContext = object : ContextWrapper(context) {
                override fun getNoBackupFilesDir() = temp
            }
            val history = { AndroidKeystoreVault(AgentFiles(teamContext), teamAlias) }
            runBlocking {
                withTimeout(220_000) {
                    withContext(Dispatchers.Main) {
                        exerciseDesktops(port, params.getString("codex") == "yes", vault, temp, history) {
                            runner.sendStatus(0, Bundle().apply { putString("desktopFixture", it) })
                        }
                    }
                }
            }
            check(keys.containsAlias(alias) && keys.containsAlias(teamAlias))
        } finally {
            if (keys.containsAlias(teamAlias)) keys.deleteEntry(teamAlias)
            if (keys.containsAlias(alias)) keys.deleteEntry(alias)
            check(temp.deleteRecursively())
            check(!keys.containsAlias(alias) && !keys.containsAlias(teamAlias))
        }
        runner.sendStatus(0, Bundle().apply { putString("desktopFixture", "key-store-restored") })
    }
}
