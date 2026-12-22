package dev.sightline.fieldtest

/**
 * Pure-Kotlin comparison between two completed or interrupted [FieldTestReport]s.
 * Computes signed deltas, percentage-point differences for rates, zero-baseline safe
 * behavior, and explicit incompatibility warnings.
 */
data class MetricDelta(
    val label: String,
    val unit: String,
    val baseline: Double?,
    val target: Double?,
    val signedDelta: Double?,
    val isPercentagePoint: Boolean = false,
    val note: String? = null
)

data class ComparisonResult(
    val baselineRunId: Long,
    val targetRunId: Long,
    val compatible: Boolean,
    val warnings: List<String>,
    val deltas: List<MetricDelta>
)

object FieldTestComparison {
    fun compare(baseline: FieldTestReport, target: FieldTestReport): ComparisonResult {
        val warnings = mutableListOf<String>()
        if (baseline.config.mode != target.config.mode) {
            warnings.add("Different mode: ${baseline.config.mode.title} vs ${target.config.mode.title}.")
        }
        if (baseline.config.preset != target.config.preset) {
            warnings.add("Different expectation preset: ${baseline.config.preset.title} vs ${target.config.preset.title}.")
        } else if (baseline.config.expectedIds != target.config.expectedIds) {
            warnings.add("Different expected IDs.")
        }
        if (baseline.config.durationMs != target.config.durationMs) {
            warnings.add("Different target duration: ${baseline.config.durationMs / 1000}s vs ${target.config.durationMs / 1000}s.")
        }
        if (baseline.config.warmUpMs != target.config.warmUpMs) {
            warnings.add("Different warm-up duration: ${baseline.config.warmUpMs / 1000}s vs ${target.config.warmUpMs / 1000}s.")
        }
        if (baseline.status != RunStatus.COMPLETE || target.status != RunStatus.COMPLETE) {
            warnings.add("At least one run was interrupted and is incomplete.")
        }
        if (baseline.emptyRun || target.emptyRun) {
            warnings.add("At least one run has zero analyzed frames.")
        }
        if (baseline.metadata.targetAnalysisSize != target.metadata.targetAnalysisSize) {
            warnings.add("Different target analysis size: ${baseline.metadata.targetAnalysisSize} vs ${target.metadata.targetAnalysisSize}.")
        }
        if (baseline.geometry.width != target.geometry.width || baseline.geometry.height != target.geometry.height) {
            warnings.add("Different frame dimensions observed.")
        }
        if (baseline.thermal.measuredAvailable != target.thermal.measuredAvailable) {
            warnings.add("Thermal API availability differs between runs.")
        }
        if (!baseline.analyzerAvailable || !target.analyzerAvailable) {
            warnings.add("Analyzer unavailable in at least one run.")
        }

        val deltas = buildList {
            add(numeric("Analyzed FPS", "fps", baseline.analyzedFps, target.analyzedFps))
            add(numeric("Published FPS", "fps", baseline.publishedFps, target.publishedFps))
            add(numeric("Mean latency", "ms", baseline.latencyMs.meanMs, target.latencyMs.meanMs))
            add(numeric("Median latency", "ms", baseline.latencyMs.medianMs, target.latencyMs.medianMs))
            add(numeric("p95 latency", "ms", baseline.latencyMs.p95Ms, target.latencyMs.p95Ms))
            add(numeric("Max latency", "ms", baseline.latencyMs.maxMs, target.latencyMs.maxMs))
            add(numeric("Gaps > 600 ms", "count", baseline.gapsOver600Ms.toDouble(), target.gapsOver600Ms.toDouble()))
            add(numeric("Time to first ID", "ms", baseline.timeToFirstConfirmedMs?.toDouble(), target.timeToFirstConfirmedMs?.toDouble()))
            add(ratePp("Full-frame copy rate", baseline.copyStats.fullFrameRatio, target.copyStats.fullFrameRatio))
            add(numeric("Avg copied pixels", "px/frame", baseline.copyStats.avgCopiedPixelsPerAnalyzed, target.copyStats.avgCopiedPixelsPerAnalyzed))
            add(ratePp("Complete match rate", baseline.recognition.completeMatchRate, target.recognition.completeMatchRate))
            add(ratePp("False confirmation rate", baseline.recognition.falseConfirmationRate, target.recognition.falseConfirmationRate))
            add(ratePp("Ambiguous frame rate", baseline.recognition.ambiguousRate, target.recognition.ambiguousRate))
            add(numeric("Peak JVM heap", "MB", bytesToMb(baseline.heap.peakUsedBytes), bytesToMb(target.heap.peakUsedBytes)))
        }

        return ComparisonResult(
            baselineRunId = baseline.metadata.runId,
            targetRunId = target.metadata.runId,
            compatible = warnings.isEmpty(),
            warnings = warnings,
            deltas = deltas
        )
    }

    private fun bytesToMb(bytes: Long?): Double? = bytes?.let { it / (1024.0 * 1024.0) }

    private fun numeric(label: String, unit: String, base: Double?, tgt: Double?): MetricDelta {
        val delta = if (base != null && tgt != null && base.isFinite() && tgt.isFinite()) tgt - base else null
        val note = when {
            base == null || tgt == null -> "Unavailable in at least one run"
            base == 0.0 -> "Zero baseline; showing signed difference only"
            else -> null
        }
        return MetricDelta(label, unit, base, tgt, delta, isPercentagePoint = false, note = note)
    }

    private fun ratePp(label: String, base: Double?, tgt: Double?): MetricDelta {
        val basePct = base?.takeIf { it.isFinite() }?.times(100.0)
        val tgtPct = tgt?.takeIf { it.isFinite() }?.times(100.0)
        val delta = if (basePct != null && tgtPct != null) tgtPct - basePct else null
        val note = when {
            basePct == null || tgtPct == null -> "Unavailable in at least one run"
            basePct == 0.0 -> "Zero baseline; showing percentage-point diff"
            else -> null
        }
        return MetricDelta(label, "pp", basePct, tgtPct, delta, isPercentagePoint = true, note = note)
    }
}
