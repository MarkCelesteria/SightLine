package dev.sightline.fieldtest

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import dev.sightline.Action
import dev.sightline.Label
import dev.sightline.game.ScanMode
import dev.sightline.ink
import dev.sightline.lime
import java.util.Locale

private val surface = Color(0xFF253134)
private val muted = Color(0xFFC2D2D5)
private val warn = Color(0xFFFFB74D)
private val danger = Color(0xFFFF6B6B)

@Composable
internal fun FieldTestOverlayStrip(
    state: FieldTestUiState,
    onStop: () -> Unit,
    onDiscard: () -> Unit
) {
    val isWarmUp = state.sessionState == SessionState.WARM_UP
    val secs = (state.remainingMs + 999L) / 1000L
    val mins = secs / 60L
    val remSecs = secs % 60L
    val clock = String.format(Locale.US, "%d:%02d", mins, remSecs)

    Column(
        Modifier
            .fillMaxWidth()
            .background(ink.copy(alpha = 0.92f), RoundedCornerShape(12.dp))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Label(
                    if (isWarmUp) "WARM-UP  $clock" else "FIELD TEST  $clock",
                    14,
                    if (isWarmUp) warn else lime
                )
                val thermal = if (state.liveThermalState == ThermalState.UNAVAILABLE) {
                    "Thermal N/A"
                } else {
                    "Thermal ${state.liveThermalState.name}"
                }
                val fpsText = state.liveAnalyzedFps?.let { String.format(Locale.US, "%.1f fps", it) } ?: "-- fps"
                val latText = state.liveLastLatencyMs?.let { "${it} ms" } ?: "-- ms"
                Label(
                    "${state.config.mode.title} / $fpsText / $latText / $thermal",
                    11,
                    muted
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Action(if (state.liveThermalState == ThermalState.CRITICAL) "STOP NOW" else "Stop", true) {
                    onStop()
                }
                Action("Discard") { onDiscard() }
            }
        }
        val ids = if (state.liveConfirmedLabels.isEmpty()) "None" else state.liveConfirmedLabels.joinToString(", ")
        val fb = if (state.liveFallbackThrottled) "  /  Fallback cooldown" else ""
        Label("Analyzed ${state.analyzedCount}  /  IDs: $ids$fb", 11)
        state.thermalWarning?.let { warning ->
            Label(warning, 11, danger)
        }
    }
}

@Composable
internal fun FieldTestDialog(
    state: FieldTestUiState,
    mode: ScanMode,
    enrolledCount: Int,
    modelReady: Boolean,
    modelError: Boolean,
    onUpdateConfig: (FieldTestConfig) -> Unit,
    onStart: (FieldTestConfig) -> Unit,
    onRetry: () -> Unit,
    onReset: () -> Unit,
    onExport: (FieldTestReport) -> Unit,
    onSelectCompare: (Long?, Long?) -> Unit,
    onSelectReport: (Long) -> Unit,
    onDismiss: () -> Unit
) {
    Dialog(onDismissRequest = onDismiss) {
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = 620.dp)
                .background(ink, RoundedCornerShape(16.dp))
                .verticalScroll(rememberScrollState())
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            when (state.sessionState) {
                SessionState.COMPLETE, SessionState.INTERRUPTED -> {
                    ResultsContent(
                        state = state,
                        onRetry = onRetry,
                        onReset = onReset,
                        onExport = onExport,
                        onSelectCompare = onSelectCompare,
                        onSelectReport = onSelectReport,
                        onDismiss = onDismiss
                    )
                }
                else -> {
                    SetupContent(
                        state = state,
                        mode = mode,
                        enrolledCount = enrolledCount,
                        modelReady = modelReady,
                        modelError = modelError,
                        onUpdateConfig = onUpdateConfig,
                        onStart = onStart,
                        onOpenLastResults = {
                            val first = state.savedReports.firstOrNull()
                            if (first != null) onSelectReport(first.metadata.runId)
                        },
                        onDismiss = onDismiss
                    )
                }
            }
        }
    }
}

