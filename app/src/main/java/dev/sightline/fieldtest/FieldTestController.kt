package dev.sightline.fieldtest

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import dev.sightline.BuildConfig
import dev.sightline.game.ScanMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicLong

internal const val MAX_SAVED_REPORTS = 8
private const val EVENT_QUEUE_CAPACITY = 512
private const val TICK_INTERVAL_MS = 200L
private const val UI_UPDATE_INTERVAL_MS = 1_000L

/**
 * Fixed-capacity, non-blocking bridge from the single CameraX analysis worker to the main-thread
 * [FieldTestController]. Never sleeps, never throws when full, and retains no image/frame refs.
 */
internal class FieldTestRecorder(val runId: Long) {
    private val queue = ArrayBlockingQueue<FieldTestEvent>(EVENT_QUEUE_CAPACITY)
    private val dropped = AtomicLong(0L)

    fun offer(event: FieldTestEvent) {
        if (event.runId != runId) return
        if (!queue.offer(event)) {
            dropped.incrementAndGet()
        }
    }

    fun drainTo(out: MutableList<FieldTestEvent>) {
        queue.drainTo(out)
    }

    fun consumeDroppedCount(): Long = dropped.getAndSet(0L)
}

/**
 * Bounded, process-scoped in-memory store for recent reports so summaries survive
 * activity recreation (e.g., rotation) without writing anything to disk automatically.
 * Holds only pure immutable numeric reports (no Context, View, Bitmap, or camera refs).
 */
internal object FieldTestStore {
    // Keep IDs and saved results on the same lifetime across Activity recreation.
    val runIds = AtomicLong()
    private val reports = ArrayDeque<FieldTestReport>(MAX_SAVED_REPORTS)

    @Synchronized
    fun add(report: FieldTestReport) {
        reports.removeAll { it.metadata.runId == report.metadata.runId }
        reports.addFirst(report)
        while (reports.size > MAX_SAVED_REPORTS) {
            reports.removeLast()
        }
    }

    @Synchronized
    fun list(): List<FieldTestReport> = reports.toList()

    @Synchronized
    fun clear() {
        reports.clear()
    }
}

/**
 * Main-thread coordinator owning [FieldTestEngine] and periodic tick/drain scheduling.
 * Disk writes happen only on explicit user export via [exportReport] on [Dispatchers.IO].
 */
