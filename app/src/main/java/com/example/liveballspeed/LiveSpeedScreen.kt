package com.example.liveballspeed

import android.hardware.camera2.CaptureRequest
import android.util.Range
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.concurrent.Executors
import kotlin.math.abs

@OptIn(ExperimentalCamera2Interop::class)
@Composable
fun LiveSpeedScreen() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val tracker = remember { SpeedBallTracker() }
    val soundFeedback = remember { SoundFeedback() }
    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }

    var previewView by remember { mutableStateOf<PreviewView?>(null) }
    var gateLeftX by remember { mutableFloatStateOf(0.18f) }
    var gateRightX by remember { mutableFloatStateOf(0.82f) }
    var distanceMeters by remember { mutableDoubleStateOf(7.0) } // Default 7m inside 10m ground
    var selectedColor by remember { mutableStateOf(BallColorPreset.TENNIS) }
    var soundEnabled by remember { mutableStateOf(true) }

    var liveFps by remember { mutableIntStateOf(0) }
    var liveBallPoint by remember { mutableStateOf<NormalizedPoint?>(null) }
    var ballTrail by remember { mutableStateOf<List<NormalizedPoint>>(emptyList()) }
    var isTimingActive by remember { mutableStateOf(false) }

    var latestReading by remember { mutableStateOf<SpeedReading?>(null) }
    var recentSpeeds by remember { mutableStateOf<List<Double>>(emptyList()) }

    // Track which gate line the user is currently dragging (0 = none, 1 = left, 2 = right)
    var activeDragGate by remember { mutableIntStateOf(0) }

    LaunchedEffect(gateLeftX, gateRightX, distanceMeters, selectedColor) {
        tracker.gateLeftX = gateLeftX
        tracker.gateRightX = gateRightX
        tracker.gateDistanceMeters = distanceMeters
        tracker.colorPreset = selectedColor
    }

    DisposableEffect(Unit) {
        onDispose {
            soundFeedback.release()
            analysisExecutor.shutdown()
        }
    }

    LaunchedEffect(previewView) {
        val view = previewView ?: return@LaunchedEffect
        val cameraProvider = ProcessCameraProvider.awaitInstance(context)
        val cameraSelector = CameraSelector.DEFAULT_BACK_CAMERA

        // Strict 60 FPS lock on Preview + ImageAnalysis
        val targetFpsRange = Range(60, 60)

        val previewBuilder = Preview.Builder()
        Camera2Interop.Extender(previewBuilder)
            .setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, targetFpsRange)
        val preview = previewBuilder.build().apply {
            surfaceProvider = view.surfaceProvider
        }

        val analysisBuilder = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
        Camera2Interop.Extender(analysisBuilder)
            .setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, targetFpsRange)

        var frameCounter = 0
        var fpsWindowStart = System.currentTimeMillis()

        val analysis = analysisBuilder.build().apply {
            setAnalyzer(analysisExecutor) { imageProxy ->
                try {
                    frameCounter++
                    val now = System.currentTimeMillis()
                    if (now - fpsWindowStart >= 1000L) {
                        liveFps = frameCounter
                        frameCounter = 0
                        fpsWindowStart = now
                    }

                    val result = tracker.analyzeFrame(imageProxy)
                    liveBallPoint = result.ballPosition
                    ballTrail = result.trail
                    isTimingActive = result.isTimingActive

                    val reading = result.newSpeedReading
                    if (reading != null) {
                        latestReading = reading
                        recentSpeeds = (listOf(reading.speedKmh) + recentSpeeds).take(5)
                        if (soundEnabled) {
                            soundFeedback.playSpeedCapturedBeep()
                        }
                    }
                } finally {
                    imageProxy.close()
                }
            }
        }

        cameraProvider.unbindAll()
        cameraProvider.bindToLifecycle(lifecycleOwner, cameraSelector, preview, analysis)
    }

    Box(modifier = Modifier.fillMaxSize()) {
        // Camera Preview
        AndroidView(
            factory = { ctx ->
                PreviewView(ctx).apply {
                    scaleType = PreviewView.ScaleType.FILL_CENTER
                    previewView = this
                }
            },
            modifier = Modifier.fillMaxSize()
        )

        // Interactive 2-Gate Speed Trap Overlay
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    detectHorizontalDragGestures(
                        onDragStart = { offset ->
                            val touchNormX = offset.x / size.width.toFloat()
                            val distLeft = abs(touchNormX - gateLeftX)
                            val distRight = abs(touchNormX - gateRightX)
                            activeDragGate = if (distLeft <= distRight) 1 else 2
                        },
                        onDragEnd = { activeDragGate = 0 },
                        onDragCancel = { activeDragGate = 0 },
                        onHorizontalDrag = { change, dragAmount ->
                            change.consume()
                            val delta = dragAmount / size.width.toFloat()
                            if (activeDragGate == 1) {
                                gateLeftX = (gateLeftX + delta).coerceIn(0.05f, gateRightX - 0.15f)
                            } else if (activeDragGate == 2) {
                                gateRightX = (gateRightX + delta).coerceIn(gateLeftX + 0.15f, 0.95f)
                            }
                        }
                    )
                }
        ) {
            val leftPx = gateLeftX * size.width
            val rightPx = gateRightX * size.width

            // Shaded Speed Measurement Zone between Gate A & Gate B
            val zoneColor = if (isTimingActive) {
                Color(0xFF22C55E).copy(alpha = 0.22f)
            } else {
                Color(0xFF38BDF8).copy(alpha = 0.12f)
            }
            drawRect(
                color = zoneColor,
                topLeft = Offset(leftPx, 0f),
                size = Size(rightPx - leftPx, size.height)
            )

            // Gate A (Left) - Cyan
            drawLine(
                color = Color(0xFF38BDF8),
                start = Offset(leftPx, 0f),
                end = Offset(leftPx, size.height),
                strokeWidth = 6f,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(20f, 12f), 0f)
            )

            // Gate B (Right) - Orange
            drawLine(
                color = Color(0xFFFB923C),
                start = Offset(rightPx, 0f),
                end = Offset(rightPx, size.height),
                strokeWidth = 6f,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(20f, 12f), 0f)
            )

            // Ball motion trail
            if (ballTrail.size >= 2) {
                for (i in 1 until ballTrail.size) {
                    val p1 = ballTrail[i - 1]
                    val p2 = ballTrail[i]
                    val alpha = (i.toFloat() / ballTrail.size).coerceIn(0.2f, 0.9f)
                    drawLine(
                        color = Color.Yellow.copy(alpha = alpha),
                        start = Offset(p1.x * size.width, p1.y * size.height),
                        end = Offset(p2.x * size.width, p2.y * size.height),
                        strokeWidth = 5f
                    )
                }
            }

            // Live Ball Marker
            liveBallPoint?.let { pt ->
                drawCircle(
                    color = Color.Yellow,
                    radius = 22f,
                    center = Offset(pt.x * size.width, pt.y * size.height),
                    style = Stroke(width = 6f)
                )
            }
        }

        // Top HUD: Live FPS + Speed Readout + Session History
        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .padding(top = 40.dp, start = 14.dp, end = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                val fpsColor = if (liveFps >= 55) Color(0xFF16A34A) else Color(0xFFD97706)
                Surface(
                    color = fpsColor.copy(alpha = 0.88f),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text(
                        text = "LIVE: $liveFps FPS",
                        color = Color.White,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                    )
                }

                Surface(
                    color = Color.Black.copy(alpha = 0.72f),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text(
                        text = "Zone: ${"%.1f".format(distanceMeters)} m",
                        color = Color(0xFF38BDF8),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                    )
                }
            }

            // Main Speed Card
            val reading = latestReading
            Surface(
                color = Color.Black.copy(alpha = 0.78f),
                shape = RoundedCornerShape(14.dp),
                shadowElevation = 6.dp
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    if (reading != null) {
                        Text(
                            text = "${"%.1f".format(reading.speedKmh)} km/h",
                            color = Color(0xFF4ADE80),
                            fontSize = 36.sp,
                            fontWeight = FontWeight.ExtraBold
                        )
                        Text(
                            text = "${"%.1f".format(reading.speedMph)} mph  •  ${"%.0f".format(reading.transitTimeMs)} ms  •  ${"%.1f".format(reading.distanceMeters)}m",
                            color = Color.LightGray,
                            fontSize = 12.sp
                        )
                    } else {
                        Text(
                            text = if (isTimingActive) "TRACKING..." else "READY",
                            color = if (isTimingActive) Color(0xFFFACC15) else Color.White,
                            fontSize = 24.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "Drag blue & orange lines to match 6–8m markers",
                            color = Color.LightGray,
                            fontSize = 11.sp
                        )
                    }
                }
            }

            // Recent Balls + Max Speed Strip
            if (recentSpeeds.isNotEmpty()) {
                val maxSpeed = recentSpeeds.max()
                Surface(
                    color = Color.Black.copy(alpha = 0.65f),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text(
                        text = "Max: ${"%.1f".format(maxSpeed)}  |  Last: ${recentSpeeds.joinToString(" • ") { "%.0f".format(it) }} km/h",
                        color = Color.White,
                        fontSize = 11.sp,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                    )
                }
            }
        }

        // Bottom Controls
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(Color.Black.copy(alpha = 0.75f))
                .padding(horizontal = 12.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Distance Zone Presets (6m, 7m, 8m, 10m)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Zone:", color = Color.LightGray, fontSize = 13.sp)
                listOf(6.0, 7.0, 8.0, 10.0).forEach { dist ->
                    FilterChip(
                        selected = abs(distanceMeters - dist) < 0.05,
                        onClick = { distanceMeters = dist },
                        label = { Text("${dist.toInt()}m") }
                    )
                }
            }

            // Ball Color Presets + Sound & Reset
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    BallColorPreset.entries.forEach { preset ->
                        FilterChip(
                            selected = selectedColor == preset,
                            onClick = { selectedColor = preset },
                            label = { Text(preset.label) }
                        )
                    }
                }

                TextButton(
                    onClick = {
                        latestReading = null
                        recentSpeeds = emptyList()
                    }
                ) {
                    Text("Reset", color = Color(0xFFFCA5A5))
                }
            }
        }
    }
}
