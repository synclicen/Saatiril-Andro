package com.saatiril.andro.camera

import android.content.Context
import android.graphics.Bitmap
import android.hardware.usb.UsbDevice
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/**
 * ═══════════════════════════════════════════════════════════════════════════
 *  Sony USB-C (PC mode) tether — VERBATIM ALPHA BOOTH ENGINE
 * ═══════════════════════════════════════════════════════════════════════════
 *
 *  The Sony PTP engine is AlphaBooth's own compiled bytecode
 *  (`com.example.camera.SonyUsbPtpController`, from libs/alphabooth-camera.jar),
 *  running UNMODIFIED inside this app. This file is only the thin driver that
 *  reproduces AlphaBooth's CameraConnectionManager.connectUsbInternal() call
 *  pattern step for step. All engine access goes through [AlphaBoothBridge]
 *  (Java shim — the engine's Kotlin 2.4 metadata is unreadable by this app's
 *  Kotlin 1.9 compiler).
 *
 *  ═══ CRITICAL ABI NOTE (the round-6 black-screen root cause) ═══
 *  The engine's mangled suspend methods (openAndConnect-BWLJW6A etc.) follow
 *  Kotlin's value-class suspend ABI: they deliver the RAW UNDERLYING value —
 *  NOT the Result box:
 *    success → the payload object (CameraExposureInfo / ByteArray / null)
 *    failure → the Throwable INSTANCE (delivered as a plain value!)
 *  AlphaBooth's own compiler-generated caller checks this with
 *  `Result.exceptionOrNull-impl(rawValue)`. This driver does the same:
 *  `raw is Throwable` → failure, otherwise → success payload.
 *  (The previous driver cast `raw as? Result<...>` — that cast NEVER matched,
 *  so even a fully successful connection was reported as "Gagal membuka
 *  koneksi USB PTP ke Sony." and the frame relays were never started — black
 *  live view.)
 */
class SonyUsbPtp(private val context: Context) {

    companion object {
        private const val TAG = "SonyUsbPtp"
        private const val MAX_LOG = 40
    }

    // ── AlphaBooth's REAL engine (verbatim bytecode from the APK) ──────────
    // Typed Any on purpose: the engine classes were compiled with Kotlin 2.4
    // and MUST NOT be referenced from this app's Kotlin 1.9 sources — all
    // access goes through the Java bridge.
    private val controller: Any = AlphaBoothBridge.createController(context)

    // AlphaBooth's CameraConnectionManager runs everything on the scope it is
    // handed (a viewModelScope — Main dispatcher). Mirror that.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    // ── Public state (the surface Saatiril's operator UI already renders) ──
    private val _connectionState = MutableStateFlow(SonyConnectionState.DISCONNECTED)
    val connectionState: StateFlow<SonyConnectionState> = _connectionState.asStateFlow()

    private val _liveFrame = MutableStateFlow<Bitmap?>(null)
    val liveviewFrame: StateFlow<Bitmap?> = _liveFrame.asStateFlow()

    private val _model = MutableStateFlow<String?>(null)
    val model: StateFlow<String?> = _model.asStateFlow()

    /** Rolling diagnostic log, newest first, capped at 40 lines — 1:1 with
     *  AlphaBooth's CameraConnectionManager.addLog() so a failure screenshot
     *  shows the exact step where the engine stopped. */
    private val _diagnostics = MutableStateFlow("")
    val diagnostics: StateFlow<String> = _diagnostics.asStateFlow()

    private val _liveStatus = MutableStateFlow("")
    val liveStatus: StateFlow<String> = _liveStatus.asStateFlow()

    private val _physicalShutterEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    val physicalShutterEvents: SharedFlow<Unit> = _physicalShutterEvents.asSharedFlow()

    // Relay jobs — same pattern as CameraConnectionManager.startUsbRelays()
    private var frameRelayJob: Job? = null
    private var exposureRelayJob: Job? = null
    private var shutterRelayJob: Job? = null
    private var streamingWatchJob: Job? = null

