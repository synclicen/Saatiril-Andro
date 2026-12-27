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
import kotlinx.coroutines.suspendCoroutine
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resume

/**
 * ═══════════════════════════════════════════════════════════════════════════
 *  Sony USB-C (PC mode) tether — VERBATIM ALPHA BOOTH ENGINE
 * ═══════════════════════════════════════════════════════════════════════════
 *
 *  This class contains NO camera-protocol code of its own.
 *
 *  The actual Sony PTP engine is AlphaBooth's own compiled bytecode
 *  (`com.example.camera.SonyUsbPtpController` + its suspend state machines),
 *  extracted byte-for-byte from the AlphaBooth APK into
 *  `libs/alphabooth-camera.jar` and bundled into this app UNMODIFIED.
 *  Every PTP opcode, every handshake step (OpenSession → Sony SDIO init →
 *  0x9209 GetAllExtDeviceInfo → live-view polling), every endpoint choice
 *  and every timing lives inside AlphaBooth's real classes.
 *
 *  This file is only the thin driver that reproduces — step for step —
 *  AlphaBooth's own CameraConnectionManager.connectUsbInternal():
 *
 *    1. registerReceiver(onPermissionResult, onDeviceDetached)
 *    2. findBestCameraDevice(preferredModel)
 *    3. hasPermission(device) ? connect : requestPermission(device)
 *    4. scope.launch { controller.openAndConnect(device, scope, onLog) }
 *    5. on success → startUsbRelays()  (frame relay + exposure relay)
 *    6. physical shutter events → downloadPendingPhysicalPhoto()
 *
 *  All access to the AlphaBooth classes goes through [AlphaBoothBridge]
 *  (a Java shim): the engine was compiled by a newer Kotlin, and Java is
 *  immune to Kotlin-metadata version skew. The three Kotlin-mangled suspend
 *  methods are invoked there by their exact JVM names via reflection —
 *  same methods, same arguments, zero re-implementation.
 *
 *  No improvisation. If AlphaBooth works on a device, this works on it too.
 */
class SonyUsbPtp(private val context: Context) {

    companion object {
        private const val TAG = "SonyUsbPtp"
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

    // Log sink — AlphaBooth passes this exact callback into openAndConnect()
    // and forwards every line into its on-screen diagnostic log.
    private val onLog: (String) -> Unit = { msg ->
        Log.i(TAG, "[AlphaBooth] $msg")
        _diagnostics.value = msg
        // AlphaBooth's live-view loop reports frame status ("Live WxH @ N fps"
        // and response-code hints) through this same callback — surface it.
        if (msg.contains("Live") || msg.contains("fps") || msg.contains("respons")) {
            _liveStatus.value = msg
        }
    }

    init {
        // ── 1:1 with CameraConnectionManager's constructor ──────────────────
        // registerReceiver(onPermission: (UsbDevice, Boolean) -> Unit,
        //                  onDetached:   (UsbDevice) -> Unit)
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
            onLog("USB: kamera Sony tidak terdeteksi. Colok kabel USB-C & set kamera ke mode PC Remote (USB).")
            return
        }
        if (!AlphaBoothBridge.hasPermission(controller, device)) {
            _connectionState.value = SonyConnectionState.CONNECTING
            onLog("Meminta izin USB untuk ${device.productName ?: "kamera"}...")
            AlphaBoothBridge.requestPermission(controller, device)
            return
        }
        scope.launch { connectUsbInternal(device) }
    }

    /** AlphaBooth CameraConnectionManager.connectUsbInternal() — step for step. */
    private suspend fun connectUsbInternal(device: UsbDevice) {
        stopRelays()
        _connectionState.value = SonyConnectionState.CONNECTING
        onLog("Membuka sesi PTP ${device.productName ?: "Sony A7"}...")

        // openAndConnect returns Kotlin's Result<CameraExposureInfo> (boxed).
        // AlphaBooth's engine reports failures as Result.failure; a hard throw
        // here would only come from cancellation — map it to the same UI path.
        val raw = try {
            suspendCoroutine<Any?> { cont ->
                val r = AlphaBoothBridge.openAndConnect(controller, device, scope, onLog, cont)
                if (r !== COROUTINE_SUSPENDED) cont.resume(r)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "openAndConnect threw: ${t.message}")
            null
        }

        @Suppress("UNCHECKED_CAST")
        val result = raw as? Result<Any?>

        val error = result?.exceptionOrNull()
        if (result == null || error != null) {
            _connectionState.value = SonyConnectionState.ERROR
            onLog(error?.message ?: "Gagal membuka koneksi USB PTP ke Sony.")
            return
        }

        val info = result.getOrNull()
        val modelName = AlphaBoothBridge.exposureModelName(info)
        _model.value = modelName
        val streaming = AlphaBoothBridge.isStreaming(controller).value
        _connectionState.value =
            if (streaming) SonyConnectionState.LIVEVIEW_ACTIVE else SonyConnectionState.CONNECTING
        onLog("Terhubung: ${modelName ?: "Kamera Sony"} — live view ${if (streaming) "aktif" else "memuat..."}.")
        startUsbRelays()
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
                val name = AlphaBoothBridge.exposureModelName(info)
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

    /** Software shutter → full-res JPEG bytes (AlphaBooth capturePhotoBytes). */
    suspend fun capturePhotoBytes(): ByteArray? {
        val raw = suspendCoroutine<Any?> { cont ->
            val r = AlphaBoothBridge.capturePhotoBytes(controller, onLog, cont)
            if (r !== COROUTINE_SUSPENDED) cont.resume(r)
        }
        @Suppress("UNCHECKED_CAST")
        val result = raw as? Result<ByteArray?>
        result?.exceptionOrNull()?.let { onLog("Capture gagal: ${it.message}") }
        return result?.getOrNull()
    }

    /** After the camera's PHYSICAL shutter fired (ObjectAdded event),
     *  download the photo — AlphaBooth downloadPendingPhysicalPhoto. */
    suspend fun downloadPendingPhysicalPhoto(): ByteArray? {
        val raw = suspendCoroutine<Any?> { cont ->
            val r = AlphaBoothBridge.downloadPendingPhysicalPhoto(controller, onLog, cont)
            if (r !== COROUTINE_SUSPENDED) cont.resume(r)
        }
        @Suppress("UNCHECKED_CAST")
        val result = raw as? Result<ByteArray?>
        result?.exceptionOrNull()?.let { onLog("Download foto gagal: ${it.message}") }
        return result?.getOrNull()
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
        val found = AlphaBoothBridge.scanDevices(controller) as List<Any?>
        onLog(if (found.isEmpty())
            "USB: tidak ada kamera PTP terdeteksi — colok kabel & set mode PC Remote."
        else
            "USB: ${found.size} kamera terdeteksi.")
        return found
    }
}
