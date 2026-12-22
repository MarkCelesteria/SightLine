package dev.sightline.fieldtest

import dev.sightline.game.ScanMode
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.Locale

class FieldTestJsonTest {
    private fun sampleReport(
        runId: Long = 1L,
        mode: ScanMode = ScanMode.COMPETITIVE,
        preset: TestPreset = TestPreset.SINGLE_EXPECTED,
        durationMs: Long = 15_000L,
        warmUpMs: Long = 3_000L,
        deviceModel: String = "Pixel 7",
        nonFiniteTest: Boolean = false
    ): FieldTestReport {
        val engine = FieldTestEngine(
            runIds = java.util.concurrent.atomic.AtomicLong(runId - 1),
            metadataProvider = { id, epoch ->
                ReportMetadata(
                    schemaVersion = FIELD_TEST_SCHEMA_VERSION,
                    runId = id,
                    appVersionName = "0.1.4",
                    appVersionCode = 4,
                    androidApiLevel = 34,
                    deviceModel = deviceModel,
                    manufacturer = "Google",
                    isEmulator = false,
                    createdEpochMs = epoch,
                    thermalApiAvailable = true,
                    targetAnalysisSize = "1280x720"
                )
            },
            epochMsProvider = { 1_766_415_600_000L },
            heapReader = { 24_000_000L to 256_000_000L }
        )
        val cfg = FieldTestConfig(
            mode = mode,
            preset = preset,
            durationMs = durationMs,
            warmUpMs = warmUpMs,
            expectedIds = if (preset.expectsIds) setOf(0) else emptySet(),
            manualContext = ManualContext(DistanceBand.MID_2_4M, LightingBand.BRIGHT_INDOOR, BandsVisible.HEAD_AND_WRISTS)
        )
        val activeRun = engine.start(0L, cfg, analyzerInitiallyAvailable = true, initialThermal = ThermalState.NORMAL)!!
        engine.onEvent(
            FieldTestEvent.Boundary(
                activeRun, warmUpMs,
                CounterSnapshot(5, 5, 5, 0, 0, 0, 0, 0),
                ThermalState.NORMAL, false, true
            )
        )
        var t = warmUpMs
        var seq = 5L
        while (t + 500L <= warmUpMs + durationMs) {
            seq++
            val end = t + 42L
            engine.onEvent(
                FieldTestEvent.Analyzed(
                    runId = activeRun,
                    startMs = t,
                    endMs = end,
                    counters = CounterSnapshot(seq, seq, seq, 0, 0, 0, 0, 0),
                    published = true,
                    frameWidth = 1280,
                    frameHeight = 720,
                    rotationDegrees = 0,
                    copyKind = CopyKind.REGIONS,
                    copiedPixels = 18_000L,
                    thermalState = ThermalState.NORMAL,
                    fallbackThrottled = false,
                    poseCount = 1,
                    confirmedMask = 1,
                    hasAmbiguous = false,
                    hasUnconfirmedCandidate = false,
                    stageConvertUs = 3_000L,
                    stageRotateUs = 0L,
                    stageInferenceUs = 32_000L,
                    stageCopyUs = 1_200L,
                    stageMatchUs = 250L,
                    stageMapUs = 150L
                )
            )
            t += 500L
        }
        engine.tick(warmUpMs + durationMs)
        val report = engine.lastReport!!
        return if (nonFiniteTest) {
            report.copy(
                analyzedFps = Double.NaN,
                publishedFps = Double.POSITIVE_INFINITY,
                latencyMs = report.latencyMs.copy(meanMs = Double.NEGATIVE_INFINITY)
            )
        } else report
    }

    @Test fun jsonIsLocaleIndependentAndEscapesSpecialCharsAndNonFinite() {
        val original = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            val report = sampleReport(
                deviceModel = "Model \"X\" \\ \n\t<script>alert(1)</script>\u2028",
                nonFiniteTest = true
            )
            val json = FieldTestJson.serialize(report)
            assertTrue(json.contains("\"analyzedFps\": null"))
            assertTrue(json.contains("\"publishedFps\": null"))
            assertTrue(json.contains("\"meanMs\": null"))
            assertFalse(json.contains("NaN"))
            assertFalse(json.contains("Infinity"))
            assertTrue(json.contains("Model \\\"X\\\" \\\\ \\n\\t<script>alert(1)</script>\\u2028"))
            // Verify decimal dot even under German locale.
            assertTrue(json.contains("\"medianMs\": 42"))
            assertFalse(json.contains(",0"))
        } finally {
            Locale.setDefault(original)
        }
    }

    @Test fun goldenFixtureMatchesKotlinSerializerExactly() {
        val report = sampleReport(runId = 1L)
        val json = FieldTestJson.serialize(report)
        val fixture = listOf(
            File("tools/fieldtest/fixtures/golden_normal.json"),
            File("../tools/fieldtest/fixtures/golden_normal.json")
        ).firstOrNull { it.exists() }
        assertNotNull("Expected shared golden fixture golden_normal.json", fixture)
        assertEquals(fixture!!.readText(Charsets.UTF_8).replace("\r\n", "\n"), json)
    }

    @Test fun comparisonFlagsIncompatibilitiesAndHandlesZeroBaseline() {
        val base = sampleReport(runId = 1L, mode = ScanMode.STANDARD, preset = TestPreset.EMPTY_SCENE)
            .copy(gapsOver600Ms = 0L)
        val target = sampleReport(runId = 2L, mode = ScanMode.COMPETITIVE, preset = TestPreset.SINGLE_EXPECTED)
            .copy(gapsOver600Ms = 3L)
        val cmp = FieldTestComparison.compare(base, target)
        assertFalse(cmp.compatible)
        assertTrue(cmp.warnings.any { it.contains("mode", ignoreCase = true) })
        assertTrue(cmp.warnings.any { it.contains("preset", ignoreCase = true) })
        val gapDelta = cmp.deltas.first { it.label == "Gaps > 600 ms" }
        assertEquals(3.0, gapDelta.signedDelta!!, 0.0001)
        assertTrue(gapDelta.note!!.contains("Zero baseline"))
    }
}
