package dev.sightline.fieldtest

import java.util.Locale

/**
 * Pure-Kotlin, locale-independent UTF-8 JSON serializer for [FieldTestReport].
 *
 * Avoids Android org.json stubs so serialization runs identically on the JVM and on-device.
 * Non-finite doubles (NaN, Infinity) are always emitted as explicit JSON null.
 */
object FieldTestJson {
    fun serialize(report: FieldTestReport): String {
        val sb = StringBuilder(4096)
        sb.append("{\n")
        field(sb, 1, "metadata") { writeMetadata(sb, report.metadata) }
        comma(sb)
        field(sb, 1, "config") { writeConfig(sb, report.config) }
        comma(sb)
        field(sb, 1, "status") { str(sb, report.status.name) }
        comma(sb)
        field(sb, 1, "interruptReason") { strOrNull(sb, report.interruptReason?.name) }
        comma(sb)
        field(sb, 1, "analyzerAvailable") { sb.append(report.analyzerAvailable) }
        comma(sb)
        field(sb, 1, "emptyRun") { sb.append(report.emptyRun) }
        comma(sb)
        field(sb, 1, "activeDurationMs") { sb.append(report.activeDurationMs) }
        comma(sb)
        field(sb, 1, "warmUpDurationMs") { sb.append(report.warmUpDurationMs) }
        comma(sb)
        field(sb, 1, "analyzedFps") { numOrNull(sb, report.analyzedFps) }
        comma(sb)
        field(sb, 1, "publishedFps") { numOrNull(sb, report.publishedFps) }
        comma(sb)
        field(sb, 1, "counters") { writeCounters(sb, report.counters) }
        comma(sb)
        field(sb, 1, "latencyMs") { writeDurationStats(sb, report.latencyMs) }
        comma(sb)
        field(sb, 1, "gapsOver600Ms") { sb.append(report.gapsOver600Ms) }
        comma(sb)
        field(sb, 1, "maxInterResultGapMs") { longOrNull(sb, report.maxInterResultGapMs) }
        comma(sb)
        field(sb, 1, "timeToFirstConfirmedMs") { longOrNull(sb, report.timeToFirstConfirmedMs) }
        comma(sb)
        field(sb, 1, "geometry") { writeGeometry(sb, report.geometry) }
        comma(sb)
        field(sb, 1, "copyStats") { writeCopyStats(sb, report.copyStats) }
        comma(sb)
        field(sb, 1, "stageStats") {
            val s = report.stageStats
            if (s == null) sb.append("null") else writeStageStats(sb, s)
        }
        comma(sb)
        field(sb, 1, "thermal") { writeThermal(sb, report.thermal) }
        comma(sb)
        field(sb, 1, "heap") { writeHeap(sb, report.heap) }
        comma(sb)
        field(sb, 1, "recognition") { writeRecognition(sb, report.recognition) }
        comma(sb)
        field(sb, 1, "buckets") { writeBuckets(sb, report.buckets) }
        comma(sb)
        field(sb, 1, "caveats") { writeStringArray(sb, report.caveats) }
        sb.append("\n}\n")
        return sb.toString()
    }

    private fun writeMetadata(sb: StringBuilder, m: ReportMetadata) {
        sb.append("{\n")
        field(sb, 2, "schemaVersion") { str(sb, m.schemaVersion) }
        comma(sb)
        field(sb, 2, "runId") { sb.append(m.runId) }
        comma(sb)
        field(sb, 2, "appVersionName") { str(sb, m.appVersionName) }
        comma(sb)
        field(sb, 2, "appVersionCode") { sb.append(m.appVersionCode) }
        comma(sb)
        field(sb, 2, "androidApiLevel") { sb.append(m.androidApiLevel) }
        comma(sb)
        field(sb, 2, "deviceModel") { str(sb, m.deviceModel) }
        comma(sb)
        field(sb, 2, "manufacturer") { str(sb, m.manufacturer) }
        comma(sb)
        field(sb, 2, "isEmulator") { sb.append(m.isEmulator) }
        comma(sb)
        field(sb, 2, "createdEpochMs") { sb.append(m.createdEpochMs) }
        comma(sb)
        field(sb, 2, "thermalApiAvailable") { sb.append(m.thermalApiAvailable) }
        comma(sb)
        field(sb, 2, "targetAnalysisSize") { str(sb, m.targetAnalysisSize) }
        sb.append("\n  }")
    }

