package dev.sightline.vision

import dev.sightline.game.Point
import dev.sightline.game.Pixels
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

// Single analysis worker. Never expose a previous frame's dimensions for an empty plan.
internal class FramePixels {
    private val empty = Pixels(0, 0)
    private var buffer = empty

    inline fun load(
        plan: PoseRoiPlanner.CopyPlan, width: Int, height: Int,
        copy: (IntArray, Int, Int, Int, Int, Int) -> Unit
    ): Pixels {
        if (plan === PoseRoiPlanner.CopyPlan.Empty) return empty
        if (buffer.width != width || buffer.height != height) buffer = Pixels(width, height)
        if (plan is PoseRoiPlanner.CopyPlan.Regions) {
            for (r in plan.rects) {
                copy(buffer.data, r.top * width + r.left, r.left, r.top, r.width, r.height)
            }
        } else {
            copy(buffer.data, 0, 0, 0, width, height)
        }
        return buffer
    }

    fun clear() { buffer = empty }
}

/**
 * Pure-Kotlin planner that computes clamped image regions covering every pixel read by
 * [dev.sightline.game.Pose.bands] and [dev.sightline.game.Outfit.read], with safety padding
 * so minor recognition tuning does not clip sampled patches.
 */
object PoseRoiPlanner {
    private const val MIN_BAND_SCALE = 20f
    private const val MIN_OUTFIT_SCALE = 36f
    private const val ROUNDING_PAD_PX = 2
    private const val FULL_FRAME_THRESHOLD_PERCENT = 60L
    private const val MERGE_OVERHEAD_PIXELS = 1024L

