package dev.sightline.fieldtest

import dev.sightline.game.ScanMode
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

class FieldTestEngineTest {
    private fun makeEngine(
        runIds: AtomicLong = AtomicLong(),
        apiLevel: Int = 34,
        thermalApi: Boolean = true,
        heapSamples: List<Pair<Long, Long>> = emptyList()
    ): FieldTestEngine {
        var idx = 0
        return FieldTestEngine(
            runIds = runIds,
            metadataProvider = { runId, epochMs ->
                ReportMetadata(
                    schemaVersion = FIELD_TEST_SCHEMA_VERSION,
                    runId = runId,
                    appVersionName = "0.1.4",
                    appVersionCode = 4,
                    androidApiLevel = apiLevel,
                    deviceModel = "TestPhone",
                    manufacturer = "Acme",
                    isEmulator = false,
                    createdEpochMs = epochMs,
                    thermalApiAvailable = thermalApi,
                    targetAnalysisSize = "1280x720"
                )
            },
            epochMsProvider = { 1_700_000_000_000L },
            heapReader = {
                if (heapSamples.isEmpty()) null
                else heapSamples[idx++.coerceAtMost(heapSamples.lastIndex)]
            }
        )
    }

    private fun counters(
        delivered: Long,
        analyzed: Long,
        published: Long = analyzed,
        skipNotReady: Long = 0,
        skipNonMono: Long = 0,
        skipThermal: Long = 0,
        skipFallback: Long = 0,
        skipTransform: Long = 0
    ) = CounterSnapshot(
        delivered = delivered,
        analyzed = analyzed,
        published = published,
        skippedNotReady = skipNotReady,
        skippedNonMonotonic = skipNonMono,
        skippedThermal = skipThermal,
        skippedFallback = skipFallback,
        skippedInvalidTransform = skipTransform
    )

    @Test fun recreatedEngineDoesNotOverwritePreviousReport() {
        val sequence = AtomicLong()
        val first = makeEngine(runIds = sequence).start(0L)!!
        val afterRotation = makeEngine(runIds = sequence)
        val second = afterRotation.start(1_000L)!!
        assertTrue(second > first)
        assertFalse(afterRotation.onEvent(
            FieldTestEvent.Boundary(first, 1_001L, counters(1, 1), ThermalState.CRITICAL, false, true)
        ))
    }

    @Test fun thirtyMinuteCustomBucketsCoverEntireRun() {
        val engine = makeEngine()
        val config = FieldTestConfig(durationMs = 1_800_000L, bucketMs = 1_000L, warmUpMs = 0L)
        assertEquals(5_000L, config.normalized().bucketMs)
        engine.start(0L, config)
        engine.tick(config.durationMs)
        assertEquals(config.durationMs, engine.lastReport!!.buckets.sumOf { it.durationMs })
    }

    @Test fun casualSetupDropsUnenrolledOutfitSelections() {
        val config = FieldTestConfig(mode = ScanMode.CASUAL, enrolledOutfitCount = 2,
            preset = TestPreset.TWO_PLAYER, expectedIds = setOf(7, 1))
        assertEquals(setOf(0, 1), config.normalized().expectedIds)
        assertEquals(listOf(1, 0), config.normalized().expectedIds.toList())
    }

    @Test fun stagePercentilesAreNotSkewedByOneSlowFrame() {
        val stage = BoundedHistogram(scaleToMs = 0.001)
        repeat(99) { stage.record(32_000) }
        stage.record(300_000)
        val stats = stage.snapshot()
        assertEquals(0L, stats.overflowCount)
        assertEquals(32.0, stats.p95Ms!!, 1.0)
        assertEquals(300.0, stats.maxMs!!, 0.0)
    }

