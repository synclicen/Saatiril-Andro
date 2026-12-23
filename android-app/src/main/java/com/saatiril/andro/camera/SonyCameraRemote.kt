package com.saatiril.andro.camera

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStreamWriter
import java.lang.System.currentTimeMillis
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger

/**
 * ═════════════════════════════════════════════════════════════════════════
 * SonyCameraRemote — direct Sony Camera Remote API client (WiFi)
 * ═════════════════════════════════════════════════════════════════════════
 *
 * Makes Saatiril Android a FULL DSLR controller — live view + shutter +
 * photo download — WITHOUT the Imaging Edge Mobile app. Saatiril talks
 * directly to the Sony camera's built-in WiFi API (JSON-RPC over HTTP).
 *
 * HOW IT WORKS:
 *   1. Camera is in "PC Remote" / "Smart Remote Embedded" mode (WiFi ON)
 *   2. Android connects to the camera's WiFi hotspot (DIRECT-xxxx:ILCE-xxxx)
 *      or both join the same WiFi network
 *   3. Camera API endpoint: http://10.0.0.1:10000/sony/camera (default)
 *   4. JSON-RPC calls: startRecMode → startLiveview → actTakePicture
 *   5. Live view: continuous HTTP stream of JPEG frames (Sony's format)
 *   6. Photo: actTakePicture returns URLs → HTTP GET → full-res JPEG (24 MP)
 *
 * LIVE VIEW FORMAT (Sony's custom streaming):
 *   Each frame = 8-byte header + JPEG payload:
 *     byte 0:   0xFF (start byte)
 *     byte 1:   payload type (0x01 = live view JPEG)
 *     bytes 2-3: payload size (big-endian, excluding header)
 *     bytes 4-7: sequence + timestamp (informational)
 *     then:     JPEG data (payload size bytes)
 *   The stream is continuous — read frame-by-frame until stopped/disconnected.
 *
 * RESULT: true DSLR-quality photos on Android. The downloaded JPEG is the
 * actual photo the camera wrote to its card — 24 MP, full sensor detail.
 * No manufacturer app, no video frame grab, no USB cable.
 */
