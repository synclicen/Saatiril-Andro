package com.saatiril.andro.camera

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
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

data class SonyExposureInfo(
    val iso: String = "AUTO",
    val shutterSpeed: String = "—",
    val aperture: String = "—",
    val modelName: String = "Sony A7",
    val batteryPercent: Int? = null,
    val liveFps: Int = 0,
    val resolutionLabel: String = "—",
    val liveViewHint: String = ""
)

data class UsbCameraDeviceInfo(
    val deviceName: String,
    val vendorId: Int,
    val productId: Int,
    val manufacturerName: String,
    val productName: String,
    val isSony: Boolean,
    val isPtpImaging: Boolean,
    val hasPermission: Boolean,
    val interfaceClass: Int = 0,
    val interfaceClassLabel: String = "Tidak diketahui",
    val endpointSummary: String = ""
)

/**
 * Native Kotlin Android USB Host ISO 15740 PTP controller with Sony Alpha SDIO
 * PC Remote extensions (A7 / A7 II / A7 III / A7 IV / A7R / A7S / A7C / FX / ZV).
 *
 * Based on the Aray2 camera engine and hardened for Sony ILCE-7M4 (0x054C:0x0DA7):
 * - Strictly selects USB Still Image / PTP interface (never touches Mass Storage / UVC).
 * - Uses ISO 15740 TransactionID = 0 for pre-session GetDeviceInfo / OpenSession.
 * - Clears ENDPOINT_HALT stalls, drains stale IN packets, and retries OpenSession
 *   with PTP DeviceReset fallback and SessionAlreadyOpen (0x201E) recovery.
 * - Negotiates SDIO protocol version 300 (0x012C) first on BIONZ XR bodies (A7 IV+)
 *   and 200 (0x00C8) first on older bodies, then falls back cleanly to the other.
 * - Retries SDIO_GetAllExtDeviceInfo (0x9209) with version param if empty param fails.
 * - Recovers from 0x200F (AccessDenied) and transient stalls by re-arming SDIO and
 *   surfacing exact Indonesian troubleshooting hints instead of a blank screen.
 * - Skips interleaved event containers on bulk IN and trims JPEG SOI..EOI strictly.
 */
class SonyUsbPtpController(private val context: Context) {

    private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private val ioMutex = Mutex()
    private val permissionAction = "${context.packageName}.USB_PERMISSION"

    private val _detectedDevices = MutableStateFlow<List<UsbCameraDeviceInfo>>(emptyList())
    val detectedDevices: StateFlow<List<UsbCameraDeviceInfo>> = _detectedDevices.asStateFlow()

    private val _liveFrame = MutableStateFlow<Bitmap?>(null)
    val liveFrame: StateFlow<Bitmap?> = _liveFrame.asStateFlow()

    private val _exposure = MutableStateFlow(SonyExposureInfo(modelName = "Sony A7 (USB PTP)"))
    val exposure: StateFlow<SonyExposureInfo> = _exposure.asStateFlow()

    private val _isStreaming = MutableStateFlow(false)
    val isStreaming: StateFlow<Boolean> = _isStreaming.asStateFlow()

    private val _physicalShutterEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    val physicalShutterEvents: SharedFlow<Unit> = _physicalShutterEvents.asSharedFlow()

    @Volatile
    private var isCapturingPhoto: Boolean = false
    @Volatile
    private var objectAddedFlag: Boolean = false

