package com.yagoto12.movieapp.nearby

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NearbyProtocolTest {

    @Test
    fun roundTripFramePairHeader() {
        val original = NearbyMessage.FramePairHeader(
            taskId = "p12_s1",
            pairIndex = 12,
            subIndex = 1,
            t = 0.5f,
            payloadIdA = 1001L,
            payloadIdB = 1002L,
            engineId = "motion",
            isTest = false
        )
        val parsed = NearbyMessage.fromJson(original.toJson())
        assertTrue(parsed is NearbyMessage.FramePairHeader)
        assertEquals(original, parsed)
    }

    @Test
    fun roundTripProgressSync() {
        val original = NearbyMessage.ProgressSync(
            phase = "分散フレーム補間中",
            completedTasks = 45,
            totalTasks = 100,
            hostCompleted = 30,
            workerCompleted = 15,
            targetFps = 90
        )
        val parsed = NearbyMessage.fromJson(original.toJson())
        assertEquals(original, parsed)
    }
}