class SonyCameraRemote(
    private var cameraHost: String = DEFAULT_HOST,
    private val cameraPort: Int = DEFAULT_PORT,
) {
    companion object {
        private const val TAG = "SonyCameraRemote"
        const val DEFAULT_HOST = "10.0.0.1"
        const val DEFAULT_PORT = 10000

        // Sony live view frame header is 8 bytes: marker + type + 2-byte size + 4-byte seq/time
        private const val LV_HEADER_SIZE = 8
        private const val LV_START_BYTE: Byte = 0xFF.toByte()
        private const val LV_PAYLOAD_JPEG: Byte = 0x01

        /** Auto-reconnect cadence while the camera is unreachable. */
        private const val AUTO_RETRY_MS = 4000L
    }

    private val requestId = AtomicInteger(1)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // ─── State ───────────────────────────────────────────────────────────
    private val _connectionState = MutableStateFlow(SonyConnectionState.DISCONNECTED)
    val connectionState: StateFlow<SonyConnectionState> = _connectionState.asStateFlow()

    private val _liveviewFrame = MutableStateFlow<Bitmap?>(null)
    /** Latest live view frame as a Bitmap — observe in the UI to render the preview. */
    val liveviewFrame: StateFlow<Bitmap?> = _liveviewFrame.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    /** The phone's current WiFi IP (updated by the auto-connect loop) — the UI
     *  shows it so the operator can SEE which network the phone is on:
     *  192.168.x.x = router (wrong network), 10.0.0.x = camera's WiFi. */
    private val _phoneIp = MutableStateFlow<String?>(null)
    val phoneIp: StateFlow<String?> = _phoneIp.asStateFlow()

    private var liveviewJob: Job? = null
    private var liveviewStreamUrl: String? = null

    // ─── Auto-connect engine ─────────────────────────────────────────────
    // Keeps trying to reach the camera every few seconds while the mode is ON,
    // so the operator can: toggle ON → go to WiFi settings → join the camera's
    // WiFi (DIRECT-xxxx) → come back — and Saatiril connects by itself.
    private var autoConnectJob: Job? = null
    private var lastScanMs: Long = 0

    /** Start the auto-reconnect loop: retry while ON + not LIVEVIEW_ACTIVE,
     *  re-scan the local network for the camera periodically. */
    fun startAutoConnect() {
        if (autoConnectJob?.isActive == true) return
        autoConnectJob = scope.launch {
            Log.i(TAG, "auto-connect: watching for Sony camera (host=$cameraHost)")
            while (isActive) {
                _phoneIp.value = readPhoneIp()
                if (_connectionState.value != SonyConnectionState.LIVEVIEW_ACTIVE) {
                    val ok = connect()
                    if (!ok) {
                        // Camera unreachable — periodically scan the network for
                        // it (cooldown 30s so we don't hammer the router).
                        if (currentTimeMillis() - lastScanMs > 30_000) {
                            lastScanMs = currentTimeMillis()
                            val found = discoverCameraHost()
                            if (found != null && found != cameraHost) {
                                cameraHost = found
                                Log.i(TAG, "auto-connect: Sony API found at $found — switching host")
                                continue // immediate retry with the new host
                            }
                        }
                        delay(AUTO_RETRY_MS)
                    }
                } else {
                    // Connected — watch for live view stream breakage (the
                    // stream reader flips state to ERROR; we reconnect).
                    delay(3000)
                }
            }
        }
    }

    /** Stop the auto-reconnect loop and disconnect from the camera. */
    fun stopAutoConnect() {
        autoConnectJob?.cancel()
        autoConnectJob = null
        scope.launch { disconnect() }
    }

    // ─── JSON-RPC ─────────────────────────────────────────────────────────

    /**
     * Send a JSON-RPC POST to the camera API. Returns the full response JSON.
     * Throws [IOException] on network errors, [SonyApiException] on API errors.
     */
    private suspend fun rpcCall(method: String, params: JSONArray = JSONArray(), target: String = "camera"): JSONObject {
        val id = requestId.getAndIncrement()
        val body = JSONObject().apply {
            put("method", method)
            put("params", params)
            put("id", id)
            put("version", "1.0")
        }
        val url = "http://$cameraHost:$cameraPort/sony/$target"

        return withContext(Dispatchers.IO) {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 5000
                readTimeout = 10000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            try {
                OutputStreamWriter(conn.outputStream, "UTF-8").use { it.write(body.toString()) }
                val code = conn.responseCode
                if (code != 200) {
                    throw IOException("HTTP $code from $url")
                }
                val responseText = conn.inputStream.bufferedReader().use { it.readText() }
                val json = JSONObject(responseText)
                // Sony returns { "error": [code, "message"] } on failure
                val error = json.opt("error")
                if (error is JSONArray && error.length() >= 2) {
                    val errCode = error.getInt(0)
                    val errMsg = error.getString(1)
                    throw SonyApiException(errCode, errMsg, method)
                }
                json
            } finally {
                conn.disconnect()
            }
        }
    }

    // ─── Connection lifecycle ─────────────────────────────────────────────

    /**
     * Connect to the camera: verify it's reachable, start recording (remote)
     * mode, then start the live view stream. The camera must be in WiFi range
     * and the Android device connected to the camera's WiFi.
     */
    suspend fun connect(): Boolean {
        return try {
            _connectionState.value = SonyConnectionState.CONNECTING
            _lastError.value = null
            Log.i(TAG, "connect: starting rec mode on $cameraHost:$cameraPort")

            // startRecMode is required before live view / shutter on most Sony cameras
            try {
                rpcCall("startRecMode")
            } catch (e: SonyApiException) {
                // Some cameras are already in rec mode and return an error — ignore
                Log.w(TAG, "startRecMode returned ${e.code} (may already be in rec mode): ${e.message}")
            }

            // Start live view
            val result = rpcCall("startLiveview")
            liveviewStreamUrl = rewriteHost(result.getJSONArray("result").getString(0))
            Log.i(TAG, "connect: live view URL = $liveviewStreamUrl")

            startLiveviewStream()
            _connectionState.value = SonyConnectionState.LIVEVIEW_ACTIVE
            Log.i(TAG, "connect: live view stream started")
            true
        } catch (e: Exception) {
            _connectionState.value = SonyConnectionState.ERROR
            _lastError.value = e.message ?: "Unknown error"
            Log.e(TAG, "connect failed: ${e.message}", e)
            false
        }
    }

    /** Disconnect: stop live view, stop the stream reader. */
    suspend fun disconnect() {
        Log.i(TAG, "disconnect")
        liveviewJob?.cancel()
        liveviewJob = null
        _liveviewFrame.value = null
        try {
            rpcCall("stopLiveview")
        } catch (_: Exception) {
            // Camera may already be off — ignore
        }
        _connectionState.value = SonyConnectionState.DISCONNECTED
    }

    // ─── Live view stream ─────────────────────────────────────────────────

    /**
     * Start reading the live view HTTP stream. Parses Sony's 8-byte-header
     * frame format, decodes each JPEG to a Bitmap, and publishes via
     * [liveviewFrame]. Runs until [disconnect] or the stream breaks.
     */
    private fun startLiveviewStream() {
        val streamUrl = liveviewStreamUrl ?: return
        liveviewJob = scope.launch {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(streamUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 5000
                    readTimeout = 0 // no timeout for streaming
                }
                val input = DataInputStream(conn.inputStream)
                Log.i(TAG, "Live view stream connected, reading frames...")

                while (isActive) {
                    // Read 8-byte header
                    val header = ByteArray(LV_HEADER_SIZE)
                    input.readFully(header)

                    // Validate start byte
                    if (header[0] != LV_START_BYTE) {
                        // Re-sync: skip until we find 0xFF
                        Log.w(TAG, "Live view: missed start byte, re-syncing...")
                        var found = false
                        for (i in 1 until header.size) {
                            if (header[i] == LV_START_BYTE) {
                                // Shift — not a full re-sync but avoids crashing
                                found = true
                                break
                            }
                        }
                        if (!found) continue
                    }

                    // Payload size (big-endian, bytes 2-3)
                    val payloadSize = ((header[2].toInt() and 0xFF) shl 8) or (header[3].toInt() and 0xFF)
                    if (payloadSize <= 0 || payloadSize > 10 * 1024 * 1024) {
                        // Sanity check — skip if the size is unreasonable
                        Log.w(TAG, "Live view: implausible payload size $payloadSize, skipping")
                        continue
                    }

                    // Read JPEG payload
                    val jpegData = ByteArray(payloadSize)
                    input.readFully(jpegData)

                    // Decode to Bitmap (no scaling — native live view resolution)
                    val bitmap = BitmapFactory.decodeByteArray(jpegData, 0, jpegData.size)
                    if (bitmap != null) {
                        // NOTE: do NOT recycle the previous frame here — Compose's
                        // Image composable may still be rendering it when the new
                        // one arrives. Let GC collect the old Bitmap (live view
                        // frames are ~1-3 MB each; GC keeps up at 10-15 fps).
                        _liveviewFrame.value = bitmap
                    }
                }
            } catch (e: IOException) {
                if (isActive) {
                    Log.w(TAG, "Live view stream ended: ${e.message}")
                    _connectionState.value = SonyConnectionState.ERROR
                    _lastError.value = "Live view stream terputus: ${e.message}"
                }
            } catch (e: Exception) {
                Log.e(TAG, "Live view stream error: ${e.message}", e)
            } finally {
                conn?.disconnect()
            }
        }
    }

    // ─── Network discovery ───────────────────────────────────────────────

    /**
     * Scan for a Sony camera API server on the phone's current network.
     * Order: the default 10.0.0.1 (camera's own WiFi) first, then a port
     * probe of the whole local subnet (for cameras that joined the router).
     * Returns a reachable, JSON-RPC-verified host, or null.
     */
    suspend fun discoverCameraHost(): String? = withContext(Dispatchers.IO) {
        // 1. Default camera host (camera's WiFi Direct network)
        if (probePort(DEFAULT_HOST) && verifySonyApi(DEFAULT_HOST)) {
            return@withContext DEFAULT_HOST
        }
        // 2. Scan the phone's local subnet(s) for port 10000 + Sony JSON-RPC
        val subnets = localSubnets()
        for (subnet in subnets) {
            val found = scanSubnet(subnet)
            if (found != null) return@withContext found
        }
        null
    }

    /** TCP-connect probe — true if the camera API port is open. */
    private fun probePort(host: String, timeoutMs: Int = 350): Boolean {
        return try {
            Socket().use { s -> s.connect(InetSocketAddress(host, cameraPort), timeoutMs) }
            true
        } catch (_: Exception) {
            false
        }
    }

    /** Verify the host actually speaks the Sony JSON-RPC Camera Remote API. */
    private fun verifySonyApi(host: String): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("http://$host:$cameraPort/sony/camera").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 1500
                readTimeout = 2000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            val probe = JSONObject().apply {
                put("method", "getEvent")
                put("params", JSONArray().put(false))
                put("id", 1)
                put("version", "1.0")
            }
            OutputStreamWriter(conn.outputStream, "UTF-8").use { it.write(probe.toString()) }
            if (conn.responseCode != 200) return false
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            body.contains("\"result\"") || body.contains("\"error\"")
        } catch (_: Exception) {
            false
        } finally {
            conn?.disconnect()
        }
    }

    /** The phone's IPv4 subnets (e.g. "192.168.0"). */
    private fun localSubnets(): List<String> {
        val out = LinkedHashSet<String>()
        try {
            val enums = NetworkInterface.getNetworkInterfaces()
            while (enums.hasMoreElements()) {
                val ni = enums.nextElement() ?: continue
                if (!ni.isUp || ni.isLoopback || !ni.name.startsWith("wlan")) continue
                for (ia in ni.interfaceAddresses) {
                    val ip = (ia.address as? Inet4Address)?.hostAddress ?: continue
                    if (ip.startsWith("127.")) continue
                    out.add(ip.substringBeforeLast('.'))
                }
            }
        } catch (_: Exception) {
        }
        return out.toList()
    }

    /** Scan a /24 subnet for the Sony API — 32 hosts in parallel. */
    private suspend fun scanSubnet(subnet: String): String? = withContext(Dispatchers.IO) {
        var found: String? = null
        val hosts = (1..254).map { "$subnet.$it" }
        hosts.chunked(32).forEach { batch ->
            if (found != null) return@forEach
            coroutineScope {
                batch.map { h ->
                    async(Dispatchers.IO) {
                        if (found == null && probePort(h)) {
                            if (verifySonyApi(h)) found = h
                        }
                    }
                }.forEach { it.await() }
            }
        }
        found
    }

    /** The phone's current WiFi IPv4 address (wlan interfaces only). */
    private fun readPhoneIp(): String? {
        return try {
            val enums = NetworkInterface.getNetworkInterfaces()
            while (enums.hasMoreElements()) {
                val ni = enums.nextElement() ?: continue
                if (!ni.isUp || ni.isLoopback || !ni.name.startsWith("wlan")) continue
                for (ia in ni.interfaceAddresses) {
                    val ip = (ia.address as? Inet4Address)?.hostAddress ?: continue
                    if (!ip.startsWith("127.")) return ip
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Rewrite a live view URL's host to the host that actually answered. Some
     * cameras advertise their self-IP (10.0.0.1) in the live view URL even
     * when reached over the LAN — the stream would then fail to connect.
     */
    private fun rewriteHost(url: String): String {
        return try {
            val u = URL(url)
            if (u.host != cameraHost) {
                val rebuilt = URL("http", cameraHost, u.port, u.file)
                Log.i(TAG, "rewriteHost: $url → $rebuilt")
                rebuilt.toString()
            } else {
                url
            }
        } catch (_: Exception) {
            url
        }
    }

    // ─── Shutter + photo download ─────────────────────────────────────────

    /**
     * Trigger the camera shutter. Returns the URLs of the captured photo(s)
     * on the camera's storage. Use [downloadPhoto] to fetch the JPEG.
     *
     * The camera writes the full-resolution JPEG (24 MP for A7 series) to its
     * card, then returns the URL — this is the ACTUAL photo, not a frame grab.
     */
    suspend fun actTakePicture(): List<String> {
        val result = rpcCall("actTakePicture")
        val resultArray = result.getJSONArray("result")
        if (resultArray.length() == 0) return emptyList()
        // result[0] is an array of URLs
        val urls = resultArray.getJSONArray(0)
        return (0 until urls.length()).map { urls.getString(it) }
    }

    /**
     * Download a photo from the camera by URL. Returns the full-resolution
     * JPEG as a Bitmap (native DSLR resolution, typically 6000×4000 = 24 MP).
     */
    suspend fun downloadPhoto(url: String): Bitmap? {
        return withContext(Dispatchers.IO) {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10000
                readTimeout = 30000
            }
            try {
                if (conn.responseCode != 200) {
                    Log.e(TAG, "downloadPhoto: HTTP ${conn.responseCode} for $url")
                    return@withContext null
                }
                conn.inputStream.use { stream ->
                    BitmapFactory.decodeStream(stream)
                }
            } finally {
                conn.disconnect()
            }
        }
    }

    /**
     * Convenience: trigger shutter + download the first photo. Returns the
     * Bitmap at native DSLR resolution, ready for [CameraCapture.processFrame].
     */
    suspend fun capturePhoto(): Bitmap? {
        val urls = actTakePicture()
        if (urls.isEmpty()) {
            Log.w(TAG, "capturePhoto: no photo URLs returned")
            return null
        }
        Log.i(TAG, "capturePhoto: shutter fired, downloading ${urls.size} photo(s)")
        return downloadPhoto(urls.first())
    }

    // ─── Settings (optional — for future UI) ──────────────────────────────

    /** Get the current shoot mode ("still", "movie", "audio"). */
    suspend fun getShootMode(): String? {
        return try {
            val r = rpcCall("getShootMode")
            r.getJSONArray("result").getString(0)
        } catch (_: Exception) { null }
    }

    /** Set the shoot mode. */
    suspend fun setShootMode(mode: String): Boolean {
        return try {
            rpcCall("setShootMode", JSONArray().put(mode))
            true
        } catch (_: Exception) { false }
    }
}

// ─── Helpers ───────────────────────────────────────────────────────────────

/** Sony camera connection state. */
enum class SonyConnectionState {
    DISCONNECTED,
    CONNECTING,
    LIVEVIEW_ACTIVE,
    ERROR,
}

/** Sony API returned an error code. */
class SonyApiException(val code: Int, override val message: String, val method: String) : Exception(message)