    private var connection: UsbDeviceConnection? = null
    private var usbInterface: UsbInterface? = null
    private var epOut: UsbEndpoint? = null
    private var epIn: UsbEndpoint? = null
    private var epInt: UsbEndpoint? = null
    private var activeDevice: UsbDevice? = null
    private var transactionId: Int = 1
    private var isSonySdioActive: Boolean = false
    private var sdioVersion: Int = 0x00C8
    private var streamJob: Job? = null
    private var eventDrainJob: Job? = null
    private var receiverRegistered = false
    private var onPermissionCallback: ((UsbDevice, Boolean) -> Unit)? = null
    private var onDetachedCallback: ((UsbDevice) -> Unit)? = null

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val device: UsbDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent?.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent?.getParcelableExtra(UsbManager.EXTRA_DEVICE)
            }
            when (intent?.action) {
                permissionAction -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    scanDevices()
                    if (device != null) {
                        onPermissionCallback?.invoke(device, granted)
                    }
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    scanDevices()
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    scanDevices()
                    if (device != null && activeDevice?.deviceName == device.deviceName) {
                        onDetachedCallback?.invoke(device)
                    }
                }
            }
        }
    }

    fun registerReceiver(
        onPermission: (UsbDevice, Boolean) -> Unit,
        onDetached: (UsbDevice) -> Unit
    ) {
        onPermissionCallback = onPermission
        onDetachedCallback = onDetached
        if (!receiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(permissionAction)
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            }
            ContextCompat.registerReceiver(
                context,
                usbReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            receiverRegistered = true
        }
        scanDevices()
    }

    fun unregisterReceiver() {
        if (receiverRegistered) {
            runCatching { context.unregisterReceiver(usbReceiver) }
            receiverRegistered = false
        }
    }

    fun scanDevices(): List<UsbCameraDeviceInfo> {
        val list = usbManager.deviceList.values.map { device ->
            val ptpIntf = findPreferredPtpInterface(device)
            val displayIntf = ptpIntf ?: if (device.interfaceCount > 0) device.getInterface(0) else null
            val intfClass = displayIntf?.interfaceClass ?: device.deviceClass
            val isPtp = ptpIntf != null
            val isSony = device.vendorId == SONY_VENDOR_ID
            UsbCameraDeviceInfo(
                deviceName = device.deviceName,
                vendorId = device.vendorId,
                productId = device.productId,
                manufacturerName = device.manufacturerName ?: if (isSony) "Sony" else "Perangkat USB",
                productName = device.productName ?: "Kamera USB",
                isSony = isSony,
                isPtpImaging = isPtp,
                hasPermission = usbManager.hasPermission(device),
                interfaceClass = intfClass,
                interfaceClassLabel = describeUsbClass(intfClass, displayIntf?.interfaceSubclass ?: 0),
                endpointSummary = buildEndpointSummary(displayIntf)
            )
        }.sortedByDescending { (if (it.isSony) 4 else 0) + (if (it.isPtpImaging) 2 else 0) }
        _detectedDevices.value = list
        return list
    }

    private fun buildEndpointSummary(intf: UsbInterface?): String {
        if (intf == null) return "0 endpoint"
        val parts = mutableListOf<String>()
        for (i in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(i)
            val dir = if (ep.direction == UsbConstants.USB_DIR_IN) "IN" else "OUT"
            val type = when (ep.type) {
                UsbConstants.USB_ENDPOINT_XFER_BULK -> "BULK"
                UsbConstants.USB_ENDPOINT_XFER_INT -> "INT"
                UsbConstants.USB_ENDPOINT_XFER_ISOC -> "ISOC"
                else -> "CTRL"
            }
            parts.add("$type-$dir")
        }
        return parts.joinToString(", ")
    }

    private fun describeUsbClass(usbClass: Int, subClass: Int): String = when (usbClass) {
        UsbConstants.USB_CLASS_STILL_IMAGE -> if (subClass == 1) "PTP / PC Remote (0x06)" else "Imaging (0x06)"
        UsbConstants.USB_CLASS_MASS_STORAGE -> "Mass Storage (0x08) — bukan PC Remote"
        UsbConstants.USB_CLASS_VIDEO -> "UVC Webcam (0x0E) — bukan PTP"
        UsbConstants.USB_CLASS_AUDIO -> "USB Audio (0x01)"
        UsbConstants.USB_CLASS_VENDOR_SPEC -> "Vendor Specific (0xFF)"
        UsbConstants.USB_CLASS_PER_INTERFACE -> "Composite (0x00)"
        else -> "Class 0x${usbClass.toString(16).uppercase(Locale.US)}"
    }

    private fun findPreferredPtpInterface(device: UsbDevice): UsbInterface? {
        val interfaces = (0 until device.interfaceCount).map { device.getInterface(it) }
        interfaces.firstOrNull {
            it.interfaceClass == UsbConstants.USB_CLASS_STILL_IMAGE &&
                it.interfaceSubclass == 1 &&
                it.interfaceProtocol == 1 &&
                hasBulkPair(it)
        }?.let { return it }

        interfaces.firstOrNull {
            it.interfaceClass == UsbConstants.USB_CLASS_STILL_IMAGE && hasBulkPair(it)
        }?.let { return it }

        interfaces.firstOrNull {
            it.interfaceClass == UsbConstants.USB_CLASS_VENDOR_SPEC &&
                device.vendorId == SONY_VENDOR_ID &&
                hasBulkPair(it)
        }?.let { return it }

        return null
    }

    private fun hasBulkPair(intf: UsbInterface): Boolean {
        var hasIn = false
        var hasOut = false
        for (i in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(i)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if (ep.direction == UsbConstants.USB_DIR_IN) hasIn = true
                if (ep.direction == UsbConstants.USB_DIR_OUT) hasOut = true
            }
        }
        return hasIn && hasOut
    }

    fun findBestCameraDevice(preferredDeviceName: String? = null): UsbDevice? {
        val devices = usbManager.deviceList.values
        if (preferredDeviceName != null) {
            devices.firstOrNull { it.deviceName == preferredDeviceName }?.let { return it }
        }
        return devices.firstOrNull { it.vendorId == SONY_VENDOR_ID && findPreferredPtpInterface(it) != null }
            ?: devices.firstOrNull { it.vendorId == SONY_VENDOR_ID }
            ?: devices.firstOrNull { findPreferredPtpInterface(it) != null }
    }

    fun hasPermission(device: UsbDevice): Boolean = usbManager.hasPermission(device)

    fun requestPermission(device: UsbDevice) {
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE
        } else {
            0
        }
        val intent = Intent(permissionAction).setPackage(context.packageName)
        val pendingIntent = PendingIntent.getBroadcast(context, 0, intent, flags)
        usbManager.requestPermission(device, pendingIntent)
    }

    suspend fun openAndConnect(
        device: UsbDevice,
        scope: CoroutineScope,
        onLog: (String) -> Unit
    ): Result<SonyExposureInfo> = withContext(Dispatchers.IO) {
        runCatching {
            disconnectInternal()

            val classList = (0 until device.interfaceCount).joinToString(" | ") { idx ->
                val i = device.getInterface(idx)
                "IF$idx:0x${i.interfaceClass.toString(16)}/${i.interfaceSubclass}/${i.interfaceProtocol}(${i.endpointCount}ep)"
            }
            onLog("USB ${device.productName ?: "Kamera"} VID:0x${device.vendorId.toString(16).uppercase(Locale.US)} PID:0x${device.productId.toString(16).uppercase(Locale.US)} [$classList]")

            val intf = findPreferredPtpInterface(device)
            if (intf == null) {
                val hasMsc = (0 until device.interfaceCount).any {
                    device.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE
                }
                val hasUvc = (0 until device.interfaceCount).any {
                    device.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_VIDEO
                }
                val reason = when {
                    hasMsc ->
                        "Kamera Sony di mode Mass Storage (MSC). Ubah di kamera: Menu → Network/USB → USB Connection → PC Remote, lalu cabut & colok ulang."
                    hasUvc ->
                        "Kamera Sony di mode USB Streaming (UVC), bukan PC Remote. Ubah USB Connection kamera ke 'PC Remote'."
                    else ->
                        "Antarmuka PTP (Class 0x06) tidak ditemukan ($classList). Pastikan USB Connection kamera = 'PC Remote'."
                }
                throw IllegalStateException(reason)
            }

            var outEndpoint: UsbEndpoint? = null
            var inEndpoint: UsbEndpoint? = null
            var intEndpoint: UsbEndpoint? = null
            for (i in 0 until intf.endpointCount) {
                val ep = intf.getEndpoint(i)
                when {
                    ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK && ep.direction == UsbConstants.USB_DIR_OUT ->
                        outEndpoint = ep
                    ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK && ep.direction == UsbConstants.USB_DIR_IN ->
                        inEndpoint = ep
                    ep.type == UsbConstants.USB_ENDPOINT_XFER_INT && ep.direction == UsbConstants.USB_DIR_IN ->
                        intEndpoint = ep
                }
            }
            if (outEndpoint == null || inEndpoint == null) {
                throw IllegalStateException("Endpoint bulk IN/OUT PTP tidak lengkap pada antarmuka kamera.")
            }

            val conn = usbManager.openDevice(device)
                ?: throw IllegalStateException("Gagal membuka koneksi USB. Pastikan izin diberikan & kabel OTG mendukung data.")

            if (!conn.claimInterface(intf, true)) {
                conn.close()
                throw IllegalStateException("Gagal mengklaim antarmuka PTP. Tutup aplikasi kamera/MTP/galeri lain lalu coba lagi.")
            }
            runCatching { conn.setInterface(intf) }

            connection = conn
            usbInterface = intf
            epOut = outEndpoint
            epIn = inEndpoint
            epInt = intEndpoint
            activeDevice = device
            transactionId = 1

            onLog(
                "Klaim IF${intf.id} (OUT:0x${outEndpoint.address.toString(16)}/${outEndpoint.maxPacketSize}B, " +
                    "IN:0x${inEndpoint.address.toString(16)}/${inEndpoint.maxPacketSize}B)"
            )

            clearEndpointHalt(conn, outEndpoint)
            clearEndpointHalt(conn, inEndpoint)
            intEndpoint?.let { clearEndpointHalt(conn, it) }
            delay(200)
            drainStaleBulkIn(conn, inEndpoint)

            val parsedModel = openSessionWithRecovery(conn, intf, outEndpoint, inEndpoint, device, onLog)

            isSonySdioActive = false
            var hint = "Menyiapkan aliran Live View..."
            if (device.vendorId == SONY_VENDOR_ID) {
                isSonySdioActive = initSonySdioHandshake(parsedModel, device.productId, onLog)
                if (!isSonySdioActive) {
                    hint = "SDIO belum aktif. Pastikan USB Connection = 'PC Remote', PC Remote Cnct Method = 'USB', & kamera di mode Foto."
                }
            } else {
                hint = "Kamera PTP non-Sony terhubung (Live View SDIO hanya untuk Sony Alpha)."
            }

            val info = SonyExposureInfo(
                modelName = parsedModel,
                liveViewHint = hint
            )
            _exposure.value = info

            if (isSonySdioActive) {
                startEventDrainLoop(scope)
                startLiveviewPolling(scope, onLog)
            } else {
                onLog(hint)
            }

            info
        }.onFailure { err ->
            disconnectInternal()
            onLog("Gagal USB PTP: ${err.message}")
        }
    }

    private suspend fun openSessionWithRecovery(
        conn: UsbDeviceConnection,
        intf: UsbInterface,
        outEp: UsbEndpoint,
        inEp: UsbEndpoint,
        device: UsbDevice,
        onLog: (String) -> Unit
    ): String {
        var deviceModel: String? = null
        runCatching {
            val preInfo = ioMutex.withLock {
                sendCommandAndReceive(
                    opCode = OP_GET_DEVICE_INFO,
                    params = intArrayOf(),
                    timeoutMs = 2000,
                    explicitTxId = 0
                )
            }
            if (preInfo.data.isNotEmpty()) {
                deviceModel = parseModelFromDeviceInfo(preInfo.data)
                onLog("GetDeviceInfo OK: ${deviceModel ?: "terbaca (${preInfo.data.size}B)"}")
            }
        }.onFailure {
            onLog("Info pra-sesi dilewati (${it.message}), lanjut OpenSession...")
            clearEndpointHalt(conn, outEp)
            clearEndpointHalt(conn, inEp)
            drainStaleBulkIn(conn, inEp)
        }

        var lastError: Throwable? = null
        for (attempt in 1..3) {
            try {
                if (attempt == 2) {
                    onLog("Percobaan #2: Clear HALT endpoint & tunggu 300ms...")
                    clearEndpointHalt(conn, outEp)
                    clearEndpointHalt(conn, inEp)
                    drainStaleBulkIn(conn, inEp)
                    delay(300)
                } else if (attempt == 3) {
                    onLog("Percobaan #3: PTP DeviceReset (0x21/0x66) & ulangi...")
                    sendPtpDeviceReset(conn, intf)
                    delay(450)
                    clearEndpointHalt(conn, outEp)
                    clearEndpointHalt(conn, inEp)
                    drainStaleBulkIn(conn, inEp)
                }

                val openResp = ioMutex.withLock {
                    sendCommandAndReceive(
                        opCode = OP_OPEN_SESSION,
                        params = intArrayOf(1),
                        timeoutMs = 3000,
                        explicitTxId = 0
                    )
                }
                onLog("PTP OpenSession (#$attempt): ${formatResponseCode(openResp.responseCode)}")

                when (openResp.responseCode) {
                    RESP_OK -> {
                        transactionId = 1
                        lastError = null
                        break
                    }
                    RESP_SESSION_ALREADY_OPEN -> {
                        onLog("Sesi lama masih terbuka (0x201E). Menutup & membuka ulang...")
                        runCatching {
                            ioMutex.withLock {
                                sendCommandAndReceive(OP_CLOSE_SESSION, intArrayOf(), timeoutMs = 1500, explicitTxId = 1)
                            }
                            delay(150)
                            ioMutex.withLock {
                                sendCommandAndReceive(OP_OPEN_SESSION, intArrayOf(1), timeoutMs = 2500, explicitTxId = 0)
                            }
                        }
                        transactionId = 1
                        lastError = null
                        break
                    }
                    else -> {
                        lastError = IllegalStateException(
                            "Kamera menolak OpenSession (${formatResponseCode(openResp.responseCode)})."
                        )
                    }
                }
            } catch (e: Exception) {
                lastError = e
                onLog("OpenSession #$attempt gagal: ${e.message}")
            }
        }

        if (lastError != null) {
            throw IllegalStateException(
                "Gagal OpenSession PTP setelah 3 percobaan (${lastError.message}). " +
                    "Pastikan USB Sony A7 = 'PC Remote', kabel data USB-C OTG aktif, dan tutup aplikasi galeri/kamera lain."
            )
        }

        if (deviceModel.isNullOrBlank()) {
            deviceModel = runCatching {
                val infoResp = ioMutex.withLock {
                    sendCommandAndReceive(OP_GET_DEVICE_INFO, intArrayOf(), timeoutMs = 2500)
                }
                parseModelFromDeviceInfo(infoResp.data)
            }.getOrNull()
        }

        return deviceModel ?: device.productName ?: "Sony Alpha (USB)"
    }

    /**
     * Sony BIONZ XR bodies (ILCE-7M4, A7R V, A7C II, A7CR, ZV-E1, FX3/FX30, A6700, A1, A7S III)
     * prefer SDIO protocol v300 (0x012C); earlier A7/A7II/A7III prefer v200 (0x00C8).
     */
    private fun preferredSdioVersions(modelName: String, productId: Int): List<Int> {
        val m = modelName.uppercase(Locale.US)
        val isV300First = productId == PID_ILCE_7M4 ||
            m.contains("7M4") ||
            m.contains("7RM5") ||
            m.contains("7CM2") ||
            m.contains("7CR") ||
            m.contains("ZV-E1") ||
            m.contains("ZV-E10M2") ||
            m.contains("FX3") ||
            m.contains("6700") ||
            m.contains("7SM3") ||
            m.contains("ILCE-1")
        return if (isV300First) listOf(SDIO_VER_300, SDIO_VER_200)
        else listOf(SDIO_VER_200, SDIO_VER_300)
    }

    /**
     * Full Sony Alpha SDIO PC Remote handshake sequence:
     * 1) SDIO_Connect(1, 0, 0)
     * 2) SDIO_Connect(2, 0, 0)
     * 3) SDIO_GetExtDeviceInfo(0x012C / 0x00C8)
     * 4) SDIO_Connect(3, 0, 0)
     * 5) SDIO_GetAllExtDeviceInfo() (fallback param: [sdioVersion])
     */
    private suspend fun initSonySdioHandshake(
        modelName: String,
        productId: Int,
        onLog: (String) -> Unit
    ): Boolean {
        return runCatching {
            val r1 = ioMutex.withLock {
                sendCommandAndReceive(OP_SONY_SDIO_CONNECT, intArrayOf(1, 0, 0), timeoutMs = 2500)
            }
            onLog("SDIO phase 1: ${formatResponseCode(r1.responseCode)}")
            delay(60)

            val r2 = ioMutex.withLock {
                sendCommandAndReceive(OP_SONY_SDIO_CONNECT, intArrayOf(2, 0, 0), timeoutMs = 2500)
            }
            onLog("SDIO phase 2: ${formatResponseCode(r2.responseCode)}")
            delay(60)

            var extOk = false
            for (ver in preferredSdioVersions(modelName, productId)) {
                val ext = ioMutex.withLock {
                    runCatching {
                        sendCommandAndReceive(OP_SONY_GET_EXT_DEVICE_INFO, intArrayOf(ver), timeoutMs = 2500)
                    }.getOrNull()
                }
                if (ext != null && ext.responseCode == RESP_OK) {
                    sdioVersion = ver
                    extOk = true
                    onLog("SDIO GetExtDeviceInfo(0x${ver.toString(16)}): OK (${ext.data.size}B)")
                    break
                } else {
                    val codeLabel = ext?.let { formatResponseCode(it.responseCode) } ?: "timeout"
                    onLog("SDIO GetExtDeviceInfo(0x${ver.toString(16)}): $codeLabel")
                }
            }
            if (!extOk) {
                onLog("SDIO GetExtDeviceInfo belum OK, lanjut phase 3...")
            }

            val r3 = ioMutex.withLock {
                sendCommandAndReceive(OP_SONY_SDIO_CONNECT, intArrayOf(3, 0, 0), timeoutMs = 2500)
            }
            onLog("SDIO phase 3: ${formatResponseCode(r3.responseCode)}")
            delay(180)

            // Sync camera properties & arm live view reporting on Sony A7 / A7 IV bodies.
            val allExtOk = refreshAllExtDeviceInfo(onLog)
            if (!allExtOk) {
                delay(120)
            }

            val ok = (r1.responseCode == RESP_OK || r1.responseCode == RESP_SESSION_ALREADY_OPEN) &&
                (r2.responseCode == RESP_OK || r3.responseCode == RESP_OK)
            if (ok) {
                onLog("Sony PC Remote (SDIO v${sdioVersion / 100}) siap untuk Live View.")
            } else {
                onLog("SDIO ditolak (pastikan dial mode Foto & USB Connection = PC Remote).")
            }
            ok
        }.onFailure {
            onLog("Handshake SDIO gagal: ${it.message}")
        }.getOrDefault(false)
    }

    private suspend fun refreshAllExtDeviceInfo(onLog: (String) -> Unit): Boolean {
        val primary = runCatching {
            ioMutex.withLock {
                sendCommandAndReceive(OP_SONY_GET_ALL_EXT_DEVICE_INFO, intArrayOf(), timeoutMs = 3000)
            }
        }.getOrNull()

        if (primary != null && primary.responseCode == RESP_OK) {
            onLog("SDIO GetAllExtDeviceInfo: OK (${primary.data.size}B)")
            return true
        }
        val firstCode = primary?.let { formatResponseCode(it.responseCode) } ?: "timeout"
        onLog("SDIO GetAllExtDeviceInfo(): $firstCode — coba param 0x${sdioVersion.toString(16)}")

        val fallback = runCatching {
            ioMutex.withLock {
                sendCommandAndReceive(OP_SONY_GET_ALL_EXT_DEVICE_INFO, intArrayOf(sdioVersion), timeoutMs = 3000)
            }
        }.getOrNull()

        return if (fallback != null && fallback.responseCode == RESP_OK) {
            onLog("SDIO GetAllExtDeviceInfo(0x${sdioVersion.toString(16)}): OK (${fallback.data.size}B)")
            true
        } else {
            val code = fallback?.let { formatResponseCode(it.responseCode) } ?: "timeout"
            onLog("GetAllExtDeviceInfo opsional: $code")
            false
        }
    }

    fun restartLiveView(scope: CoroutineScope, onLog: (String) -> Unit) {
        val dev = activeDevice ?: return
        if (connection == null) return
        if (!isSonySdioActive) {
            scope.launch(Dispatchers.IO) {
                val ok = initSonySdioHandshake(_exposure.value.modelName, dev.productId, onLog)
                isSonySdioActive = ok
                if (ok) {
                    _exposure.value = _exposure.value.copy(liveViewHint = "Meminta frame Live View...")
                    startEventDrainLoop(scope)
                    startLiveviewPolling(scope, onLog)
                } else {
                    _exposure.value = _exposure.value.copy(
                        liveViewHint = "Handshake SDIO belum berhasil. Pastikan USB Connection = PC Remote, Method = USB, & mode Foto."
                    )
                }
            }
        } else {
            scope.launch(Dispatchers.IO) {
                onLog("Menyambungkan ulang Live View Sony...")
                _exposure.value = _exposure.value.copy(liveViewHint = "Menyambungkan ulang Live View...")
                connection?.let { c -> epIn?.let { clearEndpointHalt(c, it) } }
                refreshAllExtDeviceInfo(onLog)
                delay(120)
                startLiveviewPolling(scope, onLog)
            }
        }
    }

    private fun startEventDrainLoop(scope: CoroutineScope) {
        eventDrainJob?.cancel()
        val intEp = epInt ?: return
        val conn = connection ?: return
        eventDrainJob = scope.launch(Dispatchers.IO) {
            val buf = ByteArray(intEp.maxPacketSize.coerceAtLeast(64))
            while (currentCoroutineContext().isActive && connection === conn) {
                val read = runCatching { conn.bulkTransfer(intEp, buf, buf.size, 250) }.getOrDefault(-1)
                if (read >= 8) {
                    val hdr = ByteBuffer.wrap(buf, 0, minOf(read, 12)).order(ByteOrder.LITTLE_ENDIAN)
                    val len = hdr.int
                    val type = hdr.short.toInt() and 0xFFFF
                    val code = hdr.short.toInt() and 0xFFFF
                    if (type == TYPE_EVENT && len >= 12 && (code == EVENT_SONY_OBJECT_ADDED || code == EVENT_OBJECT_ADDED)) {
                        objectAddedFlag = true
                        if (!isCapturingPhoto) {
                            _physicalShutterEvents.tryEmit(Unit)
                        }
                    }
                }
                delay(60)
            }
        }
    }

    private fun startLiveviewPolling(scope: CoroutineScope, onLog: (String) -> Unit) {
        streamJob?.cancel()
        val dev = activeDevice
        streamJob = scope.launch(Dispatchers.IO) {
            _isStreaming.value = false
            _exposure.value = _exposure.value.copy(liveViewHint = "Meminta frame Live View dari Sony A7...")
            var frameCount = 0
            var fpsWindowStart = SystemClock.elapsedRealtime()
            var consecutiveErrors = 0
            var accessDeniedCount = 0
            var sdioReinitCount = 0
            var lastLoggedCode = -1
            var useObjectInfoPreflight = true

            try {
                while (currentCoroutineContext().isActive && connection != null) {
                    if (isCapturingPhoto) {
                        delay(80)
                        continue
                    }

                    val pollResult = ioMutex.withLock {
                        if (isCapturingPhoto) return@withLock null
                        runCatching {
                            if (useObjectInfoPreflight) {
                                val info = runCatching {
                                    sendCommandAndReceive(
                                        OP_GET_OBJECT_INFO,
                                        intArrayOf(HANDLE_SONY_LIVEVIEW),
                                        timeoutMs = 1000
                                    )
                                }.getOrNull()
                                if (info == null || info.responseCode == RESP_OPERATION_NOT_SUPPORTED) {
                                    useObjectInfoPreflight = false
                                } else if (info.responseCode == RESP_ACCESS_DENIED) {
                                    // Some A7 IV firmware rejects GetObjectInfo(0xFFFFC002) with 0x200F
                                    // while still serving GetObject(0xFFFFC002) directly — try without preflight.
                                    useObjectInfoPreflight = false
                                }
                            }

                            sendCommandAndReceive(
                                OP_GET_OBJECT,
                                intArrayOf(HANDLE_SONY_LIVEVIEW),
                                timeoutMs = 1800
                            )
                        }
                    }

                    if (pollResult == null) {
                        delay(60)
                        continue
                    }

                    val resp = pollResult.getOrNull()
                    if (resp != null && resp.responseCode == RESP_OK && resp.data.isNotEmpty()) {
                        val jpegBytes = extractEmbeddedJpeg(resp.data)
                        if (jpegBytes != null && jpegBytes.isNotEmpty()) {
                            val bmp = decodeBitmapSafe(jpegBytes)
                            if (bmp != null) {
                                consecutiveErrors = 0
                                accessDeniedCount = 0
                                lastLoggedCode = -1
                                if (!_isStreaming.value) {
                                    _isStreaming.value = true
                                }
                                _liveFrame.value = bmp
                                frameCount++
                                val now = SystemClock.elapsedRealtime()
                                if (now - fpsWindowStart >= 1000L) {
                                    val fps = (frameCount * 1000L / (now - fpsWindowStart)).toInt()
                                    val status = "Live ${bmp.width}×${bmp.height} @ $fps fps"
                                    _exposure.value = _exposure.value.copy(
                                        liveFps = fps,
                                        resolutionLabel = "${bmp.width}×${bmp.height}",
                                        liveViewHint = status
                                    )
                                    onLog(status)
                                    frameCount = 0
                                    fpsWindowStart = now
                                } else if (_exposure.value.resolutionLabel == "—") {
                                    val status = "Live ${bmp.width}×${bmp.height}"
                                    _exposure.value = _exposure.value.copy(
                                        resolutionLabel = "${bmp.width}×${bmp.height}",
                                        liveViewHint = status
                                    )
                                }
                            }
                        } else {
                            consecutiveErrors++
                            if (consecutiveErrors == 5 || consecutiveErrors % 25 == 0) {
                                val msg = "Frame diterima (${resp.data.size}B) namun marker JPEG tidak ditemukan."
                                _exposure.value = _exposure.value.copy(liveViewHint = msg)
                                onLog(msg)
                            }
                            delay(50)
                        }
                    } else if (resp != null && resp.responseCode == RESP_DEVICE_BUSY) {
                        delay(110)
                    } else {
                        consecutiveErrors++
                        val code = resp?.responseCode ?: -1
                        if (code == RESP_ACCESS_DENIED) {
                            accessDeniedCount++
                            // Auto re-arm SDIO up to twice when A7 IV returns 0x200F AccessDenied
                            if (accessDeniedCount == 6 && sdioReinitCount < 2 && dev != null) {
                                sdioReinitCount++
                                onLog("Live View 0x200F (AccessDenied) — memicu ulang SDIO (#$sdioReinitCount)...")
                                connection?.let { c -> epIn?.let { clearEndpointHalt(c, it) } }
                                val reinitOk = initSonySdioHandshake(_exposure.value.modelName, dev.productId, onLog)
                                isSonySdioActive = reinitOk
                                useObjectInfoPreflight = true
                                accessDeniedCount = 0
                                delay(220)
                                continue
                            } else if (accessDeniedCount == 3 || accessDeniedCount % 12 == 0) {
                                val hint = "Live View ditolak (0x200F AccessDenied). Cek kamera: mode Foto (bukan Playback/Menu), " +
                                    "USB Connection = PC Remote, PC Remote Cnct Method = USB, lalu tap Muat Ulang Live View."
                                _exposure.value = _exposure.value.copy(liveViewHint = hint)
                                onLog(hint)
                            }
                            delay(250)
                        } else {
                            if (code != lastLoggedCode && (consecutiveErrors == 3 || consecutiveErrors % 20 == 0)) {
                                lastLoggedCode = code
                                val errMsg = if (resp != null) {
                                    "Live View respons ${formatResponseCode(code)}. Pastikan layar kamera aktif & mode Foto."
                                } else {
                                    "Live View menunggu respons (${pollResult.exceptionOrNull()?.message ?: "timeout"})."
                                }
                                _exposure.value = _exposure.value.copy(liveViewHint = errMsg)
                                onLog(errMsg)
                            }
                            if (consecutiveErrors >= 15) {
                                connection?.let { c -> epIn?.let { clearEndpointHalt(c, it) } }
                                delay(250)
                                consecutiveErrors = 0
                            } else {
                                delay(70)
                            }
                        }
                    }
                    delay(25)
                }
            } catch (ce: CancellationException) {
                throw ce
            } finally {
                _isStreaming.value = false
            }
        }
    }

    private fun decodeBitmapSafe(jpegBytes: ByteArray): Bitmap? = try {
        BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
    } catch (oom: OutOfMemoryError) {
        Log.w(TAG, "OOM decoding liveview frame (${jpegBytes.size}B): ${oom.message}")
        null
    }

    suspend fun capturePhotoBytes(onLog: (String) -> Unit): Result<ByteArray> =
        withContext(Dispatchers.IO) {
            isCapturingPhoto = true
            objectAddedFlag = false
            try {
                runCatching {
                    if (connection == null) {
                        throw IllegalStateException("Kamera USB belum terhubung.")
                    }

                    if (isSonySdioActive) {
                        onLog("Memicu shutter Sony A7 (USB SDIO)...")
                        try {
                            ioMutex.withLock {
                                runCatching { sendControlCommand(PROP_SONY_SHUTTER_S2, 0x01) }
                                runCatching { sendControlCommand(PROP_SONY_SHUTTER_S1, 0x01) }
                                delay(60)

                                val s1Ok = runCatching {
                                    sendControlCommand(PROP_SONY_SHUTTER_S1, 0x02)
                                }.isSuccess
                                onLog(if (s1Ok) "AF S1 ditekan..." else "S1 dilewati (fokus manual?), lanjut S2...")
                                delay(350)

                                sendControlCommand(PROP_SONY_SHUTTER_S2, 0x02)
                                delay(220)
                            }
                        } finally {
                            ioMutex.withLock {
                                runCatching { sendControlCommand(PROP_SONY_SHUTTER_S2, 0x01) }
                                delay(40)
                                runCatching { sendControlCommand(PROP_SONY_SHUTTER_S1, 0x01) }
                            }
                        }

                        return@runCatching pollSonyCapturedObject(timeoutTotalMs = 20000L, onLog = onLog)
                    } else {
                        onLog("Memicu InitiateCapture PTP standar...")
                        val capResp = ioMutex.withLock {
                            sendCommandAndReceive(OP_INITIATE_CAPTURE, intArrayOf(0, 0), timeoutMs = 4000)
                        }
                        if (capResp.responseCode != RESP_OK) {
                            throw IllegalStateException(
                                "InitiateCapture ditolak (${formatResponseCode(capResp.responseCode)}). Aktifkan mode PC Remote di Sony A7."
                            )
                        }
                        delay(1200)
                        val handles = ioMutex.withLock {
                            sendCommandAndReceive(OP_GET_OBJECT_HANDLES, intArrayOf(-1, 0x3801, 0), timeoutMs = 5000)
                        }
                        val lastHandle = parseLastObjectHandle(handles.data)
                            ?: throw IllegalStateException("Foto baru tidak ditemukan di memori kamera.")
                        val obj = ioMutex.withLock {
                            sendCommandAndReceive(OP_GET_OBJECT, intArrayOf(lastHandle), timeoutMs = 15000)
                        }
                        if (obj.data.isEmpty()) {
                            throw IllegalStateException("Gagal membaca berkas JPEG via PTP.")
                        }
                        onLog("Foto asli diterima (${obj.data.size / 1024} KB).")
                        obj.data
                    }
                }
            } finally {
                isCapturingPhoto = false
            }
        }

    suspend fun downloadPendingPhysicalPhoto(onLog: (String) -> Unit): Result<ByteArray> =
        withContext(Dispatchers.IO) {
            isCapturingPhoto = true
            objectAddedFlag = false
            try {
                runCatching {
                    if (connection == null || !isSonySdioActive) {
                        throw IllegalStateException("Kamera Sony USB belum siap menerima foto.")
                    }
                    onLog("Mengambil foto asli dari tombol shutter fisik Sony A7...")
                    pollSonyCapturedObject(timeoutTotalMs = 15000L, onLog = onLog)
                }
            } finally {
                isCapturingPhoto = false
            }
        }

    private suspend fun pollSonyCapturedObject(
        timeoutTotalMs: Long,
        onLog: (String) -> Unit
    ): ByteArray {
        val startMs = SystemClock.elapsedRealtime()
        var lastInfoSize = 0L
        var lastRespCode = -1
        while (SystemClock.elapsedRealtime() - startMs < timeoutTotalMs) {
            val result = ioMutex.withLock {
                val info = runCatching {
                    sendCommandAndReceive(
                        OP_GET_OBJECT_INFO,
                        intArrayOf(HANDLE_SONY_CAPTURED),
                        timeoutMs = 1500
                    )
                }.getOrNull()

                if (info != null && info.responseCode == RESP_OK && info.data.size >= 12) {
                    val compressedSize = ByteBuffer.wrap(info.data, 8, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
                    lastInfoSize = compressedSize
                    if (compressedSize == 0L && !objectAddedFlag) {
                        return@withLock null
                    }
                }

                val resp = runCatching {
                    sendCommandAndReceive(
                        OP_GET_OBJECT,
                        intArrayOf(HANDLE_SONY_CAPTURED),
                        timeoutMs = 15000
                    )
                }.getOrNull()

                if (resp != null) {
                    lastRespCode = resp.responseCode
                    if (resp.responseCode == RESP_OK && resp.data.size > 4096) {
                        val startsWithJpeg = (resp.data[0].toInt() and 0xFF) == 0xFF &&
                            (resp.data[1].toInt() and 0xFF) == 0xD8
                        return@withLock if (startsWithJpeg) resp.data else (extractEmbeddedJpeg(resp.data) ?: resp.data)
                    }
                }
                null
            }

            if (result != null) {
                val mb = String.format(Locale.US, "%.2f", result.size / (1024f * 1024f))
                onLog("Foto asli penuh diterima dari Sony A7 ($mb MB).")
                return result
            }
            delay(220)
        }
        throw IllegalStateException(
            "Waktu tunggu habis mengambil foto dari Sony A7 (info=${lastInfoSize}B, kode=${formatResponseCode(lastRespCode)}). " +
                "Pastikan: Menu → PC Remote Settings → Still Img. Save Dest. = 'PC+Camera' atau 'PC Only', format = JPEG."
        )
    }

    private fun clearEndpointHalt(conn: UsbDeviceConnection, endpoint: UsbEndpoint) {
        runCatching {
            conn.controlTransfer(0x02, 0x01, 0x00, endpoint.address, null, 0, 500)
        }
    }

    private fun sendPtpDeviceReset(conn: UsbDeviceConnection, intf: UsbInterface) {
        runCatching {
            conn.controlTransfer(0x21, 0x66, 0x00, intf.id, null, 0, 1000)
        }
    }

    private fun drainStaleBulkIn(conn: UsbDeviceConnection, inEp: UsbEndpoint) {
        val junk = ByteArray(inEp.maxPacketSize.coerceAtLeast(512))
        repeat(4) {
            val n = runCatching { conn.bulkTransfer(inEp, junk, junk.size, 120) }.getOrDefault(-1)
            if (n <= 0) return
        }
    }

    private fun sendControlCommand(propCode: Int, value: Int) {
        val payload = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(value.toShort())
            .array()
        sendCommandWithData(OP_SONY_CONTROL_DEVICE, intArrayOf(propCode), payload)
    }

    private fun sendCommandWithData(opCode: Int, params: IntArray, dataPayload: ByteArray): PtpResult {
        val conn = connection ?: throw IllegalStateException("USB tidak terhubung")
        val out = epOut ?: throw IllegalStateException("Endpoint OUT null")
        val inEp = epIn ?: throw IllegalStateException("Endpoint IN null")

        val txId = transactionId++
        val cmdLen = 12 + params.size * 4
        val cmdBuf = ByteBuffer.allocate(cmdLen).order(ByteOrder.LITTLE_ENDIAN)
        cmdBuf.putInt(cmdLen)
        cmdBuf.putShort(TYPE_COMMAND.toShort())
        cmdBuf.putShort(opCode.toShort())
        cmdBuf.putInt(txId)
        params.forEach { cmdBuf.putInt(it) }
        val sentCmd = conn.bulkTransfer(out, cmdBuf.array(), cmdLen, 2500)
        if (sentCmd != cmdLen) {
            throw IllegalStateException("Gagal mengirim perintah 0x${opCode.toString(16).uppercase(Locale.US)} (sent=$sentCmd/$cmdLen)")
        }

        val dataLen = 12 + dataPayload.size
        val dataBuf = ByteBuffer.allocate(dataLen).order(ByteOrder.LITTLE_ENDIAN)
        dataBuf.putInt(dataLen)
        dataBuf.putShort(TYPE_DATA.toShort())
        dataBuf.putShort(opCode.toShort())
        dataBuf.putInt(txId)
        dataBuf.put(dataPayload)
        val sentData = conn.bulkTransfer(out, dataBuf.array(), dataLen, 2500)
        if (sentData != dataLen) {
            throw IllegalStateException("Gagal mengirim payload 0x${opCode.toString(16).uppercase(Locale.US)} (sent=$sentData/$dataLen)")
        }

        return readResponseContainer(conn, inEp, 2500).first
    }

    private fun sendCommandAndReceive(
        opCode: Int,
        params: IntArray,
        timeoutMs: Int = 2500,
        explicitTxId: Int? = null
    ): PtpResult {
        val conn = connection ?: throw IllegalStateException("USB tidak terhubung")
        val out = epOut ?: throw IllegalStateException("Endpoint OUT null")
        val inEp = epIn ?: throw IllegalStateException("Endpoint IN null")

        val txId = explicitTxId ?: transactionId++
        val cmdLen = 12 + params.size * 4
        val cmdBuf = ByteBuffer.allocate(cmdLen).order(ByteOrder.LITTLE_ENDIAN)
        cmdBuf.putInt(cmdLen)
        cmdBuf.putShort(TYPE_COMMAND.toShort())
        cmdBuf.putShort(opCode.toShort())
        cmdBuf.putInt(txId)
        params.forEach { cmdBuf.putInt(it) }

        val sent = conn.bulkTransfer(out, cmdBuf.array(), cmdLen, timeoutMs)
        if (sent != cmdLen) {
            throw IllegalStateException(
                "Gagal mengirim perintah PTP 0x${opCode.toString(16).uppercase(Locale.US)} (bulkTransfer=$sent/$cmdLen)"
            )
        }

        val dataOut = ByteArrayOutputStream()
        var containerCount = 0
        while (containerCount < 10) {
            containerCount++
            val (container, containerType) = readResponseContainer(conn, inEp, timeoutMs)
            when (containerType) {
                TYPE_DATA -> dataOut.write(container.data)
                TYPE_EVENT -> continue
                else -> return PtpResult(container.responseCode, dataOut.toByteArray())
            }
        }
        throw IllegalStateException("Melebihi batas kontainer PTP untuk 0x${opCode.toString(16).uppercase(Locale.US)}")
    }

    private fun readResponseContainer(
        conn: UsbDeviceConnection,
        inEp: UsbEndpoint,
        timeoutMs: Int
    ): Pair<PtpResult, Int> {
        val packetSize = inEp.maxPacketSize.coerceAtLeast(512)
        val firstBuf = ByteArray(maxOf(packetSize, 16 * 1024))

        var read = 0
        var zlpTries = 0
        while (zlpTries < 5) {
            read = conn.bulkTransfer(inEp, firstBuf, firstBuf.size, timeoutMs)
            if (read != 0) break
            zlpTries++
        }
        if (read < 12) {
            throw IllegalStateException("Respons PTP tidak lengkap ($read byte).")
        }

        val header = ByteBuffer.wrap(firstBuf, 0, 12).order(ByteOrder.LITTLE_ENDIAN)
        val totalLenUnsigned = header.int.toLong() and 0xFFFFFFFFL
        val type = header.short.toInt() and 0xFFFF
        val code = header.short.toInt() and 0xFFFF
        header.int // txId

        val isUnknownLength = totalLenUnsigned == 0xFFFFFFFFL
        val out = ByteArrayOutputStream(
            if (!isUnknownLength && totalLenUnsigned in 12L..(16L * 1024L * 1024L))
                (totalLenUnsigned - 12L).toInt()
            else 16 * 1024
        )
        val alreadyRead = (read - 12).coerceAtLeast(0)
        if (alreadyRead > 0) {
            val copyLen = if (isUnknownLength) alreadyRead
            else minOf(alreadyRead.toLong(), (totalLenUnsigned - 12L).coerceAtLeast(0L)).toInt()
            if (copyLen > 0) out.write(firstBuf, 12, copyLen)
        }

        val extraBuf = ByteArray(32 * 1024)
        if (isUnknownLength) {
            var lastRead = read
            while (lastRead == firstBuf.size || lastRead % packetSize == 0) {
                val n = conn.bulkTransfer(inEp, extraBuf, extraBuf.size, timeoutMs)
                if (n <= 0) break
                out.write(extraBuf, 0, n)
                lastRead = n
                if (out.size() > 24 * 1024 * 1024) break
            }
        } else {
            var remaining = totalLenUnsigned - read.toLong()
            while (remaining > 0L) {
                val toRead = minOf(extraBuf.size.toLong(), remaining).toInt()
                val n = conn.bulkTransfer(inEp, extraBuf, toRead, timeoutMs)
                if (n < 0) break
                if (n == 0) continue
                out.write(extraBuf, 0, n)
                remaining -= n.toLong()
            }
        }

        return PtpResult(code, out.toByteArray()) to type
    }

    private fun extractEmbeddedJpeg(data: ByteArray): ByteArray? {
        if (data.size < 16) return null
        if (data.size >= 8) {
            val hdr = ByteBuffer.wrap(data, 0, 8).order(ByteOrder.LITTLE_ENDIAN)
            val offset = hdr.int
            val size = hdr.int
            if (offset in 8 until data.size - 2 &&
                size in 16..(data.size - offset) &&
                (data[offset].toInt() and 0xFF) == 0xFF &&
                (data[offset + 1].toInt() and 0xFF) == 0xD8
            ) {
                return data.copyOfRange(offset, offset + size)
            }
        }
        var start = -1
        for (i in 0 until data.size - 1) {
            if ((data[i].toInt() and 0xFF) == 0xFF && (data[i + 1].toInt() and 0xFF) == 0xD8) {
                start = i
                break
            }
        }
        if (start < 0) return null
        var end = data.size
        for (i in data.size - 2 downTo start + 2) {
            if ((data[i].toInt() and 0xFF) == 0xFF && (data[i + 1].toInt() and 0xFF) == 0xD9) {
                end = i + 2
                break
            }
        }
        return data.copyOfRange(start, end)
    }

    private fun parseModelFromDeviceInfo(data: ByteArray): String? {
        if (data.size < 20) return null
        return runCatching {
            val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
            buf.position(8)
            skipPtpString(buf)
            buf.short
            skipPtpUInt16Array(buf)
            skipPtpUInt16Array(buf)
            skipPtpUInt16Array(buf)
            skipPtpUInt16Array(buf)
            skipPtpUInt16Array(buf)
            skipPtpString(buf)
            readPtpString(buf).takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private fun parseLastObjectHandle(data: ByteArray): Int? {
        if (data.size < 8) return null
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val count = buf.int
        if (count <= 0 || data.size < 4 + count * 4) return null
        buf.position(4 + (count - 1) * 4)
        return buf.int
    }

    private fun skipPtpUInt16Array(buf: ByteBuffer) {
        val count = buf.int
        buf.position(buf.position() + count * 2)
    }

    private fun skipPtpString(buf: ByteBuffer) {
        val numChars = buf.get().toInt() and 0xFF
        buf.position(buf.position() + numChars * 2)
    }

    private fun readPtpString(buf: ByteBuffer): String {
        val numChars = buf.get().toInt() and 0xFF
        if (numChars <= 1) return ""
        val sb = StringBuilder()
        repeat(numChars) {
            val ch = buf.short.toInt().toChar()
            if (ch != '\u0000') sb.append(ch)
        }
        return sb.toString().trim()
    }

    private fun formatResponseCode(code: Int): String {
        if (code < 0) return "timeout"
        val hex = "0x${code.toString(16).uppercase(Locale.US)}"
        val name = when (code) {
            RESP_OK -> "OK"
            RESP_OPERATION_NOT_SUPPORTED -> "OperationNotSupported"
            RESP_PARAMETER_NOT_SUPPORTED -> "ParameterNotSupported"
            RESP_INVALID_OBJECT_HANDLE -> "InvalidObjectHandle"
            RESP_STORE_NOT_AVAILABLE -> "StoreNotAvailable"
            RESP_ACCESS_DENIED -> "AccessDenied"
            RESP_DEVICE_BUSY -> "DeviceBusy"
            RESP_SESSION_ALREADY_OPEN -> "SessionAlreadyOpen"
            else -> null
        }
        return if (name != null) "$hex ($name)" else hex
    }

    suspend fun disconnect(onLog: (String) -> Unit) = withContext(Dispatchers.IO) {
        disconnectInternal()
        onLog("Koneksi USB PTP diputus.")
    }

    private fun disconnectInternal() {
        streamJob?.cancel()
        eventDrainJob?.cancel()
        streamJob = null
        eventDrainJob = null
        _isStreaming.value = false
        isSonySdioActive = false
        runCatching {
            if (connection != null) {
                runCatching { sendCommandAndReceive(OP_CLOSE_SESSION, intArrayOf(), timeoutMs = 400) }
                usbInterface?.let { connection?.releaseInterface(it) }
                connection?.close()
            }
        }
        connection = null
        usbInterface = null
        epOut = null
        epIn = null
        epInt = null
        activeDevice = null
        _liveFrame.value = null
    }

    private data class PtpResult(val responseCode: Int, val data: ByteArray)

    companion object {
        private const val TAG = "SonyUsbPtpController"
        const val SONY_VENDOR_ID = 0x054C
        const val PID_ILCE_7M4 = 0x0DA7

        private const val SDIO_VER_200 = 0x00C8
        private const val SDIO_VER_300 = 0x012C

        private const val TYPE_COMMAND = 1
        private const val TYPE_DATA = 2
        private const val TYPE_EVENT = 4

        private const val EVENT_OBJECT_ADDED = 0x4002
        private const val EVENT_SONY_OBJECT_ADDED = 0xC201

        private const val RESP_OK = 0x2001
        private const val RESP_OPERATION_NOT_SUPPORTED = 0x2005
        private const val RESP_PARAMETER_NOT_SUPPORTED = 0x2006
        private const val RESP_INVALID_OBJECT_HANDLE = 0x2009
        private const val RESP_STORE_NOT_AVAILABLE = 0x200B
        private const val RESP_ACCESS_DENIED = 0x200F
        private const val RESP_DEVICE_BUSY = 0x2019
        private const val RESP_SESSION_ALREADY_OPEN = 0x201E

        private const val OP_GET_DEVICE_INFO = 0x1001
        private const val OP_OPEN_SESSION = 0x1002
        private const val OP_CLOSE_SESSION = 0x1003
        private const val OP_GET_OBJECT_HANDLES = 0x1007
        private const val OP_GET_OBJECT_INFO = 0x1008
        private const val OP_GET_OBJECT = 0x1009
        private const val OP_INITIATE_CAPTURE = 0x100E

        private const val OP_SONY_SDIO_CONNECT = 0x9201
        private const val OP_SONY_GET_EXT_DEVICE_INFO = 0x9202
        private const val OP_SONY_CONTROL_DEVICE = 0x9207
        private const val OP_SONY_GET_ALL_EXT_DEVICE_INFO = 0x9209

        private const val PROP_SONY_SHUTTER_S1 = 0xD2C1
        private const val PROP_SONY_SHUTTER_S2 = 0xD2C2

        private const val HANDLE_SONY_CAPTURED = 0xFFFFC001.toInt()
        private const val HANDLE_SONY_LIVEVIEW = 0xFFFFC002.toInt()
    }
}
