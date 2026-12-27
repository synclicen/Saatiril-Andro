package com.saatiril.andro.ui.operator

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import android.graphics.BitmapFactory
import android.graphics.SurfaceTexture
import android.util.Base64
import android.util.Log
import android.view.TextureView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.zIndex
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.draw.scale
import androidx.core.content.ContextCompat
import com.saatiril.andro.camera.CameraCapture
import com.saatiril.andro.camera.DslrPhotoImporter
import com.saatiril.andro.camera.SonyConnectionState
import com.saatiril.andro.data.AdminViewModel
import com.saatiril.andro.data.CameraModes
import com.saatiril.andro.data.CapturePhase
import com.saatiril.andro.data.Student
import com.saatiril.andro.data.getActiveChannel
import com.saatiril.andro.data.isActiveStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val BG = Color(0xFF1a0b2e)
private val PANEL = Color(0xFF2a164a)
private val CARD = Color(0xFF3b2263)
private val BORDER = Color(0xFF533485)
private val GOLD = Color(0xFFd4af37)
private val MUTED = Color(0xFFc4b5fd)
private val CYAN = Color(0xFF06b6d4)
private val GREEN = Color(0xFF4ade80)
private val RED = Color(0xFFef4444)
private val AMBER = Color(0xFFfbbf24)

/**
 * Admin Operator panel — a simplified camera panel for the admin's own phone.
 *
 * In the Electron app, the admin sees MC + Operator side-by-side. The Operator
 * panel shows the admin's webcam preview and a shutter button. On Android, this
 * uses Camera2 to show the phone's built-in camera as a BACKUP camera (the
 * primary photography is done by operators on separate phones with the
 * `android-operator` APK + DSLR + USB capture card).
 *
 * When the admin captures a photo here:
 *  1. The frame is cropped to the project's aspect ratio + filter preset applied.
 *  2. Saved to the output folder via [com.saatiril.andro.util.PhotoSaver].
 *  3. The current target student (set by MC) is marked "done".
 *  4. SYNC_DB is broadcast to all connected MC/operator clients.
 */