    private fun writeConfig(sb: StringBuilder, c: FieldTestConfig) {
        sb.append("{\n")
        field(sb, 2, "mode") { str(sb, c.mode.name) }
        comma(sb)
        field(sb, 2, "preset") { str(sb, c.preset.name) }
        comma(sb)
        field(sb, 2, "durationMs") { sb.append(c.durationMs) }
        comma(sb)
        field(sb, 2, "warmUpMs") { sb.append(c.warmUpMs) }
        comma(sb)
        field(sb, 2, "bucketMs") { sb.append(c.bucketMs) }
        comma(sb)
        field(sb, 2, "expectedIds") {
            sb.append('[')
            val sorted = c.expectedIds.sorted()
            for ((i, id) in sorted.withIndex()) {
                if (i > 0) sb.append(", ")
                sb.append(id)
            }
            sb.append(']')
        }
        comma(sb)
        field(sb, 2, "expectedLabels") {
            writeStringArray(sb, c.expectedIds.sorted().map { FieldTestConfig.formatId(c.mode, it) })
        }
        comma(sb)
        field(sb, 2, "enrolledOutfitCount") { sb.append(c.enrolledOutfitCount) }
        comma(sb)
        field(sb, 2, "manualContext") {
            sb.append("{\n")
            field(sb, 3, "distance") { str(sb, c.manualContext.distance.name) }
            comma(sb)
            field(sb, 3, "lighting") { str(sb, c.manualContext.lighting.name) }
            comma(sb)
            field(sb, 3, "visibleBands") { str(sb, c.manualContext.visibleBands.name) }
            sb.append("\n    }")
        }
        sb.append("\n  }")
    }

    private fun writeCounters(sb: StringBuilder, c: CounterDeltas) {
        sb.append("{\n")
        field(sb, 2, "delivered") { sb.append(c.delivered) }
        comma(sb)
        field(sb, 2, "analyzed") { sb.append(c.analyzed) }
        comma(sb)
        field(sb, 2, "published") { sb.append(c.published) }
        comma(sb)
        field(sb, 2, "skippedNotReady") { sb.append(c.skippedNotReady) }
        comma(sb)
        field(sb, 2, "skippedNonMonotonic") { sb.append(c.skippedNonMonotonic) }
        comma(sb)
        field(sb, 2, "skippedThermal") { sb.append(c.skippedThermal) }
        comma(sb)
        field(sb, 2, "skippedFallback") { sb.append(c.skippedFallback) }
        comma(sb)
        field(sb, 2, "skippedInvalidTransform") { sb.append(c.skippedInvalidTransform) }
        comma(sb)
        field(sb, 2, "unclassified") { sb.append(c.unclassified) }
        comma(sb)
        field(sb, 2, "counterResets") { sb.append(c.counterResets) }
        comma(sb)
        field(sb, 2, "droppedTelemetryEvents") { sb.append(c.droppedTelemetryEvents) }
        comma(sb)
        field(sb, 2, "warmUpInFlightExcluded") { sb.append(c.warmUpInFlightExcluded) }
        comma(sb)
        field(sb, 2, "inFlightAtEnd") { sb.append(c.inFlightAtEnd) }
        sb.append("\n  }")
    }

