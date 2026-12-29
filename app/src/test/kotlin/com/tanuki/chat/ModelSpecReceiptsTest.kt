// SPDX-License-Identifier: GPL-3.0-or-later
package com.tanuki.chat

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ModelSpecReceiptsTest {
    private var time = 0L
    private val receipts = ModelSpecReceipts { time }
    private val row = JSONObject().put("provider", "openai").put("baseUrl", "https://models.invalid")
        .put("apiKey", "fixture").put("noAuth", false)
    private val result = ModelCatalog.Result(listOf("m"), true, ModelSpecCatalog("openai").apply {
        add("m", JSONObject().put("id", "m").put("max_output_tokens", 23))
    })
    private fun remember(key: String = "1") = receipts.remember(key, "phone", "profile", "old", row, result)
    private fun take(key: String = "1", value: JSONObject = row, id: String = "profile",
                     edit: String = "old", scope: String = "phone") =
        receipts.take(key, scope, id, edit, value)

    @Test fun optionalSingleUseTicketIsBoundToOriginalChannelAndEditor() {
        remember()
        assertEquals(23, take()?.specs?.get("m")?.outputLimit)
        assertNull(take())
        remember()
        assertNull(take(id = "other"))
        assertNull(take())
        remember()
        assertNull(take(edit = "later"))
        remember()
        assertNull(take(scope = "next-phone"))
        remember()
        assertNull(take(key = "wrong"))
        assertSame(result, take())
        receipts.remember("a", "phone", "", "", row, result)
        assertSame(result, take("a", id = "", edit = ""))
    }

    @Test fun onceEndpointOrCredentialChangesNeverUseOldMetadata() {
        for ((field, changed) in mapOf("apiKey" to "rotated", "provider" to "anthropic",
                "baseUrl" to "https://test.invalid", "noAuth" to true)) {
            remember()
            assertNull(take(value = JSONObject(row.toString()).put(field, changed)))
        }
        remember()
        assertSame(result, take(value = JSONObject(row.toString()).put("name", "改名")))
        assertTrue(result.wire() is List<*>)
    }

    @Test fun expiredCancelledAndSupersededPreviewsAreDiscarded() {
        remember()
        time += 600001
        assertNull(take())
        remember()
        receipts.drop("1")
        assertNull(take())
        for (i in 1..6) remember(i.toString())
        assertNull(take("1"))
        assertSame(result, take("6"))
    }
}
