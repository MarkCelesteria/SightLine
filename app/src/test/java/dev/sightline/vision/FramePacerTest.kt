package dev.sightline.vision

import org.junit.Assert.*
import org.junit.Test

class FramePacerTest {
    @Test fun firstFrameRunsAtZeroTimestampEvenWhenWarm() {
        val pacer = FramePacer()
        pacer.updateThermalStatus(3, 0L) // SEVERE
        val decision = pacer.evaluate(0L, settingsChanged = false)
        assertTrue(decision.analyze)
        assertTrue(decision.isFirstFrame)
        assertTrue(decision.resetTracking)
        assertEquals(0f, decision.fps, 0.0001f)
        assertEquals(ThermalLevel.SEVERE, decision.thermalLevel)
    }

    @Test fun enforcesStrictlyMonotonicVideoTimestampsEvenWhenAnalysisAborts() {
        val pacer = FramePacer()
        pacer.recordVideoSubmitted(100L)

        val equal = pacer.evaluate(100L, settingsChanged = false)
        assertFalse(equal.analyze)
        assertEquals(SkipReason.NON_MONOTONIC, equal.skipReason)

        val earlier = pacer.evaluate(99L, settingsChanged = false)
        assertFalse(earlier.analyze)
        assertEquals(SkipReason.NON_MONOTONIC, earlier.skipReason)

        val next = pacer.evaluate(101L, settingsChanged = false)
        assertTrue(next.analyze)
        assertTrue(next.isFirstFrame) // aborted frame did not count as analyzed
    }

    @Test fun fpsSmoothingAndGapResetBoundaries() {
        val pacer = FramePacer()

        val f1 = pacer.evaluate(1_000L, settingsChanged = false)
        assertTrue(f1.analyze)
        assertEquals(0f, f1.fps, 0.0001f)
        pacer.recordVideoSubmitted(1_000L)
        pacer.recordAnalysisCompleted(1_000L, 1_030L, f1.fps, f1.resetTracking, useFallback = false)

        val f2 = pacer.evaluate(1_050L, settingsChanged = false) // 50 ms -> 20 fps
        assertTrue(f2.analyze)
        assertFalse(f2.resetTracking)
        assertEquals(20f, f2.fps, 0.001f)
        pacer.recordVideoSubmitted(1_050L)
        pacer.recordAnalysisCompleted(1_050L, 1_080L, f2.fps, f2.resetTracking, useFallback = false)

        val f3 = pacer.evaluate(1_150L, settingsChanged = false) // 100 ms -> 10 fps; 0.8*20 + 0.2*10 = 18
        assertTrue(f3.analyze)
        assertEquals(18f, f3.fps, 0.001f)
        pacer.recordVideoSubmitted(1_150L)
        pacer.recordAnalysisCompleted(1_150L, 1_180L, f3.fps, f3.resetTracking, useFallback = false)

        // Exact 600 ms gap keeps tracking alive.
        val boundary600 = pacer.evaluate(1_750L, settingsChanged = false)
        assertTrue(boundary600.analyze)
        assertFalse(boundary600.resetTracking)

        // 601 ms gap resets tracking and FPS.
        val gap601 = pacer.evaluate(1_751L, settingsChanged = false)
        assertTrue(gap601.analyze)
        assertTrue(gap601.resetTracking)
        assertEquals(0f, gap601.fps, 0.0001f)

        // Settings change resets tracking and FPS.
        val changed = pacer.evaluate(1_200L, settingsChanged = true)
        assertTrue(changed.analyze)
        assertTrue(changed.resetTracking)
        assertEquals(0f, changed.fps, 0.0001f)
    }

    @Test fun thermalPollingIsRateLimited() {
        val pacer = FramePacer(thermalPollIntervalMs = 1_000L)
        assertTrue(pacer.shouldPollThermal(500L))
        pacer.updateThermalStatus(0, 500L)
        assertFalse(pacer.shouldPollThermal(1_499L))
        assertTrue(pacer.shouldPollThermal(1_500L))
    }

    @Test fun thermalThrottlingEscalatesImmediatelyAtExactBoundaries() {
        val pacer = FramePacer()
        val first = pacer.evaluate(1_000L, settingsChanged = false)
        pacer.recordVideoSubmitted(1_000L)
        pacer.recordAnalysisCompleted(1_000L, 1_020L, first.fps, first.resetTracking, useFallback = false)

        // MODERATE (2): 125 ms min interval.
        pacer.updateThermalStatus(2, 1_050L)
        assertEquals(ThermalLevel.MODERATE, pacer.currentThermalLevel)
        assertEquals(SkipReason.THERMAL_THROTTLE, pacer.evaluate(1_124L, false).skipReason)
        assertTrue(pacer.evaluate(1_125L, false).analyze)

        // SEVERE (3): 250 ms min interval.
        pacer.updateThermalStatus(3, 1_125L)
        assertEquals(ThermalLevel.SEVERE, pacer.currentThermalLevel)
        assertEquals(SkipReason.THERMAL_THROTTLE, pacer.evaluate(1_249L, false).skipReason)
        assertTrue(pacer.evaluate(1_250L, false).analyze)

        // CRITICAL/EMERGENCY/SHUTDOWN (4/5/6): 500 ms min interval.
        for (status in listOf(4, 5, 6)) {
            pacer.updateThermalStatus(status, 1_250L)
            assertEquals(ThermalLevel.CRITICAL, pacer.currentThermalLevel)
            assertEquals(SkipReason.THERMAL_THROTTLE, pacer.evaluate(1_499L, false).skipReason)
            assertTrue(pacer.evaluate(1_500L, false).analyze)
        }
    }