@Composable
private fun SetupContent(
    state: FieldTestUiState,
    mode: ScanMode,
    enrolledCount: Int,
    modelReady: Boolean,
    modelError: Boolean,
    onUpdateConfig: (FieldTestConfig) -> Unit,
    onStart: (FieldTestConfig) -> Unit,
    onOpenLastResults: () -> Unit,
    onDismiss: () -> Unit
) {
    val cfg = state.config.copy(mode = mode, enrolledOutfitCount = enrolledCount).normalized()
    Label("Field Test / ${mode.title}", 18, lime)
    Label("Offline numeric summary only. No photos, videos, faces, or names are stored.", 11, muted)

    if (modelError) {
        Banner("Pose engine unavailable. Switch to Markers or restart before testing.", danger)
    } else if (!modelReady) {
        Banner("Pose model is still loading. Wait for the first scanner message.", warn)
    }
    state.errorNote?.let { Banner(it, danger) }

    val needsOutfits = mode == ScanMode.CASUAL && enrolledCount < cfg.preset.requiredIdCount
    if (needsOutfits) {
        Banner("Enroll ${cfg.preset.requiredIdCount} outfits first, or choose a different preset.", warn)
    }

    Label("Preset", 12, lime)
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (preset in TestPreset.entries) {
            Chip(preset.title, cfg.preset == preset) {
                onUpdateConfig(cfg.copy(preset = preset).normalized())
            }
        }
    }
    Label(cfg.preset.testerPrompt, 11, muted)

    if (cfg.preset.expectsIds) {
        Label(
            if (cfg.preset == TestPreset.TWO_PLAYER) "Expected IDs (pick 2 distinct)" else "Expected ID (pick 1)",
            12,
            lime
        )
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            val available = if (mode == ScanMode.CASUAL) enrolledCount else 8
            for (id in 0 until available) {
                val label = FieldTestConfig.formatId(mode, id)
                val selected = id in cfg.expectedIds
                Chip(label, selected) {
                    val next = if (cfg.preset == TestPreset.SINGLE_EXPECTED) {
                        setOf(id)
                    } else {
                        when {
                            selected && cfg.expectedIds.size == 2 -> cfg.expectedIds
                            selected -> cfg.expectedIds
                            cfg.expectedIds.size < 2 -> cfg.expectedIds + id
                            else -> setOf(cfg.expectedIds.last(), id)
                        }
                    }
                    onUpdateConfig(cfg.copy(expectedIds = next).normalized())
                }
            }
        }
    }

    Label("Duration", 12, lime)
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (dur in RunDuration.entries) {
            Chip(dur.label, cfg.durationMs == dur.durationMs) {
                onUpdateConfig(cfg.copy(durationMs = dur.durationMs, warmUpMs = dur.defaultWarmUpMs).normalized())
            }
        }
    }
    if (cfg.durationMs >= RunDuration.LONG_30M.durationMs) {
        Label("Long run: stop early if the phone becomes uncomfortable or thermal hits SEVERE/CRITICAL.", 11, warn)
    }

    Label("Warm-up (excluded from metrics)", 12, lime)
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (wu in listOf(0L, 3_000L, 5_000L)) {
            Chip("${wu / 1000L} s", cfg.warmUpMs == wu) {
                onUpdateConfig(cfg.copy(warmUpMs = wu).normalized())
            }
        }
    }

    Label("Optional manual notes", 12, lime)
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (d in DistanceBand.entries) {
            Chip(d.label, cfg.manualContext.distance == d) {
                onUpdateConfig(cfg.copy(manualContext = cfg.manualContext.copy(distance = d)))
            }
        }
    }
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (l in LightingBand.entries) {
            Chip(l.label, cfg.manualContext.lighting == l) {
                onUpdateConfig(cfg.copy(manualContext = cfg.manualContext.copy(lighting = l)))
            }
        }
    }
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (b in BandsVisible.entries) {
            Chip(b.label, cfg.manualContext.visibleBands == b) {
                onUpdateConfig(cfg.copy(manualContext = cfg.manualContext.copy(visibleBands = b)))
            }
        }
    }

    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!needsOutfits) Action("Start test", modelReady && !modelError) { onStart(cfg) }
        if (state.savedReports.isNotEmpty()) {
            Action("Saved (${state.savedReports.size})") { onOpenLastResults() }
        }
        Action("Close") { onDismiss() }
    }
}