    @Test fun warmUpExcludedAndExactBoundaries() {
        val engine = makeEngine()
        val cfg = FieldTestConfig(
            mode = ScanMode.COMPETITIVE,
            preset = TestPreset.SINGLE_EXPECTED,
            durationMs = 10_000L,
            warmUpMs = 3_000L,
            expectedIds = setOf(0)
        )
        val runId = engine.start(nowMs = 1_000L, newConfig = cfg, initialThermal = ThermalState.NORMAL)!!
        assertEquals(SessionState.WARM_UP, engine.state)

        // Warm-up event (just before boundary 3999 ms) must be excluded.
        engine.onEvent(
            FieldTestEvent.Analyzed(
                runId = runId, startMs = 3_900L, endMs = 3_999L,
                counters = counters(10, 10), published = true,
                frameWidth = 1280, frameHeight = 720, rotationDegrees = 0,
                copyKind = CopyKind.REGIONS, copiedPixels = 10_000L,
                thermalState = ThermalState.NORMAL, fallbackThrottled = false,
                poseCount = 1, confirmedMask = 1, hasAmbiguous = false, hasUnconfirmedCandidate = false
            )
        )
        // Double tap start while running is ignored.
        assertNull(engine.start(nowMs = 2_000L, newConfig = cfg))

        // In-flight frame starting in warm-up and ending inside active window must be excluded.
        assertFalse(
            engine.onEvent(
                FieldTestEvent.Analyzed(
                    runId = runId, startMs = 3_980L, endMs = 4_020L,
                    counters = counters(11, 11), published = true,
                    frameWidth = 1280, frameHeight = 720, rotationDegrees = 0,
                    copyKind = CopyKind.REGIONS, copiedPixels = 10_000L,
                    thermalState = ThermalState.NORMAL, fallbackThrottled = false,
                    poseCount = 1, confirmedMask = 1, hasAmbiguous = false, hasUnconfirmedCandidate = false
                )
            )
        )
        assertEquals(SessionState.ACTIVE, engine.state)

        // Two active frames: latencies 40 ms and 60 ms.
        engine.onEvent(
            FieldTestEvent.Analyzed(
                runId = runId, startMs = 4_100L, endMs = 4_140L,
                counters = counters(12, 12), published = true,
                frameWidth = 1280, frameHeight = 720, rotationDegrees = 0,
                copyKind = CopyKind.REGIONS, copiedPixels = 20_000L,
                thermalState = ThermalState.NORMAL, fallbackThrottled = false,
                poseCount = 1, confirmedMask = 1, hasAmbiguous = false, hasUnconfirmedCandidate = false
            )
        )
        engine.onEvent(
            FieldTestEvent.Analyzed(
                runId = runId, startMs = 4_900L, endMs = 4_960L,
                counters = counters(13, 13), published = true,
                frameWidth = 1280, frameHeight = 720, rotationDegrees = 0,
                copyKind = CopyKind.FULL_FRAME, copiedPixels = 921_600L,
                thermalState = ThermalState.NORMAL, fallbackThrottled = false,
                poseCount = 1, confirmedMask = 1, hasAmbiguous = false, hasUnconfirmedCandidate = false
            )
        )

        // Late frame crossing end boundary (14_000 ms) counted as inFlightAtEnd and finishes run.
        assertFalse(
            engine.onEvent(
                FieldTestEvent.Analyzed(
                    runId = runId, startMs = 13_990L, endMs = 14_050L,
                    counters = counters(14, 14), published = true,
                    frameWidth = 1280, frameHeight = 720, rotationDegrees = 0,
                    copyKind = CopyKind.REGIONS, copiedPixels = 10_000L,
                    thermalState = ThermalState.NORMAL, fallbackThrottled = false,
                    poseCount = 1, confirmedMask = 1, hasAmbiguous = false, hasUnconfirmedCandidate = false
                )
            )
        )
        assertEquals(SessionState.COMPLETE, engine.state)

        val report = engine.lastReport!!
        assertEquals(RunStatus.COMPLETE, report.status)
        assertEquals(10_000L, report.activeDurationMs)
        assertEquals(3_000L, report.warmUpDurationMs)
        assertEquals(2L, report.counters.analyzed)
        assertEquals(1L, report.counters.warmUpInFlightExcluded)
        assertEquals(1L, report.counters.inFlightAtEnd)
        assertEquals(0.2, report.analyzedFps!!, 0.0001)
        assertEquals(50.0, report.latencyMs.meanMs!!, 0.001)
        assertEquals(1L, report.gapsOver600Ms) // 4960 - 4140 = 820 ms
        assertEquals(820L, report.maxInterResultGapMs)
        assertEquals(140L, report.timeToFirstConfirmedMs)
        assertEquals(1L, report.copyStats.regionFrames)
        assertEquals(1L, report.copyStats.fullFrames)
        assertEquals(10_000L, report.thermal.normalMs)

        // Stale event after completion is ignored.
        assertFalse(
            engine.onEvent(
                FieldTestEvent.Boundary(
                    runId = runId, timestampMs = 14_500L, counters = counters(20, 20),
                    thermalState = ThermalState.CRITICAL, fallbackThrottled = false, analyzerAvailable = true
                )
            )
        )
    }

