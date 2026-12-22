package dev.sightline.fieldtest

import dev.sightline.game.Band
import dev.sightline.game.ScanMode
import dev.sightline.vision.ThermalLevel

const val FIELD_TEST_SCHEMA_VERSION = "1.0"
const val FIELD_TEST_BUCKET_MS = 5_000L
const val FIELD_TEST_MAX_DURATION_MS = 30L * 60L * 1_000L
const val FIELD_TEST_MAX_BUCKETS = (FIELD_TEST_MAX_DURATION_MS / FIELD_TEST_BUCKET_MS).toInt()
const val FIELD_TEST_GAP_THRESHOLD_MS = 600L

enum class SessionState {
    IDLE,
    SETUP,
    WARM_UP,
    ACTIVE,
    COMPLETE,
    INTERRUPTED
}

enum class RunStatus {
    COMPLETE,
    INTERRUPTED
}

enum class InterruptReason {
    USER_STOP,
    USER_DISCARD,
    APP_BACKGROUNDED,
    MODE_CHANGED,
    GALLERY_CHANGED,
    CONFIG_CHANGED,
    ACTIVITY_DESTROYED,
    MODEL_ERROR,
    CAMERA_ERROR,
    PERMISSION_LOST,
    THERMAL_STOP
}

enum class RunDuration(val label: String, val durationMs: Long, val defaultWarmUpMs: Long) {
    SHORT_30S("30 s", 30_000L, 3_000L),
    MEDIUM_2M("2 min", 120_000L, 5_000L),
    LONG_30M("30 min", 1_800_000L, 5_000L)
}

enum class TestPreset(
    val title: String,
    val shortDescription: String,
    val testerPrompt: String,
    val expectsIds: Boolean,
    val requiredIdCount: Int
) {
    PERF_ONLY(
        title = "Performance only",
        shortDescription = "Measure FPS, latency, copies and heat without expected IDs.",
        testerPrompt = "Keep normal movement in view. No identity scoring is applied.",
        expectsIds = false,
        requiredIdCount = 0
    ),
    EMPTY_SCENE(
        title = "Empty scene",
        shortDescription = "No players in view; checks for false confirmations.",
        testerPrompt = "Aim at the empty background. Any confirmed ID counts as a false confirmation.",
        expectsIds = false,
        requiredIdCount = 0
    ),
    SINGLE_EXPECTED(
        title = "One player",
        shortDescription = "Expect one specific band or enrolled outfit.",
        testerPrompt = "Show the selected player, then try occlusion, side changes, and re-entry.",
        expectsIds = true,
        requiredIdCount = 1
    ),
    NO_CONFIRMATION(
        title = "No confirmation",
        shortDescription = "Ambiguous or covered target; no ID should confirm.",
        testerPrompt = "Try a covered band, duplicate colors, or conflicting wrist/head colors.",
        expectsIds = false,
        requiredIdCount = 0
    ),
    TWO_PLAYER(
        title = "Two players",
        shortDescription = "Two distinct players visible with different expected IDs.",
        testerPrompt = "Keep both players in frame. Try crossing, occlusion, and re-entry.",
        expectsIds = true,
        requiredIdCount = 2
    )
}

enum class ThermalState {
    NORMAL,
    MODERATE,
    SEVERE,
    CRITICAL,
    UNAVAILABLE;

    companion object {
        fun fromLevel(level: ThermalLevel?, measured: Boolean): ThermalState =
            if (!measured || level == null) {
                UNAVAILABLE
            } else {
                when (level) {
                    ThermalLevel.NORMAL -> NORMAL
                    ThermalLevel.MODERATE -> MODERATE
                    ThermalLevel.SEVERE -> SEVERE
                    ThermalLevel.CRITICAL -> CRITICAL
                }
            }
    }
}

enum class CopyKind {
    NONE,
    EMPTY,
    REGIONS,
    FULL_FRAME
}

