package com.saatiril.andro.camera

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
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
import java.net.HttpURLConnection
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
    private val cameraHost: String = DEFAULT_HOST,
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
    }

    private val baseUrl = "http://$cameraHost:$cameraPort/sony/camera"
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

    private var liveviewJob: Job? = null
    private var liveviewStreamUrl: String? = null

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
            liveviewStreamUrl = result.getJSONArray("result").getString(0)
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