    data class PixelRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width: Int get() = right - left
        val height: Int get() = bottom - top
        val area: Long get() = width.toLong() * height.toLong()
    }

    sealed class CopyPlan {
        data object Empty : CopyPlan()
        data object FullFrame : CopyPlan()
        data class Regions(val rects: List<PixelRect>) : CopyPlan()
    }

    fun plan(
        poses: List<List<Point?>>,
        width: Int,
        height: Int,
        includeWrists: Boolean,
        casualMode: Boolean
    ): CopyPlan {
        if (poses.isEmpty() || width <= 0 || height <= 0) return CopyPlan.Empty
        val rawRects = ArrayList<PixelRect>(poses.size * if (includeWrists) 3 else 2)
        for (joints in poses) {
            if (casualMode) addOutfitRects(joints, width, height, rawRects)
            else addBandRects(joints, width, height, includeWrists, rawRects)
        }
        if (rawRects.isEmpty()) return CopyPlan.Empty
        val merged = mergeOverlapping(rawRects)
        val totalPixels = merged.sumOf { it.area }
        val framePixels = width.toLong() * height.toLong()
        return if (totalPixels * 100L >= framePixels * FULL_FRAME_THRESHOLD_PERCENT) {
            CopyPlan.FullFrame
        } else {
            CopyPlan.Regions(merged)
        }
    }

    private fun middle(joints: List<Point?>, i: Int, j: Int): Point? {
        val a = joints.getOrNull(i) ?: return joints.getOrNull(j)
        val b = joints.getOrNull(j)
        return if (b != null) a.towards(b, 0.5f) else a
    }

    private fun scaleOf(joints: List<Point?>, shoulders: Point?, hips: Point?, eyes: Point?): Float {
        val leftShoulder = joints.getOrNull(11)
        val rightShoulder = joints.getOrNull(12)
        val leftEar = joints.getOrNull(7)
        val rightEar = joints.getOrNull(8)
        return when {
            shoulders != null && hips != null -> shoulders.distance(hips)
            shoulders != null && eyes != null -> shoulders.distance(eyes) * 2.6f
            leftShoulder != null && rightShoulder != null -> leftShoulder.distance(rightShoulder) * 1.35f
            leftEar != null && rightEar != null -> leftEar.distance(rightEar) * 3.2f
            else -> 0f
        }
    }

    private fun addBandRects(
        joints: List<Point?>,
        width: Int,
        height: Int,
        includeWrists: Boolean,
        out: MutableList<PixelRect>
    ) {
        val shoulders = middle(joints, 11, 12)
        val hips = middle(joints, 23, 24)
        val eyes = middle(joints, 2, 5) ?: middle(joints, 7, 8)
        val center = shoulders ?: eyes ?: joints.getOrNull(0) ?: hips ?: return
        if (!center.x.isFinite() || !center.y.isFinite()) return
        val scale = scaleOf(joints, shoulders, hips, eyes)
        if (!scale.isFinite() || scale < MIN_BAND_SCALE) return

        if (eyes != null) {
            val top = if (shoulders != null) {
                eyes.towards(shoulders, -0.31f)
            } else {
                Point(eyes.x, eyes.y - 0.13f * scale)
            }
            // Padded relative to Recognition.kt head patch (0.15f x 0.105f * scale).
            rectAround(top.x, top.y, 0.20f * scale, 0.16f * scale, width, height)?.let(out::add)
        }
        if (includeWrists) {
            addForearmRect(joints, 15, 13, scale, width, height, out)
            addForearmRect(joints, 16, 14, scale, width, height, out)
        }
    }

    private fun addForearmRect(
        joints: List<Point?>,
        wristIndex: Int,
        elbowIndex: Int,
        scale: Float,
        width: Int,
        height: Int,
        out: MutableList<PixelRect>
    ) {
        val w = joints.getOrNull(wristIndex) ?: return
        val e = joints.getOrNull(elbowIndex) ?: return
        // Enclose entire wrist-to-elbow segment expanded beyond Recognition.kt (0.09f * scale).
        val pad = 0.14f * scale
        clampedRect(
            min(w.x, e.x) - pad,
            min(w.y, e.y) - pad,
            max(w.x, e.x) + pad,
            max(w.y, e.y) + pad,
            width,
            height
        )?.let(out::add)
    }

    private fun addOutfitRects(
        joints: List<Point?>,
        width: Int,
        height: Int,
        out: MutableList<PixelRect>
    ) {
        val shoulders = middle(joints, 11, 12) ?: return
        val hips = middle(joints, 23, 24) ?: return
        val thigh = middle(joints, 25, 26)?.let { hips.towards(it, 0.42f) } ?: return
        val scale = scaleOf(joints, shoulders, hips, middle(joints, 2, 5) ?: middle(joints, 7, 8))
        if (!scale.isFinite() || scale < MIN_OUTFIT_SCALE) return

        // Padded relative to Outfits.kt shirt (0.16f * scale) and pants (0.12f * scale).
        val shirt = shoulders.towards(hips, 0.46f)
        val pants = hips.towards(thigh, 0.52f)
        rectAround(shirt.x, shirt.y, 0.22f * scale, 0.22f * scale, width, height)?.let(out::add)
        rectAround(pants.x, pants.y, 0.18f * scale, 0.18f * scale, width, height)?.let(out::add)
    }

    private fun rectAround(
        cx: Float,
        cy: Float,
        rx: Float,
        ry: Float,
        width: Int,
        height: Int
    ): PixelRect? = clampedRect(cx - rx, cy - ry, cx + rx, cy + ry, width, height)

    private fun clampedRect(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        width: Int,
        height: Int
    ): PixelRect? {
        if (!left.isFinite() || !top.isFinite() || !right.isFinite() || !bottom.isFinite()) return null
        val x0 = (floor(left).toInt() - ROUNDING_PAD_PX).coerceIn(0, width)
        val y0 = (floor(top).toInt() - ROUNDING_PAD_PX).coerceIn(0, height)
        val x1 = (ceil(right).toInt() + ROUNDING_PAD_PX).coerceIn(0, width)
        val y1 = (ceil(bottom).toInt() + ROUNDING_PAD_PX).coerceIn(0, height)
        return if (x0 < x1 && y0 < y1) PixelRect(x0, y0, x1, y1) else null
    }

    private fun mergeOverlapping(rects: List<PixelRect>): List<PixelRect> {
        val result = ArrayList(rects)
        var changed = true
        while (changed) {
            changed = false
            var i = 0
            while (i < result.size) {
                var j = i + 1
                while (j < result.size) {
                    val a = result[i]
                    val b = result[j]
                    val overlaps = a.left <= b.right && b.left <= a.right &&
                        a.top <= b.bottom && b.top <= a.bottom
                    if (overlaps) {
                        val union = PixelRect(
                            min(a.left, b.left),
                            min(a.top, b.top),
                            max(a.right, b.right),
                            max(a.bottom, b.bottom)
                        )
                        if (union.area <= a.area + b.area + MERGE_OVERHEAD_PIXELS) {
                            result[i] = union
                            result.removeAt(j)
                            changed = true
                            continue
                        }
                    }
                    j++
                }
                i++
            }
        }
        return result
    }
}
