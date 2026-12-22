package dev.sightline.fieldtest

import dev.sightline.game.ScanMode

/**
 * Pure-Kotlin guided recognition evaluator comparing published confirmed ID sets
 * against a tester-declared expectation.
 *
 * This is NOT a verified ground-truth accuracy metric; it only compares live app
 * output against manual expectations declared by the operator.
 */
class RecognitionScorer(
    private val mode: ScanMode,
    private val preset: TestPreset,
    expectedIds: Set<Int>
) {
    private val expectedMask: Int = expectedIds.fold(0) { acc, id ->
        if (id in 0..7) acc or (1 shl id) else acc
    }
    private val expectedLabels: List<String> = (0..7)
        .filter { (expectedMask and (1 shl it)) != 0 }
        .map { FieldTestConfig.formatId(mode, it) }

    private var scoredFrames = 0L
    private var analyzedEmptySceneFrames = 0L
    private var noPoseFrames = 0L
    private var completeMatchFrames = 0L
    private var framesWithMissedExpected = 0L
    private var missedExpectedIdCount = 0L
    private var framesWithUnexpected = 0L
    private var unexpectedIdCount = 0L
    private var falseConfirmationFrames = 0L
    private var ambiguousFrames = 0L
    private var unconfirmedPoseFrames = 0L
    private var unconfirmedDurationMs = 0L

    private var lastStateTimestampMs: Long? = null
    private var lastWasUnconfirmed = false

    fun reset(startMs: Long? = null) {
        scoredFrames = 0L
        analyzedEmptySceneFrames = 0L
        noPoseFrames = 0L
        completeMatchFrames = 0L
        framesWithMissedExpected = 0L
        missedExpectedIdCount = 0L
        framesWithUnexpected = 0L
        unexpectedIdCount = 0L
        falseConfirmationFrames = 0L
        ambiguousFrames = 0L
        unconfirmedPoseFrames = 0L
        unconfirmedDurationMs = 0L
        lastStateTimestampMs = startMs
        lastWasUnconfirmed = expectedMask != 0
    }

    fun recordFrame(
        timestampMs: Long,
        poseCount: Int,
        confirmedMask: Int,
        hasAmbiguous: Boolean,
        hasUnconfirmedCandidate: Boolean
    ) {
        if (preset == TestPreset.PERF_ONLY) {
            if (poseCount == 0) noPoseFrames++
            return
        }
        val cleanMask = confirmedMask and 0xFF
        val isEmptyExpected = expectedMask == 0

        advanceDuration(timestampMs)

        scoredFrames++
        if (poseCount == 0) {
            noPoseFrames++
            if (isEmptyExpected) analyzedEmptySceneFrames++
        }
        if (hasAmbiguous) ambiguousFrames++
        if (poseCount > 0 && cleanMask == 0 && (hasUnconfirmedCandidate || !hasAmbiguous)) {
            unconfirmedPoseFrames++
        }

        val missedMask = expectedMask and cleanMask.inv()
        val unexpectedMask = cleanMask and expectedMask.inv()
        val missedCount = Integer.bitCount(missedMask)
        val unexpectedCount = Integer.bitCount(unexpectedMask)

        if (missedCount == 0 && unexpectedCount == 0) {
            completeMatchFrames++
        }
        if (missedCount > 0) {
            framesWithMissedExpected++
            missedExpectedIdCount += missedCount
        }
        if (unexpectedCount > 0) {
            framesWithUnexpected++
            unexpectedIdCount += unexpectedCount
            if (isEmptyExpected) falseConfirmationFrames++
        }

        lastWasUnconfirmed = if (isEmptyExpected) {
            cleanMask != 0
        } else {
            missedCount > 0 || unexpectedCount > 0
        }
        lastStateTimestampMs = maxOf(lastStateTimestampMs ?: timestampMs, timestampMs)
    }

    fun finish(endMs: Long) {
        if (preset == TestPreset.PERF_ONLY) return
        advanceDuration(endMs)
    }

    private fun advanceDuration(nowMs: Long) {
        val prev = lastStateTimestampMs
        if (prev != null && nowMs > prev && lastWasUnconfirmed) {
            unconfirmedDurationMs += (nowMs - prev)
        }
        if (prev == null || nowMs > prev) {
            lastStateTimestampMs = nowMs
        }
    }

    fun snapshot(): RecognitionSummary {
        val denom = if (preset == TestPreset.PERF_ONLY || scoredFrames == 0L) null else scoredFrames.toDouble()
        val isEmptyPreset = preset == TestPreset.EMPTY_SCENE || preset == TestPreset.NO_CONFIRMATION
        return RecognitionSummary(
            preset = preset,
            expectedLabels = expectedLabels,
            scoredFrames = scoredFrames,
            analyzedEmptySceneFrames = analyzedEmptySceneFrames,
            noPoseFrames = noPoseFrames,
            completeMatchFrames = completeMatchFrames,
            framesWithMissedExpected = framesWithMissedExpected,
            missedExpectedIdCount = missedExpectedIdCount,
            framesWithUnexpected = framesWithUnexpected,
            unexpectedIdCount = unexpectedIdCount,
            falseConfirmationFrames = falseConfirmationFrames,
            ambiguousFrames = ambiguousFrames,
            unconfirmedPoseFrames = unconfirmedPoseFrames,
            unconfirmedDurationMs = unconfirmedDurationMs,
            completeMatchRate = denom?.let { completeMatchFrames / it },
            falseConfirmationRate = if (isEmptyPreset && denom != null) falseConfirmationFrames / denom else null,
            ambiguousRate = denom?.let { ambiguousFrames / it },
            missedFrameRate = if (!isEmptyPreset && denom != null) framesWithMissedExpected / denom else null,
            unexpectedFrameRate = denom?.let { framesWithUnexpected / it }
        )
    }

    companion object {
        fun maskToLabels(mode: ScanMode, mask: Int): List<String> =
            (0..7)
                .filter { (mask and (1 shl it)) != 0 }
                .map { FieldTestConfig.formatId(mode, it) }
    }
}
