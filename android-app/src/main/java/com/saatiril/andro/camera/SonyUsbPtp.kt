package com.saatiril.andro.camera

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Sony Alpha tethering over the USB-C cable in "PC Remote" mode — a faithful
 * port of the recipe audited from AlphaBooth (the APK the user verified working:
 * live view + physical shutter + full-res photo download, all over one cable).
 *
 * Protocol (Sony PTP-over-USB, "SDIO extension"):
 *  - OpenSession (0x1002) → GetDeviceInfo (0x1001) → Sony SDIO handshake
 *    (0x9201 phases 1/2/3 + 0x9202 + 0x9219).
 *  - Live view  = poll GetObject(0xFFFFC002) every ~80 ms; the response is a
 *    blob with an 8-byte header (u32 jpegOffset + u32 jpegSize) + JPEG payload.
 *  - App shutter = SetControlDevice(0x9207) with prop 0xD281 (S1, half-press/AF)
 *    and prop 0xD282 (S2, full press), value 2 = pressed / 1 = released.
 *  - Physical shutter = the PTP interrupt endpoint emits ObjectAdded events
 *    (0x4002 / 0xC201) → we emit [physicalShutterEvents] and the UI downloads
 *    the real photo from the PC queue.
 *  - Photo download = GetObjectInfo/GetObject with the magic handle 0xFFFFC001
 *    ("next pending object" in the camera's PC queue).
 *
 * All opcodes, timeouts, delays and the byte-level container format replicate
 * the audited implementation so a camera that works with AlphaBooth works here.
 */
class SonyUsbPtp(private val context: Context) {

    companion object {
        private const val TAG = "SonyUsbPtp"

        /** Broadcast action for the USB permission dialog result. */
        const val ACTION_USB_PERMISSION = "com.saatiril.andro.USB_PERMISSION"

        // ── PTP standard operations ──
        private const val OP_GET_DEVICE_INFO = 0x1001      // 4097
        private const val OP_OPEN_SESSION = 0x1002         // 4098
        private const val OP_CLOSE_SESSION = 0x1003        // 4099
        private const val OP_GET_OBJECT_INFO = 0x1008      // 4104
        private const val OP_GET_OBJECT = 0x1009           // 4105

        // ── Sony vendor ("SDIO") operations ──
        private const val OP_SONY_SDIO_CONNECT = 0x9201       // 37377 — phases 1/2/3
        private const val OP_SONY_GET_EXT_DEVICE_INFO = 0x9202 // 37378 — param 200 / 300
        private const val OP_SONY_CONTROL_DEVICE = 0x9207       // 37383 — SetControlDevice (data-out)
        private const val OP_SONY_GET_ALL_EXT_DEVICE_INFO = 0x9219 // 37385

        // ── Sony device properties (via SetControlDevice) ──
        private const val PROP_SONY_SHUTTER_S1 = 0xD281   // 53953 — AF / half-press
        private const val PROP_SONY_SHUTTER_S2 = 0xD282   // 53954 — full press

        // ── Sony magic object handles ──
        private const val HANDLE_SONY_CAPTURED = 0xFFFFC001.toInt() // -16383 — next pending photo
        private const val HANDLE_SONY_LIVEVIEW = 0xFFFFC002.toInt() // -16382 — live view frame

        // ── PTP events (interrupt endpoint) ──
        private const val EVENT_OBJECT_ADDED = 0x4002       // 16386
        private const val EVENT_SONY_OBJECT_ADDED = 0xC201  // 49665

        // ── PTP response codes ──
        private const val RESP_OK = 0x2001                    // 8193
        private const val RESP_GENERAL_ERROR = 0x2002          // 8194
        private const val RESP_OPERATION_NOT_SUPPORTED = 0x2005 // 8197
        private const val RESP_SESSION_ALREADY_OPEN = 0x2026    // 8222

        // ── Container types ──
        private const val TYPE_COMMAND = 1
        private const val TYPE_DATA = 2
        private const val TYPE_RESPONSE = 3
        private const val TYPE_EVENT = 4

        const val SONY_VENDOR_ID = 0x054C                    // 1356
        private const val USB_CLASS_PTP = 6
        private const val USB_CLASS_VENDOR = 255

        // Endpoint types/directions as raw ints (the audited implementation
        // compares against the numeric values — immune to SDK naming).
        private const val EP_TYPE_BULK = 2
        private const val EP_TYPE_INTERRUPT = 3
        private const val EP_DIR_IN = 128                    // 0x80
        private const val EP_DIR_OUT = 0

        private const val LIVEVIEW_POLL_MS = 80L             // ≈12.5 fps cap (audited value)
        private const val LIVEVIEW_GET_TIMEOUT = 1800        // ms (audited value)
        private const val CAPTURE_POLL_TIMEOUT_MS = 20_000L   // wait for the photo (audited value)
        private const val PHYSICAL_DOWNLOAD_TIMEOUT_MS = 8_000L
    }

    // ─── Public state ───────────────────────────────────────────────────────
    private val _connectionState = MutableStateFlow(SonyConnectionState.DISCONNECTED)
    val connectionState: StateFlow<SonyConnectionState> = _connectionState.asStateFlow()

    private val _liveFrame = MutableStateFlow<Bitmap?>(null)
    val liveviewFrame: StateFlow<Bitmap?> = _liveFrame.asStateFlow()

    private val _model = MutableStateFlow<String?>(null)
    val model: StateFlow<String?> = _model.asStateFlow()

    private val _diagnostics = MutableStateFlow("")
    val diagnostics: StateFlow<String> = _diagnostics.asStateFlow()

    private val _physicalShutterEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    val physicalShutterEvents: SharedFlow<Unit> = _physicalShutterEvents.asSharedFlow()

    // ─── USB plumbing ───────────────────────────────────────────────────────
    private val usbManager: UsbManager =
        context.getSystemService(Context.USB_SERVICE) as UsbManager

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ioMutex = Mutex()

    private var connection: UsbDeviceConnection? = null
    private var usbInterface: UsbInterface? = null
    private var epOut: UsbEndpoint? = null
    private var epIn: UsbEndpoint? = null
    private var epInt: UsbEndpoint? = null
    private var activeDevice: UsbDevice? = null
    private var transactionId = 1

    @Volatile private var isSonySdioActive = false
    @Volatile private var isCapturingPhoto = false
    @Volatile private var objectAddedFlag = false

    private var streamJob: Job? = null
    private var eventDrainJob: Job? = null

    // ─── Receiver (permission grant / attach / detach) ──────────────────────
    @SuppressLint("UnspecifiedRegisterReceiverFlag", "WrongConstant")
    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            when (action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> scanDevices()
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    scanDevices()
                    val device = parcelableDevice(intent)
                    if (device != null && activeDevice?.deviceName == device.deviceName) {
                        logDiag("Kabel USB dicabut — memutus koneksi kamera")
                        scope.launch { disconnectInternal() }
                    }
                }
                ACTION_USB_PERMISSION -> {
                    val device = parcelableDevice(intent)
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    if (device != null && granted) {
                        logDiag("Izin USB diberikan — menghubungkan kamera")
                        scope.launch { openAndConnect(device) }
                    } else {
                        _connectionState.value = SonyConnectionState.ERROR
                        logDiag("Izin akses USB ditolak — tekan tombol Sony USB lagi dan izinkan.")
                    }
                }
            }
        }
    }

    init {
        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(usbReceiver, filter)
        }
    }

    @Suppress("DEPRECATION")
    private fun parcelableDevice(intent: Intent): UsbDevice? {
        return if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
    }

    // ─── Device / interface discovery (audited priority order) ─────────────

    /** All interfaces of a [UsbDevice] (no such property in the SDK — helper). */
    private fun UsbDevice.allInterfaces(): List<UsbInterface> =
        (0 until interfaceCount).map { getInterface(it) }

    /**
     * Priority 1: class 6 / subclass 1 / protocol 1 (PTP over USB) with a bulk
     * IN+OUT pair. Priority 2: any class-6 imaging interface with a bulk pair.
     * Priority 3: vendor-specific (0xFF) interface with a bulk pair, but only
     * for Sony (vendor 1356). Returns null when nothing matches.
     */
    fun findPreferredPtpInterface(device: UsbDevice): UsbInterface? {
        return runCatching {
            val list = device.allInterfaces()
            val ptp = list.firstOrNull {
                it.interfaceClass == USB_CLASS_PTP && it.interfaceSubclass == 1 && it.interfaceProtocol == 1 && hasBulkPair(it)
            }
            if (ptp != null) return@runCatching ptp
            val imaging = list.firstOrNull {
                it.interfaceClass == USB_CLASS_PTP && hasBulkPair(it)
            }
            if (imaging != null) return@runCatching imaging
            if (device.vendorId == SONY_VENDOR_ID) {
                list.firstOrNull {
                    it.interfaceClass == USB_CLASS_VENDOR && hasBulkPair(it)
                }
            } else null
        }.getOrNull()
    }

    private fun hasBulkPair(intf: UsbInterface): Boolean {
        var hasIn = false
        var hasOut = false
        for (i in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(i)
            if (ep.type == EP_TYPE_BULK) {
                if (ep.direction == EP_DIR_IN) hasIn = true
                if (ep.direction == EP_DIR_OUT) hasOut = true
            }
        }
        return hasIn && hasOut
    }

    /** Best camera on the bus: preferred name → any Sony → any device with a PTP interface. */
    fun findBestCameraDevice(): UsbDevice? {
        val devices = usbManager.deviceList.values.toList()
        val sony = devices.firstOrNull { it.vendorId == SONY_VENDOR_ID }
        if (sony != null) return sony
        return devices.firstOrNull { findPreferredPtpInterface(it) != null }
    }

    /** Re-scan the bus (updates nothing internally — diagnostics only). */
    fun scanDevices(): List<UsbDevice> {
        val list = usbManager.deviceList.values.toList()
        val sony = list.firstOrNull { it.vendorId == SONY_VENDOR_ID }
        val ptp = list.firstOrNull { findPreferredPtpInterface(it) != null }
        logDiag(
            if (sony != null) "USB: kamera Sony terdeteksi — ${sony.productName ?: sony.deviceName}"
            else if (ptp != null) "USB: kamera PTP terdeteksi — ${ptp.productName ?: ptp.deviceName}"
            else "USB: ${list.size} perangkat, tidak ada kamera PTP — colok kabel & set PC Remote."
        )
        return list
    }

    // ─── Permission ─────────────────────────────────────────────────────────
    private fun requestPermission(device: UsbDevice) {
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val intent = Intent(ACTION_USB_PERMISSION).setPackage(context.packageName)
        val pi = PendingIntent.getBroadcast(context, 0, intent, flags)
        usbManager.requestPermission(device, pi)
    }

    /** Entry point from the UI toggle. Picks the best camera, handles permission. */
    fun requestConnect(preferredDevice: UsbDevice? = null) {
        scope.launch {
            val device = preferredDevice ?: findBestCameraDevice()
            if (device == null) {
                _connectionState.value = SonyConnectionState.ERROR
                logDiag("Kamera Sony tidak terdeteksi via USB. Colok kabel USB-C & set kamera ke mode PC Remote.")
                return@launch
            }
            if (!usbManager.hasPermission(device)) {
                _connectionState.value = SonyConnectionState.CONNECTING
                logDiag("Meminta izin USB untuk ${device.productName ?: "kamera"}...")
                requestPermission(device)
                return@launch
            }
            openAndConnect(device)
        }
    }

    // ─── Connection sequence (audited: claim → halt-clear → drain → session → SDIO) ───

    private suspend fun openAndConnect(device: UsbDevice) {
        _connectionState.value = SonyConnectionState.CONNECTING
        logDiag("Membuka koneksi PTP ke ${device.productName ?: device.deviceName}...")
        try {
            val intf = findPreferredPtpInterface(device)
            if (intf == null) {
                throw IllegalStateException("Antarmuka PTP tidak ditemukan — pastikan kamera di mode PC Remote.")
            }
            // Locate the endpoints: bulk OUT, bulk IN, interrupt IN (events).
            var out: UsbEndpoint? = null
            var inp: UsbEndpoint? = null
            var intp: UsbEndpoint? = null
            for (i in 0 until intf.endpointCount) {
                val ep = intf.getEndpoint(i)
                when {
                    ep.type == EP_TYPE_BULK && ep.direction == EP_DIR_OUT -> out = ep
                    ep.type == EP_TYPE_BULK && ep.direction == EP_DIR_IN -> inp = ep
                    ep.type == EP_TYPE_INTERRUPT && ep.direction == EP_DIR_IN -> intp = ep
                }
            }
            if (out == null || inp == null) throw IllegalStateException("Endpoint bulk PTP tidak lengkap.")

            val conn = usbManager.openDevice(device)
                ?: throw IllegalStateException("Tidak bisa membuka perangkat USB (izin?).")
            if (!conn.claimInterface(intf, true)) {
                conn.close()
                throw IllegalStateException("Gagal mengklaim antarmuka PTP (kamera dipakai aplikasi lain?).")
            }
            runCatching { conn.setInterface(intf) }

            connection = conn
            usbInterface = intf
            epOut = out
            epIn = inp
            epInt = intp
            activeDevice = device

            // Audited sequence: clear halt on both bulk endpoints, settle 200 ms,
            // drain stale bytes left by a previous session.
            runCatching { clearEndpointHalt(conn, out) }
            runCatching { clearEndpointHalt(conn, inp) }
            delay(200)
            drainStaleBulkIn(conn, inp)

            // OpenSession + GetDeviceInfo (model name).
            openSessionWithRecovery(conn, out, inp)

            // Sony SDIO extension handshake — enables live view + shutter props.
            isSonySdioActive = initSonySdioHandshake()
            if (isSonySdioActive) {
                logDiag("SDIO Sony aktif — live view + shutter siap.")
                startEventDrainLoop()
                startLiveviewPolling()
                _connectionState.value = SonyConnectionState.LIVEVIEW_ACTIVE
            } else {
                // Still a working PTP camera (non-Sony bodies) — no live view.
                logDiag("Handshake SDIO gagal — kamera terhubung sebagai PTP generik (tanpa live view Sony).")
                _connectionState.value = SonyConnectionState.LIVEVIEW_ACTIVE
            }
        } catch (e: Exception) {
            logDiag("Koneksi gagal: ${e.message}")
            Log.w(TAG, "openAndConnect failed", e)
            disconnectInternal()
            _connectionState.value = SonyConnectionState.ERROR
        }
    }

    /** OpenSession with the audited recovery: 0x2026 → close+retry, 0x2002 → settle retries. */
    private fun openSessionWithRecovery(conn: UsbDeviceConnection, out: UsbEndpoint, inEp: UsbEndpoint) {
        fun openOnce(): PtpResult {
            transactionId = 0
            return sendCommandAndReceive(OP_OPEN_SESSION, intArrayOf(1), 3500, explicitTxId = 0)
        }
        var result = openOnce()
        if (!result.isOk) {
            when (result.responseCode) {
                RESP_SESSION_ALREADY_OPEN -> {
                    Log.d(TAG, "Session already open — closing and retrying")
                    runCatching { sendCommandAndReceive(OP_CLOSE_SESSION, intArrayOf(), 400) }
                    sleep(150)
                    flushBulkIn(conn, inEp)
                    result = openOnce()
                }
                RESP_GENERAL_ERROR -> {
                    val settle = longArrayOf(1000, 1500, 2000)
                    for (i in settle.indices) {
                        Log.d(TAG, "GeneralError on OpenSession — settling ${settle[i]} ms (retry ${i + 1}/3)")
                        sleep(settle[i])
                        flushBulkIn(conn, inEp)
                        result = openOnce()
                        if (result.isOk) break
                    }
                }
            }
        }
        if (!result.isOk) throw IllegalStateException("OpenSession gagal (0x${result.responseCode.toString(16)})")

        // GetDeviceInfo → model name (e.g. "ILCE-7M4").
        transactionId = 0
        val info = runCatching { sendCommandAndReceive(OP_GET_DEVICE_INFO, intArrayOf(), 2500, explicitTxId = 0) }.getOrNull()
        val parsed = info?.let { parseModelFromDeviceInfo(it.data) }
        _model.value = parsed ?: "Sony Alpha"
        logDiag("Sesi PTP terbuka — model: ${_model.value}")
    }

    /** Audited Sony SDIO handshake: connect phases 1→2→3 + GetExtDeviceInfo + GetAllExtDeviceInfo. */
    private suspend fun initSonySdioHandshake(): Boolean {
        return try {
            ioMutex.withLock {
                // Phase 1 + 2 (each followed by a 60 ms settle).
                val p1 = runCatching { sendCommandAndReceive(OP_SONY_SDIO_CONNECT, intArrayOf(1, 0, 0), 2500) }.getOrNull()
                logDiag("SDIO phase 1: 0x${p1?.responseCode?.toString(16) ?: "?"}")
                delay(60)
                val p2 = runCatching { sendCommandAndReceive(OP_SONY_SDIO_CONNECT, intArrayOf(2, 0, 0), 2500) }.getOrNull()
                logDiag("SDIO phase 2: 0x${p2?.responseCode?.toString(16) ?: "?"}")
                delay(60)

                // GetExtDeviceInfo — param 200 (0xC8), fallback 300 (0x12C).
                var ext = runCatching { sendCommandAndReceive(OP_SONY_GET_EXT_DEVICE_INFO, intArrayOf(200), 2500) }.getOrNull()
                if (ext == null || !ext.isOk) {
                    flushBulkInSafe()
                    ext = runCatching { sendCommandAndReceive(OP_SONY_GET_EXT_DEVICE_INFO, intArrayOf(300), 2500) }.getOrNull()
                }
                logDiag("GetExtDeviceInfo: ${ext?.isOk ?: false} (${ext?.data?.size ?: 0}B)")

                // Phase 3 (150 ms settle).
                val p3 = runCatching { sendCommandAndReceive(OP_SONY_SDIO_CONNECT, intArrayOf(3, 0, 0), 2500) }.getOrNull()
                logDiag("SDIO phase 3: 0x${p3?.responseCode?.toString(16) ?: "?"}")
                delay(150)

                // GetAllExtDeviceInfo — optional (tolerate failure).
                val all = runCatching { sendCommandAndReceive(OP_SONY_GET_ALL_EXT_DEVICE_INFO, intArrayOf(), 2500) }.getOrNull()
                logDiag("GetAllExtDeviceInfo: ${all?.isOk ?: false} (${all?.data?.size ?: 0}B)")

                (p1 != null && p1.isOk) && (p2 != null && p2.isOk)
            }
        } catch (e: Exception) {
            Log.w(TAG, "SDIO handshake error: ${e.message}")
            false
        }
    }

    // ─── Live view: poll GetObject(0xFFFFC002) every 80 ms ──────────────────

    private fun startLiveviewPolling() {
        streamJob?.cancel()
        streamJob = scope.launch(Dispatchers.IO) {
            var useObjectInfoPreflight = true
            var frameCount = 0
            var fpsWindowStart = System.currentTimeMillis()
            var consecutiveErrors = 0
            var lastLoggedCode = 0
            logDiag("Live view mulai (polling PTP 80 ms)...")
            while (isActive && connection != null) {
                delay(LIVEVIEW_POLL_MS)
                if (isCapturingPhoto) continue
                val resp = try {
                    ioMutex.withLock {
                        // Optional preflight (some bodies require it before GetObject).
                        if (useObjectInfoPreflight) {
                            val pre = runCatching {
                                sendCommandAndReceive(OP_GET_OBJECT_INFO, intArrayOf(HANDLE_SONY_LIVEVIEW), 1000)
                            }.getOrNull()
                            if (pre == null || pre.responseCode == RESP_OPERATION_NOT_SUPPORTED) {
                                useObjectInfoPreflight = false
                            }
                        }
                        runCatching {
                            sendCommandAndReceive(OP_GET_OBJECT, intArrayOf(HANDLE_SONY_LIVEVIEW), LIVEVIEW_GET_TIMEOUT)
                        }.getOrNull()
                    }
                } catch (_: Exception) {
                    null
                }
                if (resp == null) {
                    delay(60)
                    continue
                }
                if (resp.isOk && resp.data.isNotEmpty()) {
                    consecutiveErrors = 0
                    val jpeg = extractEmbeddedJpeg(resp.data) ?: resp.data
                    if (jpeg.isEmpty()) continue
                    val bmp = runCatching { BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) }.getOrNull()
                    if (bmp != null) {
                        _liveFrame.value = bmp
                        frameCount++
                        val now = System.currentTimeMillis()
                        if (now - fpsWindowStart >= 1000) {
                            val fps = frameCount * 1000L / (now - fpsWindowStart)
                            logDiag("Live view ${bmp.width}×${bmp.height} @ ${fps} fps")
                            frameCount = 0
                            fpsWindowStart = now
                        }
                    }
                } else {
                    if (resp.responseCode != lastLoggedCode) {
                        logDiag("Live view kode 0x${resp.responseCode.toString(16)} (${resp.data.size}B)")
                        lastLoggedCode = resp.responseCode
                    }
                    consecutiveErrors++
                    // Sustained failure → re-run the SDIO handshake once, then keep polling.
                    if (consecutiveErrors >= 25) {
                        consecutiveErrors = 0
                        logDiag("Live view tersendat — menjalankan ulang handshake SDIO...")
                        runCatching { initSonySdioHandshake() }
                    }
                }
            }
        }
    }

    // ─── Event drain: physical shutter detection on the interrupt endpoint ──

    private fun startEventDrainLoop() {
        eventDrainJob?.cancel()
        val conn = connection ?: return
        val intEp = epInt ?: return
        eventDrainJob = scope.launch(Dispatchers.IO) {
            val buf = ByteArray(maxOf(intEp.maxPacketSize, 64))
            while (isActive && connection === conn) {
                val read = runCatching { conn.bulkTransfer(intEp, buf, buf.size, 250) }.getOrDefault(-1)
                if (read >= 8) {
                    val hdr = ByteBuffer.wrap(buf, 0, kotlin.math.min(read, 12)).order(ByteOrder.LITTLE_ENDIAN)
                    val len = hdr.int
                    val type = hdr.short.toInt() and 0xFFFF
                    val code = hdr.short.toInt() and 0xFFFF
                    if (type == TYPE_EVENT && len >= 12 && (code == EVENT_SONY_OBJECT_ADDED || code == EVENT_OBJECT_ADDED)) {
                        objectAddedFlag = true
                        if (!isCapturingPhoto) {
                            logDiag("Shutter fisik terdeteksi (event 0x${code.toString(16)})")
                            _physicalShutterEvents.tryEmit(Unit)
                        }
                    }
                }
                delay(60)
            }
        }
    }

    // ─── Capture (app-triggered): S1 half-press → S2 full press → poll photo ──

    /**
     * Fires the camera shutter over PTP and returns the full-res JPEG bytes.
     * Sequence (audited): S1=2 (AF) → 350 ms → S2=2 (press) → 220 ms → release
     * both → wait up to 20 s for the photo in the PC queue.
     */
    suspend fun capturePhotoBytes(): ByteArray? = withContext(Dispatchers.IO) {
        isCapturingPhoto = true
        objectAddedFlag = false
        try {
            // Half-press (AF). Manual-focus bodies reject it — tolerated & skipped.
            val s1 = runCatching { sendControlCommand(PROP_SONY_SHUTTER_S1, 2) }.getOrNull()
            if (s1 != null && s1.isOk) {
                logDiag("AF (S1) ditekan...")
            } else {
                logDiag("S1 dilewati (fokus manual?) — langsung S2...")
            }
            delay(350)
            // Full press.
            runCatching { sendControlCommand(PROP_SONY_SHUTTER_S2, 2) }
            delay(220)
            // Release both.
            runCatching { sendControlCommand(PROP_SONY_SHUTTER_S2, 1) }
            delay(40)
            runCatching { sendControlCommand(PROP_SONY_SHUTTER_S1, 1) }
            // Download from the PC queue.
            val bytes = pollSonyCapturedObject(CAPTURE_POLL_TIMEOUT_MS)
            if (bytes != null) logDiag("Foto ${bytes.size / 1024} KB diterima dari kamera.")
            else logDiag("Foto tidak muncul dalam ${CAPTURE_POLL_TIMEOUT_MS / 1000} dtk.")
            bytes
        } finally {
            // Safety release in case of an early exit.
            runCatching { sendControlCommand(PROP_SONY_SHUTTER_S2, 1) }
            runCatching { sendControlCommand(PROP_SONY_SHUTTER_S1, 1) }
            isCapturingPhoto = false
        }
    }

    /**
     * Downloads the photo the photographer just took with the camera's own
     * (physical) shutter — triggered by [physicalShutterEvents].
     */
    suspend fun downloadPendingPhysicalPhoto(): ByteArray? = withContext(Dispatchers.IO) {
        isCapturingPhoto = true
        try {
            pollSonyCapturedObject(PHYSICAL_DOWNLOAD_TIMEOUT_MS)
        } finally {
            isCapturingPhoto = false
        }
    }

    /** Poll the camera's PC queue (magic handle 0xFFFFC001) until a photo arrives. */
    private suspend fun pollSonyCapturedObject(timeoutTotalMs: Long): ByteArray? {
        val startMs = System.currentTimeMillis()
        var lastInfoSize = -1L
        while (System.currentTimeMillis() - startMs < timeoutTotalMs && connection != null) {
            try {
                val bytes: ByteArray? = ioMutex.withLock {
                    var result: ByteArray? = null
                    // Preflight with GetObjectInfo — also serves as a light poll.
                    val info = runCatching {
                        sendCommandAndReceive(OP_GET_OBJECT_INFO, intArrayOf(HANDLE_SONY_CAPTURED), 1000)
                    }.getOrNull()
                    if (info != null && info.isOk && info.data.size >= 12) {
                        val size = parseObjectInfoSize(info.data)
                        if (size > 0 && size != lastInfoSize) {
                            lastInfoSize = size
                            // New object in the queue → download it in full.
                            val obj = runCatching {
                                sendCommandAndReceive(OP_GET_OBJECT, intArrayOf(HANDLE_SONY_CAPTURED), 15000)
                            }.getOrNull()
                            if (obj != null && obj.isOk && obj.data.size > 4096) {
                                val jpeg = extractEmbeddedJpeg(obj.data) ?: obj.data
                                if (jpeg.size > 4096) result = jpeg
                            }
                        }
                    }
                    result
                }
                if (bytes != null) {
                    logDiag("Foto asli ${bytes.size / 1024} KB diunduh dari antrean PC.")
                    return bytes
                }
            } catch (e: Exception) {
                Log.w(TAG, "pollSonyCapturedObject: ${e.message}")
            }
            delay(120)
        }
        return null
    }

    /** Compressed size field from a PTP ObjectInfo dataset (u32 at offset 12). */
    private fun parseObjectInfoSize(data: ByteArray): Long {
        if (data.size < 16) return -1
        return ByteBuffer.wrap(data, 12, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
    }

    // ─── Sony SetControlDevice: command + DATA-out phase ────────────────────

    private fun sendControlCommand(propCode: Int, value: Int): PtpResult {
        val payload = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(value.toShort()).array()
        return sendCommandWithData(OP_SONY_CONTROL_DEVICE, intArrayOf(propCode), payload)
    }

    // ─── PTP container transport (audited byte format) ──────────────────────

    private fun nextTxId(): Int {
        val id = transactionId
        transactionId = id + 1
        if (transactionId > 0x0FFFFFFF) transactionId = 1
        return id
    }

    /** Command container → read containers → accumulate DATA until the final RESPONSE. */
    private fun sendCommandAndReceive(opCode: Int, params: IntArray, timeoutMs: Int = 2500, explicitTxId: Int? = null): PtpResult {
        val conn = connection ?: throw IllegalStateException("USB tidak terhubung")
        val out = epOut ?: throw IllegalStateException("Endpoint OUT null")
        val inEp = epIn ?: throw IllegalStateException("Endpoint IN null")
        val txId = explicitTxId ?: nextTxId()

        val cmdLen = params.size * 4 + 12
        val cmdBuf = ByteBuffer.allocate(cmdLen).order(ByteOrder.LITTLE_ENDIAN)
        cmdBuf.putInt(cmdLen)
        cmdBuf.putShort(TYPE_COMMAND.toShort())
        cmdBuf.putShort(opCode.toShort())
        cmdBuf.putInt(txId)
        for (p in params) cmdBuf.putInt(p)
        val sent = conn.bulkTransfer(out, cmdBuf.array(), cmdLen, timeoutMs)
        if (sent != cmdLen) {
            throw IllegalStateException("Gagal mengirim perintah PTP 0x${opCode.toString(16)} (bulkTransfer=$sent/$cmdLen)")
        }

        val dataOut = ByteArrayOutputStream()
        var containers = 0
        while (true) {
            if (containers >= 8) throw IllegalStateException("Melebihi batas kontainer PTP untuk 0x${opCode.toString(16)}")
            containers++
            val (container, isData) = readResponseContainer(conn, inEp, timeoutMs)
            if (isData) {
                dataOut.write(container.data)
            } else {
                return PtpResult(container.responseCode, dataOut.toByteArray())
            }
        }
    }

    /** Command container + DATA container (same txId) → read response. */
    private fun sendCommandWithData(opCode: Int, params: IntArray, dataPayload: ByteArray): PtpResult {
        val conn = connection ?: throw IllegalStateException("USB tidak terhubung")
        val out = epOut ?: throw IllegalStateException("Endpoint OUT null")
        val inEp = epIn ?: throw IllegalStateException("Endpoint IN null")
        val txId = nextTxId()

        val cmdLen = params.size * 4 + 12
        val cmdBuf = ByteBuffer.allocate(cmdLen).order(ByteOrder.LITTLE_ENDIAN)
        cmdBuf.putInt(cmdLen)
        cmdBuf.putShort(TYPE_COMMAND.toShort())
        cmdBuf.putShort(opCode.toShort())
        cmdBuf.putInt(txId)
        for (p in params) cmdBuf.putInt(p)
        val sentCmd = conn.bulkTransfer(out, cmdBuf.array(), cmdLen, 2500)
        if (sentCmd != cmdLen) throw IllegalStateException("Gagal mengirim perintah 0x${opCode.toString(16)}")

        val dataLen = dataPayload.size + 12
        val dataBuf = ByteBuffer.allocate(dataLen).order(ByteOrder.LITTLE_ENDIAN)
        dataBuf.putInt(dataLen)
        dataBuf.putShort(TYPE_DATA.toShort())
        dataBuf.putShort(opCode.toShort())
        dataBuf.putInt(txId)
        dataBuf.put(dataPayload)
        val sentData = conn.bulkTransfer(out, dataBuf.array(), dataLen, 2500)
        if (sentData != dataLen) throw IllegalStateException("Gagal mengirim payload 0x${opCode.toString(16)}")

        return readResponseContainer(conn, inEp, 2500).first
    }

    /**
     * Reads one container from the bulk-IN pipe. Handles zero-length packets,
     * unknown lengths (0xFFFFFFFF) and containers that arrive in many chunks.
     * Returns (PtpResult, isDataContainer) — isData=true means "more coming".
     */
    private fun readResponseContainer(conn: UsbDeviceConnection, inEp: UsbEndpoint, timeoutMs: Int): Pair<PtpResult, Boolean> {
        val packetSize = maxOf(inEp.maxPacketSize, 512)
        val firstBuf = ByteArray(maxOf(packetSize, 16384))
        var read = 0
        var zlpTries = 0
        while (zlpTries < 5) {
            read = runCatching { conn.bulkTransfer(inEp, firstBuf, firstBuf.size, timeoutMs) }.getOrDefault(-1)
            if (read != 0) break
            zlpTries++
        }
        if (read < 12) throw IllegalStateException("Respons PTP tidak lengkap ($read byte).")

        val header = ByteBuffer.wrap(firstBuf, 0, 12).order(ByteOrder.LITTLE_ENDIAN)
        val totalLenUnsigned = header.int.toLong() and 0xFFFFFFFFL
        val type = header.short.toInt() and 0xFFFF
        val code = header.short.toInt() and 0xFFFF
        header.int // txId — ignored

        val isUnknownLength = totalLenUnsigned == 0xFFFFFFFFL
        val extraBuf = ByteArray(32768)

        if (!isUnknownLength && totalLenUnsigned in 12..0x1000000L) {
            // Known length — collect exactly (totalLen - 12) payload bytes.
            val expected = (totalLenUnsigned - 12).toInt()
            val out = ByteArrayOutputStream(maxOf(expected, 1024))
            val inFirst = minOf(maxOf(read - 12, 0), expected)
            if (inFirst > 0) out.write(firstBuf, 12, 12 + inFirst)
            var got = inFirst
            while (got < expected) {
                val n = runCatching {
                    conn.bulkTransfer(inEp, extraBuf, minOf(extraBuf.size, expected - got), timeoutMs)
                }.getOrDefault(-1)
                if (n <= 0) break
                out.write(extraBuf, 0, n)
                got += n
            }
            return PtpResult(code, out.toByteArray()) to (type == TYPE_DATA)
        }

        // Unknown length — accumulate until a short read (end of container).
        val out = ByteArrayOutputStream(16384)
        val inFirst = maxOf(read - 12, 0)
        if (inFirst > 0) out.write(firstBuf, 12, 12 + inFirst)
        while (out.size() <= 24_000_000) {
            val n = runCatching { conn.bulkTransfer(inEp, extraBuf, extraBuf.size, timeoutMs) }.getOrDefault(-1)
            if (n <= 0) break
            out.write(extraBuf, 0, n)
            if (n < extraBuf.size && n % packetSize != 0) break   // short read → end
        }
        return PtpResult(code, out.toByteArray()) to (type == TYPE_DATA)
    }

    // ─── Endpoint hygiene (audited) ─────────────────────────────────────────

    private fun clearEndpointHalt(conn: UsbDeviceConnection, endpoint: UsbEndpoint) {
        runCatching { conn.controlTransfer(0x02, 1, 0, endpoint.address, null, 0, 500) }
    }

    /** Drain up to 4 stale packets (120 ms timeout each) from the bulk-IN pipe. */
    private fun drainStaleBulkIn(conn: UsbDeviceConnection, inEp: UsbEndpoint) {
        val junk = ByteArray(maxOf(inEp.maxPacketSize, 512))
        for (i in 0 until 4) {
            val n = runCatching { conn.bulkTransfer(inEp, junk, junk.size, 120) }.getOrDefault(-1)
            if (n <= 0) return
        }
    }

    private fun flushBulkIn(conn: UsbDeviceConnection, inEp: UsbEndpoint) {
        val junk = ByteArray(maxOf(inEp.maxPacketSize, 512))
        while (true) {
            val n = runCatching { conn.bulkTransfer(inEp, junk, junk.size, 50) }.getOrDefault(-1)
            if (n <= 0) break
        }
    }

    private fun flushBulkInSafe() {
        val conn = connection ?: return
        val inEp = epIn ?: return
        try { flushBulkIn(conn, inEp) } catch (_: Exception) {}
    }

    // ─── Payload parsing ────────────────────────────────────────────────────

    /**
     * Sony live-view/photo blobs carry an 8-byte header (u32 jpeg offset +
     * u32 jpeg size); RAW files embed a JPEG. This extracts the actual JPEG.
     */
    fun extractEmbeddedJpeg(data: ByteArray): ByteArray? {
        if (data.size < 16) return null
        // 8-byte header variant (live view frames + PC queue objects).
        if (data.size >= 8) {
            val hdr = ByteBuffer.wrap(data, 0, 8).order(ByteOrder.LITTLE_ENDIAN)
            val offset = hdr.int
            val size = hdr.int
            if (offset in 8..(data.size - 2) && size in 16..(data.size - offset)) {
                if ((data[offset].toInt() and 0xFF) == 0xFF && (data[offset + 1].toInt() and 0xFF) == 0xD8) {
                    return data.copyOfRange(offset, offset + size)
                }
            }
        }
        // Fallback: scan for the JPEG SOI/EOI markers (RAW → embedded JPEG).
        var start = -1
        var i = 0
        val limit = data.size - 1
        while (i < limit) {
            if ((data[i].toInt() and 0xFF) == 0xFF && (data[i + 1].toInt() and 0xFF) == 0xD8) {
                start = i
                break
            }
            i++
        }
        if (start < 0) return null
        var end = data.size
        var j = data.size - 2
        val minJ = start + 2
        while (j >= minJ) {
            if ((data[j].toInt() and 0xFF) == 0xFF && (data[j + 1].toInt() and 0xFF) == 0xD9) {
                end = j + 2
                break
            }
            j--
        }
        return data.copyOfRange(start, end)
    }

    /** Model string from a PTP DeviceInfo dataset (audited skip sequence). */
    private fun parseModelFromDeviceInfo(data: ByteArray): String? {
        if (data.size < 20) return null
        return runCatching {
            val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
            buf.position(8)
            skipPtpString(buf)          // vendor description
            buf.short                    // version
            repeat(5) { skipPtpUInt16Array(buf) } // functional/ops/storages/events/props arrays
            skipPtpString(buf)          // serial
            val model = readPtpString(buf)  // model
            if (model.isNullOrBlank()) null else model
        }.getOrNull()
    }

    private fun skipPtpUInt16Array(buf: ByteBuffer) {
        if (buf.remaining() < 4) return
        val n = buf.int
        val skip = n * 2
        if (buf.remaining() >= skip) buf.position(buf.position() + skip)
    }

    private fun skipPtpString(buf: ByteBuffer) {
        if (buf.remaining() < 1) return
        val n = buf.get().toInt() and 0xFF
        val skip = n * 2
        if (buf.remaining() >= skip) buf.position(buf.position() + skip)
    }

    private fun readPtpString(buf: ByteBuffer): String? {
        if (buf.remaining() < 1) return null
        val n = buf.get().toInt() and 0xFF
        if (n == 0 || buf.remaining() < n * 2) return null
        val chars = CharArray(n)
        for (i in 0 until n) chars[i] = (buf.short.toInt() and 0xFFFF).toChar()
        return String(chars).trim()
    }

    // ─── Disconnect / release ───────────────────────────────────────────────

    suspend fun disconnect() {
        disconnectInternal()
    }

    private suspend fun disconnectInternal() {
        streamJob?.cancel(); streamJob = null
        eventDrainJob?.cancel(); eventDrainJob = null
        _liveFrame.value = null
        isSonySdioActive = false
        isCapturingPhoto = false
        val conn = connection
        if (conn != null) {
            runCatching {
                // Politely close the PTP session (tolerate any error).
                try { sendCommandAndReceive(OP_CLOSE_SESSION, intArrayOf(), 400) } catch (_: Exception) {}
            }
            val intf = usbInterface
            if (intf != null) runCatching { conn.releaseInterface(intf) }
            runCatching { conn.close() }
        }
        connection = null
        usbInterface = null
        epOut = null; epIn = null; epInt = null
        activeDevice = null
        if (_connectionState.value != SonyConnectionState.ERROR) {
            _connectionState.value = SonyConnectionState.DISCONNECTED
        }
    }

    /** Unregister the USB receiver — call from ViewModel.onCleared(). */
    fun release() {
        runCatching { context.unregisterReceiver(usbReceiver) }
        scope.launch { disconnectInternal() }
    }

    // ─── Diagnostics ────────────────────────────────────────────────────────
    private val diagLines = ArrayDeque<String>(6)

    @Synchronized
    private fun logDiag(message: String) {
        diagLines.addLast(message)
        while (diagLines.size > 6) diagLines.removeFirst()
        _diagnostics.value = diagLines.joinToString("\n")
        Log.d(TAG, message)
    }
}

/** One PTP response: code + accumulated DATA-phase payload. */
internal class PtpResult(val responseCode: Int, val data: ByteArray) {
    val isOk: Boolean get() = responseCode == 0x2001
}

private fun sleep(ms: Long) {
    runCatching { Thread.sleep(ms) }
}