@Composable
fun AdminOperatorScreen(viewModel: AdminViewModel, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val project by viewModel.project.collectAsState()

    // Camera permission state
    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED
        )
    }
    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> hasCameraPermission = granted }

    // Request camera permission on first entry
    LaunchedEffect(Unit) {
        if (!hasCameraPermission) {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    // ── 3-camera support: use ViewModel's managers (UVC + Camera2) ──
    // The ViewModel exposes cameraUVCManager (USB capture cards via USB Host)
    // and camera2Manager (built-in front/back). Both are the SAME hardened
    // managers from the android-operator APK — ported verbatim.
    val textureView = remember { TextureView(context) }
    val availableCameras by viewModel.availableCameras.collectAsState()
    val activeEngine by viewModel.activeCameraEngine.collectAsState()
    val cameraSource by viewModel.cameraSource.collectAsState()
    val currentCameraId by viewModel.currentCameraId.collectAsState()
    val uvcConnected by viewModel.cameraUVCManager.isConnected.collectAsState()
    val c2Connected by viewModel.camera2Manager.isConnected.collectAsState()
    // Sony WiFi Remote + DSLR Hot Folder states
    val sonyWifiMode by viewModel.sonyWifiMode.collectAsState()
    val sonyLiveviewFrame by viewModel.sonyLiveviewFrame.collectAsState()
    val sonyConnectionState by viewModel.sonyConnectionState.collectAsState()
    // Live WiFi IP of this phone — shows WHICH network the phone is on so the
    // operator understands why the camera is unreachable (192.168.x.x = router,
    // 10.0.0.x = the Sony camera's own WiFi).
    val sonyPhoneIp by viewModel.sonyPhoneIp.collectAsState()
    val sonyDiagnostics by viewModel.sonyDiagnostics.collectAsState()
    val sonySoupLog by viewModel.sonySoupLog.collectAsState()
    // Sony USB (PC mode over the USB-C cable) states — the tethered-camera
    // transport with live view + physical shutter over one cable.
    val sonyUsbMode by viewModel.sonyUsbMode.collectAsState()
    val sonyUsbFrame by viewModel.sonyUsbLiveviewFrame.collectAsState()
    val sonyUsbState by viewModel.sonyUsbState.collectAsState()
    val sonyUsbModel by viewModel.sonyUsbModel.collectAsState()
    val sonyUsbDiagnostics by viewModel.sonyUsbDiagnostics.collectAsState()
    val sonyUsbDiagnosticLogs by viewModel.sonyUsbDiagnosticLogs.collectAsState()
    // Last PTP live-status line (fps / response code / hint) — rendered ON the
    // camera panel so a black Sony live view is never silent (AlphaBooth-style
    // exposure hint on the preview).
    val sonyUsbLiveStatus by viewModel.sonyUsbLiveStatus.collectAsState()
    val dslrHotFolderMode by viewModel.dslrHotFolderMode.collectAsState()
    val frameBitmap by viewModel.frameBitmap.collectAsState()
    // Observe the UVC's negotiated preview size as state so the FILL Matrix
    // is re-applied automatically when the camera connects and the real
    // preview size is known.
    val uvcNegotiatedSize by viewModel.cameraUVCManager.negotiatedSizeFlow.collectAsState()
    // Observe the Camera2's negotiated preview size as state — same reason.
    // The Camera2 manager now queries the camera's supported preview sizes and
    // picks one matching the project ratio, so the FILL matrix uses the ACTUAL
    // frame size (not the stale default 1920×1080).
    val c2NegotiatedSize by viewModel.camera2Manager.negotiatedSizeFlow.collectAsState()
    // Select the negotiated size based on which camera engine is active.
    // This ensures the FILL matrix is calculated with the correct video
    // dimensions for whichever camera is currently in use.
    val negotiatedSize = if (activeEngine == "uvc") uvcNegotiatedSize else c2NegotiatedSize
    var showCameraPicker by remember { mutableStateOf(false) }

    val cameraConnected = if (activeEngine == "uvc") uvcConnected else c2Connected

    var capturedBitmap by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    var captureError by remember { mutableStateOf<String?>(null) }
    var isCapturing by remember { mutableStateOf(false) }

    // ── Shutter modes (manual / timer-3 / timer-5 / timer-10 / hand) ──
    var shutterMode by remember { mutableStateOf("manual") }
    // ── Camera mirror (flip horizontal) ──
    // Toggles Modifier.scale(scaleX = -1f) on the camera preview (AndroidView)
    // so the live preview is mirrored. Does NOT affect the captured photo
    // (CameraX ImageCapture captures the raw sensor frame, not the TextureView
    // display) — photos are saved correctly oriented.
    var mirror by remember { mutableStateOf(false) }
    // ── Crop OSD (hide HDMI info overlay from DSLR/capture card) ──
    // Some capture cards + DSLRs show OSD info (F, ISO, resolution, battery)
    // on the HDMI output even when "HDMI Info" is OFF in the camera menu.
    // This toggle crops ~8% from top + bottom of the camera preview, hiding
    // the OSD bars. Also crops the captured photo (via CameraCapture).
    // Persisted in SharedPreferences so it survives tab switches.
    val cropOsdPrefs = remember { context.getSharedPreferences("saatiril_operator", android.content.Context.MODE_PRIVATE) }
    var cropOsd by remember { mutableStateOf(cropOsdPrefs.getBoolean("crop_osd_enabled", false)) }
    LaunchedEffect(cropOsd) { cropOsdPrefs.edit().putBoolean("crop_osd_enabled", cropOsd).apply() }
    var timerCountdown by remember { mutableStateOf<Int?>(null) }
    var timerJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }

    // ── Hot shoe trigger (camera physical shutter → audio pulse → capture) ──
    // When ON, the AudioRecord monitors the mic input for sharp amplitude spikes
    // (hot shoe pulse from the camera's flash/shutter). When detected → trigger
    // capture (same as tapping the on-screen shutter). Uses AUDIO JACK (not
    // Bluetooth) → no conflict with BLE MC remote. Simultaneous with USB video
    // capture (different input paths).
    var hotShoeTrigger by rememberSaveable { mutableStateOf(false) }

    // ── DSLR Hardware Shutter Detection (visual — adapted from ARAY) ──
    // Detects DSLR shutter press via USB capture card by analyzing brightness +
    // pixel change between consecutive frames. When the DSLR shutter fires:
    // 1. Mirror flips → entire frame changes (massive pixel change)
    // 2. Viewfinder briefly goes dark → brightness drops
    // This is a VISUAL approach (no audio cable needed) — works with any
    // USB capture card + DSLR combo.
    //
    // ISSUE 2 FIX: persist in SharedPreferences so the toggle survives
    // Admin↔Operator tab switches. rememberSaveable alone wasn't enough
    // because the Composable is fully disposed when switching tabs.
    val dslrShutterPrefs = remember { context.getSharedPreferences("saatiril_operator", android.content.Context.MODE_PRIVATE) }
    var dslrShutterTrigger by remember {
        mutableStateOf(dslrShutterPrefs.getBoolean("dslr_shutter_enabled", false))
    }
    // Persist whenever the toggle changes
    LaunchedEffect(dslrShutterTrigger) {
        dslrShutterPrefs.edit().putBoolean("dslr_shutter_enabled", dslrShutterTrigger).apply()
    }
    val dslrShutterDetector = remember { com.saatiril.andro.camera.HardwareShutterDetector(sensitivity = "auto") }
    var hotShoePulseCount by remember { mutableStateOf(0) }

    // ── Hot shoe: RECORD_AUDIO runtime permission ──
    // The manifest declares RECORD_AUDIO but it was never REQUESTED at
    // runtime, so AudioRecord failed silently and the hot shoe trigger was
    // dead. Request it when the user toggles hot shoe ON; the pulse monitor
    // only starts once permission is granted.
    var hasAudioPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED
        )
    }
    var showAudioPermissionDenied by remember { mutableStateOf(false) }
    val audioPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasAudioPermission = granted
        if (granted) {
            // Auto-start the pulse monitor now that permission is granted.
            hotShoeTrigger = true
        } else {
            showAudioPermissionDenied = true
        }
    }

    // ── Hand trigger (matches Electron palmTriggerEnabled + usePalmDetection) ──
    var handState by remember { mutableStateOf(com.saatiril.andro.camera.HandTriggerDetector.HandState.NONE) }
    var handDetectionJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    val scope = rememberCoroutineScope()
    val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())


    // Initialize + start/stop hand detection based on shutter mode
    LaunchedEffect(shutterMode) {
        if (shutterMode == "hand") {
            // Initialize MediaPipe Hand Landmarker (loads 7.8MB model from assets)
            val initialized = com.saatiril.andro.camera.HandTriggerDetector.initialize(context)
            if (initialized) {
                com.saatiril.andro.camera.HandTriggerDetector.start()
                Log.i("OperatorScreen", "Hand trigger detection started")

                // Start detection loop — grab preview frame every 200ms
                handDetectionJob = scope.launch(Dispatchers.IO) {
                    while (shutterMode == "hand" && com.saatiril.andro.camera.HandTriggerDetector.isDetecting()) {
                        try {
                            val bitmap = withContext(Dispatchers.Main) { textureView.bitmap }
                            if (bitmap != null) {
                                com.saatiril.andro.camera.HandTriggerDetector.processFrame(bitmap)
                                handState = com.saatiril.andro.camera.HandTriggerDetector.handState
                            }
                        } catch (e: Exception) {
                            Log.w("OperatorScreen", "Hand detect frame error: ${e.message}")
                        }
                        delay(200)
                    }
                }
            } else {
                Log.e("OperatorScreen", "Failed to initialize HandTriggerDetector")
                shutterMode = "manual" // fallback
            }
        } else {
            // Stop hand detection when mode changes
            com.saatiril.andro.camera.HandTriggerDetector.stop()
            handDetectionJob?.cancel()
            handDetectionJob = null
            handState = com.saatiril.andro.camera.HandTriggerDetector.HandState.NONE
        }
    }

    // ── Gridline overlay (matches Electron operator-panel.tsx:263-266) ──
    var gridlineEnabled by remember { mutableStateOf(true) }
    var gridlineType by remember { mutableStateOf("thirds") }  // thirds | quarters | crosshair | diagonal
    var gridlineThickness by remember { mutableStateOf(1) }  // 1=thin, 2=medium, 3=thick
    var gridlineColor by remember { mutableStateOf("white") }  // white | yellow | red | cyan | green

    // ── Flash overlay on capture ──
    var showFlash by remember { mutableStateOf(false) }
    // ── Capture status overlay states ──
    // 'saving' → progress bar (gold, left→right, ~1s). Shows while photo is
    //   being saved (isCapturing=true).
    // 'ready' → green checkmark that fades out after ~1.5s. Shows when
    //   capture is complete + DSLR shutter detector is ready for next shot.
    // null → no overlay (clean preview — operator knows the camera is live
    //   and no action is pending).
    var captureStatus by remember { mutableStateOf<String?>(null) }  // null | "saving" | "ready"
    var readyFadeAlpha by remember { mutableStateOf(1f) }

    // ── Capture phase (from ViewModel) ──
    val capturePhase by viewModel.capturePhase.collectAsState()
    val opCapturedPhotos by viewModel.opCapturedPhotos.collectAsState()

    // Find the current target student (the one MC called to the stage)
    val db = project?.database ?: emptyList()
    val mode = project?.config?.mode ?: CameraModes.SINGLE
    val isPhotoshoot = CameraModes.isPhotoshootMode(mode)
    val isDual = CameraModes.isDualMode(mode)
    val myChannel by viewModel.myChannel.collectAsState()

    // Operator queue: in photoshoot mode, operator can pick from 'sent' students
    // (matches Electron operator-panel.tsx renderOpSearch + renderQueueList).
    // In non-photoshoot, the active student is auto-assigned by MC.
    var opSearchQuery by remember { mutableStateOf("") }
    var opSelectedStudent by remember { mutableStateOf<Student?>(null) }

    // Photoshoot: list of 'sent' students (operator's queue)
    val opSentQueue = if (isPhotoshoot) db.filter { it.status == "sent" } else emptyList()
    val opSearchResults = if (isPhotoshoot && opSearchQuery.trim().isNotEmpty()) {
        val q = opSearchQuery.trim().lowercase()
        opSentQueue.filter { it.nama.lowercase().contains(q) || it.nim.lowercase().contains(q) }
    } else opSentQueue

    // Active target:
    // - Non-photoshoot: auto from MC_CALL (active_N on our channel)
    // - Photoshoot: operator-selected, OR first 'sent' student if none selected
    val activeStudent = if (isPhotoshoot) {
        opSelectedStudent ?: opSentQueue.firstOrNull()
    } else {
        db.firstOrNull { isActiveStatus(it.status) && getActiveChannel(it.status) == myChannel }
    }
    val activeChannel = activeStudent?.let {
        if (isPhotoshoot) it.assignedChannel else (getActiveChannel(it.status) ?: myChannel)
    } ?: myChannel

    // Reset capture state when the active student changes (new student called)
    val activeStudentId = activeStudent?.id
    LaunchedEffect(activeStudentId) {
        viewModel.resetCaptureState()
    }
    // ── Hot shoe: extract the capture logic into a reusable lambda ──
    // (used by the on-screen shutter button, hot shoe audio detector, and
    // the DSLR hardware shutter detector).
    //
    // preCapturedFrame: when non-null (DSLR hardware shutter path), this is
    // the last GOOD (non-black) frame captured by the polling loop JUST
    // BEFORE the DSLR blackout. Using it makes capture INSTANT — no need to
    // grab textureView.bitmap (which would be BLACK during the mirror-flip
    // blackout) and no 450ms black-retry loop. When null (button / hand /
    // hot-shoe paths), doCapture grabs from textureView with the retry loop.
    val triggerCapture: (android.graphics.Bitmap?) -> Unit = { preCapturedFrame ->
        if (!isCapturing && activeStudent != null && timerCountdown == null) {
            captureError = null
            val timerDuration = when (shutterMode) { "timer-3" -> 3; "timer-5" -> 5; "timer-10" -> 10; else -> 0 }
            val doCapture: () -> Unit = {
                isCapturing = true
                captureStatus = "saving"  // Show progress bar overlay
                scope.launch(Dispatchers.Default) {
                    // ── Sony USB (PC mode): capture the ACTUAL photo over the
                    // USB-C cable — PTP half-press (AF) + full press, then the
                    // full-res JPEG is pulled from the camera's PC queue.
                    // Same 24 MP output as the WiFi path, no WiFi needed.
                    // Dispatch on sonyUsbMode ALONE: if the cable isn't live
                    // yet this path reports a clear error instead of silently
                    // capturing the phone camera. ──
                    if (sonyUsbMode) {
                        try {
                            val bytes = viewModel.sonyUsbPtp.capturePhotoBytes()
                            val sonyBitmap = if (bytes != null) BitmapFactory.decodeByteArray(bytes, 0, bytes.size) else null
                            if (sonyBitmap != null && activeStudent != null) {
                                val projS = project
                                val processedS = if (projS != null)
                                    try { CameraCapture.processFrame(sonyBitmap, projS.config, frameBitmap) } catch (e: Exception) { sonyBitmap }
                                else sonyBitmap
                                val base64S = CameraCapture.bitmapToBase64(processedS)
                                if (sonyBitmap != processedS) try { sonyBitmap.recycle() } catch (_: Exception) {}
                                try { processedS.recycle() } catch (_: Exception) {}
                                withContext(Dispatchers.Main) {
                                    showFlash = true
                                    scope.launch { delay(200); showFlash = false }
                                    viewModel.handleLocalCapture(activeStudent!!, base64S, activeChannel)
                                }
                            } else {
                                withContext(Dispatchers.Main) { captureError = "Sony USB: tidak ada foto yang kembali — cek kabel & mode PC Remote." }
                            }
                        } catch (e: Exception) {
                            withContext(Dispatchers.Main) { captureError = "Sony USB gagal: ${e.message}" }
                        } finally {
                            withContext(Dispatchers.Main) { isCapturing = false }
                        }
                        return@launch
                    }
                    // ── Sony WiFi Remote: capture the ACTUAL photo from the Sony
                    // camera (actTakePicture → download full-res 24 MP JPEG).
                    // This bypasses the TextureView entirely — no frame grab. ──
                    if (sonyWifiMode && sonyConnectionState == SonyConnectionState.LIVEVIEW_ACTIVE) {
                        try {
                            val sonyBitmap = viewModel.sonyCameraRemote.capturePhoto()
                            if (sonyBitmap != null && activeStudent != null) {
                                val projS = project
                                val processedS = if (projS != null)
                                    try { CameraCapture.processFrame(sonyBitmap, projS.config, frameBitmap) } catch (e: Exception) { sonyBitmap }
                                else sonyBitmap
                                val base64S = CameraCapture.bitmapToBase64(processedS)
                                if (sonyBitmap != processedS) try { sonyBitmap.recycle() } catch (_: Exception) {}
                                try { processedS.recycle() } catch (_: Exception) {}
                                withContext(Dispatchers.Main) {
                                    showFlash = true
                                    scope.launch { delay(200); showFlash = false }
                                    viewModel.handleLocalCapture(activeStudent!!, base64S, activeChannel)
                                }
                            } else {
                                withContext(Dispatchers.Main) { captureError = "Sony: tidak ada foto yang kembali — cek koneksi kamera." }
                            }
                        } catch (e: Exception) {
                            withContext(Dispatchers.Main) { captureError = "Sony gagal: ${e.message}" }
                        } finally {
                            withContext(Dispatchers.Main) { isCapturing = false }
                        }
                        return@launch
                    }
                    // ── DSLR Hot Folder: import the ACTUAL DSLR photo from MediaStore
                    // (transferred via WiFi / manufacturer app). Waits up to 5s,
                    // falls back to TextureView capture if nothing arrives. ──
                    if (dslrHotFolderMode) {
                        var hfSent = false
                        try {
                            val beforeShutter = System.currentTimeMillis()
                            val uri = withContext(Dispatchers.IO) {
                                viewModel.dslrPhotoImporter.waitForNewPhoto(beforeShutter, DslrPhotoImporter.DEFAULT_TIMEOUT_MS)
                            }
                            val hfBitmap = if (uri != null) withContext(Dispatchers.IO) {
                                viewModel.dslrPhotoImporter.readPhotoAsBitmap(uri)
                            } else null
                            if (hfBitmap != null && activeStudent != null) {
                                val projH = project
                                val processedH = if (projH != null)
                                    try { CameraCapture.processFrame(hfBitmap, projH.config, frameBitmap) } catch (e: Exception) { hfBitmap }
                                else hfBitmap
                                val base64H = CameraCapture.bitmapToBase64(processedH)
                                if (hfBitmap != processedH) try { hfBitmap.recycle() } catch (_: Exception) {}
                                try { processedH.recycle() } catch (_: Exception) {}
                                withContext(Dispatchers.Main) {
                                    showFlash = true
                                    scope.launch { delay(200); showFlash = false }
                                    viewModel.handleLocalCapture(activeStudent!!, base64H, activeChannel)
                                }
                                hfSent = true
                            } else {
                                // No photo arrived — fall through to TextureView capture
                                Log.w("OperatorScreen", "DSLR Hot Folder: no photo in 5s — TextureView fallback")
                            }
                        } catch (e: Exception) {
                            withContext(Dispatchers.Main) { captureError = "Hot Folder gagal: ${e.message}" }
                            hfSent = true // error surfaced — don't double-capture
                        }
                        if (hfSent) {
                            withContext(Dispatchers.Main) { isCapturing = false }
                            return@launch
                        }
                    }
                    // Track whether we own the bitmap (need to recycle it).
                    // preCapturedFrame is owned by us (stolen from the polling
                    // loop's lastGoodFrame). textureView.bitmap is also a fresh
                    // copy we own. Either way, recycle after processing.
                    var ownedBitmap: android.graphics.Bitmap? = null
                    try {
                        var bitmap: android.graphics.Bitmap?
                        if (preCapturedFrame != null && !preCapturedFrame.isRecycled) {
                            // DSLR hardware shutter path: use the pre-captured
                            // frame (the last GOOD frame from JUST BEFORE the
                            // DSLR mirror-flip blackout). This is INSTANT — no
                            // need to grab textureView.bitmap (which would be
                            // BLACK during the blackout) and no 450ms retry
                            // loop. The pre-blackout frame is the actual scene.
                            bitmap = preCapturedFrame
                            ownedBitmap = preCapturedFrame
                            Log.i("OperatorScreen", "Capture: using pre-blackout frame (DSLR shutter path) — instant capture, no retry")
                        } else {
                            // Button / hand / hot-shoe path: grab from
                            // textureView with black-retry (USB capture card
                            // might not be ready). Retry up to 3 times with
                            // 100ms delay. If all 3 are black, capture anyway.
                            bitmap = null
                            var blackAttempts = 0
                            for (attempt in 0 until 3) {
                                bitmap = withContext(Dispatchers.Main) { textureView.bitmap }
                                if (bitmap == null || bitmap.isRecycled) {
                                    delay(100)
                                    continue
                                }
                                // Check if bitmap is all black
                                val w = bitmap.width
                                val h = bitmap.height
                                val stepX = maxOf(1, w / 20)
                                val stepY = maxOf(1, h / 20)
                                var blackCount = 0
                                var totalCount = 0
                                for (x in 0 until w step stepX) {
                                    for (y in 0 until h step stepY) {
                                        val pixel = bitmap.getPixel(x, y)
                                        totalCount++
                                        val r = (pixel shr 16) and 0xFF
                                        val g = (pixel shr 8) and 0xFF
                                        val b = pixel and 0xFF
                                        if (r + g + b < 30) blackCount++
                                    }
                                }
                                if (totalCount > 0 && blackCount.toFloat() / totalCount > 0.95f) {
                                    // >95% black — likely USB capture card not ready. Retry.
                                    blackAttempts++
                                    bitmap.recycle()
                                    bitmap = null
                                    delay(150)
                                    continue
                                }
                                break  // Good frame found
                            }
                            ownedBitmap = bitmap
                            if (bitmap != null && blackAttempts >= 3) {
                                Log.w("OperatorScreen", "Capture: all 3 attempts were black — capturing anyway")
                            }
                        }

                        val proj = project
                        if (bitmap != null && proj != null) {
                            // Crop OSD if enabled — crop 8% from top + bottom
                            val captureBitmap = if (cropOsd) {
                                val cropH = bitmap.height / 12  // ~8% each side
                                android.graphics.Bitmap.createBitmap(
                                    bitmap, 0, cropH, bitmap.width, bitmap.height - cropH * 2
                                )
                            } else bitmap
                            val processed = try { CameraCapture.processFrame(captureBitmap, proj.config, frameBitmap) } catch (e: Exception) { captureBitmap }
                            val base64 = CameraCapture.bitmapToBase64(processed)
                            withContext(Dispatchers.Main) {
                                showFlash = true
                                scope.launch { delay(200); showFlash = false }
                            }
                            viewModel.handleLocalCapture(activeStudent!!, base64, activeChannel)
                        } else {
                            withContext(Dispatchers.Main) {
                                captureError = if (bitmap == null) "Preview belum siap (USB capture card tidak merespon). Coba lagi." else "Proyek tidak ditemukan."
                            }
                        }
                    } catch (e: Exception) {
                        withContext(Dispatchers.Main) { captureError = "Gagal: ${e.message}" }
                    } finally {
                        // Recycle the owned bitmap (preCapturedFrame or
                        // textureView.bitmap copy) to avoid accumulation.
                        // CameraCapture.processFrame/bitmapToBase64 create
                        // their own bitmaps; the source is no longer needed.
                        try { ownedBitmap?.recycle() } catch (_: Exception) {}
                        withContext(Dispatchers.Main) {
                            isCapturing = false
                            // Reset DSLR shutter detector cooldown so it's
                            // immediately ready for the NEXT shutter (critical
                            // for wisuda 2-shoot: toga→ijazah berurutan).
                            dslrShutterDetector.resetCooldown()
                            // Show "ready" checkmark overlay → fades out after 1.5s
                            captureStatus = "ready"
                            readyFadeAlpha = 1f
                            scope.launch {
                                delay(300); readyFadeAlpha = 0.7f
                                delay(300); readyFadeAlpha = 0.4f
                                delay(300); readyFadeAlpha = 0.15f
                                delay(600); captureStatus = null; readyFadeAlpha = 1f
                            }
                        }
                    }
                }
            }
            if (timerDuration > 0) {
                timerCountdown = timerDuration
                timerJob = scope.launch {
                    for (i in timerDuration downTo 1) { timerCountdown = i; delay(1000) }
                    timerCountdown = null; timerJob = null; doCapture()
                }
            } else { doCapture() }
        }
    }

    // ═══════════════════════════════════════════════════════════════════════
    // DSLR INSTANT SHUTTER CAPTURE — fully decoupled from isCapturing
    // ═══════════════════════════════════════════════════════════════════════
    // This is a DEDICATED capture path for the DSLR hardware shutter detector.
    // It does NOT check/set isCapturing — every detected shutter press is
    // accepted immediately + processed in the background. This makes capture
    // RATA (consistent) — bagaimanapun caranya, setiap tekan shutter = 1 foto.
    //
    // Why decoupled (previous problem): triggerCapture checked isCapturing,
    // so a 2nd shutter press during the 1st capture's background processing
    // (base64 encode + save = ~300-500ms) was SILENTLY DROPPED. The user had
    // to press 2-4 times because the 1st press's processing window ate the
    // 2nd press. Also, polling paused during isCapturing → lastGoodFrame
    // became stale → the 2nd press fell back to the 450ms black-retry loop
    // → slow + sometimes captured a black photo → user pressed again.
    //
    // Fix:
    //  1. dslrShutterCapture does NOT check isCapturing. Every shutter = 1 capture.
    //  2. It does NOT set isCapturing (the detector keeps running + polling
    //     continues, so lastGoodFrame stays fresh for the next press).
    //  3. It COPYs lastGoodFrame (not steal) — so a rapid 2nd press within
    //     100ms still has a frame to use.
    //  4. It processes in the background (crop + processFrame + base64 +
    //     handleLocalCapture) — the detector is free to detect the next
    //     shutter immediately.
    //  5. handleLocalCapture accumulates photos (1/2 → 2/2 → done), so two
    //     rapid presses = toga + ijazah = correct 2-photo session.
    //
    // The on-screen button / hand / hot-shoe paths still use triggerCapture
    // (with the isCapturing guard) — those are user-initiated + don't need
    // sub-second rapid-fire.
    val dslrShutterCapture: (android.graphics.Bitmap?) -> Unit = { preFrame ->
        val student = activeStudent
        val proj = project
        if (student == null || proj == null) {
            Log.w("OperatorScreen", "DSLR shutter capture skipped — no active student/project")
        } else {
        // Instant visual feedback — flash overlay (200ms)
        showFlash = true
        scope.launch { delay(200); showFlash = false }
        Log.i("OperatorScreen", "DSLR shutter capture — student=${student.nama}, frame=${if (preFrame != null) "pre-blackout" else "fallback-textureView"}")
        // Background processing — does NOT touch isCapturing
        scope.launch(Dispatchers.Default) {
            var ownedBitmap: android.graphics.Bitmap? = null
            try {
                val bitmap: android.graphics.Bitmap?
                if (preFrame != null && !preFrame.isRecycled) {
                    // Use the pre-blackout frame (copy — don't steal, so the
                    // polling loop's lastGoodFrame stays available for a rapid
                    // 2nd press).
                    bitmap = preFrame.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
                    ownedBitmap = bitmap
                } else {
                    // Fallback: grab from textureView (no retry loop — instant).
                    // This happens if lastGoodFrame was null (e.g. right after
                    // the detector started, before the 1st good poll). Accept
                    // whatever frame we get — better than dropping the press.
                    bitmap = withContext(Dispatchers.Main) { textureView.bitmap }
                    ownedBitmap = bitmap
                }
                if (bitmap != null) {
                    val captureBitmap = if (cropOsd) {
                        val cropH = bitmap.height / 12  // ~8% each side
                        android.graphics.Bitmap.createBitmap(
                            bitmap, 0, cropH, bitmap.width, bitmap.height - cropH * 2
                        )
                    } else bitmap
                    val processed = try { CameraCapture.processFrame(captureBitmap, proj.config, frameBitmap) } catch (e: Exception) { captureBitmap }
                    val base64 = CameraCapture.bitmapToBase64(processed)
                    // handleLocalCapture accumulates (1/2 → 2/2 → done). Two
                    // rapid DSLR presses = toga + ijazah = correct session.
                    viewModel.handleLocalCapture(student, base64, activeChannel)
                }
            } catch (e: Exception) {
                Log.e("OperatorScreen", "DSLR shutter capture error: ${e.message}", e)
            } finally {
                try { ownedBitmap?.recycle() } catch (_: Exception) {}
                // Reset the detector cooldown so it's ready for the next
                // shutter immediately (toga → ijazah fast succession).
                dslrShutterDetector.resetCooldown()
            }
        }
        } // end else (student != null && proj != null)
    }

    // ── Hot shoe: AudioRecord pulse detector ──
    // Monitors the mic input for sharp amplitude spikes (hot shoe pulse from
    // camera's flash/shutter). When detected → increment hotShoePulseCount →
    // the LaunchedEffect below calls triggerCapture(). Uses AUDIO JACK (not
    // Bluetooth) → no conflict with BLE MC remote.
    DisposableEffect(hotShoeTrigger, hasAudioPermission) {
        // Only start the monitor thread when the toggle is ON AND the
        // RECORD_AUDIO permission is actually granted (see launcher above).
        if (!hotShoeTrigger || !hasAudioPermission) {
            onDispose { }
        } else {
            val sampleRate = 44100
            val minBuf = android.media.AudioRecord.getMinBufferSize(
                sampleRate,
                android.media.AudioFormat.CHANNEL_IN_MONO,
                android.media.AudioFormat.ENCODING_PCM_16BIT
            )
            val bufferSize = maxOf(minBuf, 1024)
            val audioRecord = try {
                android.media.AudioRecord(
                    android.media.MediaRecorder.AudioSource.MIC,
                    sampleRate,
                    android.media.AudioFormat.CHANNEL_IN_MONO,
                    android.media.AudioFormat.ENCODING_PCM_16BIT,
                    bufferSize
                )
            } catch (e: Exception) {
                Log.e("HotShoe", "AudioRecord init failed: ${e.message}")
                null
            }
            if (audioRecord != null && audioRecord.state == android.media.AudioRecord.STATE_INITIALIZED) {
                audioRecord.startRecording()
                val buffer = ShortArray(1024)
                var lastTriggerTime = 0L
                val threshold = 25000  // High — only sharp hot shoe pulses (scale 0-32767)
                val debounceMs = 2000L  // 2 seconds between triggers (anti double + anti noise)
                val monitorThread = Thread {
                    while (hotShoeTrigger && audioRecord.recordingState == android.media.AudioRecord.RECORDSTATE_RECORDING) {
                        val read = audioRecord.read(buffer, 0, buffer.size)
                        if (read > 0) {
                            var sum = 0L
                            for (i in 0 until read) { sum += buffer[i].toLong() * buffer[i].toLong() }
                            val rms = Math.sqrt(sum.toDouble() / read).toInt()
                            if (rms > threshold) {
                                val now = System.currentTimeMillis()
                                if (now - lastTriggerTime > debounceMs) {
                                    lastTriggerTime = now
                                    Log.i("HotShoe", "Pulse detected (RMS=$rms) — triggering capture")
                                    mainHandler.post { hotShoePulseCount++ }
                                }
                            }
                        }
                    }
                }
                monitorThread.start()
                Log.i("HotShoe", "Audio pulse detector started (threshold=$threshold, debounce=${debounceMs}ms)")
            }
            onDispose {
                try { audioRecord?.stop() } catch (_: Exception) {}
                try { audioRecord?.release() } catch (_: Exception) {}
                Log.i("HotShoe", "Audio pulse detector stopped")
            }
        }
    }

    // ── Hot shoe: when a pulse is detected → trigger capture ──
    LaunchedEffect(hotShoePulseCount) {
        if (hotShoePulseCount > 0) {
            triggerCapture(null)
        }
    }

    // ── DSLR Hardware Shutter Detection: polling loop ──
    // Polls TextureView.getBitmap() every ~80ms (~12fps) + feeds each frame
    // to HardwareShutterDetector. When the DSLR shutter fires → detector
    // detects brightness dip + pixel change spike → onShutterDetected →
    // dslrShutterCapture(lastGoodFrame).
    //
    // PRE-BLACKOUT FRAME CAPTURE (instant + consistent):
    // The polling loop maintains `lastGoodFrame` — the most recent frame
    // whose brightness was above 30 (NOT a blackout frame). When the DSLR
    // shutter fires, the detector sees the blackout (mirror up → dark). At
    // that moment, textureView.bitmap would be BLACK. We pass lastGoodFrame
    // (the pre-blackout frame = the actual scene) to dslrShutterCapture,
    // which processes it in the background. Capture is INSTANT.
    //
    // POLLING CONTINUES DURING CAPTURE (critical for consistency):
    // The polling loop does NOT pause when isCapturing=true. The textureView
    // shows the LIVE HDMI feed from the capture card — it is NOT affected by
    // the UI's showFlash overlay (that's a Compose overlay on top, not in
    // textureView.bitmap). So polling during capture is safe: the detector
    // keeps seeing the live scene + lastGoodFrame stays fresh. This means a
    // 2nd shutter press (even during the 1st capture's background save) gets
    // a fresh lastGoodFrame → instant + consistent. The old code paused
    // polling during capture, which made lastGoodFrame stale → the 2nd press
    // fell back to the slow 450ms black-retry loop → inconsistent timing.
    //
    // The detector's own COOLDOWN_MS (800ms) prevents mirror-flip retrigger
    // — that's the only rate-limit needed. isCapturing is NOT used as a
    // rate-limit here (dslrShutterCapture doesn't check it).
    val lastGoodFrameHolder = remember { Array<Any?>(1) { null } }  // [0] = Bitmap?
    val frameLock = remember { Any() }
    DisposableEffect(dslrShutterTrigger, uvcConnected, activeStudent) {
        if (!dslrShutterTrigger || !uvcConnected || activeStudent == null) {
            onDispose { }
        } else {
            dslrShutterDetector.onShutterDetected = {
                // Shutter detected — READ lastGoodFrame (do NOT steal/null it).
                // dslrShutterCapture copies the bitmap, so the original stays
                // available for a rapid 2nd press. This is critical: if the
                // user presses twice within 100ms (before the next poll
                // refreshes lastGoodFrame), both presses get a frame.
                val frame = synchronized(frameLock) {
                    lastGoodFrameHolder[0] as? android.graphics.Bitmap
                }
                // Run dslrShutterCapture on the MAIN thread (it reads Compose
                // state: activeStudent, project, cropOsd, frameBitmap, showFlash).
                scope.launch(kotlinx.coroutines.Dispatchers.Main) {
                    dslrShutterCapture(frame)
                }
            }
            dslrShutterDetector.start()
            val pollingScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
            val pollingJob = pollingScope.launch {
                while (dslrShutterTrigger && uvcConnected && activeStudent != null) {
                    // NOTE: polling CONTINUES during capture (isCapturing is
                    // not checked here). The textureView shows the live HDMI
                    // feed — it's not affected by the capture's UI flash or
                    // background save. Keeping polling running ensures
                    // lastGoodFrame stays fresh for rapid 2nd presses.
                    try {
                        // CRITICAL: textureView.bitmap MUST be called on the main thread.
                        val bitmap = withContext(kotlinx.coroutines.Dispatchers.Main) { textureView.bitmap }
                        if (bitmap != null && !bitmap.isRecycled) {
                            // Feed to detector (downscales to 32×32 internally).
                            dslrShutterDetector.processFrame(bitmap)

                            // Save as lastGoodFrame if this frame is NOT black
                            // (brightness > 30). Black frames (during DSLR
                            // blackout) are NOT saved — we keep the previous
                            // good frame as the pre-blackout capture candidate.
                            if (dslrShutterDetector.lastFrameBrightness > 30f) {
                                synchronized(frameLock) {
                                    val old = lastGoodFrameHolder[0] as? android.graphics.Bitmap
                                    lastGoodFrameHolder[0] = bitmap
                                    old?.recycle()
                                }
                            } else {
                                // Black frame — don't save, recycle it.
                                bitmap.recycle()
                            }
                        }
                    } catch (e: Exception) {
                        // Expected — keep polling
                    }
                    kotlinx.coroutines.delay(80)  // ~12fps polling — faster = catches shorter blackouts + refreshes lastGoodFrame sooner
                }
            }
            onDispose {
                pollingJob.cancel()
                dslrShutterDetector.stop()
                synchronized(frameLock) {
                    (lastGoodFrameHolder[0] as? android.graphics.Bitmap)?.recycle()
                    lastGoodFrameHolder[0] = null
                }
            }
        }
    }

    // Clear operator selection when the selected student becomes 'done'
    LaunchedEffect(opSelectedStudent?.status) {
        if (opSelectedStudent?.status == "done") {
            opSelectedStudent = null
        }
    }

    // Wire hand trigger callback — when hand leaves frame, trigger capture.
    // rememberUpdatedState: the DisposableEffect below only re-runs when
    // shutterMode changes, so capturing activeStudent etc. directly froze
    // them at the moment hand mode was entered — after MC called the next
    // student, photos were attributed to the WRONG student. Reading through
    // the updated State references always uses the CURRENT values.
    val currentActiveStudent by rememberUpdatedState(activeStudent)
    val currentActiveChannel by rememberUpdatedState(activeChannel)
    val currentProject by rememberUpdatedState(project)
    val currentFrameBitmap by rememberUpdatedState(frameBitmap)

    // ── Sony USB PHYSICAL SHUTTER: the photographer presses the REAL shutter
    // button on the camera body. The PTP interrupt endpoint reports ObjectAdded
    // → sonyUsbShutterEvents fires → download the full-res photo from the
    // camera's PC queue and save it for the active student. No countdown —
    // the shot is already taken; this is the classic photobooth DSLR flow. ──
    LaunchedEffect(sonyUsbMode) {
        if (!sonyUsbMode) return@LaunchedEffect
        viewModel.sonyUsbShutterEvents.collect {
            val student = currentActiveStudent
            if (student != null && !isCapturing && timerCountdown == null) {
                isCapturing = true
                captureStatus = "saving"  // Show progress bar overlay
                scope.launch(Dispatchers.Default) {
                    try {
                        val bytes = viewModel.sonyUsbPtp.downloadPendingPhysicalPhoto()
                        val bmp = if (bytes != null) BitmapFactory.decodeByteArray(bytes, 0, bytes.size) else null
                        if (bmp != null) {
                            val proj = currentProject
                            val processed = if (proj != null)
                                try { CameraCapture.processFrame(bmp, proj.config, currentFrameBitmap) } catch (e: Exception) { bmp }
                            else bmp
                            val base64 = CameraCapture.bitmapToBase64(processed)
                            if (bmp != processed) try { bmp.recycle() } catch (_: Exception) {}
                            try { processed.recycle() } catch (_: Exception) {}
                            withContext(Dispatchers.Main) {
                                showFlash = true
                                scope.launch { delay(200); showFlash = false }
                                viewModel.handleLocalCapture(student, base64, currentActiveChannel)
                            }
                        } else {
                            withContext(Dispatchers.Main) { captureError = "Sony USB: foto tidak muncul di antrean PC." }
                        }
                    } catch (e: Exception) {
                        withContext(Dispatchers.Main) { captureError = "Sony USB: ${e.message}" }
                    } finally {
                        withContext(Dispatchers.Main) { isCapturing = false }
                    }
                }
            }
        }
    }

    DisposableEffect(shutterMode) {
        if (shutterMode == "hand") {
            com.saatiril.andro.camera.HandTriggerDetector.onHandLeft = {
                scope.launch(Dispatchers.Main) {
                    timerCountdown = 3
                    timerJob = scope.launch {
                        for (i in 3 downTo 1) {
                            timerCountdown = i
                            delay(1000)
                        }
                        timerCountdown = null
                        timerJob = null
                        val student = currentActiveStudent
                        if (student != null && !isCapturing) {
                            isCapturing = true
                            try {
                                val bitmap = textureView.bitmap
                                val proj = currentProject
                                if (bitmap != null && proj != null) {
                                    val processed = try {
                                        CameraCapture.processFrame(bitmap, proj.config, currentFrameBitmap)
                                    } catch (e: Exception) { bitmap }
                                    val base64 = CameraCapture.bitmapToBase64(processed)
                                    showFlash = true
                                    scope.launch { delay(200); showFlash = false }
                                    viewModel.handleLocalCapture(student, base64, currentActiveChannel)
                                }
                            } catch (e: Exception) {
                                captureError = "Gagal capture: ${e.message}"
                            } finally {
                                isCapturing = false
                            }
                        }
                    }
                }
            }
        }
        onDispose {
            com.saatiril.andro.camera.HandTriggerDetector.onHandLeft = null
        }
    }

    // Init camera on first show (only if permission granted), release on dispose
    DisposableEffect(hasCameraPermission) {
        if (hasCameraPermission) {
            // Set project aspect ratio so camera preview buffer matches selected ratio
            val projRatio = project?.config?.ratio ?: "4:3"
            val parts = projRatio.split(":")
            val ar = if (parts.size == 2) (parts[0].toFloatOrNull() ?: 4f) / (parts[1].toFloatOrNull() ?: 3f) else 4f / 3f
            viewModel.camera2Manager.setProjectAspectRatio(ar)
            // Also set on UVC so preview-size negotiation prefers resolutions
            // matching the project ratio (4:3 → 1280x960/640x480, avoiding
            // the 16:9-with-embedded-black-bars problem).
            viewModel.cameraUVCManager.setProjectAspectRatio(ar)

            // Bind TextureView to both managers + enumerate + open default (back camera)
            viewModel.camera2Manager.setTextureView(textureView)
            viewModel.cameraUVCManager.setTextureView(textureView)

            // BUG FIX: TextureView keeps only ONE surfaceTextureListener — the
            // second setTextureView call above replaced Camera2's, so Camera2
            // never received surface events (intermittent permanent black
            // preview). Install ONE shared listener LAST that fans the events
            // out to BOTH managers.
            textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                    viewModel.camera2Manager.onSurfaceTextureAvailable(width, height)
                    viewModel.cameraUVCManager.onSurfaceTextureAvailable(surface, width, height)
                }

                override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                    viewModel.camera2Manager.onSurfaceTextureSizeChanged(width, height)
                    viewModel.cameraUVCManager.onSurfaceTextureSizeChanged(surface, width, height)
                }

                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                    val c2Handled = viewModel.camera2Manager.onSurfaceTextureDestroyed()
                    val uvcHandled = viewModel.cameraUVCManager.onSurfaceTextureDestroyed()
                    return c2Handled && uvcHandled
                }

                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
                    // Called on every frame — no-op (both managers no-op here)
                }
            }

            viewModel.camera2Manager.enumerateCameras()
            viewModel.cameraUVCManager.initCamera()
            viewModel.refreshAvailableCameras()
            viewModel.camera2Manager.openCamera()

            // AUTO-RECONNECT: if UVC was previously connected (user returned
            // from Admin tab), force reconnect to recover the camera. Without
            // this, initCamera() is skipped (isInitialized=true) → camera
            // stays disconnected → black preview.
            if (activeEngine == "uvc") {
                scope.launch(Dispatchers.IO) {
                    delay(500)  // Give USBMonitor time to register
                    if (!viewModel.cameraUVCManager.isConnected.value) {
                        Log.i("OperatorScreen", "Auto-reconnect: UVC not connected after screen re-enter → forceReconnect()")
                        viewModel.cameraUVCManager.forceReconnect()
                    }
                }
            }

            // WATCHDOG: auto-retry every 5s if UVC is disconnected but a USB
            // device is physically present (camera battery replaced, cable
            // re-plugged, USB hang). This handles the "ganti baterai" scenario
            // — operator replaces battery, camera turns back on, watchdog
            // detects it + auto-reconnects within 5 seconds. No manual button
            // press needed.
            if (activeEngine == "uvc") {
                scope.launch(Dispatchers.IO) {
                    while (true) {
                        delay(5000)
                        if (!viewModel.cameraUVCManager.isConnected.value) {
                            // Check if any USB device is present
                            val usbManager = context.getSystemService(android.content.Context.USB_SERVICE) as? android.hardware.usb.UsbManager
                            val hasUsbDevice = usbManager?.deviceList?.isNotEmpty() == true
                            if (hasUsbDevice) {
                                Log.i("OperatorScreen", "Watchdog: UVC disconnected + USB device present → forceReconnect()")
                                viewModel.cameraUVCManager.forceReconnect()
                            }
                        }
                    }
                }
            }
        }
        onDispose {
            // Cancel any in-flight countdown timer (was never cancelled on dispose)
            timerJob?.cancel()
            timerJob = null
            try { viewModel.camera2Manager.closeCamera() } catch (_: Exception) {}
            // Release the UVC camera's preview surface on screen exit so that
            // on re-entry, the camera is properly re-connected to the NEW
            // TextureView. Without this, the camera stays "connected" with a
            // stale surface reference → black screen on reload.
            // The auto-reconnect (500ms) + watchdog (5s) on re-entry will
            // re-open the camera via forceReconnect() if needed.
            try { viewModel.cameraUVCManager.releaseForScreenExit() } catch (_: Exception) {}
        }
    }

    // Keep the UVC + Camera2 project-aspect-ratio in sync with the loaded
    // project. DisposableEffect (above) only fires once on first entry, so
    // if the user switches project (or the project's ratio is edited), this
    // LaunchedEffect re-applies the new ratio → next camera re-open negotiates
    // a matching resolution (4:3 → 1280x960/640x480, avoiding embedded black
    // bars from 16:9 HDMI capture cards).
    LaunchedEffect(project?.config?.ratio) {
        val projRatio = project?.config?.ratio ?: "4:3"
        val parts = projRatio.split(":")
        val ar = if (parts.size == 2) (parts[0].toFloatOrNull() ?: 4f) / (parts[1].toFloatOrNull() ?: 3f) else 4f / 3f
        viewModel.camera2Manager.setProjectAspectRatio(ar)
        viewModel.cameraUVCManager.setProjectAspectRatio(ar)
    }

    // If no camera permission, show a request screen
    if (!hasCameraPermission) {
        Column(
            modifier = Modifier.fillMaxSize().background(BG).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Icon(Icons.Default.PhotoCamera, contentDescription = null, tint = GOLD, modifier = Modifier.size(48.dp))
            Spacer(Modifier.height(12.dp))
            Text("Izin Kamera Diperlukan", style = TextStyle(color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold))
            Spacer(Modifier.height(8.dp))
            Text(
                "Panel Operator membutuhkan akses kamera untuk pratinjau dan tangkap foto. Klik tombol di bawah untuk berikan izin.",
                style = TextStyle(color = MUTED, fontSize = 12.sp), textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(16.dp))
            Button(
                onClick = { cameraPermissionLauncher.launch(Manifest.permission.CAMERA) },
                colors = ButtonDefaults.buttonColors(containerColor = GOLD),
                shape = RoundedCornerShape(10.dp)
            ) {
                Text("Berikan Izin Kamera", color = BG, fontWeight = FontWeight.Bold)
            }
        }
        return
    }

    // Collapsible panels state
    var showQueuePanel by remember { mutableStateOf(false) }
    var showSettingsPanel by remember { mutableStateOf(false) }

    // ── RESTRUCTURED: NO floating popups. Queue & settings are INLINE panels
    // below the shutter button (show/hide). They take vertical space from the
    // camera preview, so the camera shrinks when a panel is open — but the
    // shutter button is ALWAYS visible and NEVER covered.
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(BG),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        // ─── Compact target info bar (single line, ~4% of screen) ───
        // HIGHLIGHTED: gold-tinted bg + gold border + gold bold name so the
        // operator can clearly read + compare this name with the one MC sent
        // (matches the React OperatorPanel's isActive row highlight).
        activeStudent?.let { student ->
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(GOLD.copy(alpha = 0.18f))
                    .border(1.5.dp, GOLD, RoundedCornerShape(6.dp))
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(Icons.Default.Person, contentDescription = null, tint = GOLD, modifier = Modifier.size(14.dp))
                Text(student.nama.take(25).ifBlank { student.nim.take(25) }, style = TextStyle(color = GOLD, fontWeight = FontWeight.Black, fontSize = 12.sp), modifier = Modifier.weight(1f), maxLines = 1)
                Text(student.nim.take(15), style = TextStyle(color = MUTED, fontSize = 9.sp, fontFamily = FontFamily.Monospace))
                Card(colors = CardDefaults.cardColors(containerColor = GOLD), shape = RoundedCornerShape(3.dp)) {
                    Text("Ch.$activeChannel", Modifier.padding(horizontal = 4.dp, vertical = 1.dp), style = TextStyle(color = BG, fontWeight = FontWeight.Bold, fontSize = 8.sp))
                }
            }
        } ?: run {
            // Plan B: Manual mode when MC is disconnected/unavailable
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Icon(Icons.Default.Info, contentDescription = null, tint = MUTED, modifier = Modifier.size(12.dp))
                Text(" Menunggu MC…", style = TextStyle(color = MUTED, fontSize = 10.sp))
                Spacer(Modifier.weight(1f))
                // Plan B: Manual PANGGIL button — operator can call next student directly
                val db = project?.database ?: emptyList()
                val nextPending = db.firstOrNull { it.status == "pending" }
                if (nextPending != null) {
                    Button(
                        onClick = { viewModel.callStudent(nextPending, 1) },
                        modifier = Modifier.height(28.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = AMBER),
                        shape = RoundedCornerShape(6.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp)
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(14.dp), tint = BG)
                        Spacer(Modifier.width(4.dp))
                        Text("PANGGIL MANUAL", color = BG, fontSize = 9.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        // ─── Camera preview — aspect-ratio-locked to project ratio ───
        // The OUTER box fills the available space (fillMaxWidth + weight(1f)).
        // The INNER box is sized to EXACTLY the project's aspect ratio using
        // `Modifier.aspectRatio()` alone (NOT fillMaxWidth/fillMaxHeight first).
        //
        // WHY aspectRatio() ALONE (not fillMaxWidth().aspectRatio()):
        // When the OUTER container is WIDER than the project ratio (e.g. a 16:9
        // outer with a 4:3 project), `fillMaxWidth().aspectRatio(1.333)` would
        // set width=full, height=full/1.333 — but if that height exceeds the
        // outer's height, Compose clamps height to the outer's height WITHOUT
        // recomputing width → the inner becomes the outer's full size (broken
        // aspect). Using `aspectRatio()` alone lets Compose pick the LARGEST
        // size that maintains the ratio within the outer's constraints → the
        // inner is always exactly 4:3 (or whatever ratio), centered in the
        // outer, with black bars ONLY outside the PNG frame (never inside it).
        val ratio = project?.config?.ratio ?: "4:3"
        val aspectRatio = when (ratio) {
            "4:3" -> 4f / 3f
            "3:4" -> 3f / 4f
            "16:9" -> 16f / 9f
            "9:16" -> 9f / 16f
            "2:3" -> 2f / 3f
            "4:6" -> 4f / 6f
            "1:1" -> 1f
            else -> 4f / 3f
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .clip(RoundedCornerShape(8.dp))
                .background(Color.Black)
                .border(1.dp, BORDER, RoundedCornerShape(8.dp)),
            contentAlignment = Alignment.Center
        ) {
            // Inner Box: EXACTLY the project's aspect ratio, centered in the
            // outer box. aspectRatio() alone sizes the box to the largest size
            // that maintains the ratio within the outer's constraints — so a
            // 4:3 inner in a 16:9 outer becomes 533×400 (centered, with black
            // bars left/right OUTSIDE the PNG frame), never 720×400 (broken).
            //
            // textureSize tracks the TextureView's pixel dimensions via
            // onSizeChanged. This is CRITICAL for the FILL matrix: the `update`
            // block reads tv.width/tv.height, which are 0 before the first
            // layout pass. Without onSizeChanged, the matrix would be applied
            // with 0×0 → skipped → never re-applied when the view is actually
            // laid out (no recomposition is triggered by a layout pass alone).
            // Tracking size in state ensures the `update` block re-runs with
            // the correct dimensions as soon as the TextureView is laid out.
            var textureSize by remember { mutableStateOf(IntSize.Zero) }

            Box(
                modifier = Modifier
                    .aspectRatio(aspectRatio)
                    .clip(RoundedCornerShape(4.dp))
                    .background(Color.Black)
            ) {
                // ── AlphaBooth behavior: while the Sony USB tether is ON the
                // phone-camera preview must NOT be visible — the operator sees
                // ONLY the Sony live view (or the connecting panel below). This
                // removes the "live masih kamera HP" confusion where the phone
                // preview kept showing underneath while the Sony frames had
                // not started yet. ──
                if (!sonyUsbMode) AndroidView(
                    factory = { textureView },
                    modifier = Modifier
                        .fillMaxSize()
                        // Mirror via graphicsLayer (replaces the old Matrix-based
                        // mirror). Using graphicsLayer means the TextureView's
                        // setTransform stays at IDENTITY → the TextureView natively
                        // stretches the SurfaceTexture buffer to fill the view.
                        // This is the SAME behavior as before the FILL matrix was
                        // introduced (which the user confirmed had NO black bars).
                        //
                        // The INNER box is 4:3 (from aspectRatio modifier) and
                        // the buffer is 4:3 (from chooseCaptureSize), so the
                        // native stretch is UNIFORM → no distortion, no black bars.
                        // If the camera only supports 16:9, the buffer is 16:9 and
                        // the stretch is non-uniform (slight vertical stretch) but
                        // STILL fills the view with no black bars — the user
                        // accepted this before the FILL matrix was introduced.
                        .graphicsLayer(scaleX = if (mirror) -1f else 1f)
                        // Track the TextureView's pixel size (kept for future use
                        // + potential debugging — the native stretch doesn't need it).
                        .onSizeChanged { textureSize = it }
                        // Crop OSD: if enabled, crop 8% from top + bottom by
                        // scaling the TextureView UP + offsetting so the OSD
                        // bars are outside the visible area. The capture also
                        // crops via CameraCapture.
                        .then(
                            if (cropOsd) Modifier
                                .fillMaxHeight(1.16f)  // 16% taller = 8% crop top + 8% crop bottom
                                .offset(y = (-8).dp)   // shift up so crop is centered
                            else Modifier
                        ),
                    update = { tv ->
                        // NATIVE STRETCH — no Matrix transform.
                        //
                        // Previous approach used a FILL (crop) Matrix to match
                        // Electron's `object-cover`. But the FILL matrix scales
                        // the ENTIRE SurfaceTexture buffer — including any black
                        // bars embedded by the camera HAL (e.g. when a 16:9 HAL
                        // places 16:9 frames at the top-left of a 4:3 buffer,
                        // leaving black at bottom+right). The FILL matrix can't
                        // remove these embedded black bars — it just scales them
                        // along with the content.
                        //
                        // By setting the transform to IDENTITY (the TextureView's
                        // default), the SurfaceTexture buffer is natively
                        // stretched to fill the view. Combined with:
                        //   - INNER box = 4:3 (aspectRatio modifier) → frame fully visible
                        //   - Buffer = 4:3 (chooseCaptureSize picks a supported 4:3 size)
                        // the stretch is uniform → no distortion, no black bars.
                        //
                        // If the camera doesn't support 4:3 and the buffer is
                        // 16:9, the stretch is non-uniform (slight vertical
                        // stretch) but STILL fills the view with no black bars —
                        // the user confirmed this was acceptable before the FILL
                        // matrix was introduced.
                        //
                        // Mirror is handled by graphicsLayer(scaleX) on the
                        // AndroidView modifier (not by the matrix).
                        //
                        // Reset to identity on every update (in case a previous
                        // composition left a non-identity transform from the old
                        // FILL matrix code — the TextureView is remembered and
                        // reused across recompositions).
                        tv.setTransform(android.graphics.Matrix())
                    }
                )

                // ── Sony live view (USB PC mode has priority — frames arrive
                // over the USB-C cable; otherwise the WiFi frames) ──
                val usbFrameLocal = sonyUsbFrame
                val sonyFrame = when {
                    sonyUsbMode && usbFrameLocal != null -> usbFrameLocal
                    else -> sonyLiveviewFrame  // WiFi path
                }  // local val — safe smart-cast (delegated state props can't smart-cast directly)
                if ((sonyWifiMode || sonyUsbMode) && sonyFrame != null && !sonyFrame.isRecycled) {
                    Image(
                        bitmap = sonyFrame.asImageBitmap(),
                        contentDescription = "Sony Live View",
                        modifier = Modifier.fillMaxSize().graphicsLayer(scaleX = if (mirror) -1f else 1f),
                        contentScale = ContentScale.Fit
                    )
                }
                // ── Sony USB live-status chip — ALWAYS visible while the tether
                // is ON (top-center of the preview). Shows the last PTP status
                // line: "Live 1616×1080 @ 25 fps" when streaming, or exactly WHY
                // it is black (response code / marker hint / waiting). A black
                // live view is never silent — the operator can read the camera's
                // answer off the screen. ──
                if (sonyUsbMode && sonyUsbState == SonyConnectionState.LIVEVIEW_ACTIVE) {
                    val usbStatusLocal = sonyUsbLiveStatus
                    if (usbStatusLocal.isNotEmpty()) {
                        val streaming = usbStatusLocal.startsWith("Live ")
                        Text(
                            usbStatusLocal,
                            modifier = Modifier.align(Alignment.TopCenter)
                                .padding(top = 22.dp)
                                .clip(RoundedCornerShape(4.dp))
                                .background(Color.Black.copy(alpha = 0.65f))
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                            style = TextStyle(
                                color = if (streaming) GREEN else GOLD,
                                fontSize = 8.sp,
                                fontWeight = FontWeight.Bold
                            ),
                            textAlign = TextAlign.Center
                        )
                    }
                }
                // ── Sony USB connecting / guidance panel — the cable is in but
                // the PTP session / live view isn't up yet: show the state +
                // the PTP layer's rolling diagnostics (handshake phases, etc.).
                if (sonyUsbMode && (usbFrameLocal == null || sonyUsbState == SonyConnectionState.ERROR)) {
                    val usbModelLocal = sonyUsbModel
                    val usbDiagLocal = sonyUsbDiagnostics
                    val usbLogsLocal = sonyUsbDiagnosticLogs.take(4)
                    Column(
                        modifier = Modifier.align(Alignment.Center)
                            .fillMaxWidth(0.92f)
                            .background(BG.copy(alpha = 0.90f), RoundedCornerShape(8.dp))
                            .border(1.dp, GOLD.copy(alpha = 0.6f), RoundedCornerShape(8.dp))
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (sonyUsbState == SonyConnectionState.ERROR) {
                                Text("⚠", style = TextStyle(color = Color(0xFFEF4444), fontSize = 14.sp))
                            } else {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), color = GOLD, strokeWidth = 2.dp)
                            }
                            Text(
                                when (sonyUsbState) {
                                    SonyConnectionState.CONNECTING -> "Sony USB — menunggu sesi PTP / Live View..."
                                    SonyConnectionState.ERROR -> "Sony USB — koneksi gagal (lihat diagnosa)"
                                    else -> "Sony USB — menunggu frame Live View..."
                                },
                                style = TextStyle(color = GOLD, fontSize = 9.sp, fontWeight = FontWeight.Bold),
                                textAlign = TextAlign.Center
                            )
                        }
                        if (usbModelLocal != null) {
                            Spacer(Modifier.height(3.dp))
                            Text("Kamera: $usbModelLocal (PC Remote)", style = TextStyle(color = AMBER, fontSize = 8.sp), textAlign = TextAlign.Center)
                        }
                        Spacer(Modifier.height(4.dp))
                        Text("1. Kabel USB-C data → HP (OTG) & Sony A7", style = TextStyle(color = MUTED, fontSize = 7.sp))
                        Text("2. Kamera: USB Connection = PC Remote, Method = USB", style = TextStyle(color = MUTED, fontSize = 7.sp))
                        Text("3. Mode Foto (bukan Playback/Menu) & izinkan USB", style = TextStyle(color = MUTED, fontSize = 7.sp))
                        if (usbDiagLocal.isNotEmpty()) {
                            Spacer(Modifier.height(4.dp))
                            Text(usbDiagLocal.take(240), style = TextStyle(color = CYAN, fontSize = 7.sp), textAlign = TextAlign.Center)
                        }
                        if (usbLogsLocal.isNotEmpty()) {
                            Spacer(Modifier.height(4.dp))
                            Column(
                                modifier = Modifier.fillMaxWidth()
                                    .background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(4.dp))
                                    .padding(horizontal = 6.dp, vertical = 4.dp),
                                verticalArrangement = Arrangement.spacedBy(1.dp)
                            ) {
                                usbLogsLocal.forEach { line ->
                                    Text(
                                        line.take(110),
                                        style = TextStyle(color = MUTED.copy(alpha = 0.9f), fontSize = 6.5.sp)
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Button(
                                onClick = { viewModel.retrySonyUsbLiveView() },
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = CARD, contentColor = GOLD),
                                shape = RoundedCornerShape(6.dp)
                            ) {
                                Text("Muat Ulang LV", fontSize = 8.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                            }
                            Button(
                                onClick = { viewModel.reconnectSonyUsb() },
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = GOLD, contentColor = BG),
                                shape = RoundedCornerShape(6.dp)
                            ) {
                                Text("Sambung Ulang", fontSize = 8.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                            }
                        }
                    }
                }
                // Sony WiFi connecting / guidance panel — when the camera isn't
                // connected yet, show step-by-step instructions + the phone's
                // live WiFi IP so the operator can SEE why it fails:
                // 192.168.x.x = router (wrong network), 10.0.0.x = the camera's
                // own WiFi. Auto-retry runs every 4 s in SonyCameraRemote.
                if (sonyWifiMode && sonyConnectionState != SonyConnectionState.LIVEVIEW_ACTIVE) {
                    val phoneIpLocal = sonyPhoneIp // local val — safe smart-cast (delegated state props can't smart-cast)
                    Column(
                        modifier = Modifier.align(Alignment.Center)
                            .fillMaxWidth(0.92f)
                            .background(BG.copy(alpha = 0.88f), RoundedCornerShape(8.dp))
                            .border(1.dp, GOLD.copy(alpha = 0.6f), RoundedCornerShape(8.dp))
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), color = GOLD, strokeWidth = 2.dp)
                            Text(
                                when (sonyConnectionState) {
                                    SonyConnectionState.CONNECTING -> "Menghubungkan ke kamera Sony..."
                                    else -> "Sony WiFi — mencari kamera (auto tiap 4 dtk)"
                                },
                                style = TextStyle(color = GOLD, fontSize = 9.sp, fontWeight = FontWeight.Bold),
                                textAlign = TextAlign.Center
                            )
                        }
                        Spacer(Modifier.height(3.dp))
                        // Which network is the phone on RIGHT NOW?
                        Text(
                            when {
                                phoneIpLocal == null -> "WiFi HP: belum terhubung"
                                phoneIpLocal.startsWith("10.0.") || phoneIpLocal.startsWith("192.168.122.") -> "WiFi HP: $phoneIpLocal (jaringan kamera ✓)"
                                else -> "WiFi HP: $phoneIpLocal (router — bukan WiFi kamera)"
                            },
                            style = TextStyle(color = AMBER, fontSize = 8.sp),
                            textAlign = TextAlign.Center
                        )
                        Spacer(Modifier.height(4.dp))
                        Text("1. Kamera: nyalakan Ctrl w/ Smartphone / Smart Remote", style = TextStyle(color = MUTED, fontSize = 7.sp))
                        Text("2. HP: WiFi → pilih DIRECT-xxxx (password di layar kamera)", style = TextStyle(color = MUTED, fontSize = 7.sp))
                        Text("3. Balik ke Saatiril — otomatis tersambung, live view muncul", style = TextStyle(color = MUTED, fontSize = 7.sp))
                        Text("4. Jika WiFi balik sendiri ke router (MIUI): matikan Smart network switch", style = TextStyle(color = MUTED.copy(alpha = 0.7f), fontSize = 7.sp))
                        // Live probe results — the ground truth of what the camera
                        // exposes on THIS network (hosts + ports + SSDP).
                        if (sonyDiagnostics.isNotEmpty() && sonyDiagnostics != "-") {
                            Text("Diagnosa: $sonyDiagnostics", style = TextStyle(color = CYAN, fontSize = 7.sp), textAlign = TextAlign.Center)
                        }
                        // Last message from the camera's new-generation WebSocket
                        // (A7 IV era protocol) — what it actually answered.
                        val soupLogLocal = sonySoupLog
                        if (soupLogLocal != null) {
                            Text("Kamera: ${soupLogLocal.take(150)}", style = TextStyle(color = GREEN, fontSize = 7.sp), textAlign = TextAlign.Center)
                        }
                        Spacer(Modifier.height(5.dp))
                        Button(
                            onClick = { context.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) },
                            modifier = Modifier.height(26.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = BORDER)
                        ) {
                            Text("Buka Setelan WiFi", style = TextStyle(color = GOLD, fontSize = 8.sp, fontWeight = FontWeight.Bold))
                        }
                    }
                }

                // Gridline overlay (inside ratio box so it matches the preview)
                if (gridlineEnabled) {
                    GridlineCanvas(
                        type = gridlineType,
                        thickness = gridlineThickness,
                        colorName = gridlineColor,
                        modifier = Modifier.fillMaxSize()
                    )
                }

                // Frame overlay on top of the preview — MATCHES ELECTRON exactly.
                // Electron: <img src={frameData} className="absolute inset-0 w-full h-full object-fill" style={{ zIndex: 5 }} />
                // The frame PNG is transparent in the center (where camera shows through)
                // and opaque at the borders (decorative frame with text/logos).
                // object-fill = ContentScale.FillBounds in Compose (stretches to fill container).
                frameBitmap?.let { fb ->
                    Image(
                        bitmap = fb.asImageBitmap(),
                        contentDescription = "Frame overlay",
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.FillBounds
                    )
                }

                // Capture error overlay (inside ratio box)
                captureError?.let { err ->
                    Card(
                        modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(4.dp),
                        colors = CardDefaults.cardColors(containerColor = RED.copy(alpha = 0.8f)),
                        shape = RoundedCornerShape(4.dp)
                    ) {
                        Text(err, Modifier.padding(4.dp), style = TextStyle(color = Color.White, fontSize = 8.sp))
                    }
                }
            } // end inner aspect-ratio Box

            // Camera status + source overlay (OUTER box — always visible, not clipped by ratio)
            Row(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(4.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(Color.Black.copy(alpha = 0.6f))
                    .padding(horizontal = 4.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Box(Modifier.size(5.dp).clip(RoundedCornerShape(2.dp)).background(if (cameraConnected) GREEN else RED))
                val srcLabel = when (cameraSource) { "uvc" -> "USB"; "builtin" -> "HP"; else -> "-" }
                Text(
                    "Ch.$activeChannel • $srcLabel ${if (cameraConnected) "●" else "○"}",
                    style = TextStyle(color = Color.White, fontSize = 9.sp)
                )
                // #8: Aspect-ratio + frame + gridline badges (matches Electron operator-panel.tsx:1762-1777)
                if (project?.config?.frame != null) Text("Frame", style = TextStyle(color = GREEN, fontSize = 7.sp))
                Text(project?.config?.ratio ?: "4:3", style = TextStyle(color = MUTED, fontSize = 7.sp))
                if (gridlineEnabled) Text(gridlineType, style = TextStyle(color = MUTED, fontSize = 7.sp))
            }

            // #9: NO CAMERA SIGNAL overlay (matches Electron operator-panel.tsx:1749-1760)
            if (!cameraConnected) {
                Column(
                    modifier = Modifier.align(Alignment.Center),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(Icons.Default.VideocamOff, contentDescription = null, tint = MUTED.copy(alpha = 0.5f), modifier = Modifier.size(32.dp))
                    Text("NO CAMERA SIGNAL", style = TextStyle(color = MUTED, fontSize = 10.sp, fontWeight = FontWeight.Bold))
                    Text("Cek koneksi kamera atau pilih kamera lain", style = TextStyle(color = MUTED.copy(alpha = 0.5f), fontSize = 8.sp))
                }
            }

            // Hand trigger state indicator (matches Electron operator-panel.tsx:1708-1721)
            if (shutterMode == "hand" && handState != com.saatiril.andro.camera.HandTriggerDetector.HandState.NONE) {
                Card(
                    modifier = Modifier.align(Alignment.TopCenter).padding(4.dp),
                    colors = CardDefaults.cardColors(containerColor = when (handState) {
                        com.saatiril.andro.camera.HandTriggerDetector.HandState.HAND_DETECTED -> Color.Black.copy(alpha = 0.7f)
                        com.saatiril.andro.camera.HandTriggerDetector.HandState.CONFIRMED -> GREEN.copy(alpha = 0.8f)
                        com.saatiril.andro.camera.HandTriggerDetector.HandState.TRIGGERED -> GOLD.copy(alpha = 0.8f)
                        else -> Color.Black.copy(alpha = 0.7f)
                    }),
                    shape = RoundedCornerShape(16.dp)
                ) {
                    val handLabel = when (handState) {
                        com.saatiril.andro.camera.HandTriggerDetector.HandState.HAND_DETECTED -> "Tangan terdeteksi…"
                        com.saatiril.andro.camera.HandTriggerDetector.HandState.CONFIRMED -> "Tangan ✓ — lepaskan untuk foto"
                        com.saatiril.andro.camera.HandTriggerDetector.HandState.TRIGGERED -> "Timer berjalan!"
                        else -> ""
                    }
                    val handTint = when (handState) {
                        com.saatiril.andro.camera.HandTriggerDetector.HandState.HAND_DETECTED -> MUTED
                        com.saatiril.andro.camera.HandTriggerDetector.HandState.CONFIRMED -> BG
                        com.saatiril.andro.camera.HandTriggerDetector.HandState.TRIGGERED -> BG
                        else -> MUTED
                    }
                    Text(
                        handLabel,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        style = TextStyle(color = handTint, fontSize = 9.sp, fontWeight = FontWeight.Bold)
                    )
                }
            }

            // Camera picker dropdown button (top-right) — 3 cameras: USB / Belakang / Depan
            Box(modifier = Modifier.align(Alignment.TopEnd).padding(4.dp)) {
                IconButton(
                    onClick = { showCameraPicker = true },
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(Icons.Default.Cameraswitch, contentDescription = "Pilih Kamera", tint = GOLD, modifier = Modifier.size(20.dp))
                }
                DropdownMenu(
                    expanded = showCameraPicker,
                    onDismissRequest = { showCameraPicker = false },
                    modifier = Modifier.background(PANEL)
                ) {
                    // Header
                    Text("Pilih Kamera", modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        style = TextStyle(color = GOLD, fontSize = 12.sp, fontWeight = FontWeight.Bold))
                    HorizontalDivider(color = BORDER, thickness = 0.5.dp)

                    if (availableCameras.isNotEmpty()) {
                        availableCameras.forEach { (cameraId, displayName) ->
                            val isCurrentlySelected = cameraId == currentCameraId
                            val isUsb = displayName.contains("USB", ignoreCase = true)
                            DropdownMenuItem(
                                text = {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Icon(
                                            when {
                                                isUsb -> Icons.Default.Usb
                                                displayName.contains("Depan", ignoreCase = true) -> Icons.Default.CameraFront
                                                else -> Icons.Default.CameraAlt
                                            },
                                            contentDescription = null,
                                            tint = if (isCurrentlySelected) GREEN else MUTED,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Text(displayName, style = TextStyle(
                                            color = if (isCurrentlySelected) GREEN else Color.White,
                                            fontSize = 12.sp,
                                            fontWeight = if (isCurrentlySelected) FontWeight.Bold else FontWeight.Normal
                                        ))
                                        if (isCurrentlySelected) Text("✓", style = TextStyle(color = GREEN, fontSize = 10.sp, fontWeight = FontWeight.Bold))
                                    }
                                },
                                onClick = {
                                    viewModel.switchToCameraById(cameraId)
                                    showCameraPicker = false
                                }
                            )
                        }
                    } else {
                        Text("Memuat kamera...", modifier = Modifier.padding(12.dp),
                            style = TextStyle(color = MUTED, fontSize = 12.sp))
                    }

                    HorizontalDivider(color = BORDER, thickness = 0.5.dp)
                    // Force rescan USB
                    DropdownMenuItem(
                        text = {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Icon(Icons.Default.Refresh, contentDescription = null, tint = CYAN, modifier = Modifier.size(14.dp))
                                Text("Pindai Ulang USB", style = TextStyle(color = CYAN, fontSize = 11.sp))
                            }
                        },
                        onClick = {
                            viewModel.forceRescanUsbCamera()
                            showCameraPicker = false
                        }
                    )
                }
            }

            // #4: Timer countdown overlay ON camera preview (big number, centered)
            // Matches Electron operator-panel.tsx:1686-1706
            if (timerCountdown != null) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = Color.Black.copy(alpha = 0.7f)),
                        shape = RoundedCornerShape(50)
                    ) {
                        Text(
                            "$timerCountdown",
                            modifier = Modifier.padding(horizontal = 30.dp, vertical = 12.dp),
                            style = TextStyle(color = GOLD, fontSize = 48.sp, fontWeight = FontWeight.Black)
                        )
                    }
                }
            }

            // ── Capture status overlay: saving (progress bar) / ready (checkmark) ──
            // Simple, non-intrusive indicator so the operator knows:
            // - "saving" (gold progress bar, left→right): photo is being saved
            // - "ready" (green checkmark, fades out): DSLR shutter ready for next shot
            when (captureStatus) {
                "saving" -> {
                    // Progress bar at bottom of camera preview — gold, animates left→right
                    val progressAnim = remember { androidx.compose.animation.core.Animatable(0f) }
                    LaunchedEffect(captureStatus) {
                        progressAnim.snapTo(0f)
                        progressAnim.animateTo(1f, animationSpec = androidx.compose.animation.core.tween(durationMillis = 800, easing = androidx.compose.animation.core.LinearEasing))
                    }
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .height(3.dp)
                            .background(Color.Black.copy(alpha = 0.5f))
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(progressAnim.value)
                                .fillMaxHeight()
                                .background(GOLD)
                        )
                    }
                }
                "ready" -> {
                    // Green checkmark badge — top-right corner, fades out
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(6.dp)
                            .graphicsLayer { alpha = readyFadeAlpha }
                            .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(50))
                            .padding(horizontal = 6.dp, vertical = 3.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            Icon(
                                Icons.Default.Check,
                                contentDescription = "Siap",
                                tint = Color(0xFF4ADE80),  // emerald green
                                modifier = Modifier.size(12.dp)
                            )
                            Text(
                                "Siap",
                                style = TextStyle(
                                    color = Color(0xFF4ADE80),
                                    fontSize = 9.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            )
                        }
                    }
                }
            }

            // Flash overlay on capture
            if (showFlash) {
                Box(Modifier.fillMaxSize().background(Color.White.copy(alpha = 0.6f)))
            }

            // ── COMPACT QUEUE OVERLAY (inside camera, bottom-left) ──
            // Does NOT affect camera size or aspect ratio — it floats on top.
            // Shows 4-5 items max, auto-scrolls to active student, highlights gold.
            if (showQueuePanel) {
                Card(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(4.dp)
                        .width(150.dp)
                        .zIndex(10f),
                    colors = CardDefaults.cardColors(containerColor = Color.Black.copy(alpha = 0.75f)),
                    shape = RoundedCornerShape(6.dp),
                    border = androidx.compose.foundation.BorderStroke(1.dp, GOLD.copy(alpha = 0.5f))
                ) {
                    Column(Modifier.padding(4.dp)) {
                        // Header
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                            Icon(Icons.Default.List, contentDescription = null, tint = GOLD, modifier = Modifier.size(10.dp))
                            Text(
                                if (isPhotoshoot) "Dikirim" else "Ch.$myChannel",
                                style = TextStyle(color = GOLD, fontSize = 8.sp, fontWeight = FontWeight.Bold),
                                modifier = Modifier.weight(1f)
                            )
                            Card(modifier = Modifier.size(14.dp).clip(RoundedCornerShape(3.dp)).clickable { showQueuePanel = false },
                                colors = CardDefaults.cardColors(containerColor = BORDER)) {
                                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                    Icon(Icons.Default.Close, contentDescription = "Tutup", tint = MUTED, modifier = Modifier.size(8.dp))
                                }
                            }
                        }
                        HorizontalDivider(color = BORDER.copy(alpha = 0.5f), thickness = 0.5.dp, modifier = Modifier.padding(vertical = 1.dp))
                        // Queue list — original order, NO sorting
                        // Active student stays at original position with gold highlight
                        val opQueueList = if (isPhotoshoot) {
                            opSentQueue
                        } else {
                            db.filter { it.assignedChannel == myChannel && (it.status == "pending" || isActiveStatus(it.status)) }
                        }
                        if (opQueueList.isEmpty()) {
                            Text("Kosong", style = TextStyle(color = MUTED, fontSize = 8.sp), modifier = Modifier.padding(4.dp))
                        } else {
                            // Find active index for auto-scroll
                            val activeIdx = opQueueList.indexOfFirst { isActiveStatus(it.status) || (isPhotoshoot && it.id == activeStudent?.id) }
                            val scrollQ = rememberScrollState()
                            LaunchedEffect(activeIdx, opQueueList.size) {
                                kotlinx.coroutines.delay(50)
                                if (activeIdx >= 0) scrollQ.animateScrollTo(activeIdx * 28) // ~28dp per row
                            }
                            Column(
                                modifier = Modifier.heightIn(max = 112.dp).verticalScroll(scrollQ), // 4 items × 28dp
                                verticalArrangement = Arrangement.spacedBy(0.dp)
                            ) {
                                opQueueList.forEachIndexed { i, s ->
                                    val isActive = isActiveStatus(s.status) || (isPhotoshoot && s.id == activeStudent?.id)
                                    val isSelected = s.id == activeStudent?.id
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .then(if (isPhotoshoot) Modifier.clickable { opSelectedStudent = s } else Modifier)
                                            .padding(horizontal = 3.dp, vertical = 2.dp)
                                            .then(if (isActive) Modifier.background(GOLD.copy(alpha = 0.15f), RoundedCornerShape(3.dp)) else Modifier),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text("${i+1}", style = TextStyle(color = MUTED.copy(alpha = 0.5f), fontSize = 7.sp), modifier = Modifier.width(10.dp))
                                        Box(Modifier.size(4.dp).clip(RoundedCornerShape(2.dp)).background(if (isActive) GOLD else MUTED.copy(alpha = 0.3f)))
                                        Text(
                                            s.nama.take(18).ifBlank { s.nim.take(18) },
                                            style = TextStyle(
                                                color = if (isActive) GOLD else Color.White,
                                                fontSize = 8.sp,
                                                fontWeight = if (isActive) FontWeight.Bold else FontWeight.Normal
                                            ),
                                            modifier = Modifier.weight(1f),
                                            maxLines = 1
                                        )
                                        if (isActive) Text("◆", style = TextStyle(color = GOLD, fontSize = 6.sp))
                                    }
                                }
                            }
                        }
                        // ── "Ulang Foto" section: recently-done students on this
                        // channel (last 8). Operator can tap "Ulang" to clear
                        // the student's photos + re-activate them for an
                        // immediate retake (toga + ijazah). Use case: blurred
                        // face noticed after the 2-photo session completed. ──
                        val recentlyDone = remember(db) {
                            db.filter { it.status == "done" && it.assignedChannel == myChannel }
                                .takeLast(8)
                                .reversed()
                        }
                        if (recentlyDone.isNotEmpty()) {
                            HorizontalDivider(color = BORDER.copy(alpha = 0.5f), thickness = 0.5.dp, modifier = Modifier.padding(vertical = 1.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 3.dp, vertical = 1.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("Selesai (Ulang Foto)", style = TextStyle(color = GREEN, fontSize = 8.sp, fontWeight = FontWeight.Bold), modifier = Modifier.weight(1f))
                            }
                            val scrollDone = rememberScrollState()
                            Column(
                                modifier = Modifier.heightIn(max = 96.dp).verticalScroll(scrollDone),
                                verticalArrangement = Arrangement.spacedBy(0.dp)
                            ) {
                                recentlyDone.forEachIndexed { i, s ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 3.dp, vertical = 2.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Box(Modifier.size(4.dp).clip(RoundedCornerShape(2.dp)).background(GREEN.copy(alpha = 0.6f)))
                                        Text(
                                            s.nama.take(16).ifBlank { s.nim.take(16) },
                                            style = TextStyle(color = MUTED.copy(alpha = 0.8f), fontSize = 8.sp),
                                            modifier = Modifier.weight(1f),
                                            maxLines = 1
                                        )
                                        // "Ulang" button — clears photos + re-activates
                                        Card(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(3.dp))
                                                .clickable {
                                                    viewModel.resetStudentPhoto(s.id, myChannel)
                                                    // Reset capture phase so the operator can
                                                    // immediately shoot toga (1/2) again.
                                                    viewModel.resetCaptureState()
                                                }
                                                .border(1.dp, GOLD.copy(alpha = 0.6f), RoundedCornerShape(3.dp)),
                                            colors = CardDefaults.cardColors(containerColor = GOLD.copy(alpha = 0.15f)),
                                            shape = RoundedCornerShape(3.dp)
                                        ) {
                                            Text(
                                                "Ulang",
                                                style = TextStyle(color = GOLD, fontSize = 8.sp, fontWeight = FontWeight.Bold),
                                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // ── COMPACT SETTINGS OVERLAY (inside camera, top-right below camera picker) ──
            // Does NOT affect camera size — floats on top.
            if (showSettingsPanel) {
                Card(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 44.dp, end = 4.dp)
                        .width(160.dp)
                        .zIndex(10f),
                    colors = CardDefaults.cardColors(containerColor = Color.Black.copy(alpha = 0.8f)),
                    shape = RoundedCornerShape(6.dp),
                    border = androidx.compose.foundation.BorderStroke(1.dp, GOLD.copy(alpha = 0.5f))
                ) {
                    Column(Modifier.padding(4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                            Icon(Icons.Default.Tune, contentDescription = null, tint = GOLD, modifier = Modifier.size(10.dp))
                            Text("Pengaturan", style = TextStyle(color = GOLD, fontSize = 8.sp, fontWeight = FontWeight.Bold), modifier = Modifier.weight(1f))
                        }
                        // ── Reconnect Camera button (nuclear recovery) ──
                        // When camera disconnects mid-ceremony (battery dead,
                        // cable unplugged, USB hang), this button forces a full
                        // UVC camera re-initialization: close → unregister →
                        // re-register USBMonitor → re-scan → re-open.
                        Card(modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp)).clickable {
                                scope.launch(Dispatchers.IO) {
                                    viewModel.cameraUVCManager.forceReconnect()
                                }
                            }
                            .border(1.dp, BORDER, RoundedCornerShape(4.dp)),
                            colors = CardDefaults.cardColors(containerColor = PANEL), shape = RoundedCornerShape(4.dp)) {
                            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp, horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text("🔄", style = TextStyle(color = GOLD, fontSize = 10.sp, fontWeight = FontWeight.Bold))
                                Text("Reconnect Camera", style = TextStyle(color = GOLD, fontSize = 8.sp, fontWeight = FontWeight.Bold))
                            }
                        }
                        // Close settings button
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            Card(modifier = Modifier.size(14.dp).clip(RoundedCornerShape(3.dp)).clickable { showSettingsPanel = false },
                                colors = CardDefaults.cardColors(containerColor = BORDER)) {
                                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                    Icon(Icons.Default.Close, contentDescription = "Tutup", tint = MUTED, modifier = Modifier.size(8.dp))
                                }
                            }
                        }
                        HorizontalDivider(color = BORDER.copy(alpha = 0.5f), thickness = 0.5.dp)
                        // Phase
                        val phaseLabel = when (capturePhase) { CapturePhase.STANDBY -> "Standby"; CapturePhase.READY_1 -> "Pose 1 — Toga"; CapturePhase.READY_2 -> "Pose 2 — Ijazah"; CapturePhase.SENDING -> "Mengirim..." }
                        Text(phaseLabel, style = TextStyle(color = CYAN, fontSize = 7.sp, fontWeight = FontWeight.Bold))
                        // Grid toggle row
                        Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
                            Card(modifier = Modifier.clip(RoundedCornerShape(3.dp)).clickable { gridlineEnabled = !gridlineEnabled }.border(1.dp, if (gridlineEnabled) GOLD else BORDER, RoundedCornerShape(3.dp)),
                                colors = CardDefaults.cardColors(containerColor = if (gridlineEnabled) CARD else Color.Transparent), shape = RoundedCornerShape(3.dp)) {
                                Text("Grid", modifier = Modifier.padding(horizontal = 3.dp, vertical = 1.dp), style = TextStyle(color = if (gridlineEnabled) GOLD else MUTED, fontSize = 7.sp, fontWeight = FontWeight.Bold))
                            }
                            if (gridlineEnabled) {
                                listOf("thirds" to "⅓", "quarters" to "¼", "crosshair" to "+", "diagonal" to "╳").forEach { (t, l) ->
                                    Card(modifier = Modifier.clip(RoundedCornerShape(2.dp)).clickable { gridlineType = t }.border(1.dp, if (gridlineType == t) GOLD else BORDER, RoundedCornerShape(2.dp)),
                                        colors = CardDefaults.cardColors(containerColor = if (gridlineType == t) CARD else Color.Transparent), shape = RoundedCornerShape(2.dp)) { Text(l, modifier = Modifier.padding(horizontal = 2.dp, vertical = 1.dp), style = TextStyle(color = if (gridlineType == t) GOLD else MUTED, fontSize = 7.sp, fontWeight = FontWeight.Bold)) }
                                }
                            }
                        }
                        if (gridlineEnabled) {
                            Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
                                listOf(1 to "T", 2 to "M", 3 to "K").forEach { (th, l) ->
                                    Card(modifier = Modifier.clip(RoundedCornerShape(2.dp)).clickable { gridlineThickness = th }.border(1.dp, if (gridlineThickness == th) GOLD else BORDER, RoundedCornerShape(2.dp)),
                                        colors = CardDefaults.cardColors(containerColor = if (gridlineThickness == th) CARD else Color.Transparent), shape = RoundedCornerShape(2.dp)) { Text(l, modifier = Modifier.padding(horizontal = 2.dp, vertical = 1.dp), style = TextStyle(color = if (gridlineThickness == th) GOLD else MUTED, fontSize = 7.sp, fontWeight = FontWeight.Bold)) }
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
                                listOf("white" to Color.White, "yellow" to Color(0xFFfacc15), "red" to Color(0xFFef4444), "cyan" to Color(0xFF06b6d4), "green" to Color(0xFF22c55e)).forEach { (n, c) ->
                                    Card(modifier = Modifier.size(10.dp).clip(RoundedCornerShape(5.dp)).clickable { gridlineColor = n }.border(2.dp, if (gridlineColor == n) GOLD else Color.Transparent, RoundedCornerShape(5.dp)),
                                        colors = CardDefaults.cardColors(containerColor = c), shape = RoundedCornerShape(5.dp)) {}
                                }
                            }
                        }
                    }
                }
            }
        } // end camera preview Box

        // ─── SHUTTER CONTROLS BAR (always visible, never covered) ───
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(PANEL.copy(alpha = 0.95f))
                .padding(horizontal = 6.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            // Row 1: Shutter modes (compact) — MANUAL / 3s / 5s / 10s / HAND
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
                listOf("manual" to "M", "timer-3" to "3s", "timer-5" to "5s", "timer-10" to "10s", "hand" to "✋").forEach { (mode, label) ->
                    Card(modifier = Modifier.weight(1f).clip(RoundedCornerShape(4.dp)).clickable { shutterMode = mode }
                        .border(1.dp, if (shutterMode == mode) GOLD else BORDER, RoundedCornerShape(4.dp)),
                        colors = CardDefaults.cardColors(containerColor = if (shutterMode == mode) CARD else PANEL), shape = RoundedCornerShape(4.dp)) {
                        Text(label, modifier = Modifier.padding(vertical = 4.dp, horizontal = 2.dp).fillMaxWidth(),
                            style = TextStyle(color = if (shutterMode == mode) GOLD else MUTED, fontSize = 9.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center))
                    }
                }
            }
            // Row 1.5: Mirror toggle (flip horizontal preview — does NOT affect
            // the captured photo, only the live preview).
            Card(modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp)).clickable { mirror = !mirror }
                .border(1.dp, if (mirror) GOLD else BORDER, RoundedCornerShape(4.dp)),
                colors = CardDefaults.cardColors(containerColor = if (mirror) CARD else PANEL), shape = RoundedCornerShape(4.dp)) {
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp, horizontal = 6.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("⇄", style = TextStyle(color = if (mirror) GOLD else MUTED, fontSize = 11.sp, fontWeight = FontWeight.Bold))
                    Text("Mirror", style = TextStyle(color = if (mirror) GOLD else MUTED, fontSize = 9.sp, fontWeight = FontWeight.Bold))
                    if (mirror) { Spacer(Modifier.weight(1f)); Text("Aktif ✓", style = TextStyle(color = GOLD, fontSize = 8.sp)) }
                }
            }
            // Row 1.5b: Crop OSD toggle — hide HDMI info overlay (F, ISO, etc.)
            // Crops 8% from top + bottom of preview + captured photo.
            Card(modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp)).clickable { cropOsd = !cropOsd }
                .border(1.dp, if (cropOsd) GOLD else BORDER, RoundedCornerShape(4.dp)),
                colors = CardDefaults.cardColors(containerColor = if (cropOsd) CARD else PANEL), shape = RoundedCornerShape(4.dp)) {
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp, horizontal = 6.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("✂", style = TextStyle(color = if (cropOsd) GOLD else MUTED, fontSize = 11.sp, fontWeight = FontWeight.Bold))
                    Text("Crop OSD", style = TextStyle(color = if (cropOsd) GOLD else MUTED, fontSize = 9.sp, fontWeight = FontWeight.Bold))
                    if (cropOsd) { Spacer(Modifier.weight(1f)); Text("Aktif ✓", style = TextStyle(color = GOLD, fontSize = 8.sp)) }
                    else { Spacer(Modifier.weight(1f)); Text("Sembunyikan info HDMI", style = TextStyle(color = MUTED.copy(alpha = 0.5f), fontSize = 7.sp)) }
                }
            }
            // Row 1.6: Hot shoe trigger toggle (camera physical shutter → audio
            // pulse → capture). Uses audio jack (NOT Bluetooth) → no conflict
            // with BLE MC remote. Connect hot shoe adapter to 3.5mm audio jack.
            // Requires the RECORD_AUDIO runtime permission — requested on
            // first toggle ON (was never requested before → dead trigger).
            Card(modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp)).clickable {
                    if (!hotShoeTrigger && !hasAudioPermission) {
                        showAudioPermissionDenied = false
                        audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    } else {
                        hotShoeTrigger = !hotShoeTrigger
                    }
                }
                .border(1.dp, if (hotShoeTrigger) GOLD else BORDER, RoundedCornerShape(4.dp)),
                colors = CardDefaults.cardColors(containerColor = if (hotShoeTrigger) CARD else PANEL), shape = RoundedCornerShape(4.dp)) {
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp, horizontal = 6.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("📸", style = TextStyle(color = if (hotShoeTrigger) GOLD else MUTED, fontSize = 11.sp, fontWeight = FontWeight.Bold))
                    Text("Hot Shoe", style = TextStyle(color = if (hotShoeTrigger) GOLD else MUTED, fontSize = 9.sp, fontWeight = FontWeight.Bold))
                    if (hotShoeTrigger) { Spacer(Modifier.weight(1f)); Text("Aktif ✓", style = TextStyle(color = GOLD, fontSize = 8.sp)) }
                    else { Spacer(Modifier.weight(1f)); Text("Audio trigger", style = TextStyle(color = MUTED.copy(alpha = 0.5f), fontSize = 7.sp)) }
                }
            }
            // Hot shoe permission denied hint
            if (showAudioPermissionDenied) {
                Text(
                    "Izin mikrofon (RECORD_AUDIO) ditolak — hot shoe trigger tidak bisa mendeteksi denyut audio.",
                    style = TextStyle(color = RED, fontSize = 8.sp),
                    modifier = Modifier.padding(horizontal = 6.dp)
                )
            }
            // ── DSLR Hardware Shutter toggle (visual detection — adapted from ARAY) ──
            // Detects DSLR shutter via USB capture card by analyzing brightness +
            // pixel change. No audio cable needed — purely visual. Works with
            // any USB capture card + DSLR combo.
            Card(modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp)).clickable {
                    dslrShutterTrigger = !dslrShutterTrigger
                }
                .border(1.dp, if (dslrShutterTrigger) GOLD else BORDER, RoundedCornerShape(4.dp)),
                colors = CardDefaults.cardColors(containerColor = if (dslrShutterTrigger) CARD else PANEL), shape = RoundedCornerShape(4.dp)) {
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp, horizontal = 6.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("📷", style = TextStyle(color = if (dslrShutterTrigger) GOLD else MUTED, fontSize = 11.sp, fontWeight = FontWeight.Bold))
                    Text("DSLR Shutter", style = TextStyle(color = if (dslrShutterTrigger) GOLD else MUTED, fontSize = 9.sp, fontWeight = FontWeight.Bold))
                    if (dslrShutterTrigger) { Spacer(Modifier.weight(1f)); Text("Aktif ✓", style = TextStyle(color = GOLD, fontSize = 8.sp)) }
                    else { Spacer(Modifier.weight(1f)); Text("Visual trigger", style = TextStyle(color = MUTED.copy(alpha = 0.5f), fontSize = 7.sp)) }
                }
            }
            // ── Sony WiFi Remote toggle — direct DSLR control via Sony Camera
            // Remote API (WiFi): live view + shutter + full-res photo download.
            // No manufacturer app needed. Camera must be in PC Remote mode and
            // the device connected to the camera's WiFi. ──
            Card(modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp)).clickable {
                    viewModel.toggleSonyWifi()
                }
                .border(1.dp, if (sonyWifiMode) GOLD else BORDER, RoundedCornerShape(4.dp)),
                colors = CardDefaults.cardColors(containerColor = if (sonyWifiMode) CARD else PANEL), shape = RoundedCornerShape(4.dp)) {
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp, horizontal = 6.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("📡", style = TextStyle(color = if (sonyWifiMode) GOLD else MUTED, fontSize = 11.sp, fontWeight = FontWeight.Bold))
                    Text("Sony WiFi", style = TextStyle(color = if (sonyWifiMode) GOLD else MUTED, fontSize = 9.sp, fontWeight = FontWeight.Bold))
                    if (sonyWifiMode) {
                        Spacer(Modifier.weight(1f))
                        Text(
                            when (sonyConnectionState) {
                                SonyConnectionState.LIVEVIEW_ACTIVE -> "Aktif ✓"
                                SonyConnectionState.CONNECTING -> "Sambung..."
                                else -> "Cek WiFi kamera"
                            }, style = TextStyle(color = if (sonyConnectionState == SonyConnectionState.LIVEVIEW_ACTIVE) GOLD else androidx.compose.ui.graphics.Color(0xFFEF4444), fontSize = 8.sp)
                        )
                    } else { Spacer(Modifier.weight(1f)); Text("Kamera DSLR langsung", style = TextStyle(color = MUTED.copy(alpha = 0.5f), fontSize = 7.sp)) }
                }
            }
            // ── Sony USB (PC mode) toggle — tether the camera with a USB-C
            // cable (camera set to PC Remote). The audited AlphaBooth recipe:
            // live view + app shutter + the camera's OWN physical shutter all
            // over one cable — no WiFi, no manufacturer app. ──
            Card(modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp)).clickable {
                    viewModel.toggleSonyUsb()
                }
                .border(1.dp, if (sonyUsbMode) GOLD else BORDER, RoundedCornerShape(4.dp)),
                colors = CardDefaults.cardColors(containerColor = if (sonyUsbMode) CARD else PANEL), shape = RoundedCornerShape(4.dp)) {
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp, horizontal = 6.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("🔌", style = TextStyle(color = if (sonyUsbMode) GOLD else MUTED, fontSize = 11.sp, fontWeight = FontWeight.Bold))
                    Text("Sony USB", style = TextStyle(color = if (sonyUsbMode) GOLD else MUTED, fontSize = 9.sp, fontWeight = FontWeight.Bold))
                    if (sonyUsbMode) {
                        Spacer(Modifier.weight(1f))
                        Text(
                            when (sonyUsbState) {
                                SonyConnectionState.LIVEVIEW_ACTIVE -> "Aktif ✓"
                                SonyConnectionState.CONNECTING -> "Izin/sesi..."
                                SonyConnectionState.ERROR -> "Gagal — cek kabel"
                                else -> "Menghubungkan..."
                            }, style = TextStyle(color = if (sonyUsbState == SonyConnectionState.LIVEVIEW_ACTIVE) GOLD else androidx.compose.ui.graphics.Color(0xFFEF4444), fontSize = 8.sp)
                        )
                    } else { Spacer(Modifier.weight(1f)); Text("Auto-ON saat kabel dicolok", style = TextStyle(color = MUTED.copy(alpha = 0.5f), fontSize = 7.sp)) }
                }
            }
            // ── DSLR Hot Folder toggle — import the ACTUAL DSLR photo from the
            // device gallery (transferred via the manufacturer app / WiFi). ──
            Card(modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp)).clickable {
                    viewModel.toggleDslrHotFolder()
                }
                .border(1.dp, if (dslrHotFolderMode) GOLD else BORDER, RoundedCornerShape(4.dp)),
                colors = CardDefaults.cardColors(containerColor = if (dslrHotFolderMode) CARD else PANEL), shape = RoundedCornerShape(4.dp)) {
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp, horizontal = 6.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("📷", style = TextStyle(color = if (dslrHotFolderMode) GOLD else MUTED, fontSize = 11.sp, fontWeight = FontWeight.Bold))
                    Text("DSLR Hot Folder", style = TextStyle(color = if (dslrHotFolderMode) GOLD else MUTED, fontSize = 9.sp, fontWeight = FontWeight.Bold))
                    if (dslrHotFolderMode) { Spacer(Modifier.weight(1f)); Text("Aktif ✓", style = TextStyle(color = GOLD, fontSize = 8.sp)) }
                    else { Spacer(Modifier.weight(1f)); Text("Import foto kamera", style = TextStyle(color = MUTED.copy(alpha = 0.5f), fontSize = 7.sp)) }
                }
            }
            // Row 2: Shutter button + Queue toggle + Settings toggle
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                val shutterLabel = when {
                    isCapturing -> "..."
                    capturePhase == CapturePhase.READY_2 -> "Ijazah"
                    capturePhase == CapturePhase.SENDING -> "Kirim"
                    else -> if (CameraModes.isPhotoshootMode(project?.config?.mode ?: CameraModes.SINGLE)) "Foto" else "Toga"
                }
                Button(
                    onClick = { triggerCapture(null) },
                    modifier = Modifier.weight(1f).height(60.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = if (activeStudent != null && !isCapturing && timerCountdown == null) GOLD else BORDER),
                    shape = RoundedCornerShape(8.dp), enabled = activeStudent != null && !isCapturing && timerCountdown == null,
                    contentPadding = PaddingValues(horizontal = 6.dp)
                ) {
                    if (isCapturing) { CircularProgressIndicator(modifier = Modifier.size(20.dp), color = BG, strokeWidth = 2.dp); Spacer(Modifier.width(6.dp)); Text("Simpan", color = BG, fontSize = 13.sp, fontWeight = FontWeight.Bold) }
                    else if (timerCountdown != null) { Text("$timerCountdown", color = BG, fontSize = 18.sp, fontWeight = FontWeight.Black) }
                    else { Icon(Icons.Default.PhotoCamera, contentDescription = null, modifier = Modifier.size(24.dp), tint = BG); Spacer(Modifier.width(6.dp)); Text(shutterLabel, color = BG, fontSize = 14.sp, fontWeight = FontWeight.Bold) }
                }
                // Queue toggle — shows/hides inline queue panel BELOW this bar
                Card(modifier = Modifier.size(42.dp).clip(RoundedCornerShape(8.dp)).clickable { showQueuePanel = !showQueuePanel; showSettingsPanel = false }
                    .border(1.dp, if (showQueuePanel) GOLD else BORDER, RoundedCornerShape(8.dp)),
                    colors = CardDefaults.cardColors(containerColor = if (showQueuePanel) CARD else PANEL), shape = RoundedCornerShape(8.dp)) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Icon(Icons.Default.List, contentDescription = "Antrean", tint = if (showQueuePanel) GOLD else MUTED, modifier = Modifier.size(18.dp)) }
                }
                // Settings toggle — shows/hides inline settings panel BELOW this bar
                Card(modifier = Modifier.size(42.dp).clip(RoundedCornerShape(8.dp)).clickable { showSettingsPanel = !showSettingsPanel; showQueuePanel = false }
                    .border(1.dp, if (showSettingsPanel) GOLD else BORDER, RoundedCornerShape(8.dp)),
                    colors = CardDefaults.cardColors(containerColor = if (showSettingsPanel) CARD else PANEL), shape = RoundedCornerShape(8.dp)) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Icon(Icons.Default.Tune, contentDescription = "Pengaturan", tint = if (showSettingsPanel) GOLD else MUTED, modifier = Modifier.size(18.dp)) }
                }
            }
            // Timer cancel
            if (timerCountdown != null) {
                Button(onClick = { timerJob?.cancel(); timerJob = null; timerCountdown = null },
                    modifier = Modifier.fillMaxWidth().height(28.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = RED), shape = RoundedCornerShape(4.dp),
                    contentPadding = PaddingValues(horizontal = 4.dp)) { Text("BATAL", color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold) }
            }
        } // end shutter controls bar
    } // end main Column
}

