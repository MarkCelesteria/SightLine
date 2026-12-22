package dev.sightline.vision

enum class ThermalLevel(val minIntervalMs: Long) {
    NORMAL(0L),
    MODERATE(125L),
    SEVERE(250L),
    CRITICAL(500L);

    companion object {
        // Matches android.os.PowerManager thermal status integer constants (API 29+).
        fun fromAndroidStatus(status: Int): ThermalLevel = when {
            status <= 1 -> NORMAL   // NONE (0), LIGHT (1)
            status == 2 -> MODERATE // MODERATE (2)
            status == 3 -> SEVERE   // SEVERE (3)
            else -> CRITICAL        // CRITICAL (4), EMERGENCY (5), SHUTDOWN (6+)
        }
    }
}

enum class SkipReason {
    NON_MONOTONIC,
    THERMAL_THROTTLE,
    FALLBACK_COOLDOWN
}

data class PaceDecision(
    val analyze: Boolean,
    val skipReason: SkipReason? = null,
    val resetTracking: Boolean = false,
    val fps: Float = 0f,
    val thermalLevel: ThermalLevel = ThermalLevel.NORMAL,
    val fallbackThrottled: Boolean = false,
    val isFirstFrame: Boolean = false
)

data class FrameCounters(
    val delivered: Long,
    val analyzed: Long,
    val published: Long,
    val skippedNotReady: Long,
    val skippedNonMonotonic: Long,
    val skippedThermal: Long,
    val skippedFallback: Long,
    val skippedInvalidTransform: Long
)

/**
 * Pure-Kotlin, deterministic frame scheduler for nonblocking player pose analysis.
 *
 * - Enforces strictly monotonic video timestamps.
 * - Escalates thermal throttling immediately and steps down one tier per [recoveryHoldMs].
 * - Rate-limits PowerManager thermal polling to [thermalPollIntervalMs].
 * - Provides a latency-based duty-cycle fallback when OS thermal status is unavailable (API 26-28).
 * - Computes analyzed FPS strictly from analyzed frames and resets after gaps over [gapResetMs].
 */
class FramePacer(
    val thermalPollIntervalMs: Long = 1_000L,
    val recoveryHoldMs: Long = 10_000L,
    val gapResetMs: Long = 600L,
    val slowFrameThresholdMs: Long = 80L,
    val fastFrameThresholdMs: Long = 65L,
    val slowFramesToThrottle: Int = 10,
    val fastFramesToRecover: Int = 10,
    val fallbackCooldownMs: Long = 25L
) {
    private var hasPolledThermal = false
    private var lastThermalPollMs = 0L
    private var activeThermal = ThermalLevel.NORMAL
    private var coolerSinceMs: Long? = null

    private var hasVideoTimestamp = false
    private var lastVideoTimestampMs = 0L
    private var hasAnalyzed = false
    private var lastAnalyzedMs = 0L
    private var hasCompleted = false
    private var lastCompletedMs = 0L
    private var fps = 0f

    private var consecutiveSlow = 0
    private var consecutiveFast = 0
    private var fallbackThrottled = false

    val currentThermalLevel: ThermalLevel get() = activeThermal
    val isFallbackThrottled: Boolean get() = fallbackThrottled

    fun shouldPollThermal(nowMs: Long): Boolean =
        !hasPolledThermal || nowMs < lastThermalPollMs || nowMs - lastThermalPollMs >= thermalPollIntervalMs

    fun updateThermalStatus(status: Int, nowMs: Long) {
        hasPolledThermal = true
        lastThermalPollMs = nowMs
        val observed = ThermalLevel.fromAndroidStatus(status)
        if (observed.ordinal > activeThermal.ordinal) {
            activeThermal = observed
            coolerSinceMs = null
        } else if (observed.ordinal < activeThermal.ordinal) {
            val start = coolerSinceMs
            if (start == null || nowMs < start) {
                coolerSinceMs = nowMs
            } else if (nowMs - start >= recoveryHoldMs) {
                activeThermal = ThermalLevel.entries[activeThermal.ordinal - 1]
                coolerSinceMs = if (activeThermal.ordinal > observed.ordinal) nowMs else null
            }
        } else {
            coolerSinceMs = null
        }
    }

    fun evaluate(nowMs: Long, settingsChanged: Boolean): PaceDecision {
        if (hasVideoTimestamp && nowMs <= lastVideoTimestampMs) {
            return PaceDecision(
                analyze = false,
                skipReason = SkipReason.NON_MONOTONIC,
                thermalLevel = activeThermal,
                fallbackThrottled = fallbackThrottled
            )
        }
        if (hasAnalyzed && activeThermal.minIntervalMs > 0L && nowMs - lastAnalyzedMs < activeThermal.minIntervalMs) {
            return PaceDecision(
                analyze = false,
                skipReason = SkipReason.THERMAL_THROTTLE,
                thermalLevel = activeThermal,
                fallbackThrottled = fallbackThrottled
            )
        }
        if (hasCompleted && fallbackThrottled && nowMs - lastCompletedMs < fallbackCooldownMs) {
            return PaceDecision(
                analyze = false,
                skipReason = SkipReason.FALLBACK_COOLDOWN,
                thermalLevel = activeThermal,
                fallbackThrottled = true
            )
        }
        val gap = if (hasAnalyzed) nowMs - lastAnalyzedMs else Long.MAX_VALUE
        val reset = settingsChanged || !hasAnalyzed || gap > gapResetMs
        val nextFps = if (reset) {
            0f
        } else {
            val current = 1000f / gap
            if (fps == 0f) current else fps * 0.8f + current * 0.2f
        }
        return PaceDecision(
            analyze = true,
            resetTracking = reset,
            fps = nextFps,
            thermalLevel = activeThermal,
            fallbackThrottled = fallbackThrottled,
            isFirstFrame = !hasAnalyzed
        )
    }

    fun recordVideoSubmitted(timestampMs: Long) {
        hasVideoTimestamp = true
        lastVideoTimestampMs = timestampMs
    }

    fun recordAnalysisCompleted(
        startMs: Long,
        endMs: Long,
        nextFps: Float,
        resetTracking: Boolean,
        useFallback: Boolean
    ) {
        val elapsedMs = (endMs - startMs).coerceAtLeast(0L)
        if (hasAnalyzed && startMs - lastAnalyzedMs >= recoveryHoldMs) {
            fallbackThrottled = false
            consecutiveSlow = 0
            consecutiveFast = 0
        } else if (resetTracking && hasAnalyzed && startMs - lastAnalyzedMs > gapResetMs) {
            consecutiveSlow = 0
            consecutiveFast = 0
        }
        hasAnalyzed = true
        lastAnalyzedMs = startMs
        hasCompleted = true
        lastCompletedMs = endMs
        fps = nextFps

        if (useFallback) {
            when {
                elapsedMs >= slowFrameThresholdMs -> {
                    consecutiveSlow++
                    consecutiveFast = 0
                    if (consecutiveSlow >= slowFramesToThrottle) fallbackThrottled = true
                }
                elapsedMs <= fastFrameThresholdMs -> {
                    consecutiveFast++
                    consecutiveSlow = 0
                    if (consecutiveFast >= fastFramesToRecover) fallbackThrottled = false
                }
                else -> {
                    consecutiveSlow = 0
                    consecutiveFast = 0
                }
            }
        }
    }
}