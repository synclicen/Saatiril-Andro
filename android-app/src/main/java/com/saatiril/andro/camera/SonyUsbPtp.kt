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
import android.os.SystemClock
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
import java.util.Locale

/**
 * Sony Alpha tethering over the USB-C cable in "PC Remote" mode — a faithful
 * 1:1 port of SonyUsbPtpController from AlphaBooth (the APK the user verified
 * working: live view + physical shutter + full-res photo download over cable).
 *
 * Re-audited byte-for-byte from the AlphaBooth decompile. The previous port had
 * fatal transcription errors that are now fixed:
 *  - Shutter prop codes: S1 = 0xD2C1 / S2 = 0xD2C2 (were 0xD281/0xD282 — wrong).
 *  - Shutter values: press = 1, release = 2 (were inverted).
 *  - Capture sequence: the audited press/release cycle, control groups locked.
 *  - ObjectInfo size gate: u32 at offset 8 (was 12 → read the thumbnail size
 *    → gate never passed → photos never downloaded).
 *  - OpenSession: "SessionAlreadyOpen" is treated as success (continue), with
 *    the audited 3-attempt recovery (clear-halt → PTP DeviceReset 0x21/0x66).
 *  - SDIO success = phases 1+2+3 all OK; a failed handshake now surfaces as
 *    ERROR (before it was masked as LIVEVIEW_ACTIVE → phone camera preview).
 *
 * Protocol (Sony PTP-over-USB "SDIO"):
 *  - OpenSession (0x1002) → Sony SDIO handshake (0x9201 phases 1/2/3 +
 *    GetExtDeviceInfo 0x9202 + **GetAllExtDeviceInfo 0x9209**) — the 0x9209
 *    call is what fully switches the camera into PC-Remote streaming.
 *  - Live view = poll GetObject(0xFFFFC002) every 25 ms; the blob carries an
 *    8-byte header (u32 jpegOffset + u32 jpegSize) + JPEG payload.
 *  - App shutter = SetControlDevice(0x9207) with props 0xD2C1 (S1) / 0xD2C2 (S2).
 *  - Physical shutter = PTP interrupt endpoint emits ObjectAdded events
 *    (0x4002 / 0xC201) → [physicalShutterEvents] → UI downloads the photo.
 *  - Photo download = GetObjectInfo/GetObject with the magic handle 0xFFFFC001.
 *  - [liveStatus] surfaces the last PTP status line (fps / response code) to
 *    the operator UI — a black live view is never silent.
 */
class SonyUsbPtp(private val context: Context) {