// ─── Gridline Canvas (matches Electron SVG gridlines) ────────
@Composable
private fun GridlineCanvas(type: String, thickness: Int = 1, colorName: String = "white", modifier: Modifier = Modifier) {
    androidx.compose.foundation.Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val baseColor = when (colorName) {
            "yellow" -> Color(0xFFfacc15)
            "red" -> Color(0xFFef4444)
            "cyan" -> Color(0xFF06b6d4)
            "green" -> Color(0xFF22c55e)
            else -> Color.White
        }
        val color = baseColor.copy(alpha = 0.35f)
        val stroke = when (thickness) { 1 -> 1f; 2 -> 2f; 3 -> 3f; else -> 1f }

        when (type) {
            "thirds" -> {
                drawLine(color, Offset(w / 3f, 0f), Offset(w / 3f, h), stroke)
                drawLine(color, Offset(2 * w / 3f, 0f), Offset(2 * w / 3f, h), stroke)
                drawLine(color, Offset(0f, h / 3f), Offset(w, h / 3f), stroke)
                drawLine(color, Offset(0f, 2 * h / 3f), Offset(w, 2 * h / 3f), stroke)
            }
            "quarters" -> {
                drawLine(color, Offset(w / 4f, 0f), Offset(w / 4f, h), stroke)
                drawLine(color, Offset(w / 2f, 0f), Offset(w / 2f, h), stroke)
                drawLine(color, Offset(3 * w / 4f, 0f), Offset(3 * w / 4f, h), stroke)
                drawLine(color, Offset(0f, h / 4f), Offset(w, h / 4f), stroke)
                drawLine(color, Offset(0f, h / 2f), Offset(w, h / 2f), stroke)
                drawLine(color, Offset(0f, 3 * h / 4f), Offset(w, 3 * h / 4f), stroke)
            }
            "crosshair" -> {
                drawLine(color, Offset(w / 2f, 0f), Offset(w / 2f, h), stroke)
                drawLine(color, Offset(0f, h / 2f), Offset(w, h / 2f), stroke)
                drawCircle(color, minOf(w, h) / 6f, center = Offset(w / 2f, h / 2f), style = androidx.compose.ui.graphics.drawscope.Stroke(stroke))
            }
            "diagonal" -> {
                drawLine(color, Offset(0f, 0f), Offset(w, h), stroke)
                drawLine(color, Offset(w, 0f), Offset(0f, h), stroke)
                val faint = color.copy(alpha = 0.15f)
                drawLine(faint, Offset(w / 3f, 0f), Offset(w / 3f, h), stroke)
                drawLine(faint, Offset(2 * w / 3f, 0f), Offset(2 * w / 3f, h), stroke)
                drawLine(faint, Offset(0f, h / 3f), Offset(w, h / 3f), stroke)
                drawLine(faint, Offset(0f, 2 * h / 3f), Offset(w, 2 * h / 3f), stroke)
            }
        }
    }
}
