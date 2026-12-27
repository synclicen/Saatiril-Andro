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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Sony USB-C (PC Remote / PTP) tether wrapper backed directly by the native
 * Kotlin [SonyUsbPtpController] (Aray2 architecture, hardened for ILCE-7M4).
 */
class SonyUsbPtp(private val context: Context) {

    companion object {
        private const val TAG = "SonyUsbPtp"
    }

    private val controller = SonyUsbPtpController(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale("id", "ID"))

    private val _connectionState = MutableStateFlow(SonyConnectionState.DISCONNECTED)
    val connectionState: StateFlow<SonyConnectionState> = _connectionState.asStateFlow()

    private val _liveFrame = MutableStateFlow<Bitmap?>(null)
    val liveviewFrame: StateFlow<Bitmap?> = _liveFrame.asStateFlow()

    private val _model = MutableStateFlow<String?>(null)
    val model: StateFlow<String?> = _model.asStateFlow()

    private val _diagnostics = MutableStateFlow("")
    val diagnostics: StateFlow<String> = _diagnostics.asStateFlow()

    private val _diagnosticLogs = MutableStateFlow<List<String>>(emptyList())
    val diagnosticLogs: StateFlow<List<String>> = _diagnosticLogs.asStateFlow()

    private val _liveStatus = MutableStateFlow("")
    val liveStatus: StateFlow<String> = _liveStatus.asStateFlow()

    private val _physicalShutterEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    val physicalShutterEvents: SharedFlow<Unit> = _physicalShutterEvents.asSharedFlow()

    private var frameRelayJob: Job? = null
    private var exposureRelayJob: Job? = null
    private var shutterRelayJob: Job? = null
    private var streamingWatchJob: Job? = null

    private val onLog: (String) -> Unit = { msg ->
        Log.i(TAG, "[SonyUSB] $msg")
        _diagnostics.value = msg
        val stamped = "[${timeFmt.format(Date())}] $msg"
        _diagnosticLogs.value = (listOf(stamped) + _diagnosticLogs.value).take(30)
        if (msg.contains("Live") || msg.contains("fps") || msg.contains("0x200F") || msg.contains("respons")) {
            _liveStatus.value = msg
        }
    }

    init {
        controller.registerReceiver(
            onPermission = { device, granted ->
                if (!granted) {
                    onLog("Izin USB ditolak oleh pengguna.")
                    _connectionState.value = SonyConnectionState.ERROR
                } else {
                    onLog("Izin USB diberikan untuk ${device.productName ?: "Kamera"}.")
                    scope.launch { connectUsbInternal(device) }
                }
            },
            onDetached = { device ->
                onLog("Perangkat USB dicabut: ${device.productName ?: device.deviceName}")
                if (_connectionState.value == SonyConnectionState.LIVEVIEW_ACTIVE ||
                    _connectionState.value == SonyConnectionState.CONNECTING
                ) {
                    scope.launch { disconnect() }
                }
            },
        )
    }

    fun requestConnect(preferredDevice: UsbDevice? = null) {
        val device = preferredDevice ?: findBestCameraDevice()
        if (device == null) {
            _connectionState.value = SonyConnectionState.ERROR
            onLog("USB: kamera Sony tidak terdeteksi. Colok kabel USB-C & set kamera ke PC Remote (USB).")
            return
        }
        if (!controller.hasPermission(device)) {
            _connectionState.value = SonyConnectionState.CONNECTING
            onLog("Meminta izin USB untuk ${device.productName ?: "kamera"}...")
            controller.requestPermission(device)
            return
        }
        scope.launch { connectUsbInternal(device) }
    }

    private suspend fun connectUsbInternal(device: UsbDevice) {
        stopRelays()
        _liveFrame.value = null
        _connectionState.value = SonyConnectionState.CONNECTING
        onLog("Membuka sesi PTP ${device.productName ?: "Sony A7"}...")

        val result = controller.openAndConnect(device, scope, onLog)
        result.fold(
            onSuccess = { info ->
                _model.value = info.modelName
                val streaming = controller.isStreaming.value
                _connectionState.value =
                    if (streaming) SonyConnectionState.LIVEVIEW_ACTIVE else SonyConnectionState.CONNECTING
                onLog("Terhubung: ${info.modelName} — menunggu frame Live View...")
                startUsbRelays()
            },
            onFailure = { error ->
                _connectionState.value = SonyConnectionState.ERROR
                onLog(error.message ?: "Gagal membuka koneksi USB PTP ke Sony.")
            }
        )
    }

    private fun startUsbRelays() {
        frameRelayJob = scope.launch {
            controller.liveFrame.collect { frame ->
                if (frame != null) {
                    _liveFrame.value = frame
                    if (_connectionState.value != SonyConnectionState.LIVEVIEW_ACTIVE) {
                        _connectionState.value = SonyConnectionState.LIVEVIEW_ACTIVE
                    }
                }
            }
        }
        exposureRelayJob = scope.launch {
            controller.exposure.collect { info ->
                _model.value = info.modelName
                if (info.liveViewHint.isNotBlank()) {
                    _liveStatus.value = info.liveViewHint
                }
            }
        }
        shutterRelayJob = scope.launch {
            controller.physicalShutterEvents.collect {
                _physicalShutterEvents.tryEmit(Unit)
            }
        }
        streamingWatchJob = scope.launch {
            controller.isStreaming.collect { streaming ->
                if (streaming && _liveFrame.value != null && _connectionState.value != SonyConnectionState.ERROR) {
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

    suspend fun capturePhotoBytes(): ByteArray? {
        val result = controller.capturePhotoBytes(onLog)
        result.exceptionOrNull()?.let { onLog("Capture gagal: ${it.message}") }
        return result.getOrNull()
    }

    suspend fun downloadPendingPhysicalPhoto(): ByteArray? {
        val result = controller.downloadPendingPhysicalPhoto(onLog)
        result.exceptionOrNull()?.let { onLog("Download foto gagal: ${it.message}") }
        return result.getOrNull()
    }

    fun restartLiveView() {
        onLog("Memuat ulang Live View Sony USB...")
        controller.restartLiveView(scope, onLog)
    }

    fun release() {
        stopRelays()
        controller.unregisterReceiver()
        scope.launch { disconnect() }
    }

    suspend fun disconnect() {
        stopRelays()
        controller.disconnect(onLog)
        _connectionState.value = SonyConnectionState.DISCONNECTED
        _liveFrame.value = null
        _model.value = null
    }

    fun findBestCameraDevice(): UsbDevice? = controller.findBestCameraDevice(null)

    fun hasGrantedCamera(): Boolean {
        val device = findBestCameraDevice() ?: return false
        return controller.hasPermission(device)
    }

    fun scanDevices(): List<UsbCameraDeviceInfo> {
        val found = controller.scanDevices()
        onLog(
            if (found.isEmpty())
                "USB: tidak ada kamera PTP terdeteksi — colok kabel & set mode PC Remote."
            else
                "USB: ${found.size} perangkat terdeteksi."
        )
        return found
    }
}