    private fun writeDurationStats(sb: StringBuilder, d: DurationStats, indent: Int = 2) {
        val pad = "  ".repeat(indent)
        sb.append("{\n")
        field(sb, indent + 1, "count") { sb.append(d.count) }
        comma(sb)
        field(sb, indent + 1, "meanMs") { numOrNull(sb, d.meanMs) }
        comma(sb)
        field(sb, indent + 1, "medianMs") { numOrNull(sb, d.medianMs) }
        comma(sb)
        field(sb, indent + 1, "p95Ms") { numOrNull(sb, d.p95Ms) }
        comma(sb)
        field(sb, indent + 1, "maxMs") { numOrNull(sb, d.maxMs) }
        comma(sb)
        field(sb, indent + 1, "minMs") { numOrNull(sb, d.minMs) }
        comma(sb)
        field(sb, indent + 1, "overflowCount") { sb.append(d.overflowCount) }
        comma(sb)
        field(sb, indent + 1, "approximate") { sb.append(d.approximate) }
        sb.append('\n').append(pad).append('}')
    }

    private fun writeGeometry(sb: StringBuilder, g: FrameGeometry) {
        sb.append("{\n")
        field(sb, 2, "width") { intOrNull(sb, g.width) }
        comma(sb)
        field(sb, 2, "height") { intOrNull(sb, g.height) }
        comma(sb)
        field(sb, 2, "rotationDegrees") { intOrNull(sb, g.rotationDegrees) }
        comma(sb)
        field(sb, 2, "dimensionChanges") { sb.append(g.dimensionChanges) }
        comma(sb)
        field(sb, 2, "rotationChanges") { sb.append(g.rotationChanges) }
        sb.append("\n  }")
    }

    private fun writeCopyStats(sb: StringBuilder, c: CopyStats) {
        sb.append("{\n")
        field(sb, 2, "emptyFrames") { sb.append(c.emptyFrames) }
        comma(sb)
        field(sb, 2, "regionFrames") { sb.append(c.regionFrames) }
        comma(sb)
        field(sb, 2, "fullFrames") { sb.append(c.fullFrames) }
        comma(sb)
        field(sb, 2, "totalCopiedPixels") { sb.append(c.totalCopiedPixels) }
        comma(sb)
        field(sb, 2, "avgCopiedPixelsPerAnalyzed") { numOrNull(sb, c.avgCopiedPixelsPerAnalyzed) }
        comma(sb)
        field(sb, 2, "emptyRatio") { numOrNull(sb, c.emptyRatio) }
        comma(sb)
        field(sb, 2, "regionRatio") { numOrNull(sb, c.regionRatio) }
        comma(sb)
        field(sb, 2, "fullFrameRatio") { numOrNull(sb, c.fullFrameRatio) }
        sb.append("\n  }")
    }

    private fun writeStageStats(sb: StringBuilder, s: StageStats) {
        sb.append("{\n")
        field(sb, 2, "convertMs") { writeDurationStats(sb, s.convertUs, 2) }
        comma(sb)
        field(sb, 2, "rotateMs") { writeDurationStats(sb, s.rotateUs, 2) }
        comma(sb)
        field(sb, 2, "inferenceMs") { writeDurationStats(sb, s.inferenceUs, 2) }
        comma(sb)
        field(sb, 2, "copyMs") { writeDurationStats(sb, s.copyUs, 2) }
        comma(sb)
        field(sb, 2, "matchMs") { writeDurationStats(sb, s.matchUs, 2) }
        comma(sb)
        field(sb, 2, "mapMs") { writeDurationStats(sb, s.mapUs, 2) }
        sb.append("\n  }")
    }

    private fun writeThermal(sb: StringBuilder, t: ThermalDurationsMs) {
        sb.append("{\n")
        field(sb, 2, "normalMs") { sb.append(t.normalMs) }
        comma(sb)
        field(sb, 2, "moderateMs") { sb.append(t.moderateMs) }
        comma(sb)
        field(sb, 2, "severeMs") { sb.append(t.severeMs) }
        comma(sb)
        field(sb, 2, "criticalMs") { sb.append(t.criticalMs) }
        comma(sb)
        field(sb, 2, "unavailableMs") { sb.append(t.unavailableMs) }
        comma(sb)
        field(sb, 2, "fallbackThrottledMs") { sb.append(t.fallbackThrottledMs) }
        comma(sb)
        field(sb, 2, "measuredAvailable") { sb.append(t.measuredAvailable) }
        comma(sb)
        field(sb, 2, "transitions") { sb.append(t.transitions) }
        sb.append("\n  }")
    }