enum class DistanceBand(val label: String) {
    UNSPECIFIED("Unspecified"),
    NEAR_1_2M("1-2 m"),
    MID_2_4M("2-4 m"),
    FAR_4_6M("4-6 m"),
    VERY_FAR_6M_PLUS("6+ m")
}

enum class LightingBand(val label: String) {
    UNSPECIFIED("Unspecified"),
    BRIGHT_INDOOR("Bright indoor"),
    DIM_INDOOR("Dim indoor"),
    DAYLIGHT("Daylight"),
    SHADE_OUTDOOR("Outdoor shade"),
    MIXED("Mixed / backlight")
}

enum class BandsVisible(val label: String) {
    UNSPECIFIED("Unspecified"),
    NONE("None"),
    HEAD_ONLY("Head only"),
    HEAD_AND_WRISTS("Head + wrists"),
    BOTH_WRISTS("Both wrists"),
    ONE_WRIST("One wrist"),
    FULL_OUTFIT("Full outfit (Casual)")
}

data class ManualContext(
    val distance: DistanceBand = DistanceBand.UNSPECIFIED,
    val lighting: LightingBand = LightingBand.UNSPECIFIED,
    val visibleBands: BandsVisible = BandsVisible.UNSPECIFIED
)

data class FieldTestConfig(
    val mode: ScanMode = ScanMode.COMPETITIVE,
    val preset: TestPreset = TestPreset.SINGLE_EXPECTED,
    val durationMs: Long = RunDuration.SHORT_30S.durationMs,
    val warmUpMs: Long = RunDuration.SHORT_30S.defaultWarmUpMs,
    val expectedIds: Set<Int> = setOf(0),
    val enrolledOutfitCount: Int = 0,
    val manualContext: ManualContext = ManualContext(),
    val bucketMs: Long = FIELD_TEST_BUCKET_MS
) {
    fun normalized(): FieldTestConfig {
        val safeDuration = durationMs.coerceIn(1_000L, FIELD_TEST_MAX_DURATION_MS)
        val safeWarmUp = warmUpMs.coerceIn(0L, 60_000L)
        // Every millisecond must fit in the bounded bucket array, even on custom runs.
        val minBucket = (safeDuration + FIELD_TEST_MAX_BUCKETS - 1) / FIELD_TEST_MAX_BUCKETS
        val safeBucket = bucketMs.coerceIn(maxOf(1_000L, minBucket), FIELD_TEST_MAX_DURATION_MS)
        val available = if (mode == ScanMode.CASUAL) enrolledOutfitCount.coerceIn(0, 8) else 8
        // Keep selection order so a third tap replaces the oldest selection.
        val validIds = expectedIds.filter { it in 0 until available }
        val safeIds = when (preset) {
            TestPreset.PERF_ONLY, TestPreset.EMPTY_SCENE, TestPreset.NO_CONFIRMATION -> emptySet()
            TestPreset.SINGLE_EXPECTED -> validIds.take(1).toSet().ifEmpty { setOf(0) }
            TestPreset.TWO_PLAYER -> {
                if (validIds.size >= 2) validIds.take(2).toSet()
                else if (validIds.size == 1) {
                    val first = validIds.first()
                    setOf(first, if (first == 0) 1 else 0)
                } else setOf(0, 1)
            }
        }
        return copy(
            durationMs = safeDuration,
            warmUpMs = safeWarmUp,
            expectedIds = safeIds,
            enrolledOutfitCount = enrolledOutfitCount.coerceIn(0, 8),
            bucketMs = safeBucket
        )
    }

    companion object {
        fun formatId(mode: ScanMode, id: Int): String =
            if (mode == ScanMode.CASUAL) {
                "P${id + 1}"
            } else {
                Band.entries.getOrNull(id)?.name ?: "ID$id"
            }
    }
}

