package com.tanuki

import com.tanuki.storage.WorkspaceProjectName
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceProjectNameTest {
    @Test fun namesMustFitTheProjectAndMountBoundaries() {
        for (name in listOf("演示", "Project 1", "示例-2026_v2", "alpha+beta", "版本(2)", "文".repeat(50)))
            assertTrue(name, WorkspaceProjectName.visible(name))
        for (name in listOf("", ".", "..", "/tmp", "a/b", "a\\b", "a:b", "\u0000", "a\nb", "a\u202eb",
            ".demo", ".workspace-tmp-test", " test", "test ", "test.", "Ｘ", "文".repeat(51), "a".repeat(151)))
            assertFalse(name, WorkspaceProjectName.visible(name))
    }

    @Test fun credentialAndHiddenNamesAreNotProjectChoices() {
        for (name in listOf("local.properties", "gradle.properties", "tokens", "oauth-data",
            "my_private.key", "id_rsa", "CREDENTIALS", ".secrets", "account", "backup.db", "prod.pem"))
            assertFalse(name, WorkspaceProjectName.visible(name))
    }
}
