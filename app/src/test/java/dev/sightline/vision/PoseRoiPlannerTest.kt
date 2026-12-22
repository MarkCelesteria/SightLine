package dev.sightline.vision

import dev.sightline.game.Band
import dev.sightline.game.IdentityGate
import dev.sightline.game.Outfit
import dev.sightline.game.Pixels
import dev.sightline.game.Point
import dev.sightline.game.Pose
import org.junit.Assert.*
import org.junit.Test

class PoseRoiPlannerTest {
    private val width = 720
    private val height = 1280

    private fun sampleJoints(cx: Float = 360f, cy: Float = 400f): MutableList<Point?> =
        MutableList<Point?>(33) { null }.apply {
            this[2] = Point(cx - 16f, cy - 60f)
            this[5] = Point(cx + 16f, cy - 60f)
            this[11] = Point(cx - 50f, cy)
            this[12] = Point(cx + 50f, cy)
            this[13] = Point(cx - 90f, cy + 75f)
            this[14] = Point(cx + 90f, cy + 75f)
            this[15] = Point(cx - 95f, cy + 145f)
            this[16] = Point(cx + 95f, cy + 145f)
            this[23] = Point(cx - 35f, cy + 160f)
            this[24] = Point(cx + 35f, cy + 160f)
            this[25] = Point(cx - 35f, cy + 280f)
            this[26] = Point(cx + 35f, cy + 280f)
        }

    private fun paint(pixels: Pixels, cx: Int, cy: Int, rx: Int, ry: Int, color: Int) {
        for (y in (cy - ry).coerceAtLeast(0)..(cy + ry).coerceAtMost(pixels.height - 1)) {
            for (x in (cx - rx).coerceAtLeast(0)..(cx + rx).coerceAtMost(pixels.width - 1)) {
                pixels.data[y * pixels.width + x] = color
            }
        }
    }

    private fun copyPlannedRegions(
        source: Pixels,
        plan: PoseRoiPlanner.CopyPlan,
        poisonColor: Int
    ): Pixels {
        val cache = FramePixels()
        cache.load(PoseRoiPlanner.CopyPlan.FullFrame, source.width, source.height) { data, _, _, _, _, _ ->
            data.fill(poisonColor)
        }
        return cache.load(plan, source.width, source.height) { data, offset, x, y, w, h ->
            for (row in 0 until h) {
                System.arraycopy(source.data, (y + row) * source.width + x, data, offset + row * source.width, w)
            }
        }
    }

    @Test fun emptyPlanAfterRotationCannotReadPreviousFrame() {
        val cache = FramePixels()
        cache.load(PoseRoiPlanner.CopyPlan.FullFrame, 400, 200) { data, _, _, _, _, _ ->
            data.fill(Band.RED.rgb)
        }
        // The head sample would be outside the new width but inside the old one.
        val joints = sampleJoints(cx = 200f, cy = 160f)
        joints[2] = Point(200f, 100f)
        joints[5] = Point(200f, 100f)
        joints[11] = Point(0f, 160f)
        joints[12] = Point(0f, 160f)
        joints[23] = Point(0f, 260f)
        joints[24] = Point(0f, 260f)
        val plan = PoseRoiPlanner.plan(listOf(joints), 200, 400, false, false)
        assertSame(PoseRoiPlanner.CopyPlan.Empty, plan)
        val pixels = cache.load(plan, 200, 400) { _, _, _, _, _, _ -> fail("Unexpected pixel read") }
        assertNull(Pose(joints).bands(pixels, false)!!.id)
    }

    @Test fun emptyPosesProduceEmptyCopyPlan() {
        val plan = PoseRoiPlanner.plan(emptyList(), width, height, includeWrists = true, casualMode = false)
        assertSame(PoseRoiPlanner.CopyPlan.Empty, plan)
    }

    @Test fun orangePlayerBesideUnbandedPersonKeepsTheirId() {
        val joints = listOf(sampleJoints(180f), sampleJoints(540f))
        val source = Pixels(width, height)
        source.data.fill(0x5e3522)
        paint(source, 180, 321, 30, 22, Band.ORANGE.rgb)
        val plan = PoseRoiPlanner.plan(joints, width, height, includeWrists = true, casualMode = false)
        assertTrue(plan is PoseRoiPlanner.CopyPlan.Regions)
        val sparse = copyPlannedRegions(source, plan, Band.RED.rgb)
        val people = joints.map { Pose(it).bands(sparse, wrists = true)!! }
        val gate = IdentityGate()
        gate.accept(people, 50L)
        val results = gate.accept(people, 100L)
        assertTrue(results[0].confirmed)
        assertEquals(Band.ORANGE.ordinal, results[0].candidate.id)
        assertEquals("No band", results[1].status)
        assertFalse(results[1].confirmed)
    }