    private fun writeHeap(sb: StringBuilder, h: HeapStats) {
        sb.append("{\n")
        field(sb, 2, "startUsedBytes") { longOrNull(sb, h.startUsedBytes) }
        comma(sb)
        field(sb, 2, "endUsedBytes") { longOrNull(sb, h.endUsedBytes) }
        comma(sb)
        field(sb, 2, "peakUsedBytes") { longOrNull(sb, h.peakUsedBytes) }
        comma(sb)
        field(sb, 2, "maxHeapBytes") { longOrNull(sb, h.maxHeapBytes) }
        comma(sb)
        field(sb, 2, "sampleCount") { sb.append(h.sampleCount) }
        sb.append("\n  }")
    }

    private fun writeRecognition(sb: StringBuilder, r: RecognitionSummary) {
        sb.append("{\n")
        field(sb, 2, "preset") { str(sb, r.preset.name) }
        comma(sb)
        field(sb, 2, "expectedLabels") { writeStringArray(sb, r.expectedLabels) }
        comma(sb)
        field(sb, 2, "scoredFrames") { sb.append(r.scoredFrames) }
        comma(sb)
        field(sb, 2, "analyzedEmptySceneFrames") { sb.append(r.analyzedEmptySceneFrames) }
        comma(sb)
        field(sb, 2, "noPoseFrames") { sb.append(r.noPoseFrames) }
        comma(sb)
        field(sb, 2, "completeMatchFrames") { sb.append(r.completeMatchFrames) }
        comma(sb)
        field(sb, 2, "framesWithMissedExpected") { sb.append(r.framesWithMissedExpected) }
        comma(sb)
        field(sb, 2, "missedExpectedIdCount") { sb.append(r.missedExpectedIdCount) }
        comma(sb)
        field(sb, 2, "framesWithUnexpected") { sb.append(r.framesWithUnexpected) }
        comma(sb)
        field(sb, 2, "unexpectedIdCount") { sb.append(r.unexpectedIdCount) }
        comma(sb)
        field(sb, 2, "falseConfirmationFrames") { sb.append(r.falseConfirmationFrames) }
        comma(sb)
        field(sb, 2, "ambiguousFrames") { sb.append(r.ambiguousFrames) }
        comma(sb)
        field(sb, 2, "unconfirmedPoseFrames") { sb.append(r.unconfirmedPoseFrames) }
        comma(sb)
        field(sb, 2, "unconfirmedDurationMs") { sb.append(r.unconfirmedDurationMs) }
        comma(sb)
        field(sb, 2, "completeMatchRate") { numOrNull(sb, r.completeMatchRate) }
        comma(sb)
        field(sb, 2, "falseConfirmationRate") { numOrNull(sb, r.falseConfirmationRate) }
        comma(sb)
        field(sb, 2, "ambiguousRate") { numOrNull(sb, r.ambiguousRate) }
        comma(sb)
        field(sb, 2, "missedFrameRate") { numOrNull(sb, r.missedFrameRate) }
        comma(sb)
        field(sb, 2, "unexpectedFrameRate") { numOrNull(sb, r.unexpectedFrameRate) }
        sb.append("\n  }")
    }

