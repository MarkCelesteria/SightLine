package dev.sightline.fieldtest

import kotlin.math.min
import java.util.concurrent.atomic.AtomicLong

/**
 * Deterministic, pure-Kotlin field-test session state machine and bounded aggregator.
 *
 * Thread ownership: callers must invoke methods from a single owner (or serialize externally).
 * Memory bound: fixed-size histograms + at most [FIELD_TEST_MAX_BUCKETS] (360) 5-second buckets
 * regardless of frame rate or total frames processed.
 */
class FieldTestEngine(
    private val metadataProvider: (runId: Long, createdEpochMs: Long) -> ReportMetadata,
    private val runIds: AtomicLong = AtomicLong(),
    private val epochMsProvider: () -> Long = { System.currentTimeMillis() },
    private val heapReader: () -> Pair<Long, Long>? = { null } // (usedBytes, maxBytes)
) {
    private class MutableBucket(val index: Int, val startOffsetMs: Long) {
        var delivered = 0L
        var analyzed = 0L
        var published = 0L
        var skipped = 0L
        var fullFrames = 0L
        var gapsOver600Ms = 0L
        var latencySumMs = 0.0
        var latencyMaxMs = -1L
        val latencyHist = BoundedHistogram(scaleToMs = 1.0)
        val thermalMs = LongArray(ThermalState.entries.size)
        var fallbackThrottled = false
        var heapUsedBytes: Long? = null
    }

    var state: SessionState = SessionState.IDLE
        private set
    var config: FieldTestConfig = FieldTestConfig().normalized()
        private set
    var activeRunId: Long = 0L
        private set
    var lastReport: FieldTestReport? = null
        private set

    private var warmUpStartMs = 0L
    private var warmUpEndMs = 0L
    private var activeStartMs = 0L
    private var activeTargetEndMs = 0L
    private var lastMonotonicMs = 0L
    private var lastHeapSampleMs = Long.MIN_VALUE

    // Analyzer tracking
    private var analyzerAvailable = false
    private var hasWarmUpCounters = false
    private var lastCounters: CounterSnapshot? = null
    private var deltaDelivered = 0L
    private var deltaAnalyzed = 0L
    private var deltaPublished = 0L
    private var deltaSkipNotReady = 0L
    private var deltaSkipNonMonotonic = 0L
    private var deltaSkipThermal = 0L
    private var deltaSkipFallback = 0L
    private var deltaSkipInvalidTransform = 0L
    private var counterResets = 0L
    private var droppedTelemetryEvents = 0L
    private var warmUpInFlightExcluded = 0L
    private var inFlightAtEnd = 0L

    // Active-window frame metrics
    private var analyzedCount = 0L
    private var publishedCount = 0L
    private var lastPublishedMs: Long? = null
    private var gapsOver600Ms = 0L
    private var maxInterResultGapMs: Long? = null
    private var timeToFirstConfirmedMs: Long? = null
    private var lastLatencyMs: Long? = null
    private var liveConfirmedMask = 0

    // Geometry
    private var lastWidth: Int? = null
    private var lastHeight: Int? = null
    private var lastRotation: Int? = null
    private var dimensionChanges = 0
    private var rotationChanges = 0

    // Copy stats
    private var emptyCopyFrames = 0L
    private var regionCopyFrames = 0L
    private var fullCopyFrames = 0L
    private var totalCopiedPixels = 0L

    // Histograms (constant memory)
    private val latencyHist = BoundedHistogram(scaleToMs = 1.0)
    private val stageConvertHist = BoundedHistogram(scaleToMs = 0.001)
    private val stageRotateHist = BoundedHistogram(scaleToMs = 0.001)
    private val stageInferenceHist = BoundedHistogram(scaleToMs = 0.001)
    private val stageCopyHist = BoundedHistogram(scaleToMs = 0.001)
    private val stageMatchHist = BoundedHistogram(scaleToMs = 0.001)
    private val stageMapHist = BoundedHistogram(scaleToMs = 0.001)
    private var anyStageRecorded = false

    // Thermal & fallback tracking
    private var currentThermal: ThermalState = ThermalState.UNAVAILABLE
    private var thermalMeasuredEver = false
    private var currentFallback = false
    private val thermalDurationsMs = LongArray(ThermalState.entries.size)
    private var fallbackThrottledMs = 0L
    private var thermalTransitions = 0
    private var lastThermalClockMs = 0L

    // Heap sampling (~1 Hz)
    private var heapStartUsed: Long? = null
    private var heapEndUsed: Long? = null
    private var heapPeakUsed: Long? = null
    private var heapMaxBytes: Long? = null
    private var heapSampleCount = 0

    // Recognition scorer
    private var scorer = RecognitionScorer(config.mode, config.preset, config.expectedIds)

    // Bounded time buckets
    private var buckets: Array<MutableBucket?> = arrayOfNulls(FIELD_TEST_MAX_BUCKETS)
    private var maxBucketCount = 0

    fun openSetup(defaultConfig: FieldTestConfig = config) {
        if (state == SessionState.WARM_UP || state == SessionState.ACTIVE) return
        config = defaultConfig.normalized()
        state = SessionState.SETUP
    }

    fun updateConfig(updated: FieldTestConfig): Boolean {
        if (state == SessionState.WARM_UP || state == SessionState.ACTIVE) return false
        config = updated.normalized()
        if (state == SessionState.IDLE) state = SessionState.SETUP
        return true
    }

    fun start(
        nowMs: Long,
        newConfig: FieldTestConfig = config,
        analyzerInitiallyAvailable: Boolean = true,
        initialThermal: ThermalState = ThermalState.UNAVAILABLE
    ): Long? {
        if (state == SessionState.WARM_UP || state == SessionState.ACTIVE) return null
        config = newConfig.normalized()
        return beginRun(nowMs, analyzerInitiallyAvailable, initialThermal)
    }

    fun retry(
        nowMs: Long,
        analyzerInitiallyAvailable: Boolean = true,
        initialThermal: ThermalState = ThermalState.UNAVAILABLE
    ): Long? {
        if (state == SessionState.WARM_UP || state == SessionState.ACTIVE) return null
        return beginRun(nowMs, analyzerInitiallyAvailable, initialThermal)
    }

    fun cancel(): Boolean {
        if (state == SessionState.IDLE) return false
        if (state == SessionState.WARM_UP || state == SessionState.ACTIVE) {
            state = SessionState.IDLE
            activeRunId = 0L
            return true
        }
        state = SessionState.IDLE
        return true
    }

    fun reset() {
        state = SessionState.IDLE
        activeRunId = 0L
        lastReport = null
        clearRunData()
    }

    fun stop(nowMs: Long): FieldTestReport? {
        if (state != SessionState.WARM_UP && state != SessionState.ACTIVE) return null
        val safeNow = maxOf(nowMs, lastMonotonicMs)
        return if (state == SessionState.WARM_UP) {
            // Stopped before active measurement began: produce an interrupted empty run.
            activeStartMs = safeNow
            activeTargetEndMs = safeNow
            lastThermalClockMs = safeNow
            finalizeReport(RunStatus.INTERRUPTED, InterruptReason.USER_STOP, safeNow)
        } else {
            val endMs = min(safeNow, activeTargetEndMs)
            tick(endMs)
            if (state == SessionState.COMPLETE) {
                lastReport
            } else {
                finalizeReport(RunStatus.INTERRUPTED, InterruptReason.USER_STOP, endMs)
            }
        }
    }

    fun interrupt(reason: InterruptReason, nowMs: Long): FieldTestReport? {
        if (state != SessionState.WARM_UP && state != SessionState.ACTIVE) return null
        val safeNow = maxOf(nowMs, lastMonotonicMs)
        return if (state == SessionState.WARM_UP) {
            activeStartMs = safeNow
            activeTargetEndMs = safeNow
            lastThermalClockMs = safeNow
            finalizeReport(RunStatus.INTERRUPTED, reason, safeNow)
        } else {
            val endMs = min(safeNow, activeTargetEndMs)
            advanceThermal(endMs)
            maybeSampleHeap(endMs, force = true)
            finalizeReport(RunStatus.INTERRUPTED, reason, endMs)
        }
    }

    fun recordDroppedTelemetry(count: Long) {
        if (state == SessionState.ACTIVE && count > 0L) {
            droppedTelemetryEvents += count
        }
    }

    fun tick(nowMs: Long) {
        if (state != SessionState.WARM_UP && state != SessionState.ACTIVE) return
        val safeNow = maxOf(nowMs, lastMonotonicMs)
        lastMonotonicMs = safeNow

        if (state == SessionState.WARM_UP) {
            if (safeNow >= warmUpEndMs) {
                enterActive(warmUpEndMs)
            } else {
                return
            }
        }

        if (state == SessionState.ACTIVE) {
            if (safeNow >= activeTargetEndMs) {
                advanceThermal(activeTargetEndMs)
                maybeSampleHeap(activeTargetEndMs, force = true)
                finalizeReport(RunStatus.COMPLETE, null, activeTargetEndMs)
            } else {
                advanceThermal(safeNow)
                maybeSampleHeap(safeNow, force = false)
            }
        }
    }

    fun onEvent(event: FieldTestEvent): Boolean {
        if (state != SessionState.WARM_UP && state != SessionState.ACTIVE) return false
        if (event.runId != activeRunId) return false

        val eventTs = event.timestampMs
        // First advance state machine if event timestamp crosses warm-up end.
        if (state == SessionState.WARM_UP && eventTs >= warmUpEndMs) {
            if (event is FieldTestEvent.Analyzed && event.startMs < warmUpEndMs) {
                // Started during warm-up and finished after warm-up boundary.
                enterActive(warmUpEndMs)
                warmUpInFlightExcluded++
                advanceBaselineOnly(event.counters)
                updateThermal(event.thermalState, event.fallbackThrottled, min(eventTs, activeTargetEndMs))
                return false
            }
            enterActive(warmUpEndMs)
        }

        if (state == SessionState.WARM_UP) {
            when (event) {
                is FieldTestEvent.Boundary -> {
                    analyzerAvailable = event.analyzerAvailable
                    if (!hasWarmUpCounters) {
                        hasWarmUpCounters = true
                    }
                    lastCounters = event.counters
                    currentThermal = event.thermalState
                    if (event.thermalState != ThermalState.UNAVAILABLE) thermalMeasuredEver = true
                    currentFallback = event.fallbackThrottled
                    if (event.modelError) {
                        interrupt(InterruptReason.MODEL_ERROR, eventTs)
                        return false
                    }
                }
                is FieldTestEvent.Skipped -> {
                    analyzerAvailable = true
                    hasWarmUpCounters = true
                    lastCounters = event.counters
                    currentThermal = event.thermalState
                    if (event.thermalState != ThermalState.UNAVAILABLE) thermalMeasuredEver = true
                    currentFallback = event.fallbackThrottled
                }
                is FieldTestEvent.Analyzed -> {
                    analyzerAvailable = true
                    hasWarmUpCounters = true
                    lastCounters = event.counters
                    currentThermal = event.thermalState
                    if (event.thermalState != ThermalState.UNAVAILABLE) thermalMeasuredEver = true
                    currentFallback = event.fallbackThrottled
                }
            }
            lastMonotonicMs = maxOf(lastMonotonicMs, eventTs)
            return true
        }

        // ACTIVE state
        if (eventTs > activeTargetEndMs) {
            if (event is FieldTestEvent.Analyzed && event.startMs <= activeTargetEndMs) {
                inFlightAtEnd++
            }
            tick(activeTargetEndMs)
            return false
        }

        when (event) {
            is FieldTestEvent.Boundary -> {
                if (eventTs <= activeStartMs) {
                    analyzerAvailable = analyzerAvailable || event.analyzerAvailable
                    advanceBaselineOnly(event.counters)
                    updateThermal(event.thermalState, event.fallbackThrottled, activeStartMs)
                    if (event.modelError) {
                        interrupt(InterruptReason.MODEL_ERROR, activeStartMs)
                    }
                    return false
                }
                analyzerAvailable = analyzerAvailable || event.analyzerAvailable
                val safeTs = maxOf(eventTs, lastThermalClockMs)
                applyCounterDelta(event.counters, safeTs)
                updateThermal(event.thermalState, event.fallbackThrottled, safeTs)
                maybeSampleHeap(safeTs, force = false)
                lastMonotonicMs = maxOf(lastMonotonicMs, safeTs)
                if (event.modelError) {
                    interrupt(InterruptReason.MODEL_ERROR, safeTs)
                    return false
                }
            }

            is FieldTestEvent.Skipped -> {
                if (eventTs < activeStartMs) {
                    lastCounters = event.counters
                    return false
                }
                analyzerAvailable = true
                val safeTs = maxOf(eventTs, lastThermalClockMs)
                applyCounterDelta(event.counters, safeTs)
                updateThermal(event.thermalState, event.fallbackThrottled, safeTs)
                maybeSampleHeap(safeTs, force = false)
                lastMonotonicMs = maxOf(lastMonotonicMs, safeTs)
            }

            is FieldTestEvent.Analyzed -> {
                if (event.endMs < activeStartMs) {
                    lastCounters = event.counters
                    return false
                }
                if (event.startMs < activeStartMs) {
                    // Started during warm-up and finished in active window.
                    analyzerAvailable = true
                    warmUpInFlightExcluded++
                    advanceBaselineOnly(event.counters)
                    val safeTs = maxOf(event.endMs, lastThermalClockMs)
                    updateThermal(event.thermalState, event.fallbackThrottled, safeTs)
                    lastMonotonicMs = maxOf(lastMonotonicMs, safeTs)
                    return false
                }
                analyzerAvailable = true
                val safeTs = maxOf(event.endMs, lastThermalClockMs)
                val bucket = ensureBucket(bucketIndexFor(event.endMs))

                applyCounterDelta(event.counters, event.endMs)
                updateThermal(event.thermalState, event.fallbackThrottled, safeTs)
                if (event.fallbackThrottled) bucket.fallbackThrottled = true

                val latency = (event.endMs - event.startMs).coerceAtLeast(0L)
                analyzedCount++
                lastLatencyMs = latency
                latencyHist.record(latency)
                bucket.latencyHist.record(latency)
                bucket.latencySumMs += latency.toDouble()
                if (latency > bucket.latencyMaxMs) bucket.latencyMaxMs = latency

                recordStageTimings(event)
                recordGeometry(event.frameWidth, event.frameHeight, event.rotationDegrees)
                recordCopy(event.copyKind, event.copiedPixels, bucket)

                if (event.published) {
                    val prevPub = lastPublishedMs
                    if (prevPub != null && event.endMs >= prevPub) {
                        val gap = event.endMs - prevPub
                        if (maxInterResultGapMs == null || gap > maxInterResultGapMs!!) {
                            maxInterResultGapMs = gap
                        }
                        if (gap > FIELD_TEST_GAP_THRESHOLD_MS) {
                            gapsOver600Ms++
                            bucket.gapsOver600Ms++
                        }
                    }
                    lastPublishedMs = maxOf(prevPub ?: event.endMs, event.endMs)
                    publishedCount++
                    liveConfirmedMask = event.confirmedMask and 0xFF
                    if (timeToFirstConfirmedMs == null && liveConfirmedMask != 0) {
                        timeToFirstConfirmedMs = (event.endMs - activeStartMs).coerceAtLeast(0L)
                    }
                    scorer.recordFrame(
                        timestampMs = event.endMs,
                        poseCount = event.poseCount,
                        confirmedMask = event.confirmedMask,
                        hasAmbiguous = event.hasAmbiguous,
                        hasUnconfirmedCandidate = event.hasUnconfirmedCandidate
                    )
                }

                maybeSampleHeap(safeTs, force = false)
                lastMonotonicMs = maxOf(lastMonotonicMs, safeTs)
            }
        }
        return true
    }

    fun uiSnapshot(nowMs: Long): LiveMetricsSnapshot {
        val safeNow = maxOf(nowMs, lastMonotonicMs)
        val remaining = when (state) {
            SessionState.WARM_UP -> (warmUpEndMs - safeNow).coerceAtLeast(0L)
            SessionState.ACTIVE -> (activeTargetEndMs - safeNow).coerceAtLeast(0L)
            else -> 0L
        }
        val elapsed = when (state) {
            SessionState.WARM_UP -> (safeNow - warmUpStartMs).coerceAtLeast(0L)
            SessionState.ACTIVE -> (min(safeNow, activeTargetEndMs) - activeStartMs).coerceAtLeast(0L)
            else -> 0L
        }
        val liveFps = if (state == SessionState.ACTIVE && elapsed > 0L && analyzerAvailable) {
            analyzedCount * 1000.0 / elapsed.toDouble()
        } else null
        val warning = when {
            state != SessionState.WARM_UP && state != SessionState.ACTIVE -> null
            currentThermal == ThermalState.CRITICAL -> "Device thermal CRITICAL. Stop test now and let it cool."
            currentThermal == ThermalState.SEVERE -> "Device thermal SEVERE. Consider stopping test early."
            else -> null
        }
        return LiveMetricsSnapshot(
            remainingMs = remaining,
            elapsedMs = elapsed,
            analyzedCount = analyzedCount,
            publishedCount = publishedCount,
            liveAnalyzedFps = liveFps,
            liveLastLatencyMs = lastLatencyMs,
            liveConfirmedLabels = RecognitionScorer.maskToLabels(config.mode, liveConfirmedMask),
            liveThermalState = currentThermal,
            liveFallbackThrottled = currentFallback,
            thermalWarning = warning
        )
    }

    data class LiveMetricsSnapshot(
        val remainingMs: Long,
        val elapsedMs: Long,
        val analyzedCount: Long,
        val publishedCount: Long,
        val liveAnalyzedFps: Double?,
        val liveLastLatencyMs: Long?,
        val liveConfirmedLabels: List<String>,
        val liveThermalState: ThermalState,
        val liveFallbackThrottled: Boolean,
        val thermalWarning: String?
    )

    private fun beginRun(
        nowMs: Long,
        analyzerInitiallyAvailable: Boolean,
        initialThermal: ThermalState
    ): Long {
        clearRunData()
        activeRunId = runIds.incrementAndGet()
        warmUpStartMs = nowMs
        warmUpEndMs = nowMs + config.warmUpMs
        activeStartMs = warmUpEndMs
        activeTargetEndMs = activeStartMs + config.durationMs
        lastMonotonicMs = nowMs
        lastThermalClockMs = warmUpEndMs
        analyzerAvailable = analyzerInitiallyAvailable
        currentThermal = initialThermal
        thermalMeasuredEver = initialThermal != ThermalState.UNAVAILABLE
        maxBucketCount = (((config.durationMs + config.bucketMs - 1L) / config.bucketMs)
            .toInt()).coerceIn(1, FIELD_TEST_MAX_BUCKETS)
        buckets = arrayOfNulls(maxBucketCount)
        scorer = RecognitionScorer(config.mode, config.preset, config.expectedIds)

        if (config.warmUpMs == 0L) {
            state = SessionState.ACTIVE
            enterActive(nowMs)
        } else {
            state = SessionState.WARM_UP
        }
        return activeRunId
    }

    private fun enterActive(startMs: Long) {
        state = SessionState.ACTIVE
        activeStartMs = startMs
        activeTargetEndMs = startMs + config.durationMs
        lastThermalClockMs = startMs
        lastHeapSampleMs = Long.MIN_VALUE
        scorer.reset(startMs)
        maybeSampleHeap(startMs, force = true)
    }

    private fun clearRunData() {
        hasWarmUpCounters = false
        lastCounters = null
        deltaDelivered = 0L
        deltaAnalyzed = 0L
        deltaPublished = 0L
        deltaSkipNotReady = 0L
        deltaSkipNonMonotonic = 0L
        deltaSkipThermal = 0L
        deltaSkipFallback = 0L
        deltaSkipInvalidTransform = 0L
        counterResets = 0L
        droppedTelemetryEvents = 0L
        warmUpInFlightExcluded = 0L
        inFlightAtEnd = 0L

        analyzedCount = 0L
        publishedCount = 0L
        lastPublishedMs = null
        gapsOver600Ms = 0L
        maxInterResultGapMs = null
        timeToFirstConfirmedMs = null
        lastLatencyMs = null
        liveConfirmedMask = 0

        lastWidth = null
        lastHeight = null
        lastRotation = null
        dimensionChanges = 0
        rotationChanges = 0

        emptyCopyFrames = 0L
        regionCopyFrames = 0L
        fullCopyFrames = 0L
        totalCopiedPixels = 0L

        latencyHist.clear()
        stageConvertHist.clear()
        stageRotateHist.clear()
        stageInferenceHist.clear()
        stageCopyHist.clear()
        stageMatchHist.clear()
        stageMapHist.clear()
        anyStageRecorded = false

        currentThermal = ThermalState.UNAVAILABLE
        thermalMeasuredEver = false
        currentFallback = false
        thermalDurationsMs.fill(0L)
        fallbackThrottledMs = 0L
        thermalTransitions = 0
        lastThermalClockMs = 0L

        heapStartUsed = null
        heapEndUsed = null
        heapPeakUsed = null
        heapMaxBytes = null
        heapSampleCount = 0
        lastHeapSampleMs = Long.MIN_VALUE
    }

    private fun advanceBaselineOnly(current: CounterSnapshot) {
        val prev = lastCounters
        if (prev != null && countersDecreased(prev, current)) {
            counterResets++
        }
        lastCounters = current
    }

    private fun applyCounterDelta(current: CounterSnapshot, eventMs: Long) {
        val prev = lastCounters
        if (prev == null) {
            lastCounters = current
            return
        }
        if (countersDecreased(prev, current)) {
            counterResets++
            lastCounters = current
            return
        }
        val dDel = current.delivered - prev.delivered
        val dAna = current.analyzed - prev.analyzed
        val dPub = current.published - prev.published
        val dNotReady = current.skippedNotReady - prev.skippedNotReady
        val dNonMono = current.skippedNonMonotonic - prev.skippedNonMonotonic
        val dTherm = current.skippedThermal - prev.skippedThermal
        val dFall = current.skippedFallback - prev.skippedFallback
        val dInv = current.skippedInvalidTransform - prev.skippedInvalidTransform

        deltaDelivered += dDel
        deltaAnalyzed += dAna
        deltaPublished += dPub
        deltaSkipNotReady += dNotReady
        deltaSkipNonMonotonic += dNonMono
        deltaSkipThermal += dTherm
        deltaSkipFallback += dFall
        deltaSkipInvalidTransform += dInv

        val bucket = ensureBucket(bucketIndexFor(eventMs))
        bucket.delivered += dDel
        bucket.analyzed += dAna
        bucket.published += dPub
        bucket.skipped += dNotReady + dNonMono + dTherm + dFall + dInv

        lastCounters = current
    }

    private fun countersDecreased(prev: CounterSnapshot, current: CounterSnapshot): Boolean =
        current.delivered < prev.delivered ||
            current.analyzed < prev.analyzed ||
            current.published < prev.published ||
            current.skippedNotReady < prev.skippedNotReady ||
            current.skippedNonMonotonic < prev.skippedNonMonotonic ||
            current.skippedThermal < prev.skippedThermal ||
            current.skippedFallback < prev.skippedFallback ||
            current.skippedInvalidTransform < prev.skippedInvalidTransform

    private fun updateThermal(newState: ThermalState, newFallback: Boolean, nowMs: Long) {
        advanceThermal(nowMs)
        if (newState != ThermalState.UNAVAILABLE) thermalMeasuredEver = true
        if (newState != currentThermal) {
            thermalTransitions++
            currentThermal = newState
        }
        currentFallback = newFallback
    }

    private fun advanceThermal(nowMs: Long) {
        val start = lastThermalClockMs
        val end = nowMs.coerceIn(activeStartMs, activeTargetEndMs)
        if (end <= start) return
        var cursor = start
        while (cursor < end) {
            val idx = bucketIndexFor(cursor)
            val bucketEnd = min(end, activeStartMs + (idx + 1L) * config.bucketMs)
            val span = (bucketEnd - cursor).coerceAtLeast(0L)
            thermalDurationsMs[currentThermal.ordinal] += span
            if (currentFallback) fallbackThrottledMs += span
            val bucket = ensureBucket(idx)
            bucket.thermalMs[currentThermal.ordinal] += span
            if (currentFallback) bucket.fallbackThrottled = true
            cursor = bucketEnd
        }
        lastThermalClockMs = end
    }

    private fun maybeSampleHeap(nowMs: Long, force: Boolean) {
        if (!force && lastHeapSampleMs != Long.MIN_VALUE && nowMs - lastHeapSampleMs < 1_000L) return
        val sample = heapReader() ?: return
        val used = sample.first.coerceAtLeast(0L)
        val max = sample.second.coerceAtLeast(0L)
        if (heapStartUsed == null) heapStartUsed = used
        heapEndUsed = used
        if (heapPeakUsed == null || used > heapPeakUsed!!) heapPeakUsed = used
        if (max > 0L) heapMaxBytes = max
        heapSampleCount++
        lastHeapSampleMs = nowMs
        if (nowMs >= activeStartMs && maxBucketCount > 0) {
            ensureBucket(bucketIndexFor(nowMs)).heapUsedBytes = used
        }
    }

    private fun recordStageTimings(event: FieldTestEvent.Analyzed) {
        if (event.stageConvertUs >= 0L) {
            stageConvertHist.record(event.stageConvertUs)
            anyStageRecorded = true
        }
        if (event.stageRotateUs >= 0L) {
            stageRotateHist.record(event.stageRotateUs)
            anyStageRecorded = true
        }
        if (event.stageInferenceUs >= 0L) {
            stageInferenceHist.record(event.stageInferenceUs)
            anyStageRecorded = true
        }
        if (event.stageCopyUs >= 0L) {
            stageCopyHist.record(event.stageCopyUs)
            anyStageRecorded = true
        }
        if (event.stageMatchUs >= 0L) {
            stageMatchHist.record(event.stageMatchUs)
            anyStageRecorded = true
        }
        if (event.stageMapUs >= 0L) {
            stageMapHist.record(event.stageMapUs)
            anyStageRecorded = true
        }
    }

    private fun recordGeometry(width: Int, height: Int, rotation: Int) {
        if (width > 0 && height > 0) {
            if (lastWidth != null && (lastWidth != width || lastHeight != height)) {
                dimensionChanges++
            }
            lastWidth = width
            lastHeight = height
        }
        val normRot = ((rotation % 360) + 360) % 360
        if (lastRotation != null && lastRotation != normRot) {
            rotationChanges++
        }
        lastRotation = normRot
    }

    private fun recordCopy(kind: CopyKind, copiedPixels: Long, bucket: MutableBucket) {
        val safePixels = copiedPixels.coerceAtLeast(0L)
        when (kind) {
            CopyKind.EMPTY -> emptyCopyFrames++
            CopyKind.REGIONS -> {
                regionCopyFrames++
                totalCopiedPixels += safePixels
            }
            CopyKind.FULL_FRAME -> {
                fullCopyFrames++
                totalCopiedPixels += safePixels
                bucket.fullFrames++
            }
            CopyKind.NONE -> Unit
        }
    }

    private fun bucketIndexFor(timestampMs: Long): Int {
        val offset = (timestampMs - activeStartMs).coerceAtLeast(0L)
        val raw = (offset / config.bucketMs).toInt()
        return raw.coerceIn(0, maxBucketCount - 1)
    }

    private fun ensureBucket(index: Int): MutableBucket {
        val existing = buckets[index]
        if (existing != null) return existing
        val created = MutableBucket(index, index * config.bucketMs)
        buckets[index] = created
        return created
    }

    private fun finalizeReport(
        status: RunStatus,
        interruptReason: InterruptReason?,
        endMs: Long
    ): FieldTestReport {
        val clampedEnd = maxOf(endMs, activeStartMs)
        val activeDurationMs = (clampedEnd - activeStartMs).coerceAtLeast(0L)
        val actualWarmUpMs = (activeStartMs - warmUpStartMs).coerceAtLeast(0L)
        scorer.finish(clampedEnd)

        val finalBucketList = if (activeDurationMs == 0L) {
            emptyList()
        } else {
            val finalBucketIdx = (((activeDurationMs - 1L) / config.bucketMs).toInt())
                .coerceIn(0, maxBucketCount - 1)
            (0..finalBucketIdx).map { idx ->
                val b = buckets[idx]
                val startOff = idx * config.bucketMs
                val endOff = min(activeDurationMs, (idx + 1L) * config.bucketMs)
                val dur = (endOff - startOff).coerceAtLeast(0L)
                val partial = dur < config.bucketMs
                val analyzed = b?.analyzed ?: 0L
                val published = b?.published ?: 0L
                val delivered = b?.delivered ?: 0L
                val skipped = b?.skipped ?: 0L
                val latSnap = b?.latencyHist?.snapshot()
                val dominant = if (b != null) {
                    ThermalState.entries.maxByOrNull { b.thermalMs[it.ordinal] } ?: ThermalState.UNAVAILABLE
                } else {
                    currentThermal
                }
                val ffRatio = if (b != null && analyzed > 0L) {
                    b.fullFrames.toDouble() / analyzed.toDouble()
                } else null
                TimeBucket(
                    index = idx,
                    startOffsetMs = startOff,
                    endOffsetMs = endOff,
                    durationMs = dur,
                    isPartial = partial,
                    delivered = delivered,
                    analyzed = analyzed,
                    published = published,
                    skipped = skipped,
                    analyzedFps = if (analyzerAvailable && dur > 0L) analyzed * 1000.0 / dur else null,
                    publishedFps = if (analyzerAvailable && dur > 0L) published * 1000.0 / dur else null,
                    meanLatencyMs = if (b != null && latSnap != null && latSnap.count > 0L) latSnap.meanMs else null,
                    maxLatencyMs = if (b != null && b.latencyMaxMs >= 0L) b.latencyMaxMs.toDouble() else null,
                    p95LatencyMs = if (b != null && latSnap != null && latSnap.count > 0L) latSnap.p95Ms else null,
                    gapsOver600Ms = b?.gapsOver600Ms ?: 0L,
                    dominantThermal = dominant,
                    fallbackThrottled = b?.fallbackThrottled ?: false,
                    fullFrameRatio = ffRatio,
                    heapUsedBytes = b?.heapUsedBytes
                )
            }
        }

        // Use exact analyzedCount/publishedCount for active-window throughput.
        val totalAnalyzed = maxOf(analyzedCount, deltaAnalyzed)
        val totalPublished = maxOf(publishedCount, deltaPublished)
        val knownSkipped = deltaSkipNotReady + deltaSkipNonMonotonic +
            deltaSkipThermal + deltaSkipFallback + deltaSkipInvalidTransform
        val unclassified = (deltaDelivered - deltaAnalyzed - knownSkipped).coerceAtLeast(0L)

        val copyTotal = emptyCopyFrames + regionCopyFrames + fullCopyFrames
        val copyDenom = if (copyTotal > 0L) copyTotal.toDouble() else null
        val copyStats = CopyStats(
            emptyFrames = emptyCopyFrames,
            regionFrames = regionCopyFrames,
            fullFrames = fullCopyFrames,
            totalCopiedPixels = totalCopiedPixels,
            avgCopiedPixelsPerAnalyzed = copyDenom?.let { totalCopiedPixels / it },
            emptyRatio = copyDenom?.let { emptyCopyFrames / it },
            regionRatio = copyDenom?.let { regionCopyFrames / it },
            fullFrameRatio = copyDenom?.let { fullCopyFrames / it }
        )

        val analyzedFps = if (analyzerAvailable && activeDurationMs > 0L) {
            totalAnalyzed * 1000.0 / activeDurationMs.toDouble()
        } else null
        val publishedFps = if (analyzerAvailable && activeDurationMs > 0L) {
            totalPublished * 1000.0 / activeDurationMs.toDouble()
        } else null

        val emptyRun = analyzedCount == 0L
        val metadata = metadataProvider(activeRunId, epochMsProvider())
        val caveats = buildCaveats(metadata, emptyRun, status, interruptReason, copyStats)

        val stageStats = if (anyStageRecorded) {
            StageStats(
                convertUs = stageConvertHist.snapshot(),
                rotateUs = stageRotateHist.snapshot(),
                inferenceUs = stageInferenceHist.snapshot(),
                copyUs = stageCopyHist.snapshot(),
                matchUs = stageMatchHist.snapshot(),
                mapUs = stageMapHist.snapshot()
            )
        } else null

        val report = FieldTestReport(
            metadata = metadata,
            config = config,
            status = status,
            interruptReason = interruptReason,
            analyzerAvailable = analyzerAvailable,
            emptyRun = emptyRun,
            activeDurationMs = activeDurationMs,
            warmUpDurationMs = actualWarmUpMs,
            analyzedFps = analyzedFps,
            publishedFps = publishedFps,
            counters = CounterDeltas(
                delivered = deltaDelivered,
                analyzed = totalAnalyzed,
                published = totalPublished,
                skippedNotReady = deltaSkipNotReady,
                skippedNonMonotonic = deltaSkipNonMonotonic,
                skippedThermal = deltaSkipThermal,
                skippedFallback = deltaSkipFallback,
                skippedInvalidTransform = deltaSkipInvalidTransform,
                unclassified = unclassified,
                counterResets = counterResets,
                droppedTelemetryEvents = droppedTelemetryEvents,
                warmUpInFlightExcluded = warmUpInFlightExcluded,
                inFlightAtEnd = inFlightAtEnd
            ),
            latencyMs = latencyHist.snapshot(),
            gapsOver600Ms = gapsOver600Ms,
            maxInterResultGapMs = maxInterResultGapMs,
            timeToFirstConfirmedMs = timeToFirstConfirmedMs,
            geometry = FrameGeometry(
                width = lastWidth,
                height = lastHeight,
                rotationDegrees = lastRotation,
                dimensionChanges = dimensionChanges,
                rotationChanges = rotationChanges
            ),
            copyStats = copyStats,
            stageStats = stageStats,
            thermal = ThermalDurationsMs(
                normalMs = thermalDurationsMs[ThermalState.NORMAL.ordinal],
                moderateMs = thermalDurationsMs[ThermalState.MODERATE.ordinal],
                severeMs = thermalDurationsMs[ThermalState.SEVERE.ordinal],
                criticalMs = thermalDurationsMs[ThermalState.CRITICAL.ordinal],
                unavailableMs = thermalDurationsMs[ThermalState.UNAVAILABLE.ordinal],
                fallbackThrottledMs = fallbackThrottledMs,
                measuredAvailable = thermalMeasuredEver,
                transitions = thermalTransitions
            ),
            heap = HeapStats(
                startUsedBytes = heapStartUsed,
                endUsedBytes = heapEndUsed,
                peakUsedBytes = heapPeakUsed,
                maxHeapBytes = heapMaxBytes,
                sampleCount = heapSampleCount
            ),
            recognition = scorer.snapshot(),
            buckets = finalBucketList,
            caveats = caveats
        )

        lastReport = report
        state = if (status == RunStatus.COMPLETE) SessionState.COMPLETE else SessionState.INTERRUPTED
        return report
    }

    private fun buildCaveats(
        metadata: ReportMetadata,
        emptyRun: Boolean,
        status: RunStatus,
        reason: InterruptReason?,
        copyStats: CopyStats
    ): List<String> = buildList {
        add("Delivered count reflects frames reaching PlayerTracker.analyze(); CameraX KEEP_ONLY_LATEST drops before delivery are not measurable.")
        add("Throughput FPS uses counted events divided by elapsed active duration, not averaged instantaneous FPS.")
        add("Recognition checks compare published IDs against manual operator expectations; this is not a verified accuracy measurement.")
        add("JVM heap figures track managed Java heap only, not total process or native/MediaPipe memory.")
        add("Histogram percentiles (median, p95) are approximate for values >= 50 ms; overflow bin starts at 5000 ms (exact max is preserved).")
        if (!metadata.thermalApiAvailable || !thermalMeasuredEver) {
            add("OS thermal status is unavailable on Android API 26-28 or without PowerManager; fallback duty-cycle decisions are reported separately.")
        }
        if (metadata.isEmulator) {
            add("Run recorded on an emulator; timings and thermal behavior do not reflect physical phone performance.")
        }
        if (emptyRun) {
            add("No frames were analyzed during the active window; latency and recognition rates are null.")
        }
        if (status == RunStatus.INTERRUPTED) {
            add("Run ended early (${reason?.name ?: "UNKNOWN"}); treat as incomplete and do not compare as a full run.")
        }
        if (copyStats.fullFrames > 0L) {
            add("Some frames used full-frame pixel copy; inspect copy ratio when evaluating latency.")
        }
        if (droppedTelemetryEvents > 0L) {
            add("Telemetry queue dropped $droppedTelemetryEvents detailed event(s); cumulative counters remain intact where available.")
        }
        if (counterResets > 0L) {
            add("Analyzer counters reset $counterResets time(s) during the run.")
        }
    }
}