    private val timeFmt = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale("id", "ID"))

    // Log sink — AlphaBooth passes this exact callback into openAndConnect()
    // and forwards every line into its on-screen diagnostic log.
    private val onLog: (String) -> Unit = { msg ->
        Log.i(TAG, "[AlphaBooth] $msg")
        addLog(msg)
        // AlphaBooth's live-view loop reports frame status ("Live WxH @ N fps"
        // and response-code hints) through this same callback — surface it.
        if (msg.contains("Live") || msg.contains("fps") || msg.contains("respons")) {
            _liveStatus.value = msg
        }
    }

    /** AlphaBooth addLog(): prepend "[HH:mm:ss] " and keep the newest 40. */
    private fun addLog(message: String) {
        val line = "[${timeFmt.format(java.util.Date())}] $message"
        val current = _diagnostics.value
        val existing = if (current.isBlank()) emptyList() else current.lines()
        _diagnostics.value = (listOf(line) + existing).take(MAX_LOG).joinToString("\n")
    }

    init {
        // ── 1:1 with CameraConnectionManager's constructor ──────────────────
        // registerReceiver(onPermission: (UsbDevice, Boolean) -> Unit,
        //                  onDetached:   (UsbDevice) -> Unit)
        runCatching {
            AlphaBoothBridge.registerReceiver(
                controller,
                { device, granted ->
                    if (!granted) {
                        onLog("Izin USB ditolak oleh pengguna.")
                        _connectionState.value = SonyConnectionState.ERROR
                    } else {
                        onLog("Izin USB diberikan untuk ${device.productName ?: "Kamera"}.")
                        // AlphaBooth: scope.launch { connectUsbInternal(device) }
                        scope.launch { connectUsbInternal(device) }
                    }
                },
                { device ->
                    onLog("Perangkat USB dicabut: ${device.productName ?: device.deviceName}")
                    if (_connectionState.value == SonyConnectionState.LIVEVIEW_ACTIVE ||
                        _connectionState.value == SonyConnectionState.CONNECTING
                    ) {
                        scope.launch { disconnect() }
                    }
                },
            )
        }.onFailure { t ->
            addLog("Gagal register receiver engine: ${t.message}")
            Log.e(TAG, "registerReceiver failed", t)
        }
        // Bridge self-check: resolve the mangled engine methods eagerly so a
        // linkage failure surfaces in diagnostics NOW, not as a silent generic
        // error later.
        runCatching { AlphaBoothBridge.selfCheck(controller) }
            .onFailure { t -> addLog("Engine self-check gagal: ${t.message}") }
    }

    // ═══════════════════════════════════════════════════════════════════════
    //  Connection — mirrors CameraConnectionManager.connectUsbInternal()
    // ═══════════════════════════════════════════════════════════════════════

    /** Entry point from the UI toggle / USB-attach auto-connect.
     *  Mirrors AlphaBooth's connectUsb(device): pick the best camera,
     *  request permission when needed, then open the PTP session. */
    fun requestConnect(preferredDevice: UsbDevice? = null) {
        val device = preferredDevice ?: findBestCameraDevice()
        if (device == null) {
            _connectionState.value = SonyConnectionState.ERROR
            addLog("USB: kamera Sony tidak terdeteksi. Colok kabel USB-C & set kamera ke mode PC Remote (USB).")
            return
        }
        if (!AlphaBoothBridge.hasPermission(controller, device)) {
            _connectionState.value = SonyConnectionState.CONNECTING
            addLog("Meminta izin USB untuk ${device.productName ?: "kamera"}...")
            AlphaBoothBridge.requestPermission(controller, device)
            return
        }
        scope.launch { connectUsbInternal(device) }
    }

    /** AlphaBooth CameraConnectionManager.connectUsbInternal() — step for step. */
    private suspend fun connectUsbInternal(device: UsbDevice) {
        stopRelays()
        _connectionState.value = SonyConnectionState.CONNECTING
        addLog("Membuka sesi PTP ${device.productName ?: "Sony A7"}...")

        // Value-class suspend ABI: raw = success payload | Result.Failure
        // wrapper | Throwable — interpret exactly like AlphaBooth's own
        // compiler-generated caller (Result.exceptionOrNull-impl(rawValue)).
        val raw: Any? = callEngineSuspend { cont ->
            AlphaBoothBridge.openAndConnect(controller, device, scope, onLog, cont)
        }

        val failure = AlphaBoothBridge.extractFailure(raw)
        if (failure != null) {
            _connectionState.value = SonyConnectionState.ERROR
            addLog(failure.message ?: "Gagal membuka koneksi USB PTP ke Sony (${failure.javaClass.simpleName}).")
            Log.w(TAG, "openAndConnect failed", failure)
            return
        }
        if (raw == null) {
            _connectionState.value = SonyConnectionState.ERROR
            addLog("Gagal membuka koneksi USB PTP ke Sony (engine tidak mengembalikan info kamera).")
            return
        }

        val modelName = runCatching { AlphaBoothBridge.exposureModelName(raw) }.getOrNull()
        _model.value = modelName
        val streaming = AlphaBoothBridge.isStreaming(controller).value
        _connectionState.value =
            if (streaming) SonyConnectionState.LIVEVIEW_ACTIVE else SonyConnectionState.CONNECTING
        addLog("Terhubung: ${modelName ?: "Kamera Sony"} — live view ${if (streaming) "aktif" else "memuat..."}.")
        startUsbRelays()
    }

    /**
     * Invoke an AlphaBooth mangled suspend function through the bridge and
     * return its RAW delivered value (value-class suspend ABI):
     *   Result.Failure wrapper / Throwable → failure; else → success payload.
     */
    private suspend fun callEngineSuspend(block: (kotlin.coroutines.Continuation<Any?>) -> Any?): Any? {
        return try {
            suspendCoroutine<Any?> { cont ->
                val r = block(cont)
                if (r !== COROUTINE_SUSPENDED) cont.resume(r)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "engine suspend call threw: ${t.message}")
            t // delivered as exception → extractFailure treats it as failure
        }
    }

    // ═══════════════════════════════════════════════════════════════════════
    //  Relays — mirrors CameraConnectionManager.startUsbRelays()
    // ═══════════════════════════════════════════════════════════════════════

    private fun startUsbRelays() {
        // frameRelayJob: controller.liveFrame.collect { _liveFrame.value = it }
        frameRelayJob = scope.launch {
            AlphaBoothBridge.getLiveFrame(controller).collect { frame ->
                if (frame != null) _liveFrame.value = frame
            }
        }
        // exposureRelayJob: controller.exposure.collect { ... modelName }
        exposureRelayJob = scope.launch {
            AlphaBoothBridge.getExposure(controller).collect { info ->
                val name = runCatching { AlphaBoothBridge.exposureModelName(info) }.getOrNull()
                if (name != null) _model.value = name
            }
        }
        // AlphaBooth surfaces the controller's SharedFlow directly to its UI;
        // Saatiril's UI expects Unit emissions — relay 1:1.
        shutterRelayJob = scope.launch {
            AlphaBoothBridge.getPhysicalShutterEvents(controller).collect {
                _physicalShutterEvents.tryEmit(Unit)
            }
        }
        // Watch isStreaming so the UI state tracks the real engine state
        // (AlphaBooth's Connected state carries the same boolean).
        streamingWatchJob = scope.launch {
            AlphaBoothBridge.isStreaming(controller).collect { streaming ->
                if (streaming && _connectionState.value != SonyConnectionState.ERROR) {
                    _connectionState.value = SonyConnectionState.LIVEVIEW_ACTIVE
                }
            }
        }
    }

    private fun stopRelays() {
        frameRelayJob?.cancel()
        exposureRelayJob?.cancel()
        shutterRelayJob?.cancel()
        streamingWatchJob?.cancel()
        frameRelayJob = null
        exposureRelayJob = null
        shutterRelayJob = null
        streamingWatchJob = null
    }

    // ═══════════════════════════════════════════════════════════════════════
    //  Capture — direct pass-through to AlphaBooth's engine
    // ═══════════════════════════════════════════════════════════════════════

    /** Software shutter → full-res JPEG bytes (AlphaBooth capturePhotoBytes).
     *  Value-class ABI: ByteArray → photo; null → no photo; failure → none. */
    suspend fun capturePhotoBytes(): ByteArray? {
        val raw = callEngineSuspend { cont ->
            AlphaBoothBridge.capturePhotoBytes(controller, onLog, cont)
        }
        val failure = AlphaBoothBridge.extractFailure(raw)
        if (failure != null) {
            addLog("Capture gagal: ${failure.message ?: failure.javaClass.simpleName}")
            Log.w(TAG, "capturePhotoBytes failed", failure)
            return null
        }
        return raw as? ByteArray
    }

    /** After the camera's PHYSICAL shutter fired (ObjectAdded event),
     *  download the photo — AlphaBooth downloadPendingPhysicalPhoto.
     *  Value-class ABI: ByteArray → photo; null → none yet; failure → none. */
    suspend fun downloadPendingPhysicalPhoto(): ByteArray? {
        val raw = callEngineSuspend { cont ->
            AlphaBoothBridge.downloadPendingPhysicalPhoto(controller, onLog, cont)
        }
        val failure = AlphaBoothBridge.extractFailure(raw)
        if (failure != null) {
            addLog("Download foto gagal: ${failure.message ?: failure.javaClass.simpleName}")
            Log.w(TAG, "downloadPendingPhysicalPhoto failed", failure)
            return null
        }
        return raw as? ByteArray
    }

    /** AlphaBooth restartLiveView(scope, onLog) — recover a stalled live view. */
    fun restartLiveView() {
        AlphaBoothBridge.restartLiveView(controller, scope, onLog)
    }

    /** AlphaBooth onDestroy: unregister the USB receiver + tear the engine down. */
    fun release() {
        stopRelays()
        AlphaBoothBridge.unregisterReceiver(controller)
        scope.launch { disconnect() }
    }

    suspend fun disconnect() {
        stopRelays()
        suspendCoroutine<Unit> { cont ->
            val r = AlphaBoothBridge.disconnect(controller, onLog, cont)
            if (r !== COROUTINE_SUSPENDED) cont.resume(Unit)
        }
        _connectionState.value = SonyConnectionState.DISCONNECTED
        _liveFrame.value = null
        _model.value = null
    }

    // ── Device pickers — thin wrappers over AlphaBooth's own scanners ─────

    /** AlphaBooth findBestCameraDevice(preferredModel). */
    fun findBestCameraDevice(): UsbDevice? =
        AlphaBoothBridge.findBestCameraDevice(controller, null)

    /** True iff a camera is attached AND USB permission already granted —
     *  used by the silent startup auto-connect (cable plugged before launch). */
    fun hasGrantedCamera(): Boolean {
        val device = findBestCameraDevice() ?: return false
        return AlphaBoothBridge.hasPermission(controller, device)
    }

    /** AlphaBooth scanDevices() — refresh the diagnostics view. */
    fun scanDevices(): List<Any?> {
        @Suppress("UNCHECKED_CAST")
        val found = runCatching { AlphaBoothBridge.scanDevices(controller) as List<Any?> }
            .getOrElse { t ->
                addLog("scanDevices gagal: ${t.message}")
                emptyList()
            }
        addLog(if (found.isEmpty())
            "USB: tidak ada kamera PTP terdeteksi — colok kabel & set mode PC Remote."
        else
            "USB: ${found.size} kamera terdeteksi.")
        return found
    }
}
