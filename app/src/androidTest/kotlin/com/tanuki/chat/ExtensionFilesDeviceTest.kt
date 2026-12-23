package com.tanuki.chat

import androidx.test.platform.app.InstrumentationRegistry
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 验证 Android 实际文件描述符访问，只用测试包缓存中的临时目录。 */
class ExtensionFilesDeviceTest {
    @Test fun privateSkillRoundTripRejectsRedirectedDirectory() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".workspacecheck"))
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "mock-skills-")
        try {
            val data = Files.createDirectory(root.resolve("dsh"))
            val files = LocalSkillFiles(data, root.resolve("owners"))
            assertTrue(files.owned().isEmpty())
            assertFalse(Files.exists(data.resolve("skills")))
            files.add("sample", "演示技能", "这是一份测试说明")
            assertEquals(listOf("sample"), files.owned())
            files.remove("sample")
            assertTrue(files.owned().isEmpty())
            val outside = Files.createDirectory(root.resolve("other"))
            val skills = data.resolve("skills")
            Files.delete(skills)
            Files.createSymbolicLink(skills, outside)
            assertTrue(runCatching { files.add("sample", "说明", "内容") }.isFailure)
            assertFalse(Files.exists(outside.resolve("sample")))
            Files.delete(skills)
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