    private fun writeBuckets(sb: StringBuilder, buckets: List<TimeBucket>) {
        if (buckets.isEmpty()) {
            sb.append("[]")
            return
        }
        sb.append("[\n")
        for ((i, b) in buckets.withIndex()) {
            if (i > 0) sb.append(",\n")
            sb.append("    {\n")
            field(sb, 3, "index") { sb.append(b.index) }
            comma(sb)
            field(sb, 3, "startOffsetMs") { sb.append(b.startOffsetMs) }
            comma(sb)
            field(sb, 3, "endOffsetMs") { sb.append(b.endOffsetMs) }
            comma(sb)
            field(sb, 3, "durationMs") { sb.append(b.durationMs) }
            comma(sb)
            field(sb, 3, "isPartial") { sb.append(b.isPartial) }
            comma(sb)
            field(sb, 3, "delivered") { sb.append(b.delivered) }
            comma(sb)
            field(sb, 3, "analyzed") { sb.append(b.analyzed) }
            comma(sb)
            field(sb, 3, "published") { sb.append(b.published) }
            comma(sb)
            field(sb, 3, "skipped") { sb.append(b.skipped) }
            comma(sb)
            field(sb, 3, "analyzedFps") { numOrNull(sb, b.analyzedFps) }
            comma(sb)
            field(sb, 3, "publishedFps") { numOrNull(sb, b.publishedFps) }
            comma(sb)
            field(sb, 3, "meanLatencyMs") { numOrNull(sb, b.meanLatencyMs) }
            comma(sb)
            field(sb, 3, "maxLatencyMs") { numOrNull(sb, b.maxLatencyMs) }
            comma(sb)
            field(sb, 3, "p95LatencyMs") { numOrNull(sb, b.p95LatencyMs) }
            comma(sb)
            field(sb, 3, "gapsOver600Ms") { sb.append(b.gapsOver600Ms) }
            comma(sb)
            field(sb, 3, "dominantThermal") { str(sb, b.dominantThermal.name) }
            comma(sb)
            field(sb, 3, "fallbackThrottled") { sb.append(b.fallbackThrottled) }
            comma(sb)
            field(sb, 3, "fullFrameRatio") { numOrNull(sb, b.fullFrameRatio) }
            comma(sb)
            field(sb, 3, "heapUsedBytes") { longOrNull(sb, b.heapUsedBytes) }
            sb.append("\n    }")
        }
        sb.append("\n  ]")
    }

    private fun writeStringArray(sb: StringBuilder, values: List<String>) {
        if (values.isEmpty()) {
            sb.append("[]")
            return
        }
        sb.append("[\n")
        for ((i, v) in values.withIndex()) {
            if (i > 0) sb.append(",\n")
            sb.append("    ")
            str(sb, v)
        }
        sb.append("\n  ]")
    }

    private inline fun field(sb: StringBuilder, indent: Int, name: String, value: () -> Unit) {
        repeat(indent) { sb.append("  ") }
        str(sb, name)
        sb.append(": ")
        value()
    }

    private fun comma(sb: StringBuilder) {
        sb.append(",\n")
    }

    private fun numOrNull(sb: StringBuilder, value: Double?) {
        if (value == null || !value.isFinite()) {
            sb.append("null")
        } else {
            val formatted = String.format(Locale.US, "%.4f", value)
            if (formatted == "-0.0000") sb.append("0.0")
            else sb.append(trimTrailingZeros(formatted))
        }
    }

    private fun trimTrailingZeros(s: String): String {
        if (!s.contains('.')) return s
        var end = s.length
        while (end > 0 && s[end - 1] == '0') end--
        if (end > 0 && s[end - 1] == '.') end++
        return s.substring(0, end)
    }

    private fun longOrNull(sb: StringBuilder, value: Long?) {
        if (value == null) sb.append("null") else sb.append(value)
    }

    private fun intOrNull(sb: StringBuilder, value: Int?) {
        if (value == null) sb.append("null") else sb.append(value)
    }

    private fun strOrNull(sb: StringBuilder, value: String?) {
        if (value == null) sb.append("null") else str(sb, value)
    }

    internal fun str(sb: StringBuilder, raw: String) {
        sb.append('"')
        for (ch in raw) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\u2028' -> sb.append("\\u2028")
                '\u2029' -> sb.append("\\u2029")
                else -> {
                    if (ch.code < 0x20) {
                        sb.append(String.format(Locale.US, "\\u%04x", ch.code))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        sb.append('"')
    }
}