    companion object {
        private const val TAG = "SonyUsbPtp"

        /** Broadcast action for the USB permission dialog result. */
        const val ACTION_USB_PERMISSION = "com.saatiril.andro.USB_PERMISSION"

        // ── PTP standard operations (audited constants) ──
        private const val OP_GET_DEVICE_INFO = 0x1001      // 4097
        private const val OP_OPEN_SESSION = 0x1002         // 4098
        private const val OP_CLOSE_SESSION = 0x1003        // 4099
        private const val OP_GET_OBJECT_INFO = 0x1008      // 4104
        private const val OP_GET_OBJECT = 0x1009           // 4105
        private const val OP_INITIATE_CAPTURE = 0x100E     // 4110

        // ── Sony vendor ("SDIO") operations ──
        private const val OP_SONY_SDIO_CONNECT = 0x9201        // 37377 — phases 1/2/3
        private const val OP_SONY_GET_EXT_DEVICE_INFO = 0x9202 // 37378 — param 200 / 300
        private const val OP_SONY_GET_ALL_EXT_DEVICE_INFO = 0x9209 // 37385 — ALL ext device info
        private const val OP_SONY_CONTROL_DEVICE = 0x9207      // 37383 — SetControlDevice

        // ── Sony device properties (via SetControlDevice) — FIXED: 0xD2C1/0xD2C2 ──
        private const val PROP_SONY_SHUTTER_S1 = 0xD2C1   // 53953 — half press / AF
        private const val PROP_SONY_SHUTTER_S2 = 0xD2C2   // 53954 — full press

        // ── Sony magic object handles ──
        private const val HANDLE_SONY_CAPTURED = 0xFFFFC001.toInt() // -16383
        private const val HANDLE_SONY_LIVEVIEW = 0xFFFFC002.toInt() // -16382

        // ── PTP events (interrupt endpoint) ──
        private const val EVENT_OBJECT_ADDED = 0x4002       // 16386
        private const val EVENT_SONY_OBJECT_ADDED = 0xC201  // 49665

        // ── PTP response codes ──
        private const val RESP_OK = 0x2001                    // 8193
        private const val RESP_OPERATION_NOT_SUPPORTED = 0x2005 // 8197
        private const val RESP_DEVICE_BUSY = 0x2019              // 8217 — back off 110 ms
        private const val RESP_SESSION_ALREADY_OPEN = 0x2026    // 8222

        // ── Container types ──
        private const val TYPE_COMMAND = 1
        private const val TYPE_DATA = 2
        private const val TYPE_EVENT = 4

        const val SONY_VENDOR_ID = 0x054C                    // 1356
        private const val USB_CLASS_PTP = 6
        private const val USB_CLASS_VENDOR = 255
        private const val USB_CLASS_MASS_STORAGE = 8
        private const val USB_CLASS_UVC = 14

        // Endpoint types/directions as raw ints (audited comparison values).
        private const val EP_TYPE_BULK = 2
        private const val EP_TYPE_INTERRUPT = 3
        private const val EP_DIR_IN = 128                    // 0x80
        private const val EP_DIR_OUT = 0

        // ── Audited timings ──
        private const val LIVEVIEW_POLL_MS = 25L               // audited loop interval (40 fps max)
        private const val LIVEVIEW_NULL_DELAY_MS = 60L         // audited: null response → 60 ms
        private const val LIVEVIEW_BUSY_DELAY_MS = 110L        // audited: 0x2019 DeviceBusy → 110 ms
        private const val LIVEVIEW_CAPTURING_DELAY_MS = 80L   // audited: skip while capturing
        private const val LIVEVIEW_GET_TIMEOUT = 1800          // audited
        private const val LIVEVIEW_RECOVER_ERRORS = 15         // audited: clear HALT + 250 ms
        private const val CAPTURE_POLL_TIMEOUT_MS = 20_000L    // audited
        private const val PHYSICAL_DOWNLOAD_TIMEOUT_MS = 15_000L // audited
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

    /** Last live-view status line (fps / response code / hint) — always visible
     *  in the operator UI while the USB tether is on, so a BLACK view is never
     *  mute: the operator sees exactly what the camera is answering. */
    private val _liveStatus = MutableStateFlow("")
    val liveStatus: StateFlow<String> = _liveStatus.asStateFlow()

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
    @Volatile private var sdioVersion = 200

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
                        logDiag("Izin USB diberikan untuk ${device.productName ?: "kamera"} — menghubungkan")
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

    private fun UsbDevice.allInterfaces(): List<UsbInterface> =
        (0 until interfaceCount).map { getInterface(it) }

    private fun interfaceSummary(device: UsbDevice): String =
        device.allInterfaces().joinToString(" | ") { i ->
            "IF${i.id}:0x${i.interfaceClass.toString(16)}/${i.interfaceSubclass}/${i.interfaceProtocol}(${i.endpointCount}ep)"
        }

    /**
     * Audited priority: 1) class 6 / subclass 1 / protocol 1 with bulk IN+OUT;
     * 2) any class-6 imaging interface with a bulk pair; 3) vendor-specific
     * (0xFF) interface with a bulk pair — Sony vendor only.
     */
    fun findPreferredPtpInterface(device: UsbDevice): UsbInterface? {
        return runCatching {
            val list = device.allInterfaces()
            list.firstOrNull {
                it.interfaceClass == USB_CLASS_PTP && it.interfaceSubclass == 1 &&
                    it.interfaceProtocol == 1 && hasBulkPair(it)
            } ?: list.firstOrNull {
                it.interfaceClass == USB_CLASS_PTP && hasBulkPair(it)
            } ?: if (device.vendorId == SONY_VENDOR_ID) {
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

    /** True iff a Sony/PTP camera is attached AND its USB permission is
     *  already granted (used for the silent startup auto-connect — AlphaBooth
     *  behavior when the cable was plugged before the app started). */
    fun hasGrantedCamera(): Boolean {
        val device = findBestCameraDevice() ?: return false
        return usbManager.hasPermission(device)
    }

    /** Re-scan the bus (diagnostics only — the connection picks devices live). */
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

    // ─── Connection sequence (audited 1:1) ──────────────────────────────────

    private suspend fun openAndConnect(device: UsbDevice) {
        _connectionState.value = SonyConnectionState.CONNECTING
        logDiag("USB ${device.productName ?: "Kamera"} VID:0x${device.vendorId.toString(16)} PID:0x${device.productId.toString(16)} [${interfaceSummary(device)}]")
        try {
            disconnectInternal()

            val intf = findPreferredPtpInterface(device)
            if (intf == null) {
                // Audited error hints: distinguish Mass Storage / UVC / no PTP.
                val classes = device.allInterfaces().map { it.interfaceClass }
                val msg = when {
                    classes.contains(USB_CLASS_MASS_STORAGE) ->
                        "Kamera Sony terdeteksi dalam mode Mass Storage (MSC), bukan PC Remote. Di kamera: Menu → Setup → USB Connection → 'PC Remote', USB LUN = 'Single', lalu cabut & colok ulang kabel."
                    classes.contains(USB_CLASS_UVC) ->
                        "Kamera Sony terdeteksi dalam mode USB Streaming (UVC Webcam), bukan PTP PC Remote. Ubah mode USB kamera ke 'PC Remote'."
                    else ->
                        "Antarmuka PTP Still Image (Class 0x06) tidak ditemukan. Pastikan USB Connection kamera diset ke 'PC Remote' & USB LUN = 'Single'."
                }
                throw IllegalStateException(msg)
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
            if (out == null || inp == null) {
                throw IllegalStateException("Endpoint bulk IN/OUT PTP tidak lengkap pada antarmuka kamera.")
            }

            val conn = usbManager.openDevice(device)
                ?: throw IllegalStateException("Gagal membuka koneksi USB. Pastikan izin akses diberikan & kabel OTG mendukung data.")
            if (!conn.claimInterface(intf, true)) {
                conn.close()
                throw IllegalStateException("Tidak dapat mengklaim antarmuka PTP. Tutup aplikasi kamera/MTP lain lalu coba lagi.")
            }
            runCatching { conn.setInterface(intf) }

            connection = conn
            usbInterface = intf
            epOut = out
            epIn = inp
            epInt = intp
            activeDevice = device
            transactionId = 1
            logDiag("Klaim IF${intf.id} (OUT:0x${out.address.toString(16)}/${out.maxPacketSize}B, IN:0x${inp.address.toString(16)}/${inp.maxPacketSize}B)")

            // Audited sequence: clear halt on OUT/IN (+INT), settle 200 ms,
            // drain stale bytes left by a previous session.
            runCatching { clearEndpointHalt(conn, out) }
            runCatching { clearEndpointHalt(conn, inp) }
            intp?.let { runCatching { clearEndpointHalt(conn, it) } }
            delay(200)
            drainStaleBulkIn(conn, inp)

            // OpenSession + GetDeviceInfo, with the audited 3-attempt recovery.
            val deviceModel = openSessionWithRecovery(conn, intf, out, inp, device)
            _model.value = deviceModel

            isSonySdioActive = false
            if (device.vendorId != SONY_VENDOR_ID) {
                logDiag("Kamera PTP non-Sony terhubung (Live View SDIO hanya untuk Sony Alpha).")
                _connectionState.value = SonyConnectionState.ERROR
                logDiag("Butuh kamera Sony untuk mode USB PC Remote.")
                return
            }

            // Sony SDIO handshake — enables live view + shutter props.
            logDiag("Menyiapkan aliran Live View...")
            isSonySdioActive = initSonySdioHandshake()
            if (isSonySdioActive) {
                logDiag("SDIO Sony aktif — live view + shutter siap (model: $deviceModel).")
                startEventDrainLoop()
                startLiveviewPolling()
                _connectionState.value = SonyConnectionState.LIVEVIEW_ACTIVE
            } else {
                // Audited behavior: without SDIO there is no live view / shutter —
                // surface as ERROR (with the audited hint incl. USB LUN) instead
                // of masking it.
                _connectionState.value = SonyConnectionState.ERROR
                logDiag("Handshake SDIO belum berhasil. Pastikan USB Connection = 'PC Remote', USB LUN = 'Single', dan layar kamera aktif.")
            }
        } catch (e: Exception) {
            logDiag("Gagal USB PTP: ${e.message}")
            Log.w(TAG, "openAndConnect failed", e)
            disconnectInternal()
            _connectionState.value = SonyConnectionState.ERROR
        }
    }

    /**
     * Audited OpenSession with recovery:
     *  - pre-session GetDeviceInfo (txId 0) — skipped on failure with a clear+drain
     *  - OpenSession([1], txId 0) — 0x2026 "SessionAlreadyOpen" counts as SUCCESS
     *  - post-session GetDeviceInfo → model name
     *  - retries: #2 clear HALT + drain + 300 ms; #3 PTP DeviceReset + 450 ms.
     */
    private suspend fun openSessionWithRecovery(
        conn: UsbDeviceConnection,
        intf: UsbInterface,
        outEp: UsbEndpoint,
        inEp: UsbEndpoint,
        device: UsbDevice
    ): String {
        var lastError: Throwable? = null
        for (attempt in 1..3) {
            try {
                // Pre-session GetDeviceInfo — wakes the camera up (audited).
                try {
                    val pre = sendCommandAndReceive(OP_GET_DEVICE_INFO, intArrayOf(), 2000, explicitTxId = 0)
                    if (pre.data.isNotEmpty()) {
                        val m = parseModelFromDeviceInfo(pre.data)
                        logDiag("GetDeviceInfo OK: ${m ?: "terbaca (${pre.data.size}B)"}")
                    }
                } catch (t: Throwable) {
                    logDiag("Info pra-sesi dilewati (${t.message}), lanjut OpenSession...")
                    clearEndpointHalt(conn, outEp)
                    clearEndpointHalt(conn, inEp)
                    drainStaleBulkIn(conn, inEp)
                }

                val openResp = sendCommandAndReceive(OP_OPEN_SESSION, intArrayOf(1), 3000, explicitTxId = 0)
                if (openResp.responseCode != RESP_OK && openResp.responseCode != RESP_SESSION_ALREADY_OPEN) {
                    throw IllegalStateException("OpenSession gagal: 0x${openResp.responseCode.toString(16)}")
                }
                if (openResp.responseCode == RESP_SESSION_ALREADY_OPEN) {
                    logDiag("Sesi PTP sudah terbuka — lanjut.")
                }

                // Post-session GetDeviceInfo → model (audited: auto txId).
                var model: String? = null
                val info = runCatching {
                    sendCommandAndReceive(OP_GET_DEVICE_INFO, intArrayOf(), 2500)
                }.getOrNull()
                if (info != null && info.data.isNotEmpty()) {
                    model = parseModelFromDeviceInfo(info.data)
                }
                return model ?: "Sony USB"
            } catch (e: Exception) {
                lastError = e
                logDiag("Percobaan #$attempt gagal: ${e.message}")
                when (attempt) {
                    2 -> {
                        logDiag("Percobaan #2: Clear HALT endpoint & tunggu 300ms...")
                        clearEndpointHalt(conn, outEp)
                        clearEndpointHalt(conn, inEp)
                        drainStaleBulkIn(conn, inEp)
                        delay(300)
                    }
                    3 -> {
                        logDiag("Percobaan #3: PTP DeviceReset (0x21/0x66) & ulangi...")
                        runCatching { sendPtpDeviceReset(conn, intf) }
                        delay(450)
                        clearEndpointHalt(conn, outEp)
                        clearEndpointHalt(conn, inEp)
                        drainStaleBulkIn(conn, inEp)
                    }
                }
            }
        }
        throw lastError ?: IllegalStateException("OpenSession gagal setelah 3 percobaan")
    }

    /**
     * Audited Sony SDIO handshake:
     * phase 1 [1,0,0] → 60ms → phase 2 [2,0,0] → 60ms →
     * GetExtDeviceInfo(200|300) → phase 3 [3,0,0] → 150ms →
     * **GetAllExtDeviceInfo(0x9209, no params)** — the step that actually
     * switches the camera into full PC-Remote streaming (live-view handle
     * 0xFFFFC002 + the PC photo queue 0xFFFFC001). Missing this step is
     * exactly the "handshake OK but black live view / empty PC queue"
     * failure: the session answers commands but never starts streaming.
     * Optional per the audit — a failure is logged, not fatal.
     * Success = phase 1 (OK or SessionAlreadyOpen) && phases 2+3 OK.
     */
    private suspend fun initSonySdioHandshake(): Boolean {
        return try {
            ioMutex.withLock {
                val p1 = runCatching { sendCommandAndReceive(OP_SONY_SDIO_CONNECT, intArrayOf(1, 0, 0), 2500) }.getOrNull()
                logDiag("SDIO phase 1: 0x${p1?.responseCode?.toString(16) ?: "?"}")
                delay(60)
                val p2 = runCatching { sendCommandAndReceive(OP_SONY_SDIO_CONNECT, intArrayOf(2, 0, 0), 2500) }.getOrNull()
                logDiag("SDIO phase 2: 0x${p2?.responseCode?.toString(16) ?: "?"}")
                delay(60)

                // GetExtDeviceInfo — try SDIO version 200 then 300 (audited loop).
                var extOk = false
                for (ver in intArrayOf(200, 300)) {
                    val ext = runCatching {
                        sendCommandAndReceive(OP_SONY_GET_EXT_DEVICE_INFO, intArrayOf(ver), 2500)
                    }.getOrNull()
                    if (ext != null && ext.responseCode == RESP_OK) {
                        sdioVersion = ver
                        logDiag("SDIO GetExtDeviceInfo(0x${ver.toString(16)}): OK (${ext.data.size}B)")
                        extOk = true
                        break
                    }
                }
                if (!extOk) logDiag("SDIO GetExtDeviceInfo tidak OK, lanjut phase 3...")

                val p3 = runCatching { sendCommandAndReceive(OP_SONY_SDIO_CONNECT, intArrayOf(3, 0, 0), 2500) }.getOrNull()
                logDiag("SDIO phase 3: 0x${p3?.responseCode?.toString(16) ?: "?"}")
                delay(150)

                // ── Audited: GetAllExtDeviceInfo(0x9209), EMPTY params, 3 s —
                // the enumerate/subscribe step that activates the remote
                // services. Optional (runCatching) but always attempted. ──
                val allExt = runCatching {
                    sendCommandAndReceive(OP_SONY_GET_ALL_EXT_DEVICE_INFO, intArrayOf(), 3000)
                }.getOrNull()
                if (allExt != null) {
                    logDiag("SDIO GetAllExtDeviceInfo: 0x${allExt.responseCode.toString(16)} (${allExt.data.size}B)")
                } else {
                    logDiag("SDIO GetAllExtDeviceInfo opsional dilewati — cek kabel / mode PC Remote")
                }

                fun ok(r: PtpResult?) = r?.responseCode == RESP_OK
                fun okOrAlready(r: PtpResult?) =
                    r?.responseCode == RESP_OK || r?.responseCode == RESP_SESSION_ALREADY_OPEN
                val success = okOrAlready(p1) && ok(p2) && ok(p3)
                logDiag(if (success) "Sony PC Remote (SDIO v${sdioVersion / 100}) siap untuk Live View."
                        else "SDIO ditolak (pastikan dial/menu Sony di mode pemotretan & USB = PC Remote).")
                success
            }
        } catch (e: Exception) {
            Log.w(TAG, "SDIO handshake error: ${e.message}")
            false
        }
    }

    // ─── Live view: poll GetObject(0xFFFFC002) — audited timings ──────────────

    /**
     * Audited 1:1 live-view loop:
     *  - capturing → delay(80) and skip
     *  - withLock { optional GetObjectInfo preflight (disable on 0x2005);
     *    GetObject(0xFFFFC002, 1800) }
     *  - null response → delay(60)
     *  - OK + data → extract JPEG → decode → publish frame (+fps status line)
     *  - JPEG markers missing → every 25th: "Frame diterima (NB) namun marker
     *    JPEG tidak ditemukan."
     *  - response 0x2019 DeviceBusy → delay(110) (do NOT count as error)
     *  - other non-OK → consecutiveErrors++; on change / every 20th:
     *    "Live View respons 0x{code}. Pastikan layar kamera aktif & mode Foto
     *    (bukan Playback)."; null/exception → "Live View menunggu respons ({msg})."
     *  - 15 consecutive errors → CLEAR HALT on bulk-IN + delay(250) + reset
     *    counter (audited recovery — no handshake re-run)
     *  - loop interval: 25 ms (audited)
     */
    private fun startLiveviewPolling() {
        streamJob?.cancel()
        streamJob = scope.launch(Dispatchers.IO) {
            var useObjectInfoPreflight = true
            var frameCount = 0
            var fpsWindowStart = SystemClock.elapsedRealtime()
            var consecutiveErrors = 0
            var lastLoggedCode = Int.MIN_VALUE
            logLiveStatus("Meminta frame Live View dari Sony...")
            logDiag("Live view mulai (polling PTP ${LIVEVIEW_POLL_MS} ms)...")
            while (isActive && connection != null) {
                if (isCapturingPhoto) {
                    delay(LIVEVIEW_CAPTURING_DELAY_MS)
                    continue
                }
                // Audited: null-due-to-skip → plain delay(60); a THROWN command →
                // error path with the exception message; non-OK → error path with
                // the response code; DeviceBusy → 110 ms back-off.
                var skipped = false
                var resp: PtpResult? = null
                var respError: Throwable? = null
                try {
                    ioMutex.withLock {
                        if (isCapturingPhoto) {
                            skipped = true
                        } else {
                            // Optional preflight (audited: disable only on 0x2005).
                            if (useObjectInfoPreflight) {
                                val pre = runCatching {
                                    sendCommandAndReceive(OP_GET_OBJECT_INFO, intArrayOf(HANDLE_SONY_LIVEVIEW), 1000)
                                }.getOrNull()
                                if (pre != null && pre.responseCode == RESP_OPERATION_NOT_SUPPORTED) {
                                    useObjectInfoPreflight = false
                                }
                            }
                            val r = runCatching {
                                sendCommandAndReceive(OP_GET_OBJECT, intArrayOf(HANDLE_SONY_LIVEVIEW), LIVEVIEW_GET_TIMEOUT)
                            }
                            r.fold({ ptp -> resp = ptp }, { t -> respError = t })
                        }
                    }
                } catch (e: Exception) {
                    respError = e
                }
                if (skipped) {
                    delay(LIVEVIEW_NULL_DELAY_MS)
                    continue
                }
                val r0 = resp   // local snapshot — smart-castable
                if (r0 != null && r0.responseCode == RESP_OK && r0.data.isNotEmpty()) {
                    val jpegBytes = extractEmbeddedJpeg(r0.data)
                    if (jpegBytes != null && jpegBytes.isNotEmpty()) {
                        val bmp = runCatching { BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size) }.getOrNull()
                        if (bmp != null) {
                            _liveFrame.value = bmp
                            frameCount++
                            consecutiveErrors = 0
                            lastLoggedCode = Int.MIN_VALUE
                            val now = SystemClock.elapsedRealtime()
                            if (now - fpsWindowStart >= 1000) {
                                val fps = frameCount * 1000L / (now - fpsWindowStart)
                                logLiveStatus("Live ${bmp.width}×${bmp.height} @ ${fps} fps")
                                frameCount = 0
                                fpsWindowStart = now
                            }
                        }
                    } else {
                        // Data arrived but no JPEG markers — audited: log every 25th.
                        if (consecutiveErrors % 25 == 0) {
                            logLiveStatus("Frame diterima (${r0.data.size}B) namun marker JPEG tidak ditemukan.")
                        }
                        consecutiveErrors++
                    }
                } else if (r0 != null && r0.responseCode == RESP_DEVICE_BUSY) {
                    // Audited: DeviceBusy → back off 110 ms, not an error.
                    delay(LIVEVIEW_BUSY_DELAY_MS)
                    continue
                } else {
                    val code = r0?.responseCode ?: -1
                    consecutiveErrors++
                    if (code != lastLoggedCode || consecutiveErrors % 20 == 0) {
                        lastLoggedCode = code
                        if (r0 == null) {
                            val msg = respError?.message ?: "timeout"
                            logLiveStatus("Live View menunggu respons ($msg).")
                        } else {
                            logLiveStatus("Live View respons 0x${code.toString(16)}. Pastikan layar kamera aktif & mode Foto (bukan Playback).")
                        }
                    }
                }
                // Audited recovery: sustained errors → clear HALT + 250 ms.
                if (consecutiveErrors >= LIVEVIEW_RECOVER_ERRORS) {
                    consecutiveErrors = 0
                    val conn = connection
                    val inEp = epIn
                    if (conn != null && inEp != null) {
                        logDiag("Live view tersendat — CLEAR HALT bulk-IN + tunggu 250ms...")
                        runCatching { clearEndpointHalt(conn, inEp) }
                    }
                    delay(250)
                }
                delay(LIVEVIEW_POLL_MS)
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
                    if (type == TYPE_EVENT && len >= 12 &&
                        (code == EVENT_SONY_OBJECT_ADDED || code == EVENT_OBJECT_ADDED)
                    ) {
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

    // ─── Capture (app-triggered) — audited sequence, 1:1 ─────────────────────

    /**
     * Fires the camera shutter over PTP and returns the full-res JPEG bytes.
     * Audited sequence: (S2=1, S1=1) → 60ms → S1=2 → 350ms → S2=2 → 220ms →
     * (S2=1 → 40ms → S1=1) → poll the PC queue up to 20 s.
     */
    suspend fun capturePhotoBytes(): ByteArray? = withContext(Dispatchers.IO) {
        if (connection == null) throw IllegalStateException("Kamera USB belum terhubung.")
        isCapturingPhoto = true
        objectAddedFlag = false
        try {
            if (!isSonySdioActive) {
                // Standard PTP camera — plain InitiateCapture (audited branch).
                logDiag("Memicu InitiateCapture PTP standar...")
                val r = ioMutex.withLock {
                    sendCommandAndReceive(OP_INITIATE_CAPTURE, intArrayOf(0, 0), 4000)
                }
                if (r.responseCode != RESP_OK) {
                    throw IllegalStateException("InitiateCapture gagal: 0x${r.responseCode.toString(16)}")
                }
            } else {
                // Audited Sony SDIO double-press sequence. Control-command
                // failures are logged (they were fully silent before — the
                // operator could not tell a rejected shutter from a lost cable).
                ioMutex.withLock {
                    runCatching { sendControlCommand(PROP_SONY_SHUTTER_S2, 1) }
                        .onFailure { logDiag("S2 tekan gagal: ${it.message}") }
                    runCatching { sendControlCommand(PROP_SONY_SHUTTER_S1, 1) }
                        .onFailure { logDiag("S1 tekan gagal: ${it.message}") }
                }
                delay(60)
                val s1Ok = runCatching { ioMutex.withLock { sendControlCommand(PROP_SONY_SHUTTER_S1, 2) } }.isSuccess
                logDiag(if (s1Ok) "AF S1 ditekan..." else "S1 dilewati (mode fokus manual?), lanjut S2...")
                delay(350)
                runCatching { ioMutex.withLock { sendControlCommand(PROP_SONY_SHUTTER_S2, 2) } }
                    .onFailure { logDiag("S2 lepas gagal: ${it.message}") }
                delay(220)
                ioMutex.withLock {
                    runCatching { sendControlCommand(PROP_SONY_SHUTTER_S2, 1) }
                    delay(40)
                    runCatching { sendControlCommand(PROP_SONY_SHUTTER_S1, 1) }
                }
            }
            // Download from the PC queue (audited: 20 s).
            val bytes = pollSonyCapturedObject(CAPTURE_POLL_TIMEOUT_MS)
            if (bytes != null) {
                logDiag(String.format(Locale.US, "Foto asli penuh diterima (%.2f MB).", bytes.size / 1048576.0f))
            }
            bytes
        } finally {
            // Safety release in case of an early exit.
            runCatching { ioMutex.withLock { sendControlCommand(PROP_SONY_SHUTTER_S2, 2) } }
            runCatching { ioMutex.withLock { sendControlCommand(PROP_SONY_SHUTTER_S1, 2) } }
            isCapturingPhoto = false
        }
    }

    /**
     * Downloads the photo the photographer just took with the camera's own
     * (physical) shutter — triggered by [physicalShutterEvents].
     */
    suspend fun downloadPendingPhysicalPhoto(): ByteArray? = withContext(Dispatchers.IO) {
        if (connection == null || !isSonySdioActive) {
            throw IllegalStateException("Kamera Sony USB belum siap menerima foto.")
        }
        isCapturingPhoto = true
        objectAddedFlag = false
        try {
            logDiag("Mengambil foto asli dari tombol shutter fisik Sony...")
            pollSonyCapturedObject(PHYSICAL_DOWNLOAD_TIMEOUT_MS)
        } finally {
            isCapturingPhoto = false
        }
    }

    /**
     * Audited poll of the camera's PC queue (magic handle 0xFFFFC001):
     * GetObjectInfo (u32 size at offset 8) → GetObject (15 s) → data > 4096 →
     * JPEG (direct if it starts with FF D8, else extract the embedded JPEG).
     * Throws on timeout with the audited camera-setting hint.
     */
    private suspend fun pollSonyCapturedObject(timeoutTotalMs: Long): ByteArray? {
        val startMs = SystemClock.elapsedRealtime()
        var lastInfoSize = 0L
        var lastRespCode = -1
        var lastInfoCode = -1
        while (SystemClock.elapsedRealtime() - startMs < timeoutTotalMs && connection != null) {
            try {
                val bytes: ByteArray? = ioMutex.withLock {
                    var result: ByteArray? = null
                    // Preflight: the pending-object info (audited: u32 size @ offset 8).
                    val info = runCatching {
                        sendCommandAndReceive(OP_GET_OBJECT_INFO, intArrayOf(HANDLE_SONY_CAPTURED), 1500)
                    }.getOrNull()
                    if (info == null) {
                        // Transport error — remember it for the timeout message.
                        lastRespCode = -1
                        lastInfoCode = -1
                    } else {
                        lastInfoCode = info.responseCode
                    }
                    if (info != null && info.responseCode == RESP_OK && info.data.size >= 12) {
                        val size = ByteBuffer.wrap(info.data, 8, 4).order(ByteOrder.LITTLE_ENDIAN)
                            .int.toLong() and 0xFFFFFFFFL
                        lastInfoSize = size
                        if (size != 0L) {
                            // New object in the queue → download it in full.
                            val obj = runCatching {
                                sendCommandAndReceive(OP_GET_OBJECT, intArrayOf(HANDLE_SONY_CAPTURED), 15000)
                            }.getOrNull()
                            if (obj != null) {
                                lastRespCode = obj.responseCode
                                if (obj.responseCode == RESP_OK && obj.data.size > 4096) {
                                    result = if ((obj.data[0].toInt() and 0xFF) == 0xFF &&
                                        (obj.data[1].toInt() and 0xFF) == 0xD8
                                    ) {
                                        obj.data
                                    } else {
                                        extractEmbeddedJpeg(obj.data) ?: obj.data
                                    }
                                }
                            }
                        }
                    }
                    result
                }
                if (bytes != null) return bytes
            } catch (e: Exception) {
                Log.w(TAG, "pollSonyCapturedObject: ${e.message}")
            }
            delay(220)
        }
        throw IllegalStateException(
            "Waktu tunggu habis saat mengambil foto dari Sony (info=${lastInfoSize}B, antrean=0x${lastInfoCode.toString(16)}, kode=0x${lastRespCode.toString(16)}). " +
                "Pastikan di kamera: Menu → PC Remote Settings → Still Img. Save Dest. = 'PC+Camera' atau 'PC Only', dan format = JPEG."
        )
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
    private fun sendCommandAndReceive(
        opCode: Int,
        params: IntArray,
        timeoutMs: Int = 2500,
        explicitTxId: Int? = null
    ): PtpResult {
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
            throw IllegalStateException(
                "Gagal mengirim perintah PTP 0x${opCode.toString(16)} (bulkTransfer=$sent/$cmdLen)"
            )
        }

        val dataOut = ByteArrayOutputStream()
        var containers = 0
        while (true) {
            if (containers >= 8) {
                throw IllegalStateException("Melebihi batas kontainer PTP untuk 0x${opCode.toString(16)}")
            }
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
        if (sentCmd != cmdLen) {
            throw IllegalStateException("Gagal mengirim perintah 0x${opCode.toString(16)} (sent=$sentCmd/$cmdLen)")
        }

        val dataLen = dataPayload.size + 12
        val dataBuf = ByteBuffer.allocate(dataLen).order(ByteOrder.LITTLE_ENDIAN)
        dataBuf.putInt(dataLen)
        dataBuf.putShort(TYPE_DATA.toShort())
        dataBuf.putShort(opCode.toShort())
        dataBuf.putInt(txId)
        dataBuf.put(dataPayload)
        val sentData = conn.bulkTransfer(out, dataBuf.array(), dataLen, 2500)
        if (sentData != dataLen) {
            throw IllegalStateException("Gagal mengirim payload 0x${opCode.toString(16)} (sent=$sentData/$dataLen)")
        }

        return readResponseContainer(conn, inEp, 2500).first
    }

    /**
     * Reads one container from the bulk-IN pipe (audited): first read into a
     * 16 KB buffer (with zero-length retries), then either collect exactly
     * (totalLen - 12) bytes for known lengths or accumulate until a short
     * read for unknown lengths (0xFFFFFFFF).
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
            if (n < extraBuf.size && n % packetSize != 0) break // short read → end
        }
        return PtpResult(code, out.toByteArray()) to (type == TYPE_DATA)
    }

    // ─── Endpoint hygiene (audited) ─────────────────────────────────────────

    /** Standard USB CLEAR_HALT(1) on the endpoint (audited: bmRequest 0x02). */
    private fun clearEndpointHalt(conn: UsbDeviceConnection, endpoint: UsbEndpoint) {
        runCatching { conn.controlTransfer(0x02, 1, 0, endpoint.address, null, 0, 500) }
    }

    /** PTP class DeviceReset (audited: 0x21 / 0x66 on the interface id). */
    private fun sendPtpDeviceReset(conn: UsbDeviceConnection, intf: UsbInterface) {
        runCatching { conn.controlTransfer(0x21, 0x66, 0, intf.id, null, 0, 1000) }
    }

    /** Drain up to 4 stale packets (120 ms timeout each) from the bulk-IN pipe. */
    private fun drainStaleBulkIn(conn: UsbDeviceConnection, inEp: UsbEndpoint) {
        val junk = ByteArray(maxOf(inEp.maxPacketSize, 512))
        for (i in 0 until 4) {
            val n = runCatching { conn.bulkTransfer(inEp, junk, junk.size, 120) }.getOrDefault(-1)
            if (n <= 0) return
        }
    }

    // ─── Payload parsing (audited) ──────────────────────────────────────────

    /**
     * Sony blobs carry an 8-byte header (u32 jpeg offset + u32 jpeg size);
     * RAW files embed a JPEG. Audited: header first, then SOI/EOI scan.
     */
    fun extractEmbeddedJpeg(data: ByteArray): ByteArray? {
        if (data.size < 16) return null
        // 8-byte header variant (live view frames + PC queue objects).
        runCatching {
            val hdr = ByteBuffer.wrap(data, 0, 8).order(ByteOrder.LITTLE_ENDIAN)
            val offset = hdr.int
            val size = hdr.int
            val valid = offset > 8 && offset < data.size - 2 && size >= 16 && size <= data.size - offset &&
                (data[offset].toInt() and 0xFF) == 0xFF && (data[offset + 1].toInt() and 0xFF) == 0xD8
            if (valid) {
                return data.copyOfRange(offset, offset + size)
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
            skipPtpString(buf)                    // vendor description
            buf.short                             // version
            repeat(5) { skipPtpUInt16Array(buf) } // ops/events/props arrays
            skipPtpString(buf)                    // serial
            val model = readPtpString(buf)        // model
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
        _liveStatus.value = ""
        isSonySdioActive = false
        isCapturingPhoto = false
        val conn = connection
        if (conn != null) {
            val intf = usbInterface
            if (intf != null) {
                runCatching { conn.releaseInterface(intf) }
            }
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
    private val diagLines = ArrayDeque<String>(8)

    @Synchronized
    private fun logDiag(message: String) {
        diagLines.addLast(message)
        while (diagLines.size > 8) diagLines.removeFirst()
        _diagnostics.value = diagLines.joinToString("\n")
        Log.d(TAG, message)
    }

    /** Update the always-visible live status line (and the diagnostics log). */
    private fun logLiveStatus(message: String) {
        _liveStatus.value = message
        logDiag(message)
    }
}

/** One PTP response: code + accumulated DATA-phase payload. */
internal class PtpResult(val responseCode: Int, val data: ByteArray) {
    val isOk: Boolean get() = responseCode == 0x2001
}