@Composable
private fun ResultsContent(
    state: FieldTestUiState,
    onRetry: () -> Unit,
    onReset: () -> Unit,
    onExport: (FieldTestReport) -> Unit,
    onSelectCompare: (Long?, Long?) -> Unit,
    onSelectReport: (Long) -> Unit,
    onDismiss: () -> Unit
) {
    var showCompare by remember { mutableStateOf(false) }
    val report = state.lastReport ?: run {
        Label("No results available.", 14)
        Action("Close") { onDismiss() }
        return
    }

    val statusColor = when {
        report.status == RunStatus.INTERRUPTED -> warn
        report.emptyRun -> warn
        else -> lime
    }
    val statusText = when {
        report.status == RunStatus.INTERRUPTED -> "INTERRUPTED (${report.interruptReason?.name ?: "EARLY"})"
        report.emptyRun -> "COMPLETE / EMPTY RUN"
        else -> "COMPLETE"
    }

    Label("Run #${report.metadata.runId}  /  $statusText", 16, statusColor)
    Label(
        "${report.config.mode.title} / ${report.config.preset.title} / " +
            "${report.activeDurationMs / 1000.0}s active (warm-up ${report.warmUpDurationMs / 1000.0}s)",
        11,
        muted
    )

    if (report.emptyRun) {
        Banner("Zero frames were analyzed. Check camera framing, lighting, or pose model status before retrying.", warn)
    }
    if (report.status == RunStatus.INTERRUPTED) {
        Banner("Partial run ended early. Do not treat this report as a completed baseline.", warn)
    }

    // Core numeric summary
    MetricRow("Analyzed FPS", fmt(report.analyzedFps, "fps", 1))
    MetricRow("Published FPS", fmt(report.publishedFps, "fps", 1))
    MetricRow("Latency mean / p95", "${fmt(report.latencyMs.meanMs, "ms", 1)} / ${fmt(report.latencyMs.p95Ms, "ms", 1)}")
    MetricRow("Latency med / max", "${fmt(report.latencyMs.medianMs, "ms", 1)} / ${fmt(report.latencyMs.maxMs, "ms", 1)}")
    MetricRow("Gaps > 600 ms", "${report.gapsOver600Ms} (max ${report.maxInterResultGapMs?.let { "$it ms" } ?: "N/A"})")
    MetricRow("First confirmed ID", report.timeToFirstConfirmedMs?.let { "$it ms" } ?: "N/A")
    MetricRow(
        "Frames (del/ana/pub)",
        "${report.counters.delivered} / ${report.counters.analyzed} / ${report.counters.published}"
    )
    MetricRow(
        "Copy (E / R / Full)",
        "${report.copyStats.emptyFrames} / ${report.copyStats.regionFrames} / ${report.copyStats.fullFrames}"
    )
    MetricRow("Peak JVM heap", report.heap.peakUsedBytes?.let { String.format(Locale.US, "%.1f MB", it / (1024.0 * 1024.0)) } ?: "N/A")
    MetricRow(
        "Thermal",
        if (report.thermal.measuredAvailable) {
            "N ${report.thermal.normalMs / 1000}s / M ${report.thermal.moderateMs / 1000}s / " +
                "S ${report.thermal.severeMs / 1000}s / C ${report.thermal.criticalMs / 1000}s"
        } else {
            "Unavailable (API ${report.metadata.androidApiLevel})"
        }
    )

    if (report.recognition.preset != TestPreset.PERF_ONLY) {
        val rec = report.recognition
        Label("Manual expectation check (not verified accuracy)", 12, lime)
        MetricRow("Expected", if (rec.expectedLabels.isEmpty()) "None" else rec.expectedLabels.joinToString(", "))
        MetricRow("Complete match", pct(rec.completeMatchRate, rec.completeMatchFrames, rec.scoredFrames))
        if (rec.preset == TestPreset.EMPTY_SCENE || rec.preset == TestPreset.NO_CONFIRMATION) {
            MetricRow("False confirms", pct(rec.falseConfirmationRate, rec.falseConfirmationFrames, rec.scoredFrames))
        } else {
            MetricRow("Missed frames", pct(rec.missedFrameRate, rec.framesWithMissedExpected, rec.scoredFrames))
        }
        MetricRow("Ambiguous frames", pct(rec.ambiguousRate, rec.ambiguousFrames, rec.scoredFrames))
        MetricRow("No-pose / empty", "${rec.noPoseFrames} / ${rec.analyzedEmptySceneFrames}")
    }

    if (state.savedReports.size >= 2) {
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Chip(if (showCompare) "Hide compare" else "Compare runs", showCompare) { showCompare = !showCompare }
            for (saved in state.savedReports) {
                Chip("#${saved.metadata.runId} ${saved.config.mode.title}", saved.metadata.runId == report.metadata.runId) {
                    onSelectReport(saved.metadata.runId)
                }
            }
        }
        if (showCompare) {
            val base = state.savedReports.firstOrNull { it.metadata.runId == state.compareBaselineRunId }
                ?: state.savedReports.firstOrNull { it.metadata.runId != report.metadata.runId }
            val tgt = report
            if (base != null && base.metadata.runId != tgt.metadata.runId) {
                val cmp = FieldTestComparison.compare(base, tgt)
                Label("Compare #${base.metadata.runId} -> #${tgt.metadata.runId}", 12, lime)
                if (state.savedReports.size >= 3) {
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (saved in state.savedReports.filter { it.metadata.runId != tgt.metadata.runId }) {
                            Chip("Base #${saved.metadata.runId}", saved.metadata.runId == base.metadata.runId) {
                                onSelectCompare(saved.metadata.runId, tgt.metadata.runId)
                            }
                        }
                    }
                }
                if (!cmp.compatible) {
                    Banner("Incomparable: " + cmp.warnings.joinToString(" "), warn)
                }
                for (d in cmp.deltas) {
                    val deltaStr = d.signedDelta?.let {
                        val sign = if (it >= 0.0) "+" else ""
                        String.format(Locale.US, "%s%.2f %s", sign, it, d.unit)
                    } ?: "N/A"
                    MetricRow(d.label, deltaStr)
                }
            } else {
                Label("Select a different saved run as baseline.", 11, muted)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (saved in state.savedReports.filter { it.metadata.runId != tgt.metadata.runId }) {
                        Chip("Base #${saved.metadata.runId}", false) {
                            onSelectCompare(saved.metadata.runId, tgt.metadata.runId)
                        }
                    }
                }
            }
        }
    }

    Label("Caveats: ${report.caveats.take(3).joinToString(" ")}", 10, muted)
    state.exportMessage?.let { Banner(it, lime) }
    state.errorNote?.let { Banner(it, danger) }

    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Action(
            if (state.exportInProgress) "Exporting..." else if (report.status == RunStatus.COMPLETE) "Export JSON" else "Export partial",
            !state.exportInProgress
        ) {
            if (!state.exportInProgress) onExport(report)
        }
        Action("Retry") { onRetry() }
        Action("Reset") { onReset() }
        Action("Close") { onDismiss() }
    }
}

@Composable
private fun Chip(text: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .background(if (selected) lime else surface, RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 9.dp)
    ) {
        Label(text, 11, if (selected) ink else Color.White)
    }
}

@Composable
private fun Banner(text: String, color: Color) {
    Box(
        Modifier
            .fillMaxWidth()
            .background(surface, RoundedCornerShape(8.dp))
            .padding(8.dp)
    ) {
        Label(text, 11, color)
    }
}

@Composable
private fun MetricRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Label(label, 11, muted)
        Label(value, 11, Color.White)
    }
}

private fun fmt(value: Double?, unit: String, decimals: Int): String =
    if (value == null || !value.isFinite()) "N/A"
    else String.format(Locale.US, "%.${decimals}f %s", value, unit)

private fun pct(rate: Double?, num: Long, denom: Long): String =
    if (rate == null || denom == 0L) "N/A (0 frames)"
    else String.format(Locale.US, "%.1f%% (%d/%d)", rate * 100.0, num, denom)