data class CounterSnapshot(
    val delivered: Long,
    val analyzed: Long,
    val published: Long,
    val skippedNotReady: Long,
    val skippedNonMonotonic: Long,
    val skippedThermal: Long,
    val skippedFallback: Long,
    val skippedInvalidTransform: Long
) {
    fun knownSkipped(): Long =
        skippedNotReady + skippedNonMonotonic + skippedThermal + skippedFallback + skippedInvalidTransform
}

sealed interface FieldTestEvent {
    val runId: Long
    val timestampMs: Long

    /** Exact worker-side counter/thermal snapshot without a new analyzed frame. */
    data class Boundary(
        override val runId: Long,
        override val timestampMs: Long,
        val counters: CounterSnapshot,
        val thermalState: ThermalState,
        val fallbackThrottled: Boolean,
        val analyzerAvailable: Boolean,
        val modelError: Boolean = false
    ) : FieldTestEvent

    /** Skipped or aborted frame reported from the analysis worker. */
    data class Skipped(
        override val runId: Long,
        override val timestampMs: Long,
        val counters: CounterSnapshot,
        val thermalState: ThermalState,
        val fallbackThrottled: Boolean
    ) : FieldTestEvent

    /** Analyzed (and optionally published) frame sample emitted from the analysis worker. */
    data class Analyzed(
        override val runId: Long,
        val startMs: Long,
        val endMs: Long,
        val counters: CounterSnapshot,
        val published: Boolean,
        val frameWidth: Int,
        val frameHeight: Int,
        val rotationDegrees: Int,
        val copyKind: CopyKind,
        val copiedPixels: Long,
        val thermalState: ThermalState,
        val fallbackThrottled: Boolean,
        val poseCount: Int,
        val confirmedMask: Int,
        val hasAmbiguous: Boolean,
        val hasUnconfirmedCandidate: Boolean,
        val stageConvertUs: Long = -1L,
        val stageRotateUs: Long = -1L,
        val stageInferenceUs: Long = -1L,
        val stageCopyUs: Long = -1L,
        val stageMatchUs: Long = -1L,
        val stageMapUs: Long = -1L
    ) : FieldTestEvent {
        override val timestampMs: Long get() = endMs
    }
}

data class DurationStats(
    val count: Long,
    val meanMs: Double?,
    val medianMs: Double?,
    val p95Ms: Double?,
    val maxMs: Double?,
    val minMs: Double?,
    val overflowCount: Long,
    val approximate: Boolean = true
)

data class StageStats(
    val convertUs: DurationStats,
    val rotateUs: DurationStats,
    val inferenceUs: DurationStats,
    val copyUs: DurationStats,
    val matchUs: DurationStats,
    val mapUs: DurationStats
)

data class CounterDeltas(
    val delivered: Long,
    val analyzed: Long,
    val published: Long,
    val skippedNotReady: Long,
    val skippedNonMonotonic: Long,
    val skippedThermal: Long,
    val skippedFallback: Long,
    val skippedInvalidTransform: Long,
    val unclassified: Long,
    val counterResets: Long,
    val droppedTelemetryEvents: Long,
    val warmUpInFlightExcluded: Long,
    val inFlightAtEnd: Long
)

data class CopyStats(
    val emptyFrames: Long,
    val regionFrames: Long,
    val fullFrames: Long,
    val totalCopiedPixels: Long,
    val avgCopiedPixelsPerAnalyzed: Double?,
    val emptyRatio: Double?,
    val regionRatio: Double?,
    val fullFrameRatio: Double?
)

data class ThermalDurationsMs(
    val normalMs: Long,
    val moderateMs: Long,
    val severeMs: Long,
    val criticalMs: Long,
    val unavailableMs: Long,
    val fallbackThrottledMs: Long,
    val measuredAvailable: Boolean,
    val transitions: Int
)

data class HeapStats(
    val startUsedBytes: Long?,
    val endUsedBytes: Long?,
    val peakUsedBytes: Long?,
    val maxHeapBytes: Long?,
    val sampleCount: Int
)

