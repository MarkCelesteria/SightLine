package dev.sightline.fieldtest

/**
 * Fixed-memory piecewise-linear histogram for non-negative integer durations.
 *
 * Resolution (unit = 1 ms for frame latency, or 100 us / 1 us scaled as configured):
 * - [0, 50):   1-unit bins (50 bins)
 * - [50, 200): 2-unit bins (75 bins)
 * - [200, 500): 5-unit bins (60 bins)
 * - [500, 1000): 10-unit bins (50 bins)
 * - [1000, 5000): 50-unit bins (80 bins)
 * - Microsecond stages add 1 ms bins from 5 ms through 4999 ms.
 * - >= 5000 ms: single overflow bin (exact max still tracked separately)
 *
 * Percentiles use linear interpolation within the matching bin clamped to [min, max],
 * so results are bounded and explicitly flagged as approximate when bin width > 1.
 */
class BoundedHistogram(private val scaleToMs: Double = 1.0) {
    private val stageBins = if (scaleToMs == 0.001) 4995 else 0
    private val bins = IntArray(TOTAL_BINS + stageBins)
    private var count = 0L
    private var sum = 0.0
    private var minVal = Long.MAX_VALUE
    private var maxVal = Long.MIN_VALUE
    private var overflowCount = 0L

    fun record(rawValue: Long) {
        val v = rawValue.coerceAtLeast(0L)
        count++
        sum += v.toDouble()
        if (v < minVal) minVal = v
        if (v > maxVal) maxVal = v
        val idx = if (stageBins != 0 && v >= OVERFLOW_START) {
            OVERFLOW_BIN + ((v - OVERFLOW_START) / 1000L).coerceAtMost(stageBins.toLong()).toInt()
        } else bucketIndex(v)
        if (idx == bins.lastIndex) overflowCount++
        bins[idx]++
    }

    fun clear() {
        bins.fill(0)
        count = 0L
        sum = 0.0
        minVal = Long.MAX_VALUE
        maxVal = Long.MIN_VALUE
        overflowCount = 0L
    }

    val sampleCount: Long get() = count
    val overflowSamples: Long get() = overflowCount

    fun percentileRaw(fraction: Double): Double? {
        if (count == 0L) return null
        val f = fraction.coerceIn(0.0, 1.0)
        if (count == 1L) return minVal.toDouble()
        // Nearest-rank style target in [1, count].
        val rank = (f * count).coerceIn(1.0, count.toDouble())
        var cumulative = 0L
        for (i in bins.indices) {
            val c = bins[i]
            if (c == 0) continue
            val prev = cumulative
            cumulative += c
            if (cumulative >= rank) {
                if (i == bins.lastIndex) {
                    val low = OVERFLOW_START + stageBins * 1000.0
                    val high = maxVal.toDouble().coerceAtLeast(low)
                    val within = ((rank - prev) / c.toDouble()).coerceIn(0.0, 1.0)
                    return (low + (high - low) * within).coerceIn(minVal.toDouble(), maxVal.toDouble())
                }
                val low = if (i < OVERFLOW_BIN) binLow(i).toDouble()
                          else OVERFLOW_START + (i - OVERFLOW_BIN) * 1000.0
                val high = if (i < OVERFLOW_BIN) binHighExclusive(i).toDouble() - 1.0 else low + 999.0
                if (high <= low) return low.coerceIn(minVal.toDouble(), maxVal.toDouble())
                val within = ((rank - prev - 0.5) / c.toDouble()).coerceIn(0.0, 1.0)
                return (low + (high - low) * within).coerceIn(minVal.toDouble(), maxVal.toDouble())
            }
        }
        return maxVal.toDouble()
    }

    fun snapshot(): DurationStats {
        if (count == 0L) {
            return DurationStats(
                count = 0L,
                meanMs = null,
                medianMs = null,
                p95Ms = null,
                maxMs = null,
                minMs = null,
                overflowCount = 0L,
                approximate = true
            )
        }
        val mean = (sum / count.toDouble()) * scaleToMs
        val median = percentileRaw(0.50)?.times(scaleToMs)
        val p95 = percentileRaw(0.95)?.times(scaleToMs)
        return DurationStats(
            count = count,
            meanMs = mean,
            medianMs = median,
            p95Ms = p95,
            maxMs = maxVal.toDouble() * scaleToMs,
            minMs = minVal.toDouble() * scaleToMs,
            overflowCount = overflowCount,
            approximate = maxVal >= 50L || overflowCount > 0L
        )
    }

    companion object {
        private const val B0_END = 50L
        private const val B0_COUNT = 50      // 0..49 width 1

        private const val B1_END = 200L
        private const val B1_COUNT = 75      // 50..199 width 2

        private const val B2_END = 500L
        private const val B2_COUNT = 60      // 200..499 width 5

        private const val B3_END = 1_000L
        private const val B3_COUNT = 50      // 500..999 width 10

        private const val OVERFLOW_START = 5_000L
        private const val B4_COUNT = 80      // 1000..4999 width 50

        private const val B1_OFFSET = B0_COUNT
        private const val B2_OFFSET = B1_OFFSET + B1_COUNT
        private const val B3_OFFSET = B2_OFFSET + B2_COUNT
        private const val B4_OFFSET = B3_OFFSET + B3_COUNT
        private const val OVERFLOW_BIN = B4_OFFSET + B4_COUNT
        const val TOTAL_BINS = OVERFLOW_BIN + 1 // 316 ints = 1,264 bytes

        private fun bucketIndex(v: Long): Int = when {
            v < B0_END -> v.toInt()
            v < B1_END -> B1_OFFSET + ((v - B0_END) / 2L).toInt()
            v < B2_END -> B2_OFFSET + ((v - B1_END) / 5L).toInt()
            v < B3_END -> B3_OFFSET + ((v - B2_END) / 10L).toInt()
            v < OVERFLOW_START -> B4_OFFSET + ((v - B3_END) / 50L).toInt()
            else -> OVERFLOW_BIN
        }

        private fun binLow(i: Int): Long = when {
            i < B1_OFFSET -> i.toLong()
            i < B2_OFFSET -> B0_END + (i - B1_OFFSET).toLong() * 2L
            i < B3_OFFSET -> B1_END + (i - B2_OFFSET).toLong() * 5L
            i < B4_OFFSET -> B2_END + (i - B3_OFFSET).toLong() * 10L
            i < OVERFLOW_BIN -> B3_END + (i - B4_OFFSET).toLong() * 50L
            else -> OVERFLOW_START
        }

        private fun binHighExclusive(i: Int): Long = when {
            i < B1_OFFSET -> i.toLong() + 1L
            i < B2_OFFSET -> B0_END + (i - B1_OFFSET + 1).toLong() * 2L
            i < B3_OFFSET -> B1_END + (i - B2_OFFSET + 1).toLong() * 5L
            i < B4_OFFSET -> B2_END + (i - B3_OFFSET + 1).toLong() * 10L
            i < OVERFLOW_BIN -> B3_END + (i - B4_OFFSET + 1).toLong() * 50L
            else -> Long.MAX_VALUE
        }
    }
}