internal class FieldTestController(
    private val appContext: Context,
    private val scope: CoroutineScope,
    private val isEmulator: Boolean,
    private val targetAnalysisSize: String,
    private val attachRecorder: (FieldTestRecorder?) -> Unit,
    private val requestBoundary: (Long) -> Unit,
    private val onState: (FieldTestUiState) -> Unit
) {
    private val engine = FieldTestEngine(
        runIds = FieldTestStore.runIds,
        metadataProvider = { runId, epochMs ->
            ReportMetadata(
                schemaVersion = FIELD_TEST_SCHEMA_VERSION,
                runId = runId,
                appVersionName = BuildConfig.VERSION_NAME,
                appVersionCode = BuildConfig.VERSION_CODE,
                androidApiLevel = Build.VERSION.SDK_INT,
                deviceModel = Build.MODEL ?: "Unknown",
                manufacturer = Build.MANUFACTURER ?: "Unknown",
                isEmulator = isEmulator,
                createdEpochMs = epochMs,
                thermalApiAvailable = Build.VERSION.SDK_INT >= 29,
                targetAnalysisSize = targetAnalysisSize
            )
        },
        epochMsProvider = { System.currentTimeMillis() },
        heapReader = {
            val rt = Runtime.getRuntime()
            val used = (rt.totalMemory() - rt.freeMemory()).coerceAtLeast(0L)
            used to rt.maxMemory()
        }
    )

    private var activeRecorder: FieldTestRecorder? = null
    private var tickJob: Job? = null
    private val drainBuffer = ArrayList<FieldTestEvent>(64)
    private var lastUiEmitMs = Long.MIN_VALUE

    private var exportMessage: String? = null
    private var exportInProgress = false
    private var errorNote: String? = null
    private var compareBaselineId: Long? = null
    private var compareTargetId: Long? = null
    private var pendingExportReport: FieldTestReport? = null
    private var viewingSavedResults = false

    fun currentState(): FieldTestUiState = buildUiState(SystemClock.elapsedRealtime())

    fun openSetup(mode: ScanMode, enrolledOutfitCount: Int) {
        exportMessage = null
        errorNote = null
        viewingSavedResults = false
        val updated = engine.config.copy(mode = mode, enrolledOutfitCount = enrolledOutfitCount)
        engine.openSetup(updated)
        emit(force = true)
    }

    fun updateConfig(config: FieldTestConfig) {
        engine.updateConfig(config)
        emit(force = true)
    }

    fun start(
        config: FieldTestConfig,
        analyzerAvailable: Boolean,
        hasCameraPermission: Boolean,
        modelFailed: Boolean
    ): Boolean {
        if (config.mode == ScanMode.CASUAL && config.enrolledOutfitCount < config.preset.requiredIdCount) {
            errorNote = "Enroll the expected outfits before testing."
            emit(force = true)
            return false
        }
        if (!hasCameraPermission) {
            errorNote = "Camera permission is required before starting a field test."
            emit(force = true)
            return false
        }
        if (modelFailed) {
            errorNote = "Pose engine failed to load. Switch to Markers or restart the app."
            emit(force = true)
            return false
        }
        if (!analyzerAvailable) {
            errorNote = "Pose model is still loading. Wait for the scanner before starting."
            emit(force = true)
            return false
        }
        exportMessage = null
        errorNote = null
        viewingSavedResults = false
        val now = SystemClock.elapsedRealtime()
        // No reading exists until the analysis worker reports one.
        val initialThermal = ThermalState.UNAVAILABLE
        val runId = engine.start(
            nowMs = now,
            newConfig = config,
            analyzerInitiallyAvailable = true,
            initialThermal = initialThermal
        ) ?: return false

        val recorder = FieldTestRecorder(runId)
        activeRecorder = recorder
        attachRecorder(recorder)
        requestBoundary(runId)
        startTicker()
        emit(force = true)
        return true
    }

    fun retry(
        analyzerAvailable: Boolean,
        hasCameraPermission: Boolean,
        modelFailed: Boolean
    ): Boolean {
        val previous = pendingExportReport?.config ?: engine.config
        if (previous.mode != engine.config.mode || previous.enrolledOutfitCount != engine.config.enrolledOutfitCount) {
            openSetup(engine.config.mode, engine.config.enrolledOutfitCount)
            return false
        }
        return start(previous, analyzerAvailable, hasCameraPermission, modelFailed)
    }

    fun stop(reason: InterruptReason = InterruptReason.USER_STOP) {
        val recorder = activeRecorder
        val now = SystemClock.elapsedRealtime()
        drainRecorder(recorder)
        val report = if (engine.state == SessionState.COMPLETE || engine.state == SessionState.INTERRUPTED) {
            // The last queued frame may itself have finished the run.
            engine.lastReport
        } else if (reason == InterruptReason.USER_STOP) {
            engine.stop(now)
        } else {
            engine.interrupt(reason, now)
        }
        detachAndStopTicker()
        if (report != null) {
            FieldTestStore.add(report)
            selectDefaultComparison(report)
        }
        emit(force = true)
    }

    fun discard() {
        detachAndStopTicker()
        engine.cancel()
        viewingSavedResults = false
        exportMessage = null
        errorNote = null
        emit(force = true)
    }

    fun closePanel() {
        if (engine.state == SessionState.WARM_UP || engine.state == SessionState.ACTIVE) return
        engine.cancel()
        viewingSavedResults = false
        exportMessage = null
        errorNote = null
        emit(force = true)
    }

    fun reset() {
        detachAndStopTicker()
        engine.reset()
        viewingSavedResults = false
        exportMessage = null
        errorNote = null
        emit(force = true)
    }

    fun interruptIfRunning(reason: InterruptReason) {
        if (engine.state == SessionState.WARM_UP || engine.state == SessionState.ACTIVE) {
            stop(reason)
        }
    }

    fun setComparePair(baselineId: Long?, targetId: Long?) {
        compareBaselineId = baselineId
        compareTargetId = targetId
        emit(force = true)
    }

    fun showSavedReport(runId: Long) {
        val found = FieldTestStore.list().firstOrNull { it.metadata.runId == runId } ?: return
        pendingExportReport = found
        viewingSavedResults = true
        compareTargetId = found.metadata.runId
        if (compareBaselineId == found.metadata.runId) {
            compareBaselineId = FieldTestStore.list().firstOrNull { it.metadata.runId != found.metadata.runId }?.metadata?.runId
        }
        exportMessage = null
        emit(force = true)
    }

    fun prepareExport(report: FieldTestReport): String {
        pendingExportReport = report
        exportMessage = null
        val mode = report.config.mode.name.lowercase()
        val status = report.status.name.lowercase()
        return "sightline-fieldtest-r${report.metadata.runId}-$mode-$status.json"
    }

    fun onExportCancelled() {
        exportInProgress = false
        exportMessage = "Export canceled. Results remain available."
        emit(force = true)
    }

    fun exportToUri(uri: Uri) {
        val report = pendingExportReport ?: engine.lastReport ?: run {
            exportMessage = "No report selected to export."
            emit(force = true)
            return
        }
        exportInProgress = true
        exportMessage = "Exporting JSON report..."
        emit(force = true)
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = FieldTestJson.serialize(report).toByteArray(Charsets.UTF_8)
                    val stream = appContext.contentResolver.openOutputStream(uri)
                        ?: throw IOException("Unable to open destination file.")
                    stream.use { out ->
                        out.write(bytes)
                        out.flush()
                    }
                    bytes.size
                }
            }
            exportInProgress = false
            exportMessage = result.fold(
                onSuccess = { bytes -> "Exported JSON report ($bytes bytes)." },
                onFailure = { "Export failed (${it.javaClass.simpleName}). Results remain available to retry." }
            )
            emit(force = true)
        }
    }

    fun dispose(isChangingConfigurations: Boolean) {
        if (engine.state == SessionState.WARM_UP || engine.state == SessionState.ACTIVE) {
            stop(if (isChangingConfigurations) InterruptReason.CONFIG_CHANGED else InterruptReason.ACTIVITY_DESTROYED)
        } else {
            detachAndStopTicker()
        }
    }

    private fun startTicker() {
        tickJob?.cancel()
        tickJob = scope.launch {
            while (isActive && (engine.state == SessionState.WARM_UP || engine.state == SessionState.ACTIVE)) {
                val now = SystemClock.elapsedRealtime()
                drainRecorder(activeRecorder)
                engine.tick(now)
                if (engine.state == SessionState.COMPLETE || engine.state == SessionState.INTERRUPTED) {
                    val finished = engine.lastReport
                    detachAndStopTicker()
                    if (finished != null) {
                        FieldTestStore.add(finished)
                        selectDefaultComparison(finished)
                    }
                    emit(force = true)
                    break
                }
                emit(force = false, nowMs = now)
                delay(TICK_INTERVAL_MS)
            }
        }
    }

    private fun drainRecorder(recorder: FieldTestRecorder?) {
        if (recorder == null) return
        val dropped = recorder.consumeDroppedCount()
        if (dropped > 0L) engine.recordDroppedTelemetry(dropped)
        drainBuffer.clear()
        recorder.drainTo(drainBuffer)
        for (i in 0 until drainBuffer.size) {
            engine.onEvent(drainBuffer[i])
        }
        drainBuffer.clear()
    }

    private fun detachAndStopTicker() {
        tickJob?.cancel()
        tickJob = null
        activeRecorder = null
        attachRecorder(null)
    }

    private fun selectDefaultComparison(latest: FieldTestReport) {
        pendingExportReport = latest
        val saved = FieldTestStore.list()
        compareTargetId = latest.metadata.runId
        compareBaselineId = saved.firstOrNull { it.metadata.runId != latest.metadata.runId }?.metadata?.runId
    }

    private fun emit(force: Boolean, nowMs: Long = SystemClock.elapsedRealtime()) {
        if (!force && lastUiEmitMs != Long.MIN_VALUE && nowMs - lastUiEmitMs < UI_UPDATE_INTERVAL_MS) {
            return
        }
        lastUiEmitMs = nowMs
        onState(buildUiState(nowMs))
    }

    private fun buildUiState(nowMs: Long): FieldTestUiState {
        val snap = engine.uiSnapshot(nowMs)
        val saved = FieldTestStore.list()
        val activeReport = pendingExportReport ?: engine.lastReport ?: saved.firstOrNull()
        val effectiveState = if (viewingSavedResults && engine.state == SessionState.SETUP && activeReport != null) {
            if (activeReport.status == RunStatus.COMPLETE) SessionState.COMPLETE else SessionState.INTERRUPTED
        } else {
            engine.state
        }
        return FieldTestUiState(
            sessionState = effectiveState,
            config = engine.config,
            activeRunId = engine.activeRunId,
            remainingMs = snap.remainingMs,
            elapsedMs = snap.elapsedMs,
            analyzedCount = snap.analyzedCount,
            publishedCount = snap.publishedCount,
            liveAnalyzedFps = snap.liveAnalyzedFps,
            liveLastLatencyMs = snap.liveLastLatencyMs,
            liveConfirmedLabels = snap.liveConfirmedLabels,
            liveThermalState = snap.liveThermalState,
            liveFallbackThrottled = snap.liveFallbackThrottled,
            thermalWarning = snap.thermalWarning,
            lastReport = activeReport,
            savedReports = saved,
            compareBaselineRunId = compareBaselineId,
            compareTargetRunId = compareTargetId,
            exportMessage = exportMessage,
            exportInProgress = exportInProgress,
            errorNote = errorNote
        )
    }
}