    @Test fun sparseBandCopyMatchesFullFrameRecognition() {
        val joints = sampleJoints()
        val source = Pixels(width, height)
        // Paint head + both wrists cyan.
        paint(source, 360, 321, 30, 22, Band.CYAN.rgb)
        paint(source, 266, 530, 22, 22, Band.CYAN.rgb)
        paint(source, 454, 530, 22, 22, Band.CYAN.rgb)

        val competitivePlan = PoseRoiPlanner.plan(listOf(joints), width, height, includeWrists = true, casualMode = false)
        assertTrue(competitivePlan is PoseRoiPlanner.CopyPlan.Regions)
        val competitiveRegions = competitivePlan as PoseRoiPlanner.CopyPlan.Regions
        val copiedArea = competitiveRegions.rects.sumOf { it.area }
        assertTrue("Expected ROI copy << full frame, got $copiedArea", copiedArea < width.toLong() * height.toLong() / 10L)

        // Poison everything outside copied ROIs with a conflicting band color.
        val sparse = copyPlannedRegions(source, competitivePlan, Band.RED.rgb)
        val fullCandidate = Pose(joints).bands(source, wrists = true)!!
        val sparseCandidate = Pose(joints).bands(sparse, wrists = true)!!
        assertEquals(fullCandidate.id, sparseCandidate.id)
        assertEquals(fullCandidate.source, sparseCandidate.source)
        assertEquals(fullCandidate.samples.size, sparseCandidate.samples.size)
        assertEquals(Band.CYAN.ordinal, sparseCandidate.id)

        // Standard mode skips forearm ROIs and still matches full-frame headband detection.
        val standardPlan = PoseRoiPlanner.plan(listOf(joints), width, height, includeWrists = false, casualMode = false)
        assertTrue(standardPlan is PoseRoiPlanner.CopyPlan.Regions)
        val standardSparse = copyPlannedRegions(source, standardPlan, Band.RED.rgb)
        val fullHead = Pose(joints).bands(source, wrists = false)!!
        val sparseHead = Pose(joints).bands(standardSparse, wrists = false)!!
        assertEquals(fullHead.id, sparseHead.id)
        assertEquals("Head", sparseHead.source)
    }

    @Test fun sparseOutfitCopyMatchesFullFrameHistogram() {
        val joints = sampleJoints()
        val source = Pixels(width, height)
        paint(source, 360, 474, 40, 40, Band.GREEN.rgb)
        paint(source, 360, 586, 35, 35, Band.BLUE.rgb)

        val plan = PoseRoiPlanner.plan(listOf(joints), width, height, includeWrists = false, casualMode = true)
        assertTrue(plan is PoseRoiPlanner.CopyPlan.Regions)
        val sparse = copyPlannedRegions(source, plan, Band.PINK.rgb)

        val fullOutfit = Outfit.read(Pose(joints), source)!!
        val sparseOutfit = Outfit.read(Pose(joints), sparse)!!
        assertEquals(1f, fullOutfit.compare(sparseOutfit), 0.0001f)
    }

    @Test fun clampsToFrameBoundsAndHandlesTinyScale() {
        val nearEdge = sampleJoints(cx = 10f, cy = 40f)
        val edgePlan = PoseRoiPlanner.plan(listOf(nearEdge), width, height, includeWrists = true, casualMode = false)
        assertTrue(edgePlan is PoseRoiPlanner.CopyPlan.Regions)
        for (rect in (edgePlan as PoseRoiPlanner.CopyPlan.Regions).rects) {
            assertTrue(rect.left in 0 until width)
            assertTrue(rect.right in 1..width)
            assertTrue(rect.top in 0 until height)
            assertTrue(rect.bottom in 1..height)
            assertTrue(rect.left < rect.right && rect.top < rect.bottom)
        }

        // Scale < 20 px produces empty plan (Pose.bands returns "Too far" without reading pixels).
        val tiny = MutableList<Point?>(33) { null }.apply {
            this[11] = Point(100f, 100f)
            this[12] = Point(105f, 100f)
            this[23] = Point(100f, 110f)
            this[24] = Point(105f, 110f)
        }
        assertSame(PoseRoiPlanner.CopyPlan.Empty, PoseRoiPlanner.plan(listOf(tiny), width, height, true, false))
    }

    @Test fun sparseAndDensePosesChooseDifferentCopyStrategies() {
        val smallW = 160
        val smallH = 220
        val joints = MutableList<Point?>(33) { null }.apply {
            this[2] = Point(60f, 30f); this[5] = Point(100f, 30f)
            this[11] = Point(30f, 80f); this[12] = Point(130f, 80f)
            this[23] = Point(35f, 180f); this[24] = Point(125f, 180f)
            this[13] = Point(15f, 125f); this[14] = Point(145f, 125f)
            this[15] = Point(15f, 175f); this[16] = Point(145f, 175f)
        }
        fun plan() = PoseRoiPlanner.plan(listOf(joints), smallW, smallH, includeWrists = true, casualMode = false)
        // The head and two short vertical forearms cover only about 19% of this frame.
        assertTrue(plan() is PoseRoiPlanner.CopyPlan.Regions)
        // A diagonal forearm spans the frame. Its padded box alone covers over 60%.
        joints[13] = Point(145f, 45f)
        assertSame(PoseRoiPlanner.CopyPlan.FullFrame, plan())
    }

    @Test fun ignoresNonFiniteLandmarksAndShortJointLists() {
        val short = listOf<Point?>(Point(Float.NaN, 10f))
        assertSame(PoseRoiPlanner.CopyPlan.Empty, PoseRoiPlanner.plan(listOf(short), width, height, true, false))
    }
}
