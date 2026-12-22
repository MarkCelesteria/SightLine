package dev.sightline

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.util.Size
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.resolutionselector.*
import androidx.camera.view.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.*
import androidx.compose.ui.unit.*
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import dev.sightline.fieldtest.*
import dev.sightline.game.*
import dev.sightline.vision.*
import dev.sightline.vision.Target
import kotlinx.coroutines.*
import org.opencv.android.OpenCVLoader
import java.util.concurrent.Executors

internal val lime = Color(0xFFCAFF54)
internal val ink = Color(0xFF101618)

@Composable
internal fun Label(value: String, size: Int = 14, color: Color = Color.White) {
    BasicText(value,style=TextStyle(color=color,fontSize=size.sp,fontWeight=FontWeight.Bold,
        fontFamily=FontFamily.Monospace))
}

@Composable
internal fun Action(text: String, selected: Boolean = false, click: () -> Unit) {
    Box(Modifier.background(if (selected) lime else ink,RoundedCornerShape(10.dp))
        .clickable(onClick=click).padding(horizontal=14.dp,vertical=15.dp)) {
        Label(text,13,if (selected) ink else Color.White)
    }
}

class MainActivity : ComponentActivity() {
    private var allowed by mutableStateOf(false)
    override fun onResume() {
        super.onResume()
        allowed = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val ready = runCatching { OpenCVLoader.initLocal() }.getOrDefault(false)
        val prefs = getSharedPreferences("options",MODE_PRIVATE)
        setContent {
            var cm by remember { mutableIntStateOf(prefs.getInt("cm",16)) }
            var auto by remember { mutableStateOf(prefs.getBoolean("auto",false)) }
            var update by remember { mutableStateOf<Intent?>(null) }
            var note by remember { mutableStateOf("") }
            var failed by remember { mutableStateOf(false) }
            var targets by remember { mutableStateOf(emptyList<Target>()) }
            var mode by remember {
                mutableStateOf(ScanMode.entries.find { it.name == prefs.getString("mode",null) } ?: ScanMode.COMPETITIVE)
            }
            var gallery by remember { mutableStateOf(Gallery()) }
            var frame by remember { mutableStateOf(PlayerFrame()) }
            var choosing by remember { mutableStateOf(false) }
            val markers = mode == ScanMode.MARKERS
            val settings = remember(mode,gallery) { ScanSettings(mode,gallery) }
            val scope = rememberCoroutineScope()
            val isEmulator = remember { android.os.Build.HARDWARE in setOf("ranchu","goldfish") }
            val targetSizeLabel = if (isEmulator) "640x360" else "1280x720"
            val activeScanner = remember { mutableStateOf<PlayerTracker?>(null) }
            val activeBoundary = remember { mutableStateOf<((Long) -> Unit)?>(null) }
            var fieldTestState by remember { mutableStateOf(FieldTestUiState(savedReports = FieldTestStore.list())) }
            val fieldTestController = remember {
                FieldTestController(
                    appContext = applicationContext,
                    scope = scope,
                    isEmulator = isEmulator,
                    targetAnalysisSize = targetSizeLabel,
                    attachRecorder = { rec -> activeScanner.value?.fieldTestRecorder = rec },
                    requestBoundary = { runId -> activeBoundary.value?.invoke(runId) },
                    onState = { fieldTestState = it }
                )
            }
            val exportLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.CreateDocument("application/json")
            ) { uri ->
                if (uri == null) fieldTestController.onExportCancelled()
                else fieldTestController.exportToUri(uri)
            }
            DisposableEffect(this@MainActivity) {
                val observer = LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                        fieldTestController.interruptIfRunning(InterruptReason.APP_BACKGROUNDED)
                    }
                }
                lifecycle.addObserver(observer)
                onDispose {
                    lifecycle.removeObserver(observer)
                    fieldTestController.dispose(isChangingConfigurations)
                }
            }
            LaunchedEffect(Unit) {
                while (isActive) {
                    delay(100)
                    val current = frame
                    if (current.completed != 0L && SystemClock.elapsedRealtime()-current.completed > 500)
                        frame = PlayerFrame(status = "Waiting for next frame / last scan ${current.elapsedMs} ms")
                }
            }
            val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
                allowed = it
                failed = !it
                if (!it) fieldTestController.interruptIfRunning(InterruptReason.PERMISSION_LOST)
            }
            LaunchedEffect(auto) {
                if (auto) {
                    note = "Checking GitHub..."
                    update = withContext(Dispatchers.IO) {
                        runCatching { fetchUpdate(applicationContext) }.getOrElse {
                            withContext(Dispatchers.Main) { note = "Update check failed" }
                            null
                        }
                    }
                    if (note == "Checking GitHub...") note = if (update == null) "No update found" else ""
                } else { note = ""; update = null }
            }
            Box(Modifier.fillMaxSize().background(ink)) {
                if (markers && !ready) Box(Modifier.align(Alignment.Center)) { Label("Marker engine unavailable") }
                else if (allowed) key(markers) {
                    Camera(cm,settings,{ targets = it },{ frame = it },{
                        note = "Camera unavailable"
                        fieldTestController.interruptIfRunning(InterruptReason.CAMERA_ERROR)
                    },{ scanner, boundary ->
                        activeScanner.value = scanner
                        activeBoundary.value = boundary
                    })
                }
                else Column(Modifier.align(Alignment.Center), horizontalAlignment=Alignment.CenterHorizontally,
                    verticalArrangement=Arrangement.spacedBy(12.dp)) {
                    Label(if (markers) "Scan a printed marker" else "Scan players",18)
                    Label("Frames stay on your phone.",12,lime)
                    Action("Allow camera",true) { ask.launch(Manifest.permission.CAMERA) }
                    if (failed) Action("App settings") {
                        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:$packageName")))
                    }
                }
                if (allowed && markers && ready) Overlay(targets)
                if (allowed && !markers) PlayerOverlay(mode,frame)
                Column(Modifier.safeDrawingPadding().fillMaxWidth().padding(14.dp),
                    verticalArrangement=Arrangement.spacedBy(6.dp)) {
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween,
                        verticalAlignment=Alignment.CenterVertically) {
                        Column(Modifier.background(ink,RoundedCornerShape(10.dp)).padding(10.dp)) {
                            Label("SIGHTLINE",20,lime)
                            Label(if (markers) "01 / RANGE TEST" else "01 / PLAYER TEST",11)
                        }
                        Action(if (auto) "Auto update ON" else "Auto update OFF",auto) {
                            auto = !auto
                            prefs.edit().putBoolean("auto",auto).apply()
                        }
                    }
                    if (note.isNotEmpty()) Box(Modifier.background(ink).padding(6.dp)) { Label(note,12) }
                    update?.let { install ->
                        Action("Install update",true) {
                            runCatching {
                                startActivity(if (packageManager.canRequestPackageInstalls()) install
                                else Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,Uri.parse("package:$packageName")))
                            }.onFailure { note = "Installer unavailable" }
                        }
                    }
                }
                Column(Modifier.align(Alignment.BottomCenter).safeDrawingPadding().padding(12.dp),
                    verticalArrangement=Arrangement.spacedBy(6.dp)) {
                    val fieldTestRunning = fieldTestState.sessionState == SessionState.WARM_UP ||
                        fieldTestState.sessionState == SessionState.ACTIVE
                    if (!markers && allowed && fieldTestRunning) {
                        FieldTestOverlayStrip(
                            state = fieldTestState,
                            onStop = { fieldTestController.stop(InterruptReason.USER_STOP) },
                            onDiscard = { fieldTestController.discard() }
                        )
                    } else if (!markers && allowed) {
                        ScanPanel(mode,frame,gallery) {
                            gallery = it
                            frame = PlayerFrame()
                            fieldTestController.interruptIfRunning(InterruptReason.GALLERY_CHANGED)
                        }
                    }
                    Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                    Action("Mode / ${mode.title}",true) {
                        fieldTestController.closePanel()
                        choosing = true
                    }
                    if (!markers && allowed && !fieldTestRunning) {
                        Action(
                            if (fieldTestState.savedReports.isEmpty()) "Field Test"
                            else "Field Test (${fieldTestState.savedReports.size})"
                        ) {
                            choosing = false
                            fieldTestController.openSetup(mode, gallery.players.size)
                        }
                    }
                    if (markers) {
                    for (size in listOf(16,25)) Action(if (size == 16) "A4 16cm" else "A3 25cm",cm == size) {
                        cm = size
                        prefs.edit().putInt("cm",size).apply()
                    }
                    if (ready) Action("Share PDF") {
                        val size = cm
                        scope.launch {
                            runCatching {
                                val pdf = withContext(Dispatchers.IO) { markerPack(applicationContext,size) }
                                startActivity(Intent.createChooser(pdf,"Print markers"))
                            }.onFailure { note = "PDF sharing failed" }
                        }
                    }
                    }
                    }
                }
                if (choosing) ModePicker(mode,{ choosing = false }) {
                    val changed = it != mode
                    mode = it
                    prefs.edit().putString("mode",mode.name).apply()
                    targets = emptyList()
                    frame = PlayerFrame()
                    choosing = false
                    if (changed) fieldTestController.interruptIfRunning(InterruptReason.MODE_CHANGED)
                }
                val showFieldDialog = !choosing && !markers && allowed &&
                    fieldTestState.sessionState in setOf(
                        SessionState.SETUP,
                        SessionState.COMPLETE,
                        SessionState.INTERRUPTED
                    )
                if (showFieldDialog) {
                    val scannerRef = activeScanner.value
                    FieldTestDialog(
                        state = fieldTestState,
                        mode = mode,
                        enrolledCount = gallery.players.size,
                        modelReady = scannerRef?.isModelReady == true,
                        modelError = scannerRef?.hasModelError == true || frame.error,
                        onUpdateConfig = { fieldTestController.updateConfig(it) },
                        onStart = { cfg ->
                            fieldTestController.start(
                                config = cfg,
                                analyzerAvailable = scannerRef?.isModelReady == true,
                                hasCameraPermission = allowed,
                                modelFailed = scannerRef?.hasModelError == true || frame.error
                            )
                        },
                        onRetry = {
                            fieldTestController.retry(
                                analyzerAvailable = scannerRef?.isModelReady == true,
                                hasCameraPermission = allowed,
                                modelFailed = scannerRef?.hasModelError == true || frame.error
                            )
                        },
                        onReset = { fieldTestController.reset() },
                        onExport = { report ->
                            val filename = fieldTestController.prepareExport(report)
                            runCatching { exportLauncher.launch(filename) }
                                .onFailure { fieldTestController.onExportCancelled() }
                        },
                        onSelectCompare = { b, t -> fieldTestController.setComparePair(b, t) },
                        onSelectReport = { id -> fieldTestController.showSavedReport(id) },
                        onDismiss = { fieldTestController.closePanel() }
                    )
                }
            }
        }
    }

    @androidx.annotation.OptIn(androidx.camera.camera2.interop.ExperimentalCamera2Interop::class)
    @Composable
    private fun Camera(cm: Int, settings: ScanSettings, publish: (List<Target>) -> Unit,
                       players: (PlayerFrame) -> Unit, failed: () -> Unit,
                       bindScanner: (PlayerTracker?, ((Long) -> Unit)?) -> Unit) {
        val markers = settings.mode == ScanMode.MARKERS
        val tracker = remember { if (markers) Tracker(publish) else null }
        val scanner = remember { if (markers) null else PlayerTracker(applicationContext,settings,players) }
        SideEffect { tracker?.cm = cm; scanner?.settings = settings }
        val preview = remember { PreviewView(this).apply { implementationMode = PreviewView.ImplementationMode.COMPATIBLE } }
        AndroidView(factory={preview},modifier=Modifier.fillMaxSize())
        DisposableEffect(Unit) {
            val worker = Executors.newSingleThreadExecutor()
            scanner?.let { worker.execute(it::prepare) }
            bindScanner(scanner, scanner?.let { s ->
                { runId -> if (!worker.isShutdown) runCatching { worker.execute { s.markFieldTestBoundary(runId) } } }
            })
            val analysisSize = when {
                markers -> Size(1920,1080)
                android.os.Build.HARDWARE in setOf("ranchu","goldfish") -> Size(640,360)
                else -> Size(1280,720)
            }
            val controller = LifecycleCameraController(this@MainActivity)
            var active = true
            runCatching {
                controller.setEnabledUseCases(CameraController.IMAGE_ANALYSIS)
                controller.imageAnalysisBackpressureStrategy = ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST
                controller.imageAnalysisResolutionSelector = ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(ResolutionStrategy(analysisSize,
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)).build()
                controller.setImageAnalysisAnalyzer(worker,tracker ?: requireNotNull(scanner))
                preview.controller = controller
                controller.bindToLifecycle(this@MainActivity)
                val future = controller.initializationFuture
                future.addListener({
                    if (active) runCatching {
                        future.get()
                        tracker?.focal = focalLength(requireNotNull(controller.cameraInfo))
                    }.onFailure { failed() }
                },androidx.core.content.ContextCompat.getMainExecutor(this@MainActivity))
            }.onFailure { failed() }
            onDispose {
                active = false
                bindScanner(null, null)
                controller.clearImageAnalysisAnalyzer()
                controller.unbind()
                preview.controller = null
                worker.execute { tracker?.release(); scanner?.release() }
                worker.shutdown()
            }
        }
    }
}

@Composable
private fun Overlay(targets: List<Target>) {
    val paint = remember { android.graphics.Paint(1).apply {
        color = 0xffcaff54.toInt()
        typeface = android.graphics.Typeface.DEFAULT_BOLD
        textAlign = android.graphics.Paint.Align.CENTER
        setShadowLayer(5f,0f,2f,android.graphics.Color.BLACK)
    } }
    Canvas(Modifier.fillMaxSize()) {
        paint.strokeWidth = 2.dp.toPx()
        paint.textSize = 16.sp.toPx()
        val canvas = drawContext.canvas.nativeCanvas
        drawCircle(lime,3.dp.toPx())
        for (target in targets) {
            val p = target.points
            for (i in 0..7 step 2) canvas.drawLine(p[i],p[i+1],p[(i+2)%8],p[(i+3)%8],paint)
            val range = target.meters?.let { "%.2f m".format(it) } ?: "Uncalibrated"
            canvas.drawText("#${target.id}   $range",(p[0]+p[2]+p[4]+p[6])/4,
                minOf(p[1],p[3],p[5],p[7])-10.dp.toPx(),paint)
        }
    }
}