    @Test fun timerCompletesWithNoFramesAndProducesEmptyRun() {
        val engine = makeEngine()
        val cfg = FieldTestConfig(durationMs = 7_500L, warmUpMs = 0L, preset = TestPreset.EMPTY_SCENE)
        engine.start(nowMs = 0L, newConfig = cfg, initialThermal = ThermalState.NORMAL)
        engine.tick(3_000L)
        assertEquals(SessionState.ACTIVE, engine.state)
        engine.tick(7_500L)
        assertEquals(SessionState.COMPLETE, engine.state)
        val report = engine.lastReport!!
        assertTrue(report.emptyRun)
        assertEquals(0.0, report.analyzedFps!!, 0.0001)
        assertNull(report.latencyMs.meanMs)
        assertNull(report.latencyMs.p95Ms)
        assertNull(report.recognition.completeMatchRate)
        assertNull(report.recognition.falseConfirmationRate)
        assertEquals(2, report.buckets.size)
        assertFalse(report.buckets[0].isPartial)
        assertTrue(report.buckets[1].isPartial)
        assertEquals(2_500L, report.buckets[1].durationMs)
    }

    @Test fun counterResetAndStaleRunIdAndOutOfOrderTimestamps() {
        val engine = makeEngine()
        val run1 = engine.start(nowMs = 0L, newConfig = FieldTestConfig(durationMs = 10_000L, warmUpMs = 0L), initialThermal = ThermalState.NORMAL)!!
        engine.onEvent(
            FieldTestEvent.Boundary(run1, 100L, counters(50, 40, skipThermal = 10), ThermalState.NORMAL, false, true)
        )
        // Counter reset (smaller values than previous)
        engine.onEvent(
            FieldTestEvent.Boundary(run1, 200L, counters(5, 4, skipThermal = 1), ThermalState.NORMAL, false, true)
        )
        // Duplicate timestamp & earlier timestamp should not corrupt state.
        engine.onEvent(
            FieldTestEvent.Analyzed(
                run1, 200L, 200L, counters(6, 5, skipThermal = 1), true,
                640, 360, 90, CopyKind.EMPTY, 0L, ThermalState.NORMAL, false, 0, 0, false, false
            )
        )
        // Wrong runId ignored.
        assertFalse(
            engine.onEvent(
                FieldTestEvent.Boundary(run1 + 99L, 500L, counters(999, 999), ThermalState.CRITICAL, true, true)
            )
        )
        val report = engine.stop(1_000L)!!
        assertEquals(RunStatus.INTERRUPTED, report.status)
        assertEquals(InterruptReason.USER_STOP, report.interruptReason)
        assertEquals(1L, report.counters.counterResets)
        assertEquals(ThermalState.NORMAL.ordinal, ThermalState.NORMAL.ordinal)
        assertEquals(1_000L, report.thermal.normalMs)
        assertEquals(0L, report.thermal.criticalMs)
    }

    @Test fun api26ThermalUnavailableKeptDistinctFromFallbackAndNormal() {
        val engine = makeEngine(apiLevel = 27, thermalApi = false, heapSamples = listOf(10_000_000L to 256_000_000L, 18_000_000L to 256_000_000L))
        val runId = engine.start(
            nowMs = 0L,
            newConfig = FieldTestConfig(durationMs = 10_000L, warmUpMs = 0L),
            initialThermal = ThermalState.UNAVAILABLE
        )!!
        engine.onEvent(
            FieldTestEvent.Boundary(runId, 2_000L, counters(10, 8, skipFallback = 2), ThermalState.UNAVAILABLE, true, true)
        )
        engine.tick(10_000L)
        val report = engine.lastReport!!
        assertFalse(report.thermal.measuredAvailable)
        assertEquals(10_000L, report.thermal.unavailableMs)
        assertEquals(0L, report.thermal.normalMs)
        assertEquals(8_000L, report.thermal.fallbackThrottledMs)
        assertEquals(18_000_000L, report.heap.peakUsedBytes)
        assertTrue(report.heap.sampleCount >= 2)
    }

    @Test fun independentHistogramPercentilesAndOverflow() {
        val hist = BoundedHistogram(scaleToMs = 1.0)
        // 1..20 exact integer values (all < 50 ms, bin width = 1).
        for (v in 1L..20L) hist.record(v)
        val snap = hist.snapshot()
        assertEquals(20L, snap.count)
        assertEquals(10.5, snap.meanMs!!, 0.001)
        assertEquals(10.0, snap.medianMs!!, 1.0)
        assertEquals(19.0, snap.p95Ms!!, 1.0)
        assertEquals(20.0, snap.maxMs!!, 0.001)
        assertEquals(1.0, snap.minMs!!, 0.001)
        assertFalse(snap.approximate)

        hist.record(6_500L)
        val overflowSnap = hist.snapshot()
        assertEquals(1L, overflowSnap.overflowCount)
        assertEquals(6_500.0, overflowSnap.maxMs!!, 0.001)
        assertTrue(overflowSnap.approximate)
    }

    @Test fun missingAnalyzerProducesNullFps() {
        val engine = makeEngine()
        engine.start(
            nowMs = 0L,
            newConfig = FieldTestConfig(durationMs = 5_000L, warmUpMs = 0L),
            analyzerInitiallyAvailable = false,
            initialThermal = ThermalState.NORMAL
        )
        engine.tick(5_000L)
        val report = engine.lastReport!!
        assertFalse(report.analyzerAvailable)
        assertNull(report.analyzedFps)
        assertNull(report.publishedFps)
    }

    @Test fun thirtyMinuteHighRateSimulationRemainsBoundedWithPartialFinalBucket() {
        val engine = makeEngine()
        // 30 minutes = 1_800_000 ms (360 buckets). Interrupt at 1_797_300 ms to test partial final bucket.
        val runId = engine.start(
            nowMs = 0L,
            newConfig = FieldTestConfig(
                durationMs = FIELD_TEST_MAX_DURATION_MS,
                warmUpMs = 5_000L,
                preset = TestPreset.PERF_ONLY
            ),
            initialThermal = ThermalState.NORMAL
        )!!
        val activeStart = 5_000L
        val endOffset = 1_797_300L
        var del = 0L
        var t = activeStart
        // ~15 fps = 26,959 frames simulated instantly with zero wall-clock sleep.
        while (t + 66L <= activeStart + endOffset) {
            del++
            val thermal = when {
                t - activeStart >= 1_200_000L -> ThermalState.MODERATE
                else -> ThermalState.NORMAL
            }
            engine.onEvent(
                FieldTestEvent.Analyzed(
                    runId = runId, startMs = t, endMs = t + 33L,
                    counters = counters(del, del), published = true,
                    frameWidth = 1280, frameHeight = 720, rotationDegrees = 0,
                    copyKind = CopyKind.REGIONS, copiedPixels = 15_000L,
                    thermalState = thermal, fallbackThrottled = false,
                    poseCount = 1, confirmedMask = 1, hasAmbiguous = false, hasUnconfirmedCandidate = false
                )
            )
            t += 66L
        }
        val report = engine.interrupt(InterruptReason.THERMAL_STOP, activeStart + endOffset)!!
        assertEquals(360, report.buckets.size)
        assertTrue(report.buckets.last().isPartial)
        assertEquals(2_300L, report.buckets.last().durationMs)
        assertEquals(del, report.counters.analyzed)
        assertEquals(endOffset, report.thermal.normalMs + report.thermal.moderateMs + report.thermal.severeMs + report.thermal.criticalMs + report.thermal.unavailableMs)
        assertEquals(del * 1000.0 / endOffset, report.analyzedFps!!, 0.001)
    }

    @Test fun cancelResetAndRetryBehavior() {
        val engine = makeEngine()
        val r1 = engine.start(0L, FieldTestConfig(durationMs = 5_000L, warmUpMs = 0L))!!
        assertTrue(engine.cancel())
        assertEquals(SessionState.IDLE, engine.state)
        val r2 = engine.retry(10_000L)!!
        assertTrue(r2 > r1)
        assertEquals(SessionState.ACTIVE, engine.state)
        engine.tick(15_000L)
        assertEquals(SessionState.COMPLETE, engine.state)
        engine.reset()
        assertEquals(SessionState.IDLE, engine.state)
        assertNull(engine.lastReport)
    }
}
