package com.tanuki.agents

import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test

/** JNI 的状态只能消费一次。无法证明已经同步、身份和授权仍有效时均不报告成功。 */
class ProjectPublicationTest {
    @Test fun onlyConfirmedPublicationSucceeds() {
        for (status in listOf(0,1,2,-1,99)) {
            var writes = 0
            var refreshes = 0
            var checks = 0
            val result = projectCreateError({ writes++; status },{ refreshes++ },{ checks++; true })
            assertEquals(1,writes)
            assertEquals(if (status == 0) 0 else 1,refreshes)
            assertEquals(if (status == 1) 1 else 0,checks)
            assertEquals(when (status) {
                0 -> "create_failed"
                1 -> null
                else -> "create_uncertain"
            },result)
        }
    }

    @Test fun postPublishFailureNeverRetriesOrDisclosesDetails() {
        var writes = 0
        fun publish() = 1.also { writes++ }
        assertEquals("create_uncertain",projectCreateError(::publish,{},{ false }))
        assertEquals("create_uncertain",projectCreateError(::publish,{ error("fixture") },{ true }))
        assertEquals("create_uncertain",projectCreateError(::publish,{},{ error("fixture") }))
        assertEquals("create_uncertain",projectCreateError({ throw UnsatisfiedLinkError("fixture") },{},{ true }))
        assertEquals(3,writes)
    }

    @Test fun cancellationIsNotASuccessOrAnImplicitRetry() {
        var writes = 0
        assertThrows(CancellationException::class.java) {
            projectCreateError({ writes++; 1 },{ throw CancellationException() },{ true })
        }
        assertEquals(1,writes)
    }
}