data class FrameGeometry(
    val width: Int?,
    val height: Int?,
    val rotationDegrees: Int?,
    val dimensionChanges: Int,
    val rotationChanges: Int
)

data class RecognitionSummary(
    val preset: TestPreset,
    val expectedLabels: List<String>,
    val scoredFrames: Long,
    val analyzedEmptySceneFrames: Long,
    val noPoseFrames: Long,
    val completeMatchFrames: Long,
    val framesWithMissedExpected: Long,
    val missedExpectedIdCount: Long,
    val framesWithUnexpected: Long,
    val unexpectedIdCount: Long,
    val falseConfirmationFrames: Long,
    val ambiguousFrames: Long,
    val unconfirmedPoseFrames: Long,
    val unconfirmedDurationMs: Long,
    val completeMatchRate: Double?,
    val falseConfirmationRate: Double?,
    val ambiguousRate: Double?,
    val missedFrameRate: Double?,
    val unexpectedFrameRate: Double?
)

data class TimeBucket(
    val index: Int,
    val startOffsetMs: Long,
    val endOffsetMs: Long,
    val durationMs: Long,
    val isPartial: Boolean,
    val delivered: Long,
    val analyzed: Long,
    val published: Long,
    val skipped: Long,
    val analyzedFps: Double?,
    val publishedFps: Double?,
    val meanLatencyMs: Double?,
    val maxLatencyMs: Double?,
    val p95LatencyMs: Double?,
    val gapsOver600Ms: Long,
    val dominantThermal: ThermalState,
    val fallbackThrottled: Boolean,
    val fullFrameRatio: Double?,
    val heapUsedBytes: Long?
)

data class ReportMetadata(
    val schemaVersion: String = FIELD_TEST_SCHEMA_VERSION,
    val runId: Long,
    val appVersionName: String,
    val appVersionCode: Int,
    val androidApiLevel: Int,
    val deviceModel: String,
    val manufacturer: String,
    val isEmulator: Boolean,
    val createdEpochMs: Long,
    val thermalApiAvailable: Boolean,
    val targetAnalysisSize: String
)

data class FieldTestReport(
    val metadata: ReportMetadata,
    val config: FieldTestConfig,
    val status: RunStatus,
    val interruptReason: InterruptReason?,
    val analyzerAvailable: Boolean,
    val emptyRun: Boolean,
    val activeDurationMs: Long,
    val warmUpDurationMs: Long,
    val analyzedFps: Double?,
    val publishedFps: Double?,
    val counters: CounterDeltas,
    val latencyMs: DurationStats,
    val gapsOver600Ms: Long,
    val maxInterResultGapMs: Long?,
    val timeToFirstConfirmedMs: Long?,
    val geometry: FrameGeometry,
    val copyStats: CopyStats,
    val stageStats: StageStats?,
    val thermal: ThermalDurationsMs,
    val heap: HeapStats,
    val recognition: RecognitionSummary,
    val buckets: List<TimeBucket>,
    val caveats: List<String>
)

data class FieldTestUiState(
    val sessionState: SessionState = SessionState.IDLE,
    val config: FieldTestConfig = FieldTestConfig(),
    val activeRunId: Long = 0L,
    val remainingMs: Long = 0L,
    val elapsedMs: Long = 0L,
    val analyzedCount: Long = 0L,
    val publishedCount: Long = 0L,
    val liveAnalyzedFps: Double? = null,
    val liveLastLatencyMs: Long? = null,
    val liveConfirmedLabels: List<String> = emptyList(),
    val liveThermalState: ThermalState = ThermalState.UNAVAILABLE,
    val liveFallbackThrottled: Boolean = false,
    val thermalWarning: String? = null,
    val lastReport: FieldTestReport? = null,
    val savedReports: List<FieldTestReport> = emptyList(),
    val compareBaselineRunId: Long? = null,
    val compareTargetRunId: Long? = null,
    val exportMessage: String? = null,
    val exportInProgress: Boolean = false,
    val errorNote: String? = null
)
