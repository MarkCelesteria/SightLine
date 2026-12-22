package dev.sightline.game

import kotlin.math.*

enum class ScanMode(val title: String) {
    CASUAL("Casual"), STANDARD("Standard"), COMPETITIVE("Competitive"), MARKERS("Markers")
}

// Centers in degrees. Leave gaps between hues instead of guessing at a boundary.
enum class Band(val degrees: Int, val rgb: Int) {
    RED(0,0xFF4141), ORANGE(30,0xFF922E), YELLOW(60,0xFFE842), GREEN(120,0x50EE71),
    CYAN(180,0x38EFF5), BLUE(230,0x537BFF), PURPLE(275,0xBA62FF), PINK(325,0xFF54B9);

    companion object {
        private val lookup = Array(360) { angle ->
            entries.firstOrNull {
                val d = abs(angle-it.degrees)
                min(d,360-d) <= when(it) {
                    RED, ORANGE -> 12
                    YELLOW -> 14
                    GREEN -> 28
                    else -> 17
                }
            }
        }

        fun of(pixel: Int): Band? {
            val r = pixel shr 16 and 255
            val g = pixel shr 8 and 255
            val b = pixel and 255
            val high = maxOf(r,g,b)
            val delta = high-minOf(r,g,b)
            if (high < 75 || delta < high*.56f) return null
            val hue = when (high) {
                r -> 60*(g-b)/delta
                g -> 120+60*(b-r)/delta
                else -> 240+60*(r-g)/delta
            }
            val band = lookup[(hue+360)%360]
            // Bare skin and brown hair can share the orange hue. Require a more vivid orange.
            if (band == ORANGE && delta < high*.78f) return null
            return band
        }
    }
}

data class Point(val x: Float, val y: Float) {
    fun towards(p: Point, amount: Float) = Point(x+(p.x-x)*amount, y+(p.y-y)*amount)
    fun distance(p: Point) = hypot(x-p.x,y-p.y)
}

data class Sample(val center: Point, val radius: Float, val color: Band)
data class Evidence(val head: Sample?, val left: Sample?, val right: Sample?) {
    val visible = listOfNotNull(head,left,right)
    val band = visible.map { it.color }.distinct().singleOrNull()
    val source = when {
        visible.isEmpty() -> "No band"
        band == null -> "Color conflict"
        head != null && visible.size > 1 -> "Head + wrist"
        head != null -> "Head"
        visible.size == 2 -> "Both wrists"
        left != null -> "Left wrist"
        else -> "Right wrist"
    }
}

data class Candidate(val center: Point, val scale: Float, val id: Int?, val source: String,
                     val samples: List<Sample> = emptyList(), val singleWrist: Boolean = false)

data class Observation(val candidate: Candidate, val confirmed: Boolean, val status: String)

// Only the last analyzed frame can contribute to a new confirmation.
class IdentityGate {
    private data class Run(val last: Candidate, val length: Int)
    private var previous = emptyMap<Int,Run>()
    private var lastMs = 0L

    fun accept(people: List<Candidate>, ms: Long): List<Observation> {
        if (ms-lastMs !in 1..600) previous = emptyMap()
        lastMs = ms
        val next = mutableMapOf<Int,Run>()
        val counts = people.mapNotNull { it.id }.groupingBy { it }.eachCount()
        val results = people.map { p ->
            val id = p.id ?: return@map Observation(p,false,p.source)
            if (counts[id] != 1) return@map Observation(p,false,"Duplicate ID")
            val last = previous[id]
            val continuous = last != null &&
                last.last.center.distance(p.center) < max(last.last.scale,p.scale)*.8f &&
                (!p.singleWrist || last.last.source == p.source)
            val length = if (continuous) last!!.length + 1 else 1
            next[id] = Run(p,length)
            val needed = if (p.singleWrist) 4 else 2
            Observation(p,length >= needed, if (length >= needed) p.source else "Checking $length/$needed")
        }
        previous = next
        return results
    }
}

// Coordinates are upright image pixels. Null joints were outside the frame or lacked visibility.
class Pose(private val joints: List<Point?>) {
    private fun middle(i: Int,j: Int): Point? {
        val a = joints[i] ?: return joints[j]
        return joints[j]?.let { a.towards(it,.5f) } ?: a
    }
    val shoulders = middle(11,12)
    val hips = middle(23,24)
    private val eyes = middle(2,5) ?: middle(7,8)
    val center = shoulders ?: eyes ?: joints[0] ?: hips
    val scale = when {
        shoulders != null && hips != null -> shoulders.distance(hips)
        shoulders != null && eyes != null -> shoulders.distance(eyes)*2.6f
        joints[11] != null && joints[12] != null -> joints[11]!!.distance(joints[12]!!)*1.35f
        joints[7] != null && joints[8] != null -> joints[7]!!.distance(joints[8]!!)*3.2f
        else -> 0f
    }
    val thigh = middle(25,26)?.let { hips?.towards(it,.42f) }

    fun bands(image: Pixels, wrists: Boolean): Candidate? {
        val anchor = center ?: return null
        if (scale < 20f) return Candidate(anchor,scale,null,"Too far")
        val head = eyes?.let { point ->
            val top = if (shoulders != null) point.towards(shoulders,-.31f)
                      else Point(point.x,point.y-.13f*scale)
            image.sample(top,.15f*scale,.105f*scale)
        }
        fun forearm(wrist: Int, elbow: Int): Sample? {
            if (!wrists) return null
            val w = joints[wrist] ?: return null
            val e = joints[elbow] ?: return null
            val point = w.towards(e,.22f)
            return image.sample(point,.09f*scale,.09f*scale)
        }
        val evidence = Evidence(head,forearm(15,13),forearm(16,14))
        return Candidate(anchor,scale,evidence.band?.ordinal,evidence.source,evidence.visible,
            head == null && evidence.visible.size == 1)
    }
}

class Pixels(val width: Int, val height: Int) {
    val data = IntArray(width*height)
    private inline fun region(at: Point, rx: Float, ry: Float, visit: (Int) -> Unit): Int {
        val x0 = max(0,(at.x-rx).roundToInt())
        val x1 = min(width,(at.x+rx).roundToInt())
        val y0 = max(0,(at.y-ry).roundToInt())
        val y1 = min(height,(at.y+ry).roundToInt())
        if (x0 >= x1 || y0 >= y1) return 0
        for (y in y0 until y1) for (x in x0 until x1) visit(data[y*width+x])
        return (x1-x0)*(y1-y0)
    }

    fun sample(at: Point, rx: Float, ry: Float): Sample? {
        val votes = IntArray(Band.entries.size)
        val n = region(at,rx,ry) { pixel -> Band.of(pixel)?.let { votes[it.ordinal]++ } }
        if (n < 12 || n < rx*ry*2) return null
        val best = votes.indices.maxBy { votes[it] }
        if (votes[best] < n*.29f || votes.sum()-votes[best] > votes[best]*.5f) return null
        return Sample(at,max(rx,ry),Band.entries[best])
    }

    // A coarse color histogram for the local, experimental outfit matcher.
    fun histogram(at: Point, radius: Float): FloatArray? {
        val bins = FloatArray(64)
        val count = region(at,radius,radius) {
            val bin = ((it shr 18) and 48) or ((it shr 12) and 12) or ((it shr 6) and 3)
            bins[bin]++
        }
        if (count < 25 || count < radius*radius*3) return null
        for (i in bins.indices) bins[i] /= count.toFloat()
        return bins
    }
}
