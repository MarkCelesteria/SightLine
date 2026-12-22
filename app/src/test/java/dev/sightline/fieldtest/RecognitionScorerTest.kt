package dev.sightline.fieldtest

import dev.sightline.game.ScanMode
import org.junit.Assert.*
import org.junit.Test

class RecognitionScorerTest {
    @Test fun emptySceneDistinguishesAnalyzedEmptyFromFalseConfirmation() {
        val scorer = RecognitionScorer(ScanMode.STANDARD, TestPreset.EMPTY_SCENE, emptySet())
        scorer.reset(0L)
        // Zero observations must yield null rates, never 100%.
        val empty = scorer.snapshot()
        assertNull(empty.completeMatchRate)
        assertNull(empty.falseConfirmationRate)

        scorer.recordFrame(100L, poseCount = 0, confirmedMask = 0, hasAmbiguous = false, hasUnconfirmedCandidate = false)
        scorer.recordFrame(200L, poseCount = 0, confirmedMask = 0, hasAmbiguous = false, hasUnconfirmedCandidate = false)
        scorer.recordFrame(300L, poseCount = 1, confirmedMask = 1 shl 2, hasAmbiguous = false, hasUnconfirmedCandidate = false)
        scorer.finish(400L)

        val snap = scorer.snapshot()
        assertEquals(3L, snap.scoredFrames)
        assertEquals(2L, snap.analyzedEmptySceneFrames)
        assertEquals(2L, snap.noPoseFrames)
        assertEquals(2L, snap.completeMatchFrames)
        assertEquals(1L, snap.falseConfirmationFrames)
        assertEquals(2.0 / 3.0, snap.completeMatchRate!!, 0.0001)
        assertEquals(1.0 / 3.0, snap.falseConfirmationRate!!, 0.0001)
        assertEquals(100L, snap.unconfirmedDurationMs) // 300 -> 400
    }

    @Test fun twoPlayerDistinctIdsNotConfusedWithDuplicate() {
        val scorer = RecognitionScorer(ScanMode.COMPETITIVE, TestPreset.TWO_PLAYER, setOf(0, 3))
        scorer.reset(0L)
        // Both expected IDs confirmed simultaneously: complete match, zero ambiguous.
        scorer.recordFrame(100L, 2, (1 shl 0) or (1 shl 3), hasAmbiguous = false, hasUnconfirmedCandidate = false)
        // Only one confirmed: missed 1 expected.
        scorer.recordFrame(200L, 2, 1 shl 0, hasAmbiguous = false, hasUnconfirmedCandidate = true)
        // Wrong ID plus expected ID: missed 1, unexpected 1.
        scorer.recordFrame(300L, 2, (1 shl 0) or (1 shl 5), hasAmbiguous = false, hasUnconfirmedCandidate = false)
        // Duplicate ID conflict.
        scorer.recordFrame(400L, 2, 0, hasAmbiguous = true, hasUnconfirmedCandidate = true)
        scorer.finish(500L)

        val snap = scorer.snapshot()
        assertEquals(listOf("RED", "GREEN"), snap.expectedLabels)
        assertEquals(4L, snap.scoredFrames)
        assertEquals(1L, snap.completeMatchFrames)
        assertEquals(3L, snap.framesWithMissedExpected)
        assertEquals(4L, snap.missedExpectedIdCount) // 1 + 1 + 2
        assertEquals(1L, snap.framesWithUnexpected)
        assertEquals(1L, snap.unexpectedIdCount)
        assertEquals(1L, snap.ambiguousFrames)
        assertEquals(0.25, snap.completeMatchRate!!, 0.0001)
    }

    @Test fun casualUsesOneBasedPlayerLabelsAndHandlesNoConfirmationPreset() {
        val single = RecognitionScorer(ScanMode.CASUAL, TestPreset.SINGLE_EXPECTED, setOf(0))
        single.reset(0L)
        assertEquals(listOf("P1"), single.snapshot().expectedLabels)

        val noConfirm = RecognitionScorer(ScanMode.CASUAL, TestPreset.NO_CONFIRMATION, emptySet())
        noConfirm.reset(0L)
        noConfirm.recordFrame(100L, 1, 0, hasAmbiguous = true, hasUnconfirmedCandidate = true)
        noConfirm.recordFrame(200L, 1, 1 shl 1, hasAmbiguous = false, hasUnconfirmedCandidate = false)
        noConfirm.finish(250L)

        val snap = noConfirm.snapshot()
        assertEquals(2L, snap.scoredFrames)
        assertEquals(1L, snap.completeMatchFrames)
        assertEquals(1L, snap.falseConfirmationFrames)
        assertEquals(1L, snap.ambiguousFrames)
    }

    @Test fun perfOnlyNeverScoresIdentities() {
        val scorer = RecognitionScorer(ScanMode.STANDARD, TestPreset.PERF_ONLY, emptySet())
        scorer.reset(0L)
        scorer.recordFrame(100L, 0, 1, hasAmbiguous = true, hasUnconfirmedCandidate = true)
        val snap = scorer.snapshot()
        assertEquals(0L, snap.scoredFrames)
        assertEquals(1L, snap.noPoseFrames)
        assertNull(snap.completeMatchRate)
        assertNull(snap.falseConfirmationRate)
    }
}
