package com.saatiril.andro.data

import android.app.Application
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.saatiril.andro.camera.Camera2Manager
import com.saatiril.andro.camera.DslrPhotoImporter
import com.saatiril.andro.camera.SonyCameraRemote
import com.saatiril.andro.camera.SonyConnectionState
import com.saatiril.andro.camera.SonyUsbPtp
import com.saatiril.andro.camera.UVCCameraManager
import com.saatiril.andro.server.ClientInfo
import com.saatiril.andro.server.SaatirilServer
import com.saatiril.andro.server.ServerService
import com.saatiril.andro.server.ServerStats
import com.saatiril.andro.util.ExcelImporter
import com.saatiril.andro.util.PhotoSaver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * ═════════════════════════════════════════════════════════════════════════
 * AdminViewModel — orchestrator for the Saatiril Android Admin app.
 * ═════════════════════════════════════════════════════════════════════════
 *
 * This is the Android equivalent of the Electron `main.ts` + the React
 * `main-app.tsx`/`project-setup.tsx`/`admin-dashboard.tsx` combined. It:
 *
 *  - Enforces the offline license ([LicenseManager]).
 *  - Manages the project list + current project ([ProjectStore]).
 *  - Drives project setup (name, mode, ratio, Excel import, output folder,
 *    session password).
 *  - Starts/stops the LAN Socket.io server ([SaatirilServer] via
 *    [ServerService] foreground service).
 *  - Handles incoming lan-messages: saves photos ([PhotoSaver]), updates the
 *    project DB, and responds to REQUEST_STATE / REQUEST_FRAME.
 *  - Exposes MC actions (callStudent / resetStudent / markStudentDone) which
 *    broadcast to operators via the server.
 *  - Drives top-level navigation (LICENSE → HUB → SETUP → MAIN).
 */
class AdminViewModel(application: Application) : AndroidViewModel(application) {

    companion object { private const val TAG = "AdminViewModel" }

    private val app = application
    private val gson = Gson()

    // ─── Sub-systems ────────────────────────────────────────────
    private val licenseManager = LicenseManager(application)
    private val projectStore = ProjectStore(application)
    val photoSaver = PhotoSaver(application)
    val driveBackupManager = com.saatiril.andro.backup.DriveBackupManager(application)
    val bleServerManager = com.saatiril.andro.ble.BLEServerManager(application)

    // ─── Navigation ─────────────────────────────────────────────
    enum class Screen { LOADING, LICENSE, ROLE_SELECT, HUB, SETUP, MAIN, GENERATOR, OPERATOR_CONNECT, OPERATOR_CAMERA, MC_CONNECT, MC_PANEL, MC_REMOTE, MC_MODE_SELECT, MC_REMOTE_SERVER }

    // Start with LOADING to prevent license screen flash
    private val _screen = MutableStateFlow(Screen.LOADING)
    val screen: StateFlow<Screen> = _screen.asStateFlow()

    init {
        // Start the Google Drive upload worker (processes queue in background)
        try {
            com.saatiril.andro.backup.DriveUploadWorker.getInstance(application)
        } catch (e: Exception) {
            android.util.Log.w(TAG, "Failed to start DriveUploadWorker: ${e.message}")
        }

        // Set initial screen AFTER ViewModel is fully constructed
        // This prevents the license screen flash on app launch
        _screen.value = if (com.saatiril.andro.BuildConfig.MC_ONLY) {
            Screen.MC_MODE_SELECT
        } else if (licenseManager.getStatus().active) {
            Screen.ROLE_SELECT
        } else {
            Screen.LICENSE
        }

        // AlphaBooth behavior: if a Sony/PTP camera is ALREADY attached when
        // the app starts (cable was plugged before launch / phone rebooted)
        // and its USB permission was already granted, connect immediately —
        // the operator sees live view without touching anything.
        // NOTE: posted via Handler (NOT viewModelScope.launch — that dispatches
        // on Main.immediate and would run DURING construction, before the
        // sonyUsbPtp property below is initialized).
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            runCatching {
                if (sonyUsbPtp.hasGrantedCamera()) {
                    Log.i(TAG, "Sony USB: camera already attached at startup — auto-connecting")
                    autoConnectSonyUsb()
                }
            }
        }
    }

    // ─── Camera managers (3-camera support: USB UVC + back + front) ───
    // Exposed so the AdminOperatorScreen can bind a TextureView and call
    // switchToCameraById(). These are the SAME hardened managers from the
    // android-operator APK (UVCCameraManager + Camera2Manager) — ported
    // verbatim so USB HDMI capture cards, front, and back cameras all work.
    val cameraUVCManager = UVCCameraManager(application)
    val camera2Manager = Camera2Manager(application)

    // ─── Sony WiFi Remote + DSLR Hot Folder ────────────────────────────
    // Sony WiFi: direct DSLR control via the Sony Camera Remote API over WiFi
    // (live view + shutter + photo download). No manufacturer app needed —
    // Saatiril becomes the camera controller. The camera must be in PC Remote
    // / Smart Remote mode and the device connected to the camera's WiFi.
    val sonyCameraRemote = SonyCameraRemote(application)
    private val _sonyWifiMode = MutableStateFlow(false)
    val sonyWifiMode: StateFlow<Boolean> = _sonyWifiMode.asStateFlow()
    /** Live view frames from the Sony camera — observe in the operator UI. */
    val sonyLiveviewFrame: StateFlow<android.graphics.Bitmap?> = sonyCameraRemote.liveviewFrame
    val sonyConnectionState: StateFlow<SonyConnectionState> = sonyCameraRemote.connectionState
    /** The phone's current WiFi IP — shows WHICH network the phone is on
     *  (192.168.x.x = router → wrong network for the camera; 10.0.0.x = the
     *  camera's own WiFi). Updated live by the auto-connect loop. */
    val sonyPhoneIp: StateFlow<String?> = sonyCameraRemote.phoneIp
    /** Live camera-discovery probes ("192.168.122.1:10010 ✓ …") — shown in the UI. */
    val sonyDiagnostics: StateFlow<String> = sonyCameraRemote.diagnostics
    /** Last message from the new-generation WebSocket — the ground truth of
     *  what the camera actually says (A7 IV era protocol). */
    val sonySoupLog: StateFlow<String?> = sonyCameraRemote.soupLog

    // ─── Sony USB (PC mode over the USB-C cable) ────────────────────────
    // The audited AlphaBooth recipe: the camera is tethered with a USB-C
    // cable in "PC Remote" mode and spoken to with Sony PTP-over-USB.
    // Live view = polled GetObject(0xFFFFC002); the shutter is driven with
    // the S1/S2 props; and the camera's PHYSICAL shutter button emits
    // ObjectAdded events on the interrupt endpoint → sonyUsbShutterEvents.
    // No WiFi needed — one cable does everything.
    val sonyUsbPtp = SonyUsbPtp(application)
    private val _sonyUsbMode = MutableStateFlow(false)
    val sonyUsbMode: StateFlow<Boolean> = _sonyUsbMode.asStateFlow()
    /** Live view frames over USB (same rendering path as the WiFi frames). */
    val sonyUsbLiveviewFrame: StateFlow<android.graphics.Bitmap?> = sonyUsbPtp.liveviewFrame
    val sonyUsbState: StateFlow<SonyConnectionState> = sonyUsbPtp.connectionState
    /** Camera model (e.g. ILCE-7M4) once the PTP session is open. */
    val sonyUsbModel: StateFlow<String?> = sonyUsbPtp.model
    /** Rolling diagnostics from the PTP layer (shown in the operator UI). */
    val sonyUsbDiagnostics: StateFlow<String> = sonyUsbPtp.diagnostics
    /** Timestamped rolling log entries from the Sony USB PTP controller. */
    val sonyUsbDiagnosticLogs: StateFlow<List<String>> = sonyUsbPtp.diagnosticLogs
    /** Last live-view status line ("Live 1616×1080 @ 25 fps" / response code hint) —
     *  shown ON the camera panel so a black live view is never mute. */
    val sonyUsbLiveStatus: StateFlow<String> = sonyUsbPtp.liveStatus
    /** Fires when the photographer presses the camera's own shutter button. */
    val sonyUsbShutterEvents: kotlinx.coroutines.flow.SharedFlow<Unit> = sonyUsbPtp.physicalShutterEvents

    // DSLR Hot Folder: import the ACTUAL DSLR photo from MediaStore (the camera
    // transferred it via its manufacturer app / WiFi / USB OTG) instead of a
    // live-view frame grab. True DSLR quality (24 MP).
    val dslrPhotoImporter = DslrPhotoImporter(application)
    private val _dslrHotFolderMode = MutableStateFlow(false)
    val dslrHotFolderMode: StateFlow<Boolean> = _dslrHotFolderMode.asStateFlow()

    /** Toggle Sony WiFi Remote — connect to the camera (startRecMode + live view).
     *  Auto-reconnect is handled inside [SonyCameraRemote]: it keeps retrying
     *  every 4 s while ON, so the operator can join the camera's WiFi
     *  (DIRECT-xxxx) AFTER toggling — Saatiril connects by itself. */
    fun toggleSonyWifi() {
        val turningOn = !_sonyWifiMode.value
        if (turningOn) {
            // One transport at a time — stop the USB tether first.
            _sonyUsbMode.value = false
            viewModelScope.launch { sonyUsbPtp.disconnect() }
        }
        _sonyWifiMode.value = turningOn
        Log.i(TAG, "Sony WiFi mode: ${if (turningOn) "ON — auto-connecting to camera" else "OFF"}")
        if (turningOn) {
            sonyCameraRemote.startAutoConnect()
        } else {
            sonyCameraRemote.stopAutoConnect()
        }
    }

    /** Toggle Sony USB (PC mode) — tether the camera with the USB-C cable.
     *  Requests USB permission if needed, then opens the PTP session, runs
     *  the Sony SDIO handshake and starts live view + physical-shutter
     *  detection. */
    fun toggleSonyUsb() {
        val turningOn = !_sonyUsbMode.value
        if (turningOn) {
            // One transport at a time — stop the WiFi auto-connect first.
            _sonyWifiMode.value = false
            sonyCameraRemote.stopAutoConnect()
            _sonyUsbMode.value = true
            Log.i(TAG, "Sony USB (PC mode): ON — requesting camera")
            sonyUsbPtp.requestConnect(null)
        } else {
            _sonyUsbMode.value = false
            Log.i(TAG, "Sony USB (PC mode): OFF")
            viewModelScope.launch { sonyUsbPtp.disconnect() }
        }
    }

    /** AlphaBooth 1:1 (audited: MainActivity.handleUsbIntent → refreshUsb() +
     *  connectUsb(null)): AUTO-activate the Sony USB tether the moment the
     *  USB-C cable is plugged in. No toggle press needed — the manifest's
     *  UsbAttachActivity routes the attach event to MainActivity, which
     *  calls this. Live view + physical shutter become active instantly
     *  ("langsung aktif ketika USB di colok", exactly like AlphaBooth).
     *
     *  If the plugged device is NOT a camera (flash drive / hub / etc.), this
     *  silently ignores it — other USB workflows (UVC capture card) are not
     *  hijacked. */
    fun autoConnectSonyUsb() {
        if (_sonyUsbMode.value) {
            // Already ON — the cable was probably re-seated; re-request so the
            // PTP layer reconnects if the previous session dropped.
            Log.i(TAG, "Sony USB (PC mode): already ON — ensuring connection")
            sonyUsbPtp.requestConnect(null)
            return
        }
        val device = sonyUsbPtp.findBestCameraDevice()
        if (device == null) {
            Log.i(TAG, "autoConnectSonyUsb: no Sony/PTP camera on the USB bus — ignoring")
            return
        }
        // One transport at a time — stop the WiFi auto-connect first.
        _sonyWifiMode.value = false
        sonyCameraRemote.stopAutoConnect()
        _sonyUsbMode.value = true
        Log.i(TAG, "Sony USB (PC mode): AUTO-ON — cable plugged in, connecting to " +
            "${device.productName ?: device.deviceName}")
        sonyUsbPtp.requestConnect(device)
    }

    /** AlphaBooth 1:1 refreshUsb(): rescan the USB bus on an attach event —
     *  updates both the Sony PTP diagnostics and the UVC camera list. */
    fun refreshUsbDevices() {
        sonyUsbPtp.scanDevices()
        refreshAvailableCameras()
    }

    /** Retry Sony USB live view polling + SDIO handshake without unplugging the cable. */
    fun retrySonyUsbLiveView() {
        Log.i(TAG, "Sony USB: retrying live view")
        sonyUsbPtp.restartLiveView()
    }

    /** Force a clean reconnect of the Sony USB PTP session. */
    fun reconnectSonyUsb() {
        _sonyWifiMode.value = false
        sonyCameraRemote.stopAutoConnect()
        _sonyUsbMode.value = true
        Log.i(TAG, "Sony USB: reconnecting PTP session")
        sonyUsbPtp.requestConnect(null)
    }

    /** Toggle DSLR Hot Folder (MediaStore import) mode. */
    fun toggleDslrHotFolder() {
        _dslrHotFolderMode.value = !_dslrHotFolderMode.value
        Log.i(TAG, "DSLR Hot Folder mode: ${if (_dslrHotFolderMode.value) "ON" else "OFF"}")
    }

    /** Combined list of (cameraId, displayName) from both managers. */
    private val _availableCameras = MutableStateFlow<List<Pair<String, String>>>(emptyList())
    val availableCameras: StateFlow<List<Pair<String, String>>> = _availableCameras.asStateFlow()

    /** "uvc" or "camera2" — which engine is currently active. */
    private val _activeCameraEngine = MutableStateFlow<String>("camera2")
    val activeCameraEngine: StateFlow<String> = _activeCameraEngine.asStateFlow()

    /** The current camera ID (from whichever engine is active). */
    val currentCameraId: StateFlow<String>
        get() = if (_activeCameraEngine.value == "camera2") camera2Manager.currentCameraIdFlow
                else cameraUVCManager.currentCameraIdFlow

    /** "uvc" / "builtin" / "none" — human-readable camera source label. */
    private val _cameraSource = MutableStateFlow<String>("builtin")
    val cameraSource: StateFlow<String> = _cameraSource.asStateFlow()

    /** Refresh the combined camera list from both managers. */
    fun refreshAvailableCameras() {
        val uvcList = cameraUVCManager.availableCameras.value
        val c2List = camera2Manager.availableCameras.value
        _availableCameras.value = uvcList + c2List
    }

    /** Switch to a specific camera by ID (handles both UVC and Camera2). */
    fun switchToCameraById(cameraId: String) {
        val c2Cameras = camera2Manager.availableCameras.value
        val isCamera2 = c2Cameras.any { it.first == cameraId }
        if (isCamera2) {
            Log.i(TAG, "switchToCameraById: Camera2 $cameraId")
            _activeCameraEngine.value = "camera2"
            try { cameraUVCManager.hidePreview() } catch (_: Exception) {}
            camera2Manager.openCamera(cameraId)
            _cameraSource.value = "builtin"
        } else {
            Log.i(TAG, "switchToCameraById: UVC $cameraId")
            _activeCameraEngine.value = "uvc"
            try { camera2Manager.closeCamera() } catch (_: Exception) {}
            cameraUVCManager.switchCamera(cameraId)
            _cameraSource.value = "uvc"
        }
    }

    /** Force rescan for USB cameras (user tapped "Pindai Ulang USB"). */
    fun forceRescanUsbCamera() {
        Log.i(TAG, "forceRescanUsbCamera")
        cameraUVCManager.forceRescan()
        refreshAvailableCameras()
    }

    /** Decoded frame bitmap (for overlay during capture). */
    private val _frameBitmap = MutableStateFlow<android.graphics.Bitmap?>(null)
    val frameBitmap: StateFlow<android.graphics.Bitmap?> = _frameBitmap.asStateFlow()

    /** Decode the current frame data URL into a Bitmap (for capture overlay). */
    fun decodeFrameBitmap() {
        val dataUrl = _project.value?.config?.frame ?: return
        if (dataUrl.isBlank() || dataUrl == "__FRAME_SAVED__") return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val pure = if (dataUrl.contains(",")) dataUrl.substringAfter(",") else dataUrl
                val bytes = Base64.decode(pure, Base64.DEFAULT)
                // Recycle the previous frame bitmap to avoid the small leak
                // that compounds when the admin swaps frames mid-ceremony.
                val old = _frameBitmap.value
                _frameBitmap.value = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                old?.recycle()
                Log.i(TAG, "Frame bitmap decoded: ${_frameBitmap.value?.width}x${_frameBitmap.value?.height}")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to decode frame bitmap: ${e.message}", e)
            }
        }
    }

    // ─── License ────────────────────────────────────────────────
    private val _licenseStatus = MutableStateFlow(licenseManager.getStatus())
    val licenseStatus: StateFlow<LicenseStatus> = _licenseStatus.asStateFlow()

    fun activateLicense(code: String): Boolean {
        val ok = licenseManager.activate(code.trim())
        if (ok) {
            _licenseStatus.value = licenseManager.getStatus()
            _screen.value = Screen.ROLE_SELECT
        }
        return ok
    }

    fun deactivateLicense() {
        licenseManager.deactivate()
        _licenseStatus.value = licenseManager.getStatus()
        _screen.value = Screen.ROLE_SELECT
    }

    /** User chose Admin role — go to HUB (or LICENSE if no license). */
    fun selectAdminRole() {
        _screen.value = if (licenseManager.getStatus().active) Screen.HUB else Screen.LICENSE
    }

    /** User chose Operator role — go to OPERATOR_CONNECT (no license needed). */
    fun selectOperatorRole() {
        _screen.value = Screen.OPERATOR_CONNECT
    }

    /** User chose MC role — go to MC_CONNECT (no license needed). */
    fun selectMcRole() {
        _screen.value = Screen.MC_CONNECT
    }

    /** User chose MC Remote (BLE) role — go to MC_REMOTE (no license needed). */
    fun selectMcRemoteRole() {
        _screen.value = Screen.MC_REMOTE
    }

    /** User chose MC Remote Server (BLE Server for Electron) — go to MC_REMOTE_SERVER. */
    fun selectMcRemoteServerRole() {
        _screen.value = Screen.MC_REMOTE_SERVER
    }

    /** Go back to role selection from operator/MC screens. */
    fun backToRoleSelect() {
        // MC-only APK: return to mode selector (BLE or WiFi)
        _screen.value = if (com.saatiril.andro.BuildConfig.MC_ONLY) Screen.MC_MODE_SELECT else Screen.ROLE_SELECT
    }

    /** Operator connected — go to OPERATOR_CAMERA. */
    fun operatorConnected() {
        _screen.value = Screen.OPERATOR_CAMERA
    }

    /** Operator disconnected — go back to OPERATOR_CONNECT. */
    fun operatorDisconnected() {
        _screen.value = Screen.OPERATOR_CONNECT
    }

    /** MC connected — go to MC_PANEL. */
    fun mcConnected() {
        _screen.value = Screen.MC_PANEL
    }

    /** MC disconnected — go back to MC_CONNECT. */
    fun mcDisconnected() {
        _screen.value = Screen.MC_CONNECT
    }

    /** Open the developer license-code generator screen. */
    fun openGenerator() { _screen.value = Screen.GENERATOR }

    /** Close the generator — return to role selection. */
    fun closeGenerator() {
        _screen.value = Screen.ROLE_SELECT
    }

    /**
     * Generate a 30-day license code for a customer's Machine ID, authorized
     * by the developer Admin Key. Returns the full [LicenseManager.GenerateResult]
     * (code + expiry + display fields) or null on invalid input / wrong admin key.
     */
    fun generateLicenseCode(machineId: String, adminKey: String): LicenseManager.GenerateResult? {
        return licenseManager.generateLicenseFull(machineId.trim(), adminKey.trim())
    }

    // ─── Saved projects (Hub) ───────────────────────────────────
    private val _savedProjects = MutableStateFlow<List<Project>>(emptyList())
    val savedProjects: StateFlow<List<Project>> = _savedProjects.asStateFlow()

    fun refreshProjects() {
        _savedProjects.value = projectStore.list()
    }

    fun deleteProject(id: String) {
        projectStore.delete(id)
        refreshProjects()
    }

    fun openHub() { refreshProjects(); _screen.value = Screen.HUB }

    // ─── Project Setup state ────────────────────────────────────
    private val _setupName = MutableStateFlow("Wisuda " + android.text.format.DateFormat.format("yyyy", System.currentTimeMillis()))
    val setupName: StateFlow<String> = _setupName.asStateFlow()
    fun setSetupName(v: String) { _setupName.value = v }

    private val _setupMode = MutableStateFlow(CameraModes.SINGLE)
    val setupMode: StateFlow<String> = _setupMode.asStateFlow()
    fun setSetupMode(v: String) {
        _setupMode.value = v
        // When switching modes, re-merge the channel data so the combined
        // list reflects the new mode (dual uses both channels, others use only ch0).
        refreshCombinedStudents()
    }

    private val _setupRatio = MutableStateFlow("4:3")
    val setupRatio: StateFlow<String> = _setupRatio.asStateFlow()
    fun setSetupRatio(v: String) { _setupRatio.value = v }

    private val _setupPreset = MutableStateFlow("original")
    val setupPreset: StateFlow<String> = _setupPreset.asStateFlow()
    fun setSetupPreset(v: String) { _setupPreset.value = v }

    // Drive backup folder for the project being set up. Restored from saved
    // project on editProject so the connection persists across close/reopen.
    private val _setupDriveFolder = MutableStateFlow<String?>(null)
    val setupDriveFolder: StateFlow<String?> = _setupDriveFolder.asStateFlow()
    fun setSetupDriveFolder(v: String?) { _setupDriveFolder.value = v }

    private val _setupPassword = MutableStateFlow<String?>(null)
    val setupPassword: StateFlow<String?> = _setupPassword.asStateFlow()
    fun setSetupPassword(v: String?) { _setupPassword.value = v?.takeIf { it.isNotBlank() } }

    private val _setupStudents = MutableStateFlow<List<Student>>(emptyList())
    val setupStudents: StateFlow<List<Student>> = _setupStudents.asStateFlow()

    // ─── Dual-channel Excel uploads (matches Electron's excelData[2]) ───
    // For mode "dual", the admin uploads 2 separate Excel files: one for
    // JALUR KIRI (channel 1) and one for JALUR KANAN (channel 2). Each
    // student is tagged with assignedChannel so the operator panel can
    // filter by channel. For single/photoshoot modes, only channel 0 is used.
    private val _setupChannel0Students = MutableStateFlow<List<Student>>(emptyList())
    val setupChannel0Students: StateFlow<List<Student>> = _setupChannel0Students.asStateFlow()
    private val _setupChannel0FileName = MutableStateFlow<String>("")
    val setupChannel0FileName: StateFlow<String> = _setupChannel0FileName.asStateFlow()

    private val _setupChannel1Students = MutableStateFlow<List<Student>>(emptyList())
    val setupChannel1Students: StateFlow<List<Student>> = _setupChannel1Students.asStateFlow()
    private val _setupChannel1FileName = MutableStateFlow<String>("")
    val setupChannel1FileName: StateFlow<String> = _setupChannel1FileName.asStateFlow()

    private val _importingChannel = MutableStateFlow<Int?>(null)
    val importingChannel: StateFlow<Int?> = _importingChannel.asStateFlow()

    /** Import students from an Excel/CSV file into the given channel (0 or 1). */
    fun importExcelChannel(uri: Uri, channel: Int) {
        _importingChannel.value = channel
        viewModelScope.launch {
            try {
                val students = withContext(Dispatchers.IO) { ExcelImporter.import(app, uri) }
                if (channel == 0) {
                    _setupChannel0Students.value = students
                    _setupChannel0FileName.value = uri.lastPathSegment?.substringAfterLast('/') ?: "file.xlsx"
                } else {
                    _setupChannel1Students.value = students
                    _setupChannel1FileName.value = uri.lastPathSegment?.substringAfterLast('/') ?: "file.xlsx"
                }
                // Refresh the combined list (with assignedChannel tags)
                refreshCombinedStudents()
            } catch (e: Exception) {
                Log.e(TAG, "Excel import channel $channel failed", e)
            } finally {
                _importingChannel.value = null
            }
        }
    }

    /** Clear the Excel data for a specific channel. */
    fun clearChannelExcel(channel: Int) {
        if (channel == 0) {
            _setupChannel0Students.value = emptyList()
            _setupChannel0FileName.value = ""
        } else {
            _setupChannel1Students.value = emptyList()
            _setupChannel1FileName.value = ""
        }
        refreshCombinedStudents()
    }

    /** Merge both channels' students into _setupStudents, tagging each with assignedChannel. */
    private fun refreshCombinedStudents() {
        val mode = _setupMode.value
        val combined = mutableListOf<Student>()
        if (CameraModes.isDualMode(mode) && mode != CameraModes.DUAL_PHOTOSHOOT) {
            // dual: channel 0 → assignedChannel=1, channel 1 → assignedChannel=2
            combined.addAll(_setupChannel0Students.value.map { it.copy(assignedChannel = 1) })
            combined.addAll(_setupChannel1Students.value.map { it.copy(assignedChannel = 2) })
        } else {
            // single / single-photoshoot / dual-photoshoot: only channel 0, all assignedChannel=1
            combined.addAll(_setupChannel0Students.value.map { it.copy(assignedChannel = 1) })
        }
        _setupStudents.value = combined
    }

    private val _setupOutputFolderUri = MutableStateFlow<String?>(photoSaver.getOutputFolder()?.toString())
    val setupOutputFolderUri: StateFlow<String?> = _setupOutputFolderUri.asStateFlow()

    // ─── Frame overlay (PNG, base64 data URL) ──────────────────
    private val _setupFrame = MutableStateFlow<String?>(null)
    val setupFrame: StateFlow<String?> = _setupFrame.asStateFlow()

    private val _setupFrameFileName = MutableStateFlow<String>("")
    val setupFrameFileName: StateFlow<String> = _setupFrameFileName.asStateFlow()

    /** Set/clear the frame overlay (base64 data URL of a PNG file). */
    fun setSetupFrame(dataUrl: String?, fileName: String = "") {
        _setupFrame.value = dataUrl
        _setupFrameFileName.value = fileName
    }

    private val _importStatus = MutableStateFlow<String?>(null)
    val importStatus: StateFlow<String?> = _importStatus.asStateFlow()

    /** Begin a new project (resets setup state). */
    fun startNewProjectSetup() {
        _setupName.value = "Wisuda " + android.text.format.DateFormat.format("yyyy", System.currentTimeMillis())
        _setupMode.value = CameraModes.SINGLE
        _setupRatio.value = "4:3"
        _setupPreset.value = "original"
        _setupPassword.value = null
        _setupStudents.value = emptyList()
        _setupChannel0Students.value = emptyList()
        _setupChannel0FileName.value = ""
        _setupChannel1Students.value = emptyList()
        _setupChannel1FileName.value = ""
        _setupFrame.value = null
        _setupFrameFileName.value = ""
        _importStatus.value = null
        _editingProjectId.value = null
        _screen.value = Screen.SETUP
    }

    /** Edit an existing saved project (resume). */
    fun editProject(id: String) {
        val p = projectStore.load(id) ?: return
        _editingProjectId.value = p.id
        _setupName.value = p.name
        _setupMode.value = p.config.mode
        _setupRatio.value = p.config.ratio
        _setupPreset.value = p.config.preset
        // ISSUE 2 fix: restore driveFolder so the Google Drive backup
        // connection persists across project close/reopen. Previously
        // driveFolder was NOT restored here → createAndStartProject created
        // a new config with driveFolder=null → backup connection lost.
        _setupDriveFolder.value = p.config.driveFolder
        _setupPassword.value = p.config.sessionPassword?.takeIf { it != "__PASSWORD_SET__" }
        _setupStudents.value = p.database
        // Restore per-channel data (split the database back into channels)
        _setupChannel0Students.value = p.database.filter { it.assignedChannel == 1 }
        _setupChannel0FileName.value = if (_setupChannel0Students.value.isNotEmpty()) "channel1.xlsx" else ""
        _setupChannel1Students.value = p.database.filter { it.assignedChannel == 2 }
        _setupChannel1FileName.value = if (_setupChannel1Students.value.isNotEmpty()) "channel2.xlsx" else ""
        // Restore frame (if it was saved as a real data URL, not the stripped sentinel)
        val savedFrame = p.config.frame
        if (savedFrame != null && savedFrame != "__FRAME_SAVED__" && savedFrame.startsWith("data:image/")) {
            _setupFrame.value = savedFrame
            _setupFrameFileName.value = "frame.png"
        } else {
            _setupFrame.value = null
            _setupFrameFileName.value = ""
        }
        _importStatus.value = "${p.database.size} mahasiswa dimuat"
        _screen.value = Screen.SETUP
    }
    private val _editingProjectId = MutableStateFlow<String?>(null)

    /** Import students from an Excel (.xlsx) or CSV file at the given Uri. */
    fun importExcel(uri: Uri) {
        _importStatus.value = "Mengimpor…"
        viewModelScope.launch {
            try {
                val students = withContext(Dispatchers.IO) { ExcelImporter.import(app, uri) }
                _setupStudents.value = students
                _importStatus.value = "Berhasil: ${students.size} mahasiswa"
            } catch (e: Exception) {
                Log.e(TAG, "Excel import failed", e)
                _importStatus.value = "Gagal impor: ${e.message}"
            }
        }
    }

    /** Set the SAF output folder (from ACTION_OPEN_DOCUMENT_TREE). */
    fun pickOutputFolder(treeUri: Uri) {
        photoSaver.setOutputFolder(treeUri)
        _setupOutputFolderUri.value = treeUri.toString()
    }

    // ─── Current (running) project ──────────────────────────────
    private val _project = MutableStateFlow<Project?>(null)
    val project: StateFlow<Project?> = _project.asStateFlow()

    // BUG #2 fix: serialize all read-modify-write mutations of _project.value.
    // Multiple lan-message handlers (handlePhotosSaved, handleMcCall,
    // handleStudentDone, handleStudentReset) plus UI actions (callStudent,
    // resetStudent, markStudentDone, handleLocalCapture, …) all do
    // `_project.value = _project.value.copy(...)` — without serialization,
    // two concurrent updates race and one update is silently lost.
    private val projectMutex = Mutex()

    // BUG #9 fix: app-scoped CoroutineScope so persistProject() survives
    // ViewModel clear (the ViewModel is destroyed when the user leaves the
    // Admin screen mid-ceremony, but the foreground ServerService keeps the
    // process alive — we still want the final project state on disk).
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Startup error message (shown on the Setup screen if the server fails to start). */
    private val _startupError = MutableStateFlow<String?>(null)
    val startupError: StateFlow<String?> = _startupError.asStateFlow()

    /** True while the server is starting (disables the Start button). */
    private val _starting = MutableStateFlow(false)
    val starting: StateFlow<Boolean> = _starting.asStateFlow()

    /**
     * Create the project from setup state, persist it, start the server, and
     * move to MAIN. This is the "Start" button on the Setup screen.
     *
     * Wrapped in comprehensive error handling: if the foreground service or the
     * ktor server fails to start, the error is surfaced to the user via
     * [startupError] instead of crashing the app.
     */
    fun createAndStartProject() {
        if (_starting.value) return  // prevent double-tap
        Log.i(TAG, "createAndStartProject called — starting server initialization")
        _starting.value = true
        _startupError.value = null

        viewModelScope.launch {
            try {
                val name = _setupName.value.trim().ifEmpty { "Proyek Wisuda" }
                Log.i(TAG, "Project: name='$name', students=${_setupStudents.value.size}, mode=${_setupMode.value}")
                val students = _setupStudents.value
                val password = _setupPassword.value

                val projectId = _editingProjectId.value ?: java.util.UUID.randomUUID().toString()

                // Create project subfolder inside the admin's chosen output folder.
                // Matches Electron: targetFolder = root/sanitized_project_name
                // Electron uses fs.mkdirSync(targetFolder, {recursive:true}) + path.join.
                // Android SAF: create a sub-document (folder) inside the tree URI.
                val rootFolderUri = _setupOutputFolderUri.value ?: ""
                val sanitizedName = name.replace(Regex("[^a-zA-Z0-9_\\-\\s]"), "").replace(Regex("\\s+"), "_")
                if (rootFolderUri.isNotEmpty()) {
                    try {
                        val treeUri = android.net.Uri.parse(rootFolderUri)
                        val subfolderUri = photoSaver.createSubfolder(treeUri, sanitizedName)
                        if (subfolderUri != null) {
                            // Update the output folder to the subfolder — photos go here
                            photoSaver.setOutputFolder(subfolderUri)
                            _setupOutputFolderUri.value = subfolderUri.toString()
                            Log.i(TAG, "Project subfolder created: $sanitizedName → $subfolderUri")
                        } else {
                            Log.w(TAG, "Failed to create subfolder '$sanitizedName' — using root folder")
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Error creating project subfolder: ${e.message}", e)
                    }
                }

                val project = Project(
                    id = projectId,
                    name = name,
                    config = ProjectConfig(
                        mode = _setupMode.value,
                        ratio = _setupRatio.value,
                        preset = _setupPreset.value,
                        targetFolder = _setupOutputFolderUri.value ?: "",
                        frame = _setupFrame.value,
                        sessionPassword = password,
                        localFolder = sanitizedName,
                        // ISSUE 2 fix: restore driveFolder from setup state so
                        // the Google Drive backup connection persists across
                        // project close/reopen. The setup state is restored in
                        // editProject from the saved project's config.
                        driveFolder = _setupDriveFolder.value
                    ),
                    database = students,
                    photoHistory = emptyList(),
                    captureVersions = emptyMap()
                )

                persistProject(project)
                _project.value = project
                // Update Drive backup with the current project name so photos
                // are uploaded to a project subfolder (mirrors local structure).
                driveBackupManager.setCurrentProjectName(project.name)
                refreshProjects()

                // Wire the lan-message handler BEFORE starting the server.
                SaatirilServer.onLanMessage = ::onLanMessage
                SaatirilServer.setSessionPasswordHash(password?.let { sha256(it) })

                // Start the foreground service first (keeps the process alive).
                // This calls startForegroundService() which is async — the service's
                // onStartCommand runs on the main thread shortly after.
                withContext(Dispatchers.IO) {
                    try {
                        Log.i(TAG, "Starting foreground service...")
                        ServerService.start(app)
                        Log.i(TAG, "Foreground service start requested")
                    } catch (e: Exception) {
                        Log.e(TAG, "Foreground service start failed (non-fatal): ${e.message}", e)
                        // Non-fatal — the ktor server can still run while app is in foreground.
                    }

                    // Start the ktor server (singleton). This is the call most likely
                    // to throw if there's a port conflict or a ktor init error.
                    try {
                        Log.i(TAG, "Starting ktor SaatirilServer...")
                        SaatirilServer.start(app)
                        Log.i(TAG, "SaatirilServer started successfully on port ${SaatirilServer.port.value}")
                    } catch (e: Exception) {
                        Log.e(TAG, "SaatirilServer.start FAILED", e)
                        throw e
                    }
                }

                // Verify server is actually running before navigating
                if (!SaatirilServer.running.value) {
                    Log.e(TAG, "Server reported not running after start() returned")
                    throw RuntimeException("Server tidak berhasil dimulai (running=false)")
                }

                Log.i(TAG, "Project created successfully — navigating to MAIN")
                _screen.value = Screen.MAIN
                // Pre-decode the frame overlay bitmap for use during capture.
                decodeFrameBitmap()

                // Start BLE server for MC Remote (no WiFi needed for MC trigger)
                startBLEServer()
            } catch (e: Exception) {
                Log.e(TAG, "createAndStartProject FAILED", e)
                _startupError.value = "Gagal memulai server: ${e.message ?: e.javaClass.simpleName}"
                // Clean up partial state
                // #8: SaatirilServer.stop() blocks for seconds — run it off the
                // main thread (ANR) while the error is surfaced to the user.
                viewModelScope.launch(Dispatchers.IO) {
                    try { SaatirilServer.stop() } catch (_: Exception) {}
                }
                try { ServerService.stop(app) } catch (_: Exception) {}
                SaatirilServer.onLanMessage = null
            } finally {
                _starting.value = false
            }
        }
    }

    /**
     * Export the student database to an Excel .xls file in the output folder.
     * Uses HTML-table format with .xls extension — Excel and Google Sheets
     * open this natively with styled headers and colored status cells.
     * No Apache POI needed (POI uses invoke-polymorphic-method-handle which
     * Android D8/R8 cannot dex).
     * Columns: No, NIM, Nama, Status, Channel — matches Electron exportToExcel.
     */
    fun exportToExcel(): String? {
        val proj = _project.value ?: return null
        val timeStamp = android.text.format.DateFormat.format("yyyyMMdd_HHmmss", System.currentTimeMillis()).toString()
        val filename = "Daftar_Peserta_${proj.name.replace(" ", "_")}_$timeStamp.xls"
        return try {
            val sb = StringBuilder()
            sb.append("<html xmlns:o=\"urn:schemas-microsoft-com:office:office\" xmlns:x=\"urn:schemas-microsoft-com:office:excel\" xmlns=\"http://www.w3.org/TR/REC-html40\">")
            sb.append("<head><meta charset=\"UTF-8\"><!--[if gte mso 9]><xml><x:ExcelWorkbook><x:ExcelWorksheets><x:ExcelWorksheet><x:Name>Peserta</x:Name><x:WorksheetOptions><x:DisplayGridlines/></x:WorksheetOptions></x:ExcelWorksheet></x:ExcelWorksheets></x:ExcelWorkbook></xml><![endif]--></head>")
            sb.append("<body><table border=\"1\">")
            // Header row with styling
            sb.append("<tr style=\"background-color:#1a0b2e;color:#d4af37;font-weight:bold;\">")
            for (h in arrayOf("No", "NIM", "Nama", "Status", "Channel")) {
                sb.append("<td>").append(h).append("</td>")
            }
            sb.append("</tr>")
            // Data rows
            proj.database.forEachIndexed { i, s ->
                val statusLabel = when {
                    s.status == "pending" -> "Menunggu"
                    s.status == "sent" -> "Dikirim"
                    s.status == "done" -> "Selesai"
                    isActiveStatus(s.status) -> "Aktif Ch.${getActiveChannel(s.status) ?: "?"}"
                    else -> s.status
                }
                val rowColor = when {
                    s.status == "done" -> "#22c55e"
                    s.status == "sent" -> "#06b6d4"
                    isActiveStatus(s.status) -> "#d4af37"
                    else -> "#ffffff"
                }
                sb.append("<tr>")
                sb.append("<td>").append(i + 1).append("</td>")
                sb.append("<td style=\"mso-number-format:'\\@';\">").append(escapeXml(s.nim)).append("</td>")
                sb.append("<td>").append(escapeXml(s.nama)).append("</td>")
                sb.append("<td style=\"color:$rowColor;font-weight:bold;\">").append(statusLabel).append("</td>")
                sb.append("<td>").append(s.assignedChannel).append("</td>")
                sb.append("</tr>")
            }
            sb.append("</table></body></html>")
            val uri = photoSaver.saveTextFile(sb.toString(), filename, "application/vnd.ms-excel")
            Log.i(TAG, "Excel exported: $filename (${proj.database.size} rows)")
            filename
        } catch (e: Exception) {
            Log.e(TAG, "Excel export failed: ${e.message}", e)
            null
        }
    }

    private fun escapeXml(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    /** Legacy CSV export — kept for fallback. */
    fun exportToCsv(): String? {
        val proj = _project.value ?: return null
        val timeStamp = android.text.format.DateFormat.format("yyyyMMdd_HHmmss", System.currentTimeMillis()).toString()
        val filename = "Daftar_Peserta_${proj.name.replace(" ", "_")}_$timeStamp.csv"
        val sb = StringBuilder()
        sb.append("No,NIM,Nama,Status,Channel\n")
        proj.database.forEachIndexed { i, s ->
            val statusLabel = when {
                s.status == "pending" -> "Menunggu"
                s.status == "sent" -> "Dikirim"
                s.status == "done" -> "Selesai"
                isActiveStatus(s.status) -> "Aktif Ch.${getActiveChannel(s.status) ?: "?"}"
                else -> s.status
            }
            sb.append("${i + 1},\"${s.nim}\",\"${s.nama}\",\"$statusLabel\",${s.assignedChannel}\n")
        }
        return try {
            photoSaver.saveTextFile(sb.toString(), filename, "text/csv")
            filename
        } catch (e: Exception) { null }
    }

    /** Stop the server and return to the Hub. */
    fun stopServer() {
        // #8: SaatirilServer.stop() blocks the calling thread for ~4.5s
        // (broadcast flush + engine stop) — never on the main thread (ANR).
        // The UI flips immediately; teardown runs on Dispatchers.IO.
        _project.value = null
        _screen.value = Screen.HUB
        // Clear the Drive backup project name so no new uploads go to the
        // previous project's subfolder.
        driveBackupManager.setCurrentProjectName(null)
        SaatirilServer.onLanMessage = null
        SaatirilServer.onBleTrigger = null
        viewModelScope.launch(Dispatchers.IO) {
            try { SaatirilServer.stop() } catch (e: Exception) { Log.e(TAG, "stop error: ${e.message}", e) }
            try { ServerService.stop(app) } catch (_: Exception) {}
            stopBLEServer()
            refreshProjects()
        }
    }

    // ─── BLE Server for MC Remote ─────────────────────────────
    /** Start BLE GATT server for MC Remote trigger. */
    /**
     * Retry BLE advertising after the BLUETOOTH_ADVERTISE permission is granted.
     * Called by MainScaffold's permission-request callback. At project-start
     * time, startBLEServer ran but advertising FAILED silently because the
     * permission was missing (Android 12+) — the MC remote couldn't find the
     * admin during scan. After the user grants the permission, this restarts
     * the advertising so the MC remote can discover + connect.
     */
    fun retryBleAdvertising() {
        if (bleServerManager.isRunning()) {
            bleServerManager.restartAdvertising()
        } else {
            startBLEServer()
        }
    }

    private fun startBLEServer() {
        try {
            val proj = _project.value ?: return

            // Set up trigger callback
            bleServerManager.onTriggerReceived = { action, studentId ->
                handleBLETrigger(action, studentId)
            }
            // #5: also accept triggers forwarded over HTTP by the Electron
            // admin's embedded /admin-ble page (POST /api/ble-trigger on
            // this server) — same handler as native BLE triggers.
            SaatirilServer.onBleTrigger = { action, studentId ->
                handleBLETrigger(action, studentId)
            }

            // Re-push queue data + next student when an MC connects (the data was
            // pushed at project-start before the MC connected → notify was a no-op).
            bleServerManager.onClientConnected = {
                pushBLEQueueData()
                pushBLENextStudent()
            }

            // Send initial project info
            bleServerManager.updateProjectInfo(
                projectName = proj.name,
                mode = proj.config.mode,
                ratio = proj.config.ratio
            )

            // Start BLE server
            bleServerManager.start()

            // Send initial queue data
            pushBLEQueueData()
            pushBLENextStudent()
            bleServerManager.updateStatus(com.saatiril.andro.ble.BLEProtocol.Phase.STANDBY)

            Log.i(TAG, "BLE Server started for MC Remote")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to start BLE server: ${e.message}")
        }
    }

    /** Stop BLE GATT server. */
    private fun stopBLEServer() {
        try {
            bleServerManager.stop()
            bleServerManager.onTriggerReceived = null
            SaatirilServer.onBleTrigger = null
            Log.i(TAG, "BLE Server stopped")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to stop BLE server: ${e.message}")
        }
    }

    /** Handle trigger from MC Remote (via BLE). */
    private fun handleBLETrigger(action: String, studentId: String?) {
        // BUG #2 fix: wrap the entire action in a single coroutine so the
        // final pushBLEQueueData / pushBLENextStudent observe the updated
        // state. Previously callStudent / resetStudent did their own (now
        // async) RMW launches and the synchronous pushBLE* at the end read
        // stale state — the MC's queue list flickered back to the pre-action
        // state for one frame.
        viewModelScope.launch {
            val myChannel = 1 // Admin is always channel 1 in combined mode

            when (action) {
                com.saatiril.andro.ble.BLEProtocol.Action.PANGGIL -> {
                    val nextPending = _project.value?.database?.firstOrNull { it.status == "pending" }
                    if (nextPending != null) {
                        applyCallStudent(nextPending, myChannel)
                    }
                }
                com.saatiril.andro.ble.BLEProtocol.Action.NEXT -> {
                    val proj = _project.value
                    if (proj != null) {
                        val active = proj.database.firstOrNull { isActiveStatus(it.status) }
                        if (active != null) {
                            applyResetStudent(active.id, myChannel)
                            val nextPending = _project.value?.database?.firstOrNull { it.status == "pending" }
                            if (nextPending != null) {
                                applyCallStudent(nextPending, myChannel)
                            }
                        } else {
                            val nextPending = proj.database.firstOrNull { it.status == "pending" }
                            if (nextPending != null) {
                                applyCallStudent(nextPending, myChannel)
                            }
                        }
                    }
                }
                com.saatiril.andro.ble.BLEProtocol.Action.RESET -> {
                    val active = _project.value?.database?.firstOrNull { isActiveStatus(it.status) }
                    if (active != null) {
                        applyResetStudent(active.id, myChannel)
                    }
                }
            }

            // Update BLE data after action — now reads the updated _project.value.
            pushBLEQueueData()
            pushBLENextStudent()
        }
    }

    /**
     * BUG #2 helper: inlined callStudent RMW (acquires projectMutex).
     * Used by [handleBLETrigger] so the whole action runs in one coroutine
     * (calling the public [callStudent] would launch a SEPARATE coroutine
     * and the parent's subsequent pushBLE* would race the state update).
     */
    private suspend fun applyCallStudent(student: Student, channel: Int) {
        projectMutex.withLock {
            val cur = _project.value ?: return@withLock
            val updatedDb = cur.database.map { s ->
                if (s.id == student.id) s.copy(status = "active_$channel") else s
            }
            val updated = cur.copy(database = updatedDb)
            _project.value = updated
            persistProject(updated)
        }
        SaatirilServer.broadcastLanMessage(SocketEvents.MC_CALL, McCallData(student, channel))
        pushSyncDb()
        bleServerManager.updateStatus(com.saatiril.andro.ble.BLEProtocol.Phase.READY, student.id)
    }

    /** BUG #2 helper: inlined resetStudent RMW (acquires projectMutex). See [applyCallStudent]. */
    private suspend fun applyResetStudent(studentId: String, channel: Int) {
        projectMutex.withLock {
            val cur = _project.value ?: return@withLock
            val updatedDb = cur.database.map { s ->
                if (s.id == studentId) s.copy(status = "pending") else s
            }
            val updatedHistory = cur.photoHistory.filterNot { it.student.id == studentId }
            val updated = cur.copy(database = updatedDb, photoHistory = updatedHistory)
            _project.value = updated
            persistProject(updated)
        }
        SaatirilServer.broadcastLanMessage(SocketEvents.STUDENT_RESET, StudentResetData(studentId, channel))
        pushSyncDb()
        bleServerManager.updateStatus(com.saatiril.andro.ble.BLEProtocol.Phase.STANDBY, studentId)
    }

    /** Push current queue data to MC via BLE. */
    fun pushBLEQueueData() {
        try {
            val proj = _project.value ?: return
            val db = proj.database
            val myChannel = 1

            val pending = db.filter { it.status == "pending" }
            val active = db.filter { isActiveStatus(it.status) }
            val done = db.filter { it.status == "done" }

            // Build COMPACT JSON (array format per student — saves ~30 bytes per
            // student vs object keys). Summary uses short keys: t=total, p=pending,
            // d=done, a=active.
            // Each student is an array: [id, nim, nama(20), status, channel].
            fun compactStudent(s: Student) = org.json.JSONArray().apply {
                put(s.id); put(s.nim); put(s.nama.take(20)); put(s.status); put(s.assignedChannel)
            }

            // Build the students list in a Kotlin list first (org.json.JSONArray
            // on this classpath has no remove()), then convert to JSONArray.
            val studentList = mutableListOf<org.json.JSONArray>()
            // Active student(s) first (if any) — include assignedChannel.
            active.forEach { s -> studentList.add(compactStudent(s)) }
            // #10: add pending students one at a time while the payload still
            // fits the BLE characteristic budget (BLEProtocol.MAX_CHAR_SIZE).
            // The old fixed "next 4" could reach ~540-570B > 512B usable and the
            // notification never reached the MC remote.
            for (s in pending) {
                studentList.add(compactStudent(s))
                if (queueJsonByteSize(db.size, pending.size, done.size, active.size, studentList) >
                    com.saatiril.andro.ble.BLEProtocol.MAX_CHAR_SIZE) {
                    studentList.removeAt(studentList.size - 1)
                    break
                }
            }

            val studentsArray = org.json.JSONArray()
            studentList.forEach { studentsArray.put(it) }

            val json = org.json.JSONObject().apply {
                put("t", db.size)
                put("p", pending.size)
                put("d", done.size)
                put("a", active.size)
                put("s", studentsArray)
            }

            bleServerManager.updateQueueData(json.toString())
        } catch (e: Exception) {
            Log.w(TAG, "pushBLEQueueData error: ${e.message}")
        }
    }

    /** Serialized UTF-8 size (#10) of the queue JSON with the given students list. */
    private fun queueJsonByteSize(t: Int, p: Int, d: Int, a: Int, students: List<org.json.JSONArray>): Int {
        val arr = org.json.JSONArray()
        students.forEach { arr.put(it) }
        return org.json.JSONObject().apply {
            put("t", t); put("p", p); put("d", d); put("a", a); put("s", arr)
        }.toString().toByteArray(Charsets.UTF_8).size
    }

    /** Push next/active student to MC via BLE. */
    fun pushBLENextStudent() {
        try {
            val proj = _project.value ?: return
            val active = proj.database.firstOrNull { isActiveStatus(it.status) }
            val nextPending = proj.database.firstOrNull { it.status == "pending" }

            val student = active ?: nextPending
            if (student != null) {
                // #10: keep the payload within the BLE characteristic budget —
                // the name is the only unbounded field, so shrink it until it fits.
                var nama = student.nama
                var json = nextStudentJson(student, nama)
                while (json.toString().toByteArray(Charsets.UTF_8).size >
                    com.saatiril.andro.ble.BLEProtocol.MAX_CHAR_SIZE && nama.isNotEmpty()) {
                    nama = nama.dropLast(1)
                    json = nextStudentJson(student, nama)
                }
                bleServerManager.updateNextStudent(json.toString())
            } else {
                bleServerManager.updateNextStudent("{}")
            }
        } catch (e: Exception) {
            Log.w(TAG, "pushBLENextStudent error: ${e.message}")
        }
    }

    /** #10: next-student JSON with a (possibly truncated) display name. */
    private fun nextStudentJson(s: Student, nama: String): org.json.JSONObject =
        org.json.JSONObject().apply {
            put("id", s.id)
            put("nim", s.nim)
            put("nama", nama)
            put("status", s.status)
        }

    /**
     * Handle a photo captured locally by the admin's own phone camera (the
     * Operator tab in MainScaffold). This saves the photo to the output folder,
     * updates the project DB, and broadcasts SYNC_DB to all connected clients —
     * the same flow as [handlePhotosSaved] but initiated locally instead of
     * arriving via socket from a remote operator.
     */
    // ─── Capture phase (for admin operator's own camera) ───────
    // In standard mode, the admin captures 2 photos per student: Toga then Ijazah.
    // In photoshoot mode, only 1 photo. This state machine tracks partial captures.
    private val _opCapturedPhotos = MutableStateFlow<List<String>>(emptyList())
    val opCapturedPhotos: StateFlow<List<String>> = _opCapturedPhotos.asStateFlow()

    private val _capturePhase = MutableStateFlow(CapturePhase.STANDBY)
    val capturePhase: StateFlow<CapturePhase> = _capturePhase.asStateFlow()

    /** Reset the capture state when a new student is called or after finalize. */
    fun resetCaptureState() {
        _opCapturedPhotos.value = emptyList()
        _capturePhase.value = CapturePhase.STANDBY
    }

    /**
     * Handle a photo captured locally by the admin's own phone camera.
     *
     * In **standard mode**: the first capture is "Toga" (phase READY_1 → READY_2),
     * the second is "Ijazah" (phase READY_2 → SENDING). Both are saved with
     * versioned filenames, then PHOTOS_SAVED is broadcast.
     *
     * In **photoshoot mode**: only 1 photo is captured, saved with the
     * photoshoot filename convention, then PHOTOS_SAVED is broadcast.
     *
     * Filenames use the project's captureVersions map so retakes produce
     * `NIM_Nama_1_Toga_v2.jpg` instead of overwriting the original.
     */
    fun handleLocalCapture(student: Student, base64Photo: String, channel: Int) {
        val proj = _project.value ?: return
        val mode = proj.config.mode
        val isPhotoshoot = CameraModes.isPhotoshootMode(mode)
        val isDualPhotoshoot = mode == CameraModes.DUAL_PHOTOSHOOT
        val photosPerSession = CameraModes.photosPerSession(mode)  // 1 or 2

        // Accumulate the captured photo
        val currentPhotos = _opCapturedPhotos.value.toMutableList()
        currentPhotos.add(base64Photo)
        _opCapturedPhotos.value = currentPhotos

        if (currentPhotos.size < photosPerSession) {
            // Not enough photos yet — advance the phase, wait for the next shutter
            _capturePhase.value = if (currentPhotos.size == 1) CapturePhase.READY_2 else CapturePhase.READY_1
            // #11: Emit OP_PROGRESS so MC tab shows live operator status (matches Electron operator-panel.tsx:805)
            val progressMsg = if (currentPhotos.size == 1) "Pose 1 OK — Siap Foto 2" else "Siap Foto 1"
            // BUG #15 fix: use _opProgress.update { } for atomic RMW.
            _opProgress.update { it.toMutableMap().apply { put(channel, progressMsg) } }
            SaatirilServer.broadcastLanMessage(SocketEvents.OP_PROGRESS,
                OpProgressData(channel = channel, status = progressMsg))
            return
        }

        // ── All photos captured — finalize ──
        _capturePhase.value = CapturePhase.SENDING
        val photos = currentPhotos.toList()

        // Compute version from captureVersions (increment on retake)
        val versionKey = "${student.id}_$channel"
        val currentVersion = proj.captureVersions[versionKey] ?: 0
        val newVersion = currentVersion + 1

        // Build filenames per mode
        val filenames: List<String> = if (isPhotoshoot) {
            listOf(com.saatiril.andro.util.FilenameUtils.buildPhotoshootFilename(
                student.nim, student.nama, channel, newVersion))
        } else {
            // Standard: photo[0]=Toga (suffix 1), photo[1]=Ijazah (suffix 2)
            photos.mapIndexed { i, _ ->
                com.saatiril.andro.util.FilenameUtils.buildStandardFilename(
                    student.nim, student.nama, i + 1,
                    if (i == 0) "Toga" else "Ijazah", newVersion)
            }
        }

        // BUG #1 fix: photo save MUST complete (await) BEFORE the DB is marked
        // "done". The previous implementation launched the save fire-and-forget
        // on Dispatchers.IO and immediately marked the student done in the DB +
        // broadcast PHOTOS_SAVED. If the save failed (SAF folder revoked, disk
        // full, …) the operator was already advanced and the photos were lost
        // with no UI signal. Now the save is awaited inline; on failure we
        // surface an error and DO NOT mark done (the operator can retry the
        // shutter).
        viewModelScope.launch {
            val savedUris = withContext(Dispatchers.IO) {
                val folderUri = photoSaver.getOutputFolder()
                if (folderUri == null) {
                    Log.e(TAG, "=== SAVE FAILED: No output folder set! ===")
                    return@withContext emptyList<String>()
                }
                Log.i(TAG, "=== Saving ${photos.size} photo(s) to folder: $folderUri ===")
                val uris = mutableListOf<String>()
                for ((i, photo) in photos.withIndex()) {
                    try {
                        Log.i(TAG, "Saving photo ${i+1}/${photos.size}: ${filenames[i]}")
                        val savedUri = photoSaver.savePhoto(photo, filenames[i])
                        if (savedUri != null) {
                            Log.i(TAG, "✅ Photo saved: ${filenames[i]} → $savedUri")
                            uris.add(savedUri.toString())
                            driveBackupManager.uploadPhotoForProject(savedUri.toString(), filenames[i], _project.value?.config?.driveFolder, _project.value?.name)
                        } else {
                            Log.e(TAG, "❌ Photo save returned null: ${filenames[i]}")
                            return@withContext emptyList<String>()
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "❌ Failed to save ${filenames[i]}: ${e.message}", e)
                        return@withContext emptyList<String>()
                    }
                }
                Log.i(TAG, "=== Save complete: ${photos.size} photo(s) processed ===")
                uris
            }

            if (savedUris.isEmpty()) {
                // BUG #1: save failed — DO NOT mark done. Reset phase so the
                // operator can retry the shutter, and surface the error.
                _capturePhase.value = if (photosPerSession == 2) CapturePhase.READY_2 else CapturePhase.READY_1
                val errMsg = "Gagal simpan foto ke disk — coba lagi"
                _opProgress.update { it.toMutableMap().apply { put(channel, errMsg) } }
                SaatirilServer.broadcastLanMessage(SocketEvents.OP_PROGRESS,
                    OpProgressData(channel = channel, status = errMsg))
                return@launch
            }

            // BUG #2 fix: serialize the read-modify-write on _project.value.
            // handleMcCall / handleStudentReset / handlePhotosSaved may run
            // concurrently on the lan-message handler thread; without the
            // mutex a concurrent update would be silently lost.
            //
            // CRITICAL: the shouldMarkDone check is computed INSIDE the mutex
            // using the FRESH `cur` state — same fix as handlePhotosSaved. In
            // dual-photoshoot the admin's local camera is one of the two
            // channels; marking done unconditionally here would prematurely
            // finalize the student before the OTHER channel (remote operator)
            // captures its photo. By checking cur.captureVersions for the
            // other channel inside the mutex, we only mark done once BOTH
            // channels have captured.
            val rmwOk = projectMutex.withLock {
                val cur = _project.value ?: return@withLock false
                val shouldMarkDone = if (isDualPhotoshoot) {
                    val otherChannel = if (channel == 1) 2 else 1
                    val otherVersionKey = "${student.id}_$otherChannel"
                    cur.captureVersions.containsKey(otherVersionKey)
                } else {
                    true
                }
                Log.i(TAG, "handleLocalCapture: student=${student.nama}, channel=$channel, " +
                    "isDualPhotoshoot=$isDualPhotoshoot, shouldMarkDone=$shouldMarkDone, " +
                    "captureVersions=${cur.captureVersions.keys}")
                val updatedDb = cur.database.map { s ->
                    if (s.id == student.id && shouldMarkDone) s.copy(status = "done") else s
                }
                val historyItem = PhotoHistoryItem(student = student, photos = photos, channel = channel)
                // CRITICAL (5000p stability): photos are saved to disk by
                // photoSaver.savePhoto() above — the on-disk files ARE the
                // source of truth. Keeping base64 photos in RAM here would
                // accumulate ~5.8 MB per participant and OOM the app at
                // ~participant 150-300. Store the saved file URIs (short
                // strings, ~100 bytes each) instead of the base64 data URLs
                // (~2.9 MB each). The gallery detects URI strings (starting
                // with "content://" or "file://") and loads thumbnails
                // on-demand from disk.
                //
                // The 'photos' list is still sent to remote operators/MCs
                // via the PHOTOS_SAVED broadcast below (using the local
                // 'photos' val, NOT historyItem.photos), so this strip
                // does NOT affect the socket relay.
                val ramHistoryItem = historyItem.copy(photos = savedUris)
                val updatedHistory = cur.photoHistory.filterNot { it.student.id == student.id && it.channel == channel } + ramHistoryItem
                val updatedVersions = cur.captureVersions.toMutableMap().apply { put(versionKey, newVersion) }
                val updated = cur.copy(database = updatedDb, photoHistory = updatedHistory, captureVersions = updatedVersions)
                _project.value = updated
                persistProject(updated)
                true
            }
            if (!rmwOk) return@launch

            // Broadcast PHOTOS_SAVED (so remote operators/MCs update) + SYNC_DB
            SaatirilServer.broadcastLanMessage(SocketEvents.PHOTOS_SAVED, PhotosSavedData(
                student = student.copy(status = "done"),
                photos = photos,
                channel = channel,
                version = newVersion,
                filename = filenames.firstOrNull() ?: ""
            ))
            // In non-photoshoot modes, also emit STUDENT_DONE (matches Electron operator-panel.tsx:894)
            // so the MC panel unblocks immediately without waiting for the heavy PHOTOS_SAVED payload.
            if (!isPhotoshoot) {
                SaatirilServer.broadcastLanMessage(SocketEvents.STUDENT_DONE, StudentDoneData(student.id, channel))
            }
            // #11: Emit OP_PROGRESS "Selesai" so MC knows operator is done (matches Electron operator-panel.tsx:907)
            _opProgress.update { it.toMutableMap().apply { put(channel, "Selesai — Menunggu target...") } }
            SaatirilServer.broadcastLanMessage(SocketEvents.OP_PROGRESS,
                OpProgressData(channel = channel, status = "Selesai — Menunggu target..."))
            pushSyncDb()

            // Update BLE MC Remote — photo done, ready for next
            bleServerManager.updateStatus(com.saatiril.andro.ble.BLEProtocol.Phase.DONE, student.id)
            pushBLEQueueData()
            pushBLENextStudent()

            // Reset capture state for the next student
            resetCaptureState()
        }
    }

    // ─── Server state (delegated to SaatirilServer singleton) ───
    val serverRunning: StateFlow<Boolean> = SaatirilServer.running
    val serverClients: StateFlow<List<ClientInfo>> = SaatirilServer.clients
    val serverStats: StateFlow<ServerStats> = SaatirilServer.stats
    val lanIp: StateFlow<String?> = SaatirilServer.lanIp
    val serverPort: StateFlow<Int> = SaatirilServer.port

    /**
     * True iff the LAN server is currently running. Used by MainActivity to
     * decide whether to post a "return to SAATIRIL" notification when the
     * user presses Home.
     */
    fun isServerRunning(): Boolean = SaatirilServer.running.value

    // ─── App foreground / background events ──────────────────────
    /**
     * Fired by MainActivity.onResume() every time the app returns to the
     * foreground. Triggers an immediate UVC + Camera2 reconnect attempt so
     * the user doesn't see a 5-second black screen if Android tore down the
     * camera during sleep / background.
     *
     * Safe to call when no ceremony is running — the camera managers no-op
     * if they have no active surface.
     */
    fun onAppForegrounded() {
        // Force both camera managers to attempt reconnection. These are
        // idempotent: if the camera is already connected, they do nothing.
        try {
            cameraUVCManager.forceReconnect()
        } catch (e: Exception) {
            Log.w(TAG, "forceReconnect (UVC) on foreground failed: ${e.message}")
        }
        try {
            camera2Manager.onAppForegrounded()
        } catch (e: Exception) {
            Log.w(TAG, "reconnect (Camera2) on foreground failed: ${e.message}")
        }
    }

    // ─── Lock Task Mode (Screen Pinning / Kiosk) ────────────────
    /**
     * Whether the app is currently in Lock Task Mode (pinned/kiosk).
     * Updated by [syncLockTaskState], which is called from MainActivity
     * on `onResume` and `onLockTaskModeChanged`.
     */
    private val _lockTaskActive = MutableStateFlow(false)
    val lockTaskActive: StateFlow<Boolean> = _lockTaskActive.asStateFlow()

    /**
     * Sync the lock-task state from the activity. Called on `onResume`
     * and `onLockTaskModeChanged`. Idempotent.
     */
    fun syncLockTaskState(isActive: Boolean) {
        if (_lockTaskActive.value != isActive) {
            _lockTaskActive.value = isActive
            Log.i(TAG, "Lock Task Mode: ${if (isActive) "ACTIVE (kiosk)" else "inactive"}")
        }
    }

    /**
     * Toggle Lock Task Mode. Called by the lock button in MainScaffold.
     * The activity reference is needed because `startLockTask()` /
     * `stopLockTask()` are Activity methods (not available on the
     * Application context the ViewModel holds).
     *
     * Returns the NEW state (true = now locked, false = now unlocked).
     */
    fun toggleLockTask(activity: android.app.Activity): Boolean {
        val ma = activity as? com.saatiril.andro.MainActivity
        if (ma == null) {
            Log.w(TAG, "toggleLockTask: activity is not MainActivity — ignoring")
            return _lockTaskActive.value
        }
        return if (_lockTaskActive.value) {
            // Currently locked → unlock
            ma.exitLockTask()
            // Optimistic update; onLockTaskModeChanged will confirm.
            false
        } else {
            // Currently unlocked → lock
            ma.enterLockTask()
            // Optimistic update; onLockTaskModeChanged will confirm.
            // For non-Device-Owner, the system dialog may still be pending,
            // but we set the flag so the UI shows "locking..." feedback.
            true
        }
    }

    /**
     * True iff this app is the Device Owner (enables true kiosk mode
     * without per-launch confirmation). The UI uses this to decide
     * whether to show the "ADB setup required" hint.
     */
    fun checkDeviceOwner(activity: android.app.Activity): Boolean {
        val ma = activity as? com.saatiril.andro.MainActivity ?: return false
        return ma.isDeviceOwner()
    }

    // ─── MC channel selection (for dual modes) ─────────────────
    private val _myChannel = MutableStateFlow(1)
    val myChannel: StateFlow<Int> = _myChannel.asStateFlow()

    fun setMyChannel(ch: Int) { _myChannel.value = ch }

    // ─── MC actions (broadcast via server) ─────────────────────
    /**
     * Call a student to the stage (non-photoshoot modes: single/dual).
     * Sets status to active_<channel>, emits MC_CALL to operators on that channel.
     * Channels are INDEPENDENT in dual mode — ch1 MC → ch1 operator only.
     */
    fun callStudent(student: Student, channel: Int) {
        // BUG #2 fix: serialize the RMW on _project.value via projectMutex.
        // The broadcast + BLE push happen INSIDE the same coroutine so they
        // observe the updated state (pushSyncDb / pushBLEQueueData read
        // _project.value).
        viewModelScope.launch {
            projectMutex.withLock {
                val cur = _project.value ?: return@withLock
                val updatedDb = cur.database.map { s ->
                    if (s.id == student.id) s.copy(status = "active_$channel") else s
                }
                val updated = cur.copy(database = updatedDb)
                _project.value = updated
                persistProject(updated)
            }
            SaatirilServer.broadcastLanMessage(SocketEvents.MC_CALL, McCallData(student, channel))
            pushSyncDb()
            pushBLEQueueData()
            pushBLENextStudent()
            bleServerManager.updateStatus(com.saatiril.andro.ble.BLEProtocol.Phase.READY, student.id)
        }
    }

    /**
     * Send a student to operator(s) — photoshoot modes only.
     * - single-photoshoot: send to 1 channel (myChannel)
     * - dual-photoshoot: send to BOTH channels simultaneously (cooperative)
     * Sets status to 'sent' (not active_N), operators pick from queue.
     */
    fun sendToOperator(student: Student, channels: List<Int>) {
        // BUG #2 fix: serialize RMW via projectMutex; broadcast after the state update.
        viewModelScope.launch {
            projectMutex.withLock {
                val cur = _project.value ?: return@withLock
                val updatedDb = cur.database.map { s ->
                    if (s.id == student.id) s.copy(status = "sent") else s
                }
                val updated = cur.copy(database = updatedDb)
                _project.value = updated
                persistProject(updated)
            }
            for (ch in channels) {
                SaatirilServer.broadcastLanMessage(SocketEvents.MC_CALL, McCallData(student, ch))
            }
            pushSyncDb()
        }
    }

    /**
     * Photoshoot "RESET & KIRIM ULANG" for an already-photographed student —
     * reset + re-send in ONE action. Mirrors the Electron mc-panel's
     * handleResetForRetake: clears the student's photoHistory, sets status to
     * 'sent' (NOT 'pending' — the student goes straight back to the operator's
     * queue, no ANTREAN round-trip), broadcasts STUDENT_RESET first (so every
     * operator clears their buffer, active target and photoHistory entry) and
     * then immediately MC_CALLs the student — the operator's queue shows them
     * again right away and the retake can start.
     */
    fun resetAndResendToOperator(student: Student, channels: List<Int>) {
        viewModelScope.launch {
            projectMutex.withLock {
                val cur = _project.value ?: return@withLock
                val updatedDb = cur.database.map { s ->
                    if (s.id == student.id) s.copy(status = "sent") else s
                }
                val updatedHistory = cur.photoHistory.filterNot { it.student.id == student.id }
                val updated = cur.copy(database = updatedDb, photoHistory = updatedHistory)
                _project.value = updated
                persistProject(updated)
            }
            for (ch in channels) {
                SaatirilServer.broadcastLanMessage(SocketEvents.STUDENT_RESET, StudentResetData(student.id, ch))
            }
            val sentStudent = student.copy(status = "sent")
            for (ch in channels) {
                SaatirilServer.broadcastLanMessage(SocketEvents.MC_CALL, McCallData(sentStudent, ch))
            }
            pushSyncDb()
        }
    }

    /**
     * Wisuda (single/dual) "RESET & KIRIM ULANG" for an already-photographed
     * student — the wisuda counterpart of [resetAndResendToOperator], which
     * the queue list's done rows call. Mirrors the Electron mc-panel: clears
     * the student's photoHistory + captureVersions, sets status straight to
     * 'active_<channel>' (the single-call status of the non-photoshoot
     * operator flow — NOT 'pending', no ANTREAN round-trip), broadcasts
     * STUDENT_RESET first (so the operator clears their active target, buffer
     * and photoHistory entry) and then immediately MC_CALLs the student on
     * their OWN channel — the operator sets them as the active target and
     * can re-shoot at once.
     */
    fun resetAndRecallStudent(student: Student, channel: Int) {
        viewModelScope.launch {
            projectMutex.withLock {
                val cur = _project.value ?: return@withLock
                val updatedDb = cur.database.map { s ->
                    if (s.id == student.id) s.copy(status = "active_$channel") else s
                }
                val updatedHistory = cur.photoHistory.filterNot { it.student.id == student.id }
                val updatedVersions = cur.captureVersions.filterNot { it.key.startsWith("${student.id}_") }
                val updated = cur.copy(database = updatedDb, photoHistory = updatedHistory, captureVersions = updatedVersions)
                _project.value = updated
                persistProject(updated)
            }
            SaatirilServer.broadcastLanMessage(SocketEvents.STUDENT_RESET, StudentResetData(student.id, channel))
            val calledStudent = student.copy(status = "active_$channel")
            SaatirilServer.broadcastLanMessage(SocketEvents.MC_CALL, McCallData(calledStudent, channel))
            pushSyncDb()
        }
    }

    /**
     * Batch variant of [sendToOperator] — sends ALL selected pending students
     * to operator(s) in one pass. Mirrors the Electron handleSendBatchToOperator:
     * marks every selected student as 'sent' in a single DB pass, then emits
     * one MC_CALL per (student × channel), then emits SYNC_DB once at the end
     * (lightweight — photos stripped, see [pushSyncDb]).
     *
     * Used by the MC panel multi-select toolbar. Caller is responsible for
     * filtering out non-pending students (matches Electron's selectedStudents
     * memo which keeps only `s.status === 'pending'`).
     *
     * @param students the selected pending students to send.
     * @param channels [1] for single-photoshoot, [1, 2] for dual-photoshoot.
     */
    fun sendBatchToOperator(students: List<Student>, channels: List<Int>) {
        if (students.isEmpty()) return
        // BUG #2 fix: serialize RMW via projectMutex; broadcast after the state update.
        viewModelScope.launch {
            projectMutex.withLock {
                val cur = _project.value ?: return@withLock
                val selectedIds = students.map { it.id }.toSet()
                val updatedDb = cur.database.map { s ->
                    if (selectedIds.contains(s.id)) s.copy(status = "sent") else s
                }
                val updated = cur.copy(database = updatedDb)
                _project.value = updated
                persistProject(updated)
            }
            for (student in students) {
                val sentStudent = student.copy(status = "sent")
                for (ch in channels) {
                    SaatirilServer.broadcastLanMessage(SocketEvents.MC_CALL, McCallData(sentStudent, ch))
                }
            }
            pushSyncDb()
        }
    }

    fun resetStudent(studentId: String, channel: Int) {
        // BUG #2 fix: serialize RMW via projectMutex; broadcast after the state update.
        viewModelScope.launch {
            projectMutex.withLock {
                val cur = _project.value ?: return@withLock
                val updatedDb = cur.database.map { s ->
                    if (s.id == studentId) s.copy(status = "pending") else s
                }
                val updatedHistory = cur.photoHistory.filterNot { it.student.id == studentId }
                val updated = cur.copy(database = updatedDb, photoHistory = updatedHistory)
                _project.value = updated
                persistProject(updated)
            }
            SaatirilServer.broadcastLanMessage(SocketEvents.STUDENT_RESET, StudentResetData(studentId, channel))
            pushSyncDb()
            pushBLEQueueData()
            pushBLENextStudent()
            bleServerManager.updateStatus(com.saatiril.andro.ble.BLEProtocol.Phase.STANDBY, studentId)
        }
    }

    /**
     * Operator-initiated RETAKE ("Ulang Foto") — clears the student's captured
     * photos + captureVersions and puts them back to ACTIVE status so the
     * operator can immediately re-shoot (toga + ijazah) WITHOUT needing the MC
     * to re-call them. This is different from [resetStudent] (which resets to
     * "pending" + requires MC to re-call).
     *
     * Use case: after a 2-photo session (toga + ijazah) the operator notices a
     * blurred face → tap "Ulang Foto" → student becomes active again → re-shoot.
     *
     * Clears:
     *  - photoHistory entries for this student (all channels)
     *  - captureVersions entries for this student (all channels) — so the
     *    retake starts at v1, not v3
     * Sets:
     *  - status = "active_<channel>" (re-activates on the operator's channel)
     *
     * Broadcasts STUDENT_RESET so remote operators/MCs update their local state.
     */
    fun resetStudentPhoto(studentId: String, channel: Int) {
        viewModelScope.launch {
            projectMutex.withLock {
                val cur = _project.value ?: return@withLock
                val updatedDb = cur.database.map { s ->
                    if (s.id == studentId) s.copy(status = "active_$channel") else s
                }
                val updatedHistory = cur.photoHistory.filterNot { it.student.id == studentId }
                // Clear captureVersions for this student (both channels) so
                // the retake filenames start at v1, not v2/v3.
                val updatedVersions = cur.captureVersions.filterNot { it.key.startsWith("${studentId}_") }
                val updated = cur.copy(database = updatedDb, photoHistory = updatedHistory, captureVersions = updatedVersions)
                _project.value = updated
                persistProject(updated)
            }
            // Broadcast STUDENT_RESET so remote operators/MCs clear their local
            // photoHistory for this student. They'll then re-accumulate when the
            // operator re-shoots.
            SaatirilServer.broadcastLanMessage(SocketEvents.STUDENT_RESET, StudentResetData(studentId, channel))
            pushSyncDb()
        }
    }

    /** markStudentDone is now ONLY called automatically by handlePhotosSaved/handleLocalCapture.
     *  Removed from MC panel — completion is event-driven (operator photo → auto-done). */
    fun markStudentDone(studentId: String, channel: Int) {
        // BUG #2 fix: serialize RMW via projectMutex; broadcast after the state update.
        viewModelScope.launch {
            projectMutex.withLock {
                val cur = _project.value ?: return@withLock
                val updatedDb = cur.database.map { s ->
                    if (s.id == studentId) s.copy(status = "done") else s
                }
                val updated = cur.copy(database = updatedDb)
                _project.value = updated
                persistProject(updated)
            }
            SaatirilServer.broadcastLanMessage(SocketEvents.STUDENT_DONE, StudentDoneData(studentId, channel))
            pushSyncDb()
        }
    }

    /**
     * Set the CURRENT project's Google Drive backup folder (PER-PROJECT, opt-in).
     * @param folderUri the SAF tree Uri string (from DriveBackupManager.
     *   takeProjectBackupPermission), or null to disable backup for this project.
     * Updates the project's config.driveFolder + persists. NOT auto-connected —
     * the admin explicitly calls this per-project. Each project can have its
     * own folder (or none).
     */
    fun setProjectDriveFolder(folderUri: String?) {
        // Also update _setupDriveFolder so it persists across close/reopen
        // (editProject restores from _setupDriveFolder → createAndStartProject
        // includes it in the new config).
        _setupDriveFolder.value = folderUri
        // BUG #2 fix: serialize RMW via projectMutex.
        viewModelScope.launch {
            projectMutex.withLock {
                val cur = _project.value ?: return@withLock
                val updated = cur.copy(config = cur.config.copy(driveFolder = folderUri))
                _project.value = updated
                persistProject(updated)
            }
        }
    }

    /** Broadcast the current project state to all clients (SYNC_DB). */
    fun pushSyncDb() {
        val proj = _project.value ?: return
        // Strip sensitive/large fields (matches the protocol).
        val stripped = proj.copy(
            config = proj.config.copy(
                sessionPassword = if (proj.config.sessionPassword != null) "__PASSWORD_SET__" else null
            ),
            photoHistory = proj.photoHistory.map { it.copy(photos = emptyList()) }
        )
        SaatirilServer.broadcastLanMessage(SocketEvents.SYNC_DB, SyncDbData(stripped))
    }

    // ─── OP_PROGRESS (live operator status text per channel) ───
    // Electron mc-panel.tsx:84-85 subscribes to OP_PROGRESS and displays
    // "Ch.{n}: {status}" so MC knows when to call the next student.
    private val _opProgress = MutableStateFlow<Map<Int, String>>(emptyMap())
    val opProgress: StateFlow<Map<Int, String>> = _opProgress.asStateFlow()

    private fun handleOpProgress(data: JsonElement?) {
        val obj = data as? JsonObject ?: return
        val channel = obj.get("channel")?.takeIf { !it.isJsonNull }?.asInt ?: return
        val status = obj.get("status")?.takeIf { !it.isJsonNull }?.asString ?: return
        // BUG #15 fix: use _opProgress.update { } for atomic RMW.
        _opProgress.update { it.toMutableMap().apply { put(channel, status) } }
        Log.d(TAG, "OP_PROGRESS ch$channel: $status")
    }

    // ─── Lan-message handler (called by SaatirilServer) ─────────
    private fun onLanMessage(event: String, data: JsonElement?, senderSid: String?) {
        try {
            when (event) {
                SocketEvents.PHOTOS_SAVED -> handlePhotosSaved(data)
                SocketEvents.MC_CALL -> handleMcCall(data)
                SocketEvents.STUDENT_DONE -> handleStudentDone(data)
                SocketEvents.STUDENT_RESET -> handleStudentReset(data)
                SocketEvents.REQUEST_STATE -> handleRequestState(senderSid)
                SocketEvents.REQUEST_FRAME -> handleRequestFrame(data, senderSid)
                SocketEvents.OP_PROGRESS -> handleOpProgress(data)
                SocketEvents.SYNC_DB -> { /* we are the source of truth; ignore */ }
                else -> Log.d(TAG, "lan-message '$event' (unhandled)")
            }
        } catch (e: Exception) {
            Log.e(TAG, "onLanMessage error for $event: ${e.message}", e)
        }
    }

    private fun handlePhotosSaved(data: JsonElement?) {
        val obj = data as? JsonObject ?: return
        val student = parseStudent(obj.get("student") as? JsonObject)
        val photos = parseStringList(obj.get("photos"))
        val channel = obj.get("channel")?.takeIf { !it.isJsonNull }?.asInt ?: 1
        val version = obj.get("version")?.takeIf { !it.isJsonNull }?.asInt ?: 1
        val primaryFilename = obj.get("filename")?.takeIf { !it.isJsonNull }?.asString ?: ""

        if (photos.isEmpty() || student.id.isBlank()) return

        val proj = _project.value ?: return
        val mode = proj.config.mode
        val isPhotoshoot = CameraModes.isPhotoshootMode(mode)
        val isDualPhotoshoot = mode == CameraModes.DUAL_PHOTOSHOOT
        val photosPerSession = CameraModes.photosPerSession(mode)

        if (photos.size < photosPerSession) {
            Log.w(TAG, "PHOTOS_SAVED: not enough photos (${photos.size} < $photosPerSession) — ignoring")
            return
        }

        // BUG #1 fix: await the photo save BEFORE marking done. The previous
        // implementation launched the save fire-and-forget on Dispatchers.IO
        // and immediately marked the student done in the DB — if the save
        // failed the photos were lost and the student was wrongly shown as
        // done. Now the save is awaited; on failure we DO NOT mark done.
        viewModelScope.launch {
            val savedUris = withContext(Dispatchers.IO) {
                val uris = mutableListOf<String>()
                for ((i, photo) in photos.withIndex()) {
                    val filename = deriveFilename(primaryFilename, student, channel, version, i, photos.size, isPhotoshoot)
                    try {
                        val savedUri = photoSaver.savePhoto(photo, filename)
                        if (savedUri != null) {
                            uris.add(savedUri.toString())
                            driveBackupManager.uploadPhotoForProject(savedUri.toString(), filename, proj.config?.driveFolder, proj.name)
                        } else {
                            Log.e(TAG, "Failed to save photo $filename: savePhoto returned null")
                            return@withContext emptyList<String>()
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to save photo $filename: ${e.message}")
                        return@withContext emptyList<String>()
                    }
                }
                uris
            }
            if (savedUris.isEmpty()) {
                Log.e(TAG, "handlePhotosSaved: photo save failed — DB NOT marked done (operator may retry)")
                return@launch
            }

            // BUG #2 fix: serialize the read-modify-write on _project.value.
            // CRITICAL: the shouldMarkDone check MUST be computed INSIDE the
            // mutex using the FRESH `cur` state — NOT the stale `proj` captured
            // at handler entry. In dual-photoshoot, ch1 (Toga) and ch2 (Ijazah)
            // PHOTOS_SAVED events arrive near-simultaneously; both launch save
            // coroutines that race. If shouldMarkDone used the stale `proj`,
            // neither coroutine would see the OTHER channel's captureVersions
            // update → the student would NEVER be marked "done" → the MC panel
            // would stay stuck on "TUNGGU OPERATOR" and could not proceed to
            // the next participant. By checking inside the mutex, the second
            // channel's coroutine sees the first channel's update (the mutex
            // serializes them) and correctly marks the student done.
            projectMutex.withLock {
                val cur = _project.value ?: return@withLock
                val shouldMarkDone = if (isDualPhotoshoot) {
                    // Dual-photoshoot: done once BOTH channels have captured.
                    // Check the FRESH captureVersions for the OTHER channel's
                    // entry (the mutex guarantees this reflects any prior
                    // channel's completed save).
                    val otherChannel = if (channel == 1) 2 else 1
                    val otherVersionKey = "${student.id}_$otherChannel"
                    cur.captureVersions.containsKey(otherVersionKey)
                } else {
                    // single / dual / single-photoshoot: done after this
                    // capture session (1 or 2 photos per session, already
                    // validated above).
                    true
                }
                Log.i(TAG, "handlePhotosSaved: student=${student.nama}, channel=$channel, " +
                    "isDualPhotoshoot=$isDualPhotoshoot, shouldMarkDone=$shouldMarkDone, " +
                    "captureVersions=${cur.captureVersions.keys}")
                val updatedDb = cur.database.map { s ->
                    if (s.id == student.id && shouldMarkDone) s.copy(status = "done") else s
                }
                // CRITICAL (5000p stability): store the saved file URIs
                // (short strings, ~100 bytes each) instead of the base64
                // data URLs (~2.9 MB each). The on-disk files are the source
                // of truth; the gallery loads thumbnails on-demand from
                // the URIs. Keeping base64 in RAM would OOM the admin phone
                // at ~participant 150-300 (29 GB RAM for 5000 participants
                // × 2 photos × ~2.9 MB base64 each).
                //
                // The 'photos' list was already relayed to other clients
                // via the PHOTOS_SAVED socket event BEFORE this handler
                // ran (the operator's SocketManager emitted it; this
                // handler RECEIVES it). So stripping here does NOT affect
                // any socket relay.
                val historyItem = PhotoHistoryItem(student = student, photos = savedUris, channel = channel)
                val updatedHistory = cur.photoHistory.filterNot { it.student.id == student.id && it.channel == channel } + historyItem
                val updatedVersions = cur.captureVersions.toMutableMap().apply {
                    put("${student.id}_$channel", version)
                }
                val updated = cur.copy(database = updatedDb, photoHistory = updatedHistory, captureVersions = updatedVersions)
                _project.value = updated
                persistProject(updated)
            }
        }
    }

    private fun handleMcCall(data: JsonElement?) {
        val obj = data as? JsonObject ?: return
        val studentObj = obj.get("student") as? JsonObject ?: return
        val student = parseStudent(studentObj)
        val channel = obj.get("channel")?.takeIf { !it.isJsonNull }?.asInt ?: 1
        // BUG #2 fix: serialize RMW via projectMutex; broadcast after the state update.
        viewModelScope.launch {
            projectMutex.withLock {
                val cur = _project.value ?: return@withLock
                val mode = cur.config.mode
                val newStatus = if (CameraModes.isPhotoshootMode(mode)) "sent" else "active_$channel"
                val updatedDb = cur.database.map { s ->
                    if (s.id == student.id) s.copy(status = newStatus) else s
                }
                val updated = cur.copy(database = updatedDb)
                _project.value = updated
                persistProject(updated)
            }
            pushSyncDb()
        }
    }

    private fun handleStudentDone(data: JsonElement?) {
        val obj = data as? JsonObject ?: return
        val studentId = obj.get("studentId")?.takeIf { !it.isJsonNull }?.asString ?: return
        // BUG #2 fix: serialize RMW via projectMutex; broadcast after the state update.
        viewModelScope.launch {
            projectMutex.withLock {
                val cur = _project.value ?: return@withLock
                val updatedDb = cur.database.map { s ->
                    if (s.id == studentId) s.copy(status = "done") else s
                }
                val updated = cur.copy(database = updatedDb)
                _project.value = updated
                persistProject(updated)
            }
            pushSyncDb()
        }
    }

    private fun handleStudentReset(data: JsonElement?) {
        val obj = data as? JsonObject ?: return
        val studentId = obj.get("studentId")?.takeIf { !it.isJsonNull }?.asString ?: return
        // BUG #2 fix: serialize RMW via projectMutex; broadcast after the state update.
        viewModelScope.launch {
            projectMutex.withLock {
                val cur = _project.value ?: return@withLock
                val updatedDb = cur.database.map { s ->
                    if (s.id == studentId) s.copy(status = "pending") else s
                }
                val updatedHistory = cur.photoHistory.filterNot { it.student.id == studentId }
                // Also clear captureVersions so a retake starts at v1.
                val updatedVersions = cur.captureVersions.filterNot { it.key.startsWith("${studentId}_") }
                val updated = cur.copy(database = updatedDb, photoHistory = updatedHistory, captureVersions = updatedVersions)
                _project.value = updated
                persistProject(updated)
            }
            pushSyncDb()
        }
    }

    private fun handleRequestState(senderSid: String?) {
        // A client just connected and wants the current project state.
        pushSyncDb()
    }

    private fun handleRequestFrame(data: JsonElement?, senderSid: String?) {
        val proj = _project.value ?: return
        val frame = proj.config.frame
        if (senderSid == null) return
        if (frame.isNullOrBlank() || frame == "__FRAME_SAVED__") {
            SaatirilServer.sendLanMessageToClient(senderSid, SocketEvents.FRAME_DATA,
                FrameDataPayload(projectId = proj.id, frame = ""))
        } else {
            SaatirilServer.sendLanMessageToClient(senderSid, SocketEvents.FRAME_DATA,
                FrameDataPayload(projectId = proj.id, frame = frame))
        }
    }

    // ─── Helpers ────────────────────────────────────────────────

    // ─── Project persistence (#7) ───────────────────────────────
    // All projectStore.save() calls go through persistProject(): dispatched to
    // Dispatchers.IO (never main-thread disk I/O) and serialized behind a mutex
    // so concurrent lan-message bursts never interleave file writes.
    private val saveMutex = Mutex()

    private fun persistProject(project: Project) {
        // BUG #9 fix: use appScope (SupervisorJob + Dispatchers.IO) instead of
        // viewModelScope. viewModelScope is cancelled on ViewModel clear (when
        // the user leaves the Admin screen mid-ceremony); if a persistProject
        // call was in-flight at that moment the file write was cancelled and
        // the on-disk project JSON could be left in an inconsistent state
        // (missing the last status update). appScope outlives the ViewModel —
        // the foreground ServerService keeps the process alive, so the
        // coroutine completes the disk write even after the ViewModel is gone.
        // NonCancellable is wrapped around the actual save so the save
        // completes even if the launching scope itself is cancelled mid-write.
        appScope.launch {
            saveMutex.withLock {
                withContext(NonCancellable) { projectStore.save(project) }
            }
        }
    }

    private fun sha256(input: String): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        return md.digest(input.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    private fun parseStudent(obj: JsonObject?): Student {
        if (obj == null) return Student()
        return Student(
            id = obj.get("id")?.takeIf { !it.isJsonNull }?.asString ?: "",
            nim = obj.get("nim")?.takeIf { !it.isJsonNull }?.asString ?: "",
            nama = obj.get("nama")?.takeIf { !it.isJsonNull }?.asString ?: "",
            status = obj.get("status")?.takeIf { !it.isJsonNull }?.asString ?: "pending",
            assignedChannel = obj.get("assignedChannel")?.takeIf { !it.isJsonNull }?.asInt
                ?: obj.get("assigned_channel")?.takeIf { !it.isJsonNull }?.asInt ?: 1
        )
    }

    private fun parseStringList(el: JsonElement?): List<String> {
        if (el == null || !el.isJsonArray) return emptyList()
        return el.asArray.mapNotNull { it.takeIf { !it.isJsonNull }?.asString }
    }

    private val JsonElement.asArray get() = this.asJsonArray.toList()

    /**
     * Derive a filename for photo[index] given the primary filename from the
     * operator. Matches the NIM_Nama_N_Toga.jpg / NIM_Nama_N_Ijazah.jpg
     * convention (see FilenameUtils).
     */
    private fun deriveFilename(
        primary: String, student: Student, channel: Int, version: Int,
        index: Int, total: Int, isPhotoshoot: Boolean = false
    ): String {
        // Photoshoot mode: 1 photo, use buildPhotoshootFilename
        if (isPhotoshoot) {
            return com.saatiril.andro.util.FilenameUtils.buildPhotoshootFilename(
                student.nim, student.nama, channel, version)
        }
        // Standard mode: photo[0]=Toga (suffix 1), photo[1]=Ijazah (suffix 2)
        return com.saatiril.andro.util.FilenameUtils.buildStandardFilename(
            student.nim, student.nama, index + 1,
            if (index == 0) "Toga" else "Ijazah", version)
    }

    override fun onCleared() {
        // Don't stop the server here — it should outlive the ViewModel (foreground service).
        // Stop the Sony auto-connect loop + disconnect the camera if it was
        // active (stopAutoConnect is non-suspending — it spawns its own scope).
        sonyCameraRemote.stopAutoConnect()
        // Sony USB: disconnect + unregister the USB receiver (own scope).
        sonyUsbPtp.release()
        super.onCleared()
    }
}
