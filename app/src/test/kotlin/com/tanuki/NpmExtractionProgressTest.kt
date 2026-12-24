package com.tanuki

import com.tanuki.runtime.NpmExtractionProgress
import org.junit.Assert.*
import org.junit.Test

class NpmExtractionProgressTest {
    private val locations =
        listOf(
            "node_modules/@demo/pkg",
            "node_modules/@demo/pkg/node_modules/nested",
            "node_modules/third",
        )

    private fun event(name: String) = "npm timing reifyNode:$name Completed in 31ms"

    @Test
    fun onlyFirstCompletionForEachPlannedLocationCounts() {
        val progress = NpmExtractionProgress(locations)
        assertNull(progress.read("npm timing reify:unpack Completed in 31ms"))
        assertNull(progress.read(event("node_modules/other")))
        assertNull(progress.read(event(locations[1]).removeSuffix("ms")))
        assertEquals(1 to 3, progress.read(event(locations[1])))
        assertNull(progress.read(event(locations[1])))
        assertEquals(2 to 3, progress.read(event(locations[2])))
        assertEquals(3 to 3, progress.read(event(locations[0])))
        assertNull(progress.read(event(locations[0])))
    }

    @Test
    fun noTimingSupportAndNoPlanLeaveTheIndicatorIndeterminate() {
        val empty = NpmExtractionProgress(emptyList())
        assertNull(empty.read(event(locations[2])))
        val unusual = NpmExtractionProgress(locations)
        assertNull(unusual.read("npm http cache done"))
        assertNull(unusual.read("npm timing reifyNode:node_modules/third Completed in -3ms"))
    }
}