    @Test fun thermalRecoveryStepsDownWithHysteresisAndResetsOnReheat() {
        val pacer = FramePacer(recoveryHoldMs = 10_000L)
        pacer.updateThermalStatus(3, 0L) // SEVERE
        assertEquals(ThermalLevel.SEVERE, pacer.currentThermalLevel)

        // Cooling begins at t = 1_000 ms.
        pacer.updateThermalStatus(0, 1_000L)
        assertEquals(ThermalLevel.SEVERE, pacer.currentThermalLevel)

        // Brief spike resets the hold-down timer.
        pacer.updateThermalStatus(3, 8_000L)
        pacer.updateThermalStatus(0, 9_000L)
        pacer.updateThermalStatus(0, 18_999L)
        assertEquals(ThermalLevel.SEVERE, pacer.currentThermalLevel)

        // Full 10 s hold steps down one tier: SEVERE -> MODERATE.
        pacer.updateThermalStatus(0, 19_000L)
        assertEquals(ThermalLevel.MODERATE, pacer.currentThermalLevel)

        // Another 9.999 s still MODERATE; at 10 s steps down MODERATE -> NORMAL.
        pacer.updateThermalStatus(0, 28_999L)
        assertEquals(ThermalLevel.MODERATE, pacer.currentThermalLevel)
        pacer.updateThermalStatus(0, 29_000L)
        assertEquals(ThermalLevel.NORMAL, pacer.currentThermalLevel)
    }

    @Test fun fallbackCooldownProtectsApi26To28WithoutSlowingFastPhones() {
        val pacer = FramePacer(
            slowFrameThresholdMs = 80L,
            fastFrameThresholdMs = 65L,
            slowFramesToThrottle = 10,
            fastFramesToRecover = 10,
            fallbackCooldownMs = 25L
        )
        var t = 1_000L

        // Fast frames (35 ms) never activate fallback throttling.
        repeat(20) {
            val d = pacer.evaluate(t, false)
            assertTrue(d.analyze)
            pacer.recordVideoSubmitted(t)
            pacer.recordAnalysisCompleted(t, t + 35L, d.fps, d.resetTracking, useFallback = true)
            assertFalse(pacer.isFallbackThrottled)
            t += 40L
        }

        // Nine slow frames (80 ms) stay below threshold.
        repeat(9) {
            val d = pacer.evaluate(t, false)
            assertTrue(d.analyze)
            pacer.recordVideoSubmitted(t)
            pacer.recordAnalysisCompleted(t, t + 80L, d.fps, d.resetTracking, useFallback = true)
            assertFalse(pacer.isFallbackThrottled)
            t += 85L
        }

        // Deadband frame (72 ms) resets slow streak.
        val deadband = pacer.evaluate(t, false)
        pacer.recordVideoSubmitted(t)
        pacer.recordAnalysisCompleted(t, t + 72L, deadband.fps, deadband.resetTracking, useFallback = true)
        assertFalse(pacer.isFallbackThrottled)
        t += 80L

        // Ten consecutive slow frames activate 25 ms post-completion cooldown.
        var lastEnd = 0L
        repeat(10) {
            val d = pacer.evaluate(t, false)
            assertTrue(d.analyze)
            lastEnd = t + 90L
            pacer.recordVideoSubmitted(t)
            pacer.recordAnalysisCompleted(t, lastEnd, d.fps, d.resetTracking, useFallback = true)
            t = lastEnd + 30L
        }
        assertTrue(pacer.isFallbackThrottled)
        assertEquals(SkipReason.FALLBACK_COOLDOWN, pacer.evaluate(lastEnd + 24L, false).skipReason)
        assertTrue(pacer.evaluate(lastEnd + 25L, false).analyze)

        // Ten consecutive fast frames (<= 65 ms) recover to unthrottled operation.
        t = lastEnd + 25L
        repeat(10) {
            val d = pacer.evaluate(t, false)
            assertTrue(d.analyze)
            pacer.recordVideoSubmitted(t)
            pacer.recordAnalysisCompleted(t, t + 65L, d.fps, d.resetTracking, useFallback = true)
            t += 95L
        }
        assertFalse(pacer.isFallbackThrottled)
    }

    @Test fun longPauseClearsFallbackThrottle() {
        val pacer = FramePacer(slowFramesToThrottle = 2, recoveryHoldMs = 10_000L)
        var t = 1_000L
        repeat(2) {
            val d = pacer.evaluate(t, false)
            pacer.recordVideoSubmitted(t)
            pacer.recordAnalysisCompleted(t, t + 100L, d.fps, d.resetTracking, useFallback = true)
            t += 150L
        }
        assertTrue(pacer.isFallbackThrottled)

        // Pause longer than recoveryHoldMs clears fallback throttle once resumed frame finishes.
        val resumedAt = t + 10_000L
        val resumed = pacer.evaluate(resumedAt, false)
        assertTrue(resumed.analyze)
        pacer.recordVideoSubmitted(resumedAt)
        pacer.recordAnalysisCompleted(resumedAt, resumedAt + 40L, resumed.fps, resumed.resetTracking, useFallback = true)
        assertFalse(pacer.isFallbackThrottled)
    }
}