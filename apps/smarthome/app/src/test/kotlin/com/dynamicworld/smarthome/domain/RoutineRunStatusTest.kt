package com.dynamicworld.smarthome.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class RoutineRunStatusTest {
    @Test fun emptyRunIsFailed() = assertEquals("failed", RoutineRunStatus.project(0, 0))

    @Test fun allRejectedIsFailed() = assertEquals("failed", RoutineRunStatus.project(3, 0))

    @Test fun allCommittedIsSucceeded() = assertEquals("succeeded", RoutineRunStatus.project(3, 3))

    @Test fun mixedRunIsPartial() = assertEquals("partial", RoutineRunStatus.project(3, 1))

    @Test fun impossibleCountIsRejected() {
        assertThrows(IllegalArgumentException::class.java) { RoutineRunStatus.project(2, 3) }
    }
}
