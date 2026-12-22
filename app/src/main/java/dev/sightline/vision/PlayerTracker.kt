package dev.sightline.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.RectF
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarker
import dev.sightline.fieldtest.CopyKind
import dev.sightline.fieldtest.CounterSnapshot
import dev.sightline.fieldtest.FieldTestEvent
import dev.sightline.fieldtest.FieldTestRecorder
import dev.sightline.fieldtest.ThermalState
import dev.sightline.game.*

data class ScanSettings(val mode: ScanMode, val gallery: Gallery)
data class PlayerFrame(
    val people: List<Observation> = emptyList(),
    val outfit: Outfit? = null,
    val elapsedMs: Long = 0,
    val sampleUs: Long = 0,
    val fps: Float = 0f,
    val completed: Long = 0L,
    val error: Boolean = false,
    val status: String = "Waiting for camera..."
)

internal data class TrackerMetrics(
    val counters: FrameCounters,
    val thermalLevel: ThermalLevel,
    val fallbackThrottled: Boolean,
    val lastFrameWidth: Int,
    val lastFrameHeight: Int,
    val lastRotationDegrees: Int
)

class PlayerTracker(
    context: Context,
    initial: ScanSettings,
    private val publish: (PlayerFrame) -> Unit
) : ImageAnalysis.Analyzer {
    private val app = context.applicationContext
    private val power: PowerManager? = app.getSystemService(PowerManager::class.java)
    private val pacer = FramePacer()
    @Volatile var settings = initial
    @Volatile private var view: Matrix? = null
    @Volatile private var released = false
    @Volatile internal var fieldTestRecorder: FieldTestRecorder? = null
    @Volatile internal var isModelReady = false
    @Volatile internal var hasModelError = false
    private var lastSettings = initial
    private var gate = IdentityGate()
    private var model: PoseLandmarker? = null
    private val framePixels = FramePixels()
    private var failed = false

    // Single-worker reusable scratch objects to avoid per-frame allocations.
    private val sensorMatrix = Matrix()
    private val rotationMatrix = Matrix()
    private val toViewMatrix = Matrix()
    private val rectBuffer = RectF()
    private val pointBuffer = FloatArray(2)
    private val poseJointBuffers = ArrayList<ArrayList<Point?>>(8)

    // Lightweight counters separating delivery, analysis and published results (no per-frame logging).
    private var deliveredFrames = 0L
    private var analyzedFrames = 0L
    private var publishedFrames = 0L
    private var skippedNotReady = 0L
    private var skippedNonMonotonic = 0L
    private var skippedThermal = 0L
    private var skippedFallback = 0L
    private var skippedInvalidTransform = 0L
    private var lastFrameWidth = 0
    private var lastFrameHeight = 0
    private var lastRotationDegrees = 0

    // Run on the analysis executor while CameraX connects, before accepting frames.
    fun prepare() {
        if (released) return
        publish(PlayerFrame(status = "Loading pose model..."))
        try {
            val created = createModel()
            if (released) {
                created.close()
                return
            }
            model = created
            isModelReady = true
            hasModelError = false
            publish(PlayerFrame(status = "Waiting for camera frame..."))
        } catch (error: Exception) {
            fail(error)
        } catch (error: LinkageError) {
            fail(error)
        }
    }

    private fun fail(error: Throwable) {
        android.util.Log.e("SightLine","Pose analysis failed",error)
        failed = true
        hasModelError = true
        isModelReady = false
        val recorder = fieldTestRecorder
        if (recorder != null) {
            recorder.offer(
                FieldTestEvent.Boundary(
                    runId = recorder.runId,
                    timestampMs = SystemClock.elapsedRealtime(),
                    counters = buildCounterSnapshot(),
                    thermalState = currentThermalState(),
                    fallbackThrottled = pacer.isFallbackThrottled,
                    analyzerAvailable = false,
                    modelError = true
                )
            )
        }
        releaseModel()
        if (!released) publish(PlayerFrame(error = true))
    }

    private fun createModel(): PoseLandmarker {
        val base = BaseOptions.builder().setModelAssetPath("pose_landmarker_lite.task").build()
        val options = PoseLandmarker.PoseLandmarkerOptions.builder()
            .setBaseOptions(base)
            .setRunningMode(RunningMode.VIDEO)
            .setNumPoses(8)
            .build()
        return PoseLandmarker.createFromOptions(app,options)
    }

    override fun getTargetCoordinateSystem() = ImageAnalysis.COORDINATE_SYSTEM_VIEW_REFERENCED
    override fun updateTransform(matrix: Matrix?) { view = matrix?.let { Matrix(it) } }

    override fun analyze(image: ImageProxy) {
        val recorder = fieldTestRecorder
        var raw: Bitmap? = null
        var upright: Bitmap? = null
        try {
            deliveredFrames++
            val screen = view ?: run {
                skippedNotReady++
                emitSkip(recorder, SystemClock.elapsedRealtime())
                return
            }
            val engine = model
            if (released || failed || engine == null) {
                skippedNotReady++
                emitSkip(recorder, SystemClock.elapsedRealtime())
                return
            }
            val config = settings
            val now = SystemClock.elapsedRealtime()
            val powerManager = power
            val useFallback = Build.VERSION.SDK_INT < 29 || powerManager == null
            if (Build.VERSION.SDK_INT >= 29 && powerManager != null && pacer.shouldPollThermal(now)) {
                pacer.updateThermalStatus(powerManager.currentThermalStatus,now)
            }
            val pace = pacer.evaluate(now,config != lastSettings)
            if (!pace.analyze) {
                when (pace.skipReason) {
                    SkipReason.NON_MONOTONIC -> skippedNonMonotonic++
                    SkipReason.THERMAL_THROTTLE -> skippedThermal++
                    SkipReason.FALLBACK_COOLDOWN -> skippedFallback++
                    null -> Unit
                }
                emitSkip(recorder, now)
                return
            }
            if (!image.imageInfo.sensorToBufferTransformMatrix.invert(sensorMatrix)) {
                skippedInvalidTransform++
                emitSkip(recorder, now)
                return
            }
            val imageW = image.width
            val imageH = image.height
            val angle = normalizeRotationDegrees(image.imageInfo.rotationDegrees)
            // Check rotation/view inversion before converting YUV to Bitmap.
            if (!buildToViewMatrix(imageW,imageH,angle,sensorMatrix,screen)) {
                skippedInvalidTransform++
                emitSkip(recorder, now)
                return
            }
            val convertStartNs = if (recorder != null) SystemClock.elapsedRealtimeNanos() else 0L
            raw = image.toBitmap()
            val convertUs = if (recorder != null) (SystemClock.elapsedRealtimeNanos() - convertStartNs) / 1000L else -1L
            val rawW = raw.width
            val rawH = raw.height
            if (rawW != imageW || rawH != imageH) {
                if (!buildToViewMatrix(rawW,rawH,angle,sensorMatrix,screen)) {
                    skippedInvalidTransform++
                    emitSkip(recorder, now)
                    return
                }
            }
            lastFrameWidth = rawW
            lastFrameHeight = rawH
            lastRotationDegrees = angle
            val rotateStartNs = if (recorder != null && angle != 0) SystemClock.elapsedRealtimeNanos() else 0L
            upright = if (angle == 0) {
                raw
            } else {
                rotationMatrix.setRotate(angle.toFloat())
                Bitmap.createBitmap(raw,0,0,rawW,rawH,rotationMatrix,false)
            }
            val rotateUs = if (recorder != null) {
                if (angle == 0) 0L else (SystemClock.elapsedRealtimeNanos() - rotateStartNs) / 1000L
            } else -1L
            if (raw !== upright) {
                raw.recycle()
                raw = null
            }
            val uprightBitmap = upright
            val w = uprightBitmap.width
            val h = uprightBitmap.height

            if (pace.isFirstFrame) publish(PlayerFrame(status = "Analyzing first frame..."))
            if (pace.resetTracking) gate = IdentityGate()
            lastSettings = config
            pacer.recordVideoSubmitted(now)

            val wrists = config.mode == ScanMode.COMPETITIVE
            val casual = config.mode == ScanMode.CASUAL
            var poseCount = 0
            var copyKind = CopyKind.NONE
            var copiedPixels = 0L
            var inferenceUs = -1L
            var copyUs = -1L
            // Keep MPImage open while extracting ROI pixels from uprightBitmap so close() cannot recycle early.
            val pixels = BitmapImageBuilder(uprightBitmap).build().use { mpImage ->
                val inferStartNs = if (recorder != null) SystemClock.elapsedRealtimeNanos() else 0L
                val result = engine.detectForVideo(mpImage,now)
                val landmarkLists = result.landmarks()
                poseCount = landmarkLists.size
                val copyPlan = if (poseCount > 0) {
                    while (poseJointBuffers.size < poseCount) poseJointBuffers.add(ArrayList(33))
                    val jointLists = ArrayList<List<Point?>>(poseCount)
                    for (i in 0 until poseCount) {
                        val person = landmarkLists[i]
                        val buffer = poseJointBuffers[i]
                        buffer.clear()
                        for (j in 0 until person.size) {
                            val joint = person[j]
                            buffer.add(
                                if (joint.visibility().orElse(0f) >= .5f &&
                                    joint.presence().orElse(1f) >= .5f &&
                                    joint.x() in 0f..1f && joint.y() in 0f..1f)
                                    Point(joint.x()*w,joint.y()*h) else null
                            )
                        }
                        jointLists.add(buffer)
                    }
                    PoseRoiPlanner.plan(jointLists,w,h,wrists,casual)
                } else PoseRoiPlanner.CopyPlan.Empty
                if (recorder != null) {
                    inferenceUs = (SystemClock.elapsedRealtimeNanos() - inferStartNs) / 1000L
                    when (copyPlan) {
                        PoseRoiPlanner.CopyPlan.Empty -> {
                            copyKind = CopyKind.EMPTY
                            copiedPixels = 0L
                        }
                        is PoseRoiPlanner.CopyPlan.Regions -> {
                            copyKind = CopyKind.REGIONS
                            var sum = 0L
                            for (r in copyPlan.rects) sum += r.area
                            copiedPixels = sum
                        }
                        PoseRoiPlanner.CopyPlan.FullFrame -> {
                            copyKind = CopyKind.FULL_FRAME
                            copiedPixels = w.toLong() * h.toLong()
                        }
                    }
                }
                val copyStartNs = if (recorder != null) SystemClock.elapsedRealtimeNanos() else 0L
                val loaded = framePixels.load(copyPlan,w,h) { data, offset, x, y, width, height ->
                    uprightBitmap.getPixels(data,offset,w,x,y,width,height)
                }
                if (recorder != null) {
                    copyUs = (SystemClock.elapsedRealtimeNanos() - copyStartNs) / 1000L
                }
                loaded
            }
            if (!uprightBitmap.isRecycled) {
                uprightBitmap.recycle()
                upright = null
            }
            val start = SystemClock.elapsedRealtimeNanos()
            var capture: Outfit? = null
            val candidates = if (poseCount == 0) emptyList() else ArrayList<Candidate>(poseCount).apply {
                for (i in 0 until poseCount) {
                    val pose = Pose(poseJointBuffers[i])
                    if (casual) {
                        val anchor = pose.center ?: continue
                        val outfit = Outfit.read(pose,pixels)
                        if (poseCount == 1) capture = outfit
                        val match = outfit?.let { config.gallery.identify(it) }
                        add(Candidate(anchor,pose.scale,match,if (match == null) "Unknown" else "Outfit"))
                    } else {
                        pose.bands(pixels,wrists)?.let(::add)
                    }
                }
            }
            val observations = gate.accept(candidates,now)
            val micros = (SystemClock.elapsedRealtimeNanos()-start)/1000
            val mapStartNs = if (recorder != null) SystemClock.elapsedRealtimeNanos() else 0L
            val mapped = if (observations.isEmpty()) emptyList() else observations.map { observation ->
                val person = observation.candidate
                observation.copy(candidate = person.copy(
                    center = toViewMatrix.mapPoint(person.center),
                    scale = toViewMatrix.mapRadius(person.scale),
                    samples = person.samples.map { sample ->
                        sample.copy(center = toViewMatrix.mapPoint(sample.center),radius = toViewMatrix.mapRadius(sample.radius))
                    }
                ))
            }
            val mapUs = if (recorder != null) (SystemClock.elapsedRealtimeNanos() - mapStartNs) / 1000L else -1L
            val end = SystemClock.elapsedRealtime()
            pacer.recordAnalysisCompleted(now,end,pace.fps,pace.resetTracking,useFallback)
            analyzedFrames++
            val willPublish = !released && settings == config && view == screen
            if (willPublish) {
                publishedFrames++
                publish(PlayerFrame(mapped,capture,end-now,micros,pace.fps,end))
            }
            if (recorder != null) {
                var confirmedMask = 0
                var hasAmbiguous = false
                var hasUnconfirmed = false
                for (i in 0 until observations.size) {
                    val obs = observations[i]
                    val id = obs.candidate.id
                    if (obs.confirmed && id != null && id in 0..7) {
                        confirmedMask = confirmedMask or (1 shl id)
                    } else {
                        hasUnconfirmed = true
                    }
                    if (obs.status == "Duplicate ID" || obs.status == "Color conflict") {
                        hasAmbiguous = true
                    }
                }
                recorder.offer(
                    FieldTestEvent.Analyzed(
                        runId = recorder.runId,
                        startMs = now,
                        endMs = end,
                        counters = buildCounterSnapshot(),
                        published = willPublish,
                        frameWidth = w,
                        frameHeight = h,
                        rotationDegrees = angle,
                        copyKind = copyKind,
                        copiedPixels = copiedPixels,
                        thermalState = currentThermalState(),
                        fallbackThrottled = pacer.isFallbackThrottled,
                        poseCount = poseCount,
                        confirmedMask = confirmedMask,
                        hasAmbiguous = hasAmbiguous,
                        hasUnconfirmedCandidate = hasUnconfirmed,
                        stageConvertUs = convertUs,
                        stageRotateUs = rotateUs,
                        stageInferenceUs = inferenceUs,
                        stageCopyUs = copyUs,
                        stageMatchUs = micros,
                        stageMapUs = mapUs
                    )
                )
            }
        } catch (error: Exception) {
            fail(error)
        } catch (error: LinkageError) {
            fail(error)
        } finally {
            if (upright != null && !upright.isRecycled) upright.recycle()
            if (raw != null && raw !== upright && !raw.isRecycled) raw.recycle()
            image.close()
        }
    }

    internal fun markFieldTestBoundary(runId: Long) {
        val recorder = fieldTestRecorder ?: return
        if (recorder.runId != runId) return
        val now = SystemClock.elapsedRealtime()
        val powerManager = power
        if (Build.VERSION.SDK_INT >= 29 && powerManager != null && pacer.shouldPollThermal(now)) {
            pacer.updateThermalStatus(powerManager.currentThermalStatus, now)
        }
        recorder.offer(
            FieldTestEvent.Boundary(
                runId = runId,
                timestampMs = now,
                counters = buildCounterSnapshot(),
                thermalState = currentThermalState(),
                fallbackThrottled = pacer.isFallbackThrottled,
                analyzerAvailable = !released && !failed && model != null,
                modelError = failed
            )
        )
    }

    private fun emitSkip(recorder: FieldTestRecorder?, nowMs: Long) {
        if (recorder == null) return
        recorder.offer(
            FieldTestEvent.Skipped(
                runId = recorder.runId,
                timestampMs = nowMs,
                counters = buildCounterSnapshot(),
                thermalState = currentThermalState(),
                fallbackThrottled = pacer.isFallbackThrottled
            )
        )
    }

    private fun currentThermalState(): ThermalState {
        val measured = Build.VERSION.SDK_INT >= 29 && power != null
        return ThermalState.fromLevel(pacer.currentThermalLevel, measured)
    }

    private fun buildCounterSnapshot() = CounterSnapshot(
        delivered = deliveredFrames,
        analyzed = analyzedFrames,
        published = publishedFrames,
        skippedNotReady = skippedNotReady,
        skippedNonMonotonic = skippedNonMonotonic,
        skippedThermal = skippedThermal,
        skippedFallback = skippedFallback,
        skippedInvalidTransform = skippedInvalidTransform
    )

    internal fun snapshotMetrics() = TrackerMetrics(
        counters = FrameCounters(
            delivered = deliveredFrames,
            analyzed = analyzedFrames,
            published = publishedFrames,
            skippedNotReady = skippedNotReady,
            skippedNonMonotonic = skippedNonMonotonic,
            skippedThermal = skippedThermal,
            skippedFallback = skippedFallback,
            skippedInvalidTransform = skippedInvalidTransform
        ),
        thermalLevel = pacer.currentThermalLevel,
        fallbackThrottled = pacer.isFallbackThrottled,
        lastFrameWidth = lastFrameWidth,
        lastFrameHeight = lastFrameHeight,
        lastRotationDegrees = lastRotationDegrees
    )

    private fun normalizeRotationDegrees(angle: Int): Int = ((angle % 360) + 360) % 360

    private fun buildToViewMatrix(
        srcWidth: Int,
        srcHeight: Int,
        angle: Int,
        sensor: Matrix,
        screen: Matrix
    ): Boolean {
        rotationMatrix.setRotate(angle.toFloat())
        rectBuffer.set(0f,0f,srcWidth.toFloat(),srcHeight.toFloat())
        rotationMatrix.mapRect(rectBuffer)
        rotationMatrix.postTranslate(-rectBuffer.left,-rectBuffer.top)
        if (!rotationMatrix.invert(toViewMatrix)) return false
        toViewMatrix.postConcat(sensor)
        toViewMatrix.postConcat(screen)
        return true
    }

    private fun Matrix.mapPoint(p: Point): Point {
        pointBuffer[0] = p.x
        pointBuffer[1] = p.y
        mapPoints(pointBuffer)
        return Point(pointBuffer[0],pointBuffer[1])
    }

    private fun releaseModel() {
        val active = model ?: return
        model = null
        active.close()
    }

    fun release() {
        released = true
        isModelReady = false
        fieldTestRecorder = null
        releaseModel()
        framePixels.clear()
        poseJointBuffers.forEach { it.clear() }
        poseJointBuffers.clear()
    }
}