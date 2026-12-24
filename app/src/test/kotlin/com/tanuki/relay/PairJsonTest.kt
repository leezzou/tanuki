package com.tanuki.relay

import org.junit.Assert.*
import org.junit.Test

class PairJsonTest {
    @Test fun rejectsDuplicatesAndInvalidStructures() {
        val invalid = listOf("""{"a":0,"\u0061":1}""", """{"x":{"x":1,"x":2}}""", """{"x":1}{}""",
            """{"x":1,}""", """{"x":[true,]}""", """{"x":"\udfff"}""", """{"x":"\ud800"}""",
            """{"x":00}""", """{"x":1e999}""", """{"x":+1}""", """{"x":/*comment*/42}""",
            """{"x":""" + "[".repeat(2000) + "]".repeat(2000) + "}")
        invalid.forEach { input -> assertThrows(IllegalArgumentException::class.java) { PairJson.parse(input) } }
        assertThrows(IllegalArgumentException::class.java) { PairJson.parse("""{"x":"测试"}""", 10) }
        val result = PairJson.parse("""{"a":[-31.4e-3, false, true, null,"\ud83d\udc31"],"b":1800000000000}""")
        assertEquals("🐱", result.getJSONArray("a").getString(4))
        assertEquals(1800000000000L, result.getLong("b"))
    }
}
