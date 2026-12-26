package com.saatiril.andro.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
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
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStreamWriter
import java.lang.System.currentTimeMillis
import java.net.DatagramPacket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.Socket
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * ═════════════════════════════════════════════════════════════════════════
 * SonyCameraRemote — Sony camera remote client (AUDITED from AlphaBooth)
 * ═════════════════════════════════════════════════════════════════════════
 *
 * The connect sequence, endpoints and liveview parsing below were ported
 * from AlphaBooth.apk — decompiled and verified working with the user's
 * camera (Sony A7 IV over the camera's DIRECT WiFi):
 *
 *   1. NEW-GEN CAMERAS (A7 IV etc.) serve the CLASSIC JSON-RPC Remote API
 *      at   http://192.168.122.1:8080/sony/camera   ← the proven endpoint
 *      (NOT 10.0.0.1:10000, and NOT a WebSocket — both were wrong guesses).
 *      We probe 192.168.122.1:8080 FIRST.
 *
 *   2. Connection sequence (AlphaBooth "connect"):
 *        startRecMode            — tolerate any failure (may already be on)
 *        setPostviewImageSize("Original") — tolerate failure; this makes
 *            actTakePicture return the FULL-RESOLUTION photo URL (not the
 *            2 MP postview) → real 24 MP output for the photobooth.
 *        startLiveview → HTTP GET stream URL.
 *
 *   3. Liveview framing — REAL Sony format (AlphaBooth "parseSonyLiveviewLoop"):
 *        common header: FF <type> <2B size> <4B seq>  (types 0x01/0x02/0x11)
 *        payload header (128 B): 24 35 68 79 ("$5hy") start code,
 *            3-byte JPEG size, 1-byte padding size
 *        JPEG data, then padding. A raw-MJPEG fallback parser covers
 *        cameras that stream plain JPEG boundaries (FFD8…FFD9).
 *
 *   4. Shutter = actTakePicture → result[0][0] postview URL → HTTP GET
 *      download. The camera's physical shutter fires during capture.
 *
 *   5. WiFi network pinning is kept (camera WiFi has no internet, Android
 *      may otherwise route via mobile data).
 *
 * The WebSocket port 10010 path is retained only as a LAST-resort fallback.
 */
class SonyCameraRemote(
    private val context: Context? = null,
    private var cameraHost: String = SMART_HOST,
    private var cameraPort: Int = SMART_PORT,
) {
    companion object {
        private const val TAG = "SonyCameraRemote"

        /** NEW-generation cameras (A7 IV+) sit here on their DIRECT WiFi — PROVEN endpoint. */
        const val SMART_HOST = "192.168.122.1"
        const val SMART_PORT = 8080

        /** OLD-generation cameras ("Smart Remote Embedded") sit here. */
        const val DEFAULT_HOST = "10.0.0.1"
        const val DEFAULT_PORT = 10000

        /** New-generation WebSocket service port (fallback only). */
        const val NEWGEN_HOST = "192.168.122.1"
        const val SOUP_PORT = 10010

        /** Probe order — the AlphaBooth-proven endpoint first. */
        private val PROBE_ENDPOINTS = listOf(
            SMART_HOST to SMART_PORT,     // 192.168.122.1:8080  ← works with A7 IV
            DEFAULT_HOST to DEFAULT_PORT, // 10.0.0.1:10000      ← old generation
            SMART_HOST to DEFAULT_PORT,   // cross combos, just in case
            DEFAULT_HOST to SMART_PORT,
        )
        private val SOUP_PATHS = listOf("/", "/socket")

        /** Sony liveview payload header start code bytes: 0x24 0x35 0x68 0x79 ("$5hy"). */
        private const val LV_START_CODE_0 = 0x24
        private const val LV_START_CODE_1 = 0x35
        private const val LV_START_CODE_2 = 0x68
        private const val LV_START_CODE_3 = 0x79
        private const val LV_PAYLOAD_HEADER_SIZE = 128
        private const val LV_COMMON_REST_SIZE = 6

        /** Max plausible JPEG payload inside one liveview packet (AlphaBooth bound). */
        private const val LV_MAX_JPEG = 8 * 1024 * 1024
        /** Max buffered frame in the raw-MJPEG fallback parser. */
        private const val MJPEG_MAX_FRAME = 6 * 1024 * 1024

        /** Auto-reconnect cadence while the camera is unreachable. */
        private const val AUTO_RETRY_MS = 4000L

        private const val SSDP_TIMEOUT_MS = 1500
        private const val SSDP_GROUP = "239.255.255.250"
        private const val SSDP_PORT = 1900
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

    /** The phone's current WiFi IP — 192.168.0.x = router, 10.0.x / 192.168.122.x = camera. */
    private val _phoneIp = MutableStateFlow<String?>(null)
    val phoneIp: StateFlow<String?> = _phoneIp.asStateFlow()

    /** Live network probe results, e.g. "192.168.122.1:8080 API✓ 10.0.0.1:10000 ✗" — shown in the UI. */
    private val _diagnostics = MutableStateFlow("")
    val diagnostics: StateFlow<String> = _diagnostics.asStateFlow()

    /** Last message seen from the new-generation WebSocket (camera responses). */
    private val _soupLog = MutableStateFlow<String?>(null)
    val soupLog: StateFlow<String?> = _soupLog.asStateFlow()

    private var liveviewJob: Job? = null
    private var liveviewStreamUrl: String? = null

    // ─── WiFi network binding (camera WiFi has no internet) ───────────────
    // Without this, Android may route our HTTP requests through MOBILE DATA
    // and the camera (10.0.0.1 / 192.168.122.1) is never reachable.
    @Volatile private var boundNetwork: Network? = null
    private var netCallback: ConnectivityManager.NetworkCallback? = null

    private fun bindWifiNetwork() {
        val ctx = context ?: return
        if (netCallback != null) return
        try {
            val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    boundNetwork = network
                    Log.i(TAG, "net-bind: WiFi pinned — camera traffic stays on WiFi")
                }
                override fun onLost(network: Network) {
                    if (boundNetwork == network) boundNetwork = null
                }
            }
            cm.requestNetwork(request, cb)
            netCallback = cb
        } catch (e: Exception) {
            Log.w(TAG, "net-bind failed: ${e.message}")
        }
    }

    private fun unbindWifiNetwork() {
        val ctx = context ?: return
        netCallback?.let { cb ->
            try { ctx.getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) } catch (_: Exception) {}
        }
        netCallback = null
        boundNetwork = null
    }

    /** Open an HttpURLConnection PINNED to the WiFi network (falls back to default). */
    private fun openHttp(url: URL): HttpURLConnection {
        val net = boundNetwork
        val conn = if (net != null) net.openConnection(url) else url.openConnection()
        return conn as HttpURLConnection
    }

    /** A TCP socket that routes through the WiFi network. */
    private fun probeSocket(): Socket {
        val net = boundNetwork ?: return Socket()
        return try { net.socketFactory.createSocket() } catch (_: Exception) { Socket() }
    }

    // ─── Auto-connect engine ─────────────────────────────────────────────
    private var autoConnectJob: Job? = null
    private var lastScanMs: Long = 0
    private var lastSsdpMs: Long = 0
    private val _newGenHost = MutableStateFlow<String?>(null)

    /**
     * Start the auto-reconnect loop. While ON:
     *  1. Bind traffic to WiFi (see bindWifiNetwork)
     *  2. Probe the endpoints in AlphaBooth-proven order:
     *     192.168.122.1:8080 first, then 10.0.0.1:10000, cross combos,
     *     SSDP, subnet scan (ports 8080/10000/10010)
     *  3. JSON-RPC API found → full connect; only if nothing answers,
     *     the WebSocket (10010) path is tried as a last resort
     */
    fun startAutoConnect() {
        if (autoConnectJob?.isActive == true) return
        bindWifiNetwork()
        autoConnectJob = scope.launch {
            Log.i(TAG, "auto-connect: watching for Sony camera (8080/10000 JSON-RPC + WS fallback)")
            while (isActive) {
                _phoneIp.value = readPhoneIp()
                val live = _connectionState.value == SonyConnectionState.LIVEVIEW_ACTIVE
                if (!live) {
                    val endpoint = resolveCameraEndpoint()
                    if (endpoint != null) {
                        if (endpoint.host != cameraHost) cameraHost = endpoint.host
                        if (endpoint.port != cameraPort) cameraPort = endpoint.port
                        Log.i(TAG, "auto-connect: camera API at $cameraHost:$cameraPort")
                        if (!connect()) delay(AUTO_RETRY_MS)
                    } else {
                        val ng = _newGenHost.value
                        if (ng != null && !soupConnected) {
                            _connectionState.value = SonyConnectionState.CONNECTING
                            connectSoup(ng)
                        }
                        delay(AUTO_RETRY_MS)
                    }
                } else {
                    delay(3000)
                }
            }
        }
    }

    /** Stop the auto-reconnect loop, unbind the WiFi network, disconnect. */
    fun stopAutoConnect() {
        autoConnectJob?.cancel()
        autoConnectJob = null
        unbindWifiNetwork()
        scope.launch { disconnect() }
    }

    // ─── JSON-RPC (classic Sony Remote API — 192.168.122.1:8080 / 10.0.0.1:10000) ───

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
            val conn = openHttp(URL(url)).apply {
                requestMethod = "POST"
                connectTimeout = 4000   // AlphaBooth: connect 4 s
                readTimeout = 12000      // AlphaBooth: read 12 s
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
                val error = json.opt("error")
                if (error is JSONArray && error.length() >= 2) {
                    throw SonyApiException(error.getInt(0), error.getString(1), method)
                }
                json
            } finally {
                conn.disconnect()
            }
        }
    }

    // ─── Connection lifecycle (AlphaBooth sequence) ────────────────────────

    suspend fun connect(): Boolean {
        return try {
            _connectionState.value = SonyConnectionState.CONNECTING
            _lastError.value = null
            Log.i(TAG, "connect: $cameraHost:$cameraPort")

            // 1. startRecMode — tolerate ANY failure (camera may already be in rec mode;
            //    AlphaBooth wraps this in runCatching and proceeds regardless).
            try {
                rpcCall("startRecMode")
            } catch (e: Exception) {
                Log.w(TAG, "startRecMode tolerated: ${e.message}")
            }

            // 2. FULL-RESOLUTION photos: actTakePicture's postview URL follows this
            //    setting ("Original" = the actual sensor output, e.g. 24 MP).
            //    Tolerated — cameras without this API simply keep their default.
            try {
                rpcCall("setPostviewImageSize", JSONArray().put("Original"))
                Log.i(TAG, "connect: postview size = Original (full-resolution photos)")
            } catch (e: Exception) {
                Log.w(TAG, "setPostviewImageSize tolerated: ${e.message}")
            }

            // 3. startLiveview → stream URL
            val result = rpcCall("startLiveview")
            liveviewStreamUrl = rewriteHost(result.getJSONArray("result").getString(0))
            Log.i(TAG, "connect: live view URL = $liveviewStreamUrl")

            startLiveviewStream()
            _connectionState.value = SonyConnectionState.LIVEVIEW_ACTIVE
            true
        } catch (e: Exception) {
            _connectionState.value = SonyConnectionState.ERROR
            _lastError.value = e.message ?: "Unknown error"
            Log.e(TAG, "connect failed: ${e.message}", e)
            false
        }
    }

    suspend fun disconnect() {
        Log.i(TAG, "disconnect")
        liveviewJob?.cancel()
        liveviewJob = null
        _liveviewFrame.value = null
        try { soupWs?.close(1000, "disconnect") } catch (_: Exception) {}
        soupWs = null
        soupConnected = false
        soupApiConfirmed = false
        try {
            rpcCall("stopLiveview")
        } catch (_: Exception) {
        }
        _connectionState.value = SonyConnectionState.DISCONNECTED
    }

    // ─── Live view HTTP stream (REAL Sony framing — AlphaBooth port) ──────

    private fun startLiveviewStream() {
        val streamUrl = liveviewStreamUrl ?: return
        liveviewJob = scope.launch(Dispatchers.IO) {
            var conn: HttpURLConnection? = null
            try {
                conn = openHttp(URL(streamUrl)).apply {
                    connectTimeout = 5000
                    readTimeout = 0 // stream forever
                }
                val input = DataInputStream(BufferedInputStream(conn.inputStream, 32768))
                Log.i(TAG, "Live view stream connected, reading frames...")

                // Sniff the first 2 bytes: 0xFF 0x01/0x02/0x11 = Sony liveview
                // framing; anything else = raw MJPEG (JPEG SOI/EOI boundaries).
                val first = input.read()
                val second = input.read()
                if (first < 0 || second < 0) {
                    Log.w(TAG, "Live view: empty stream")
                    return@launch
                }
                val isSonyFrame = first == 0xFF && (second == 0x01 || second == 0x02 || second == 0x11)
                if (isSonyFrame) {
                    parseSonyLiveviewLoop(first, second, input) { isActive }
                } else {
                    parseMjpegLoop(first, second, input) { isActive }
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

    /**
     * Sony liveview framing (AlphaBooth "parseSonyLiveviewLoop"):
     *   common header : FF <type> <2B size> <4B seq>
     *   commonRest    : 6 bytes
     *   payloadHeader : 128 bytes — starts 24 35 68 79, JPEG size @ [4..6], padding @ [7]
     *   JPEG data     : jpegSize bytes
     *   padding       : paddingSize bytes
     * Only payload type 0x01 carries the JPEG live view frames.
     */
    private fun parseSonyLiveviewLoop(
        initialFirst: Int,
        initialSecond: Int,
        dis: DataInputStream,
        isAlive: () -> Boolean,
    ) {
        var first = initialFirst
        var second = initialSecond
        val payloadHeader = ByteArray(LV_PAYLOAD_HEADER_SIZE)
        val commonRest = ByteArray(LV_COMMON_REST_SIZE)

        while (isAlive()) {
            if (first != 0xFF) {
                // Re-sync: hunt for the next 0xFF start byte
                first = dis.read()
                if (first >= 0) second = dis.read()
                if (first < 0 || second < 0) break
            } else {
                val payloadType = second
                try {
                    dis.readFully(commonRest)
                    dis.readFully(payloadHeader)
                } catch (_: IOException) {
                    break
                }

                val isValidStartCode =
                    (payloadHeader[0].toInt() and 0xFF) == LV_START_CODE_0 &&
                        (payloadHeader[1].toInt() and 0xFF) == LV_START_CODE_1 &&
                        (payloadHeader[2].toInt() and 0xFF) == LV_START_CODE_2 &&
                        (payloadHeader[3].toInt() and 0xFF) == LV_START_CODE_3
                val jpegSize = ((payloadHeader[4].toInt() and 0xFF) shl 16) or
                    ((payloadHeader[5].toInt() and 0xFF) shl 8) or
                    (payloadHeader[6].toInt() and 0xFF)
                val paddingSize = payloadHeader[7].toInt() and 0xFF

                if (isValidStartCode && jpegSize in 1..LV_MAX_JPEG) {
                    try {
                        val jpeg = ByteArray(jpegSize)
                        dis.readFully(jpeg)
                        skipFully(dis, paddingSize)
                        if (payloadType == 0x01) {
                            val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
                            if (bitmap != null) _liveviewFrame.value = bitmap
                        }
                    } catch (_: IOException) {
                        break
                    }
                }
                // Next packet
                first = dis.read()
                if (first >= 0) second = dis.read()
                if (first < 0 || second < 0) break
            }
        }
    }

    /** Raw MJPEG fallback: scan JPEG SOI (FFD8) → EOI (FFD9) boundaries (AlphaBooth "parseMjpegLoop"). */
    private fun parseMjpegLoop(firstByte: Int, secondByte: Int, input: InputStream, isAlive: () -> Boolean) {
        val buffer = ByteArrayOutputStream(64 * 1024)
        var prev = firstByte and 0xFF
        var curr = secondByte and 0xFF
        var inFrame = prev == 0xFF && curr == 0xD8
        if (inFrame) {
            buffer.write(firstByte)
            buffer.write(secondByte)
        }
        while (isAlive()) {
            val next = input.read()
            if (next < 0) break
            if (!inFrame) {
                if (prev == 0xFF && next == 0xD8) {
                    buffer.reset()
                    buffer.write(0xFF)
                    buffer.write(0xD8)
                    inFrame = true
                }
            } else {
                buffer.write(next)
                if (prev == 0xFF && next == 0xD9) {
                    val bytes = buffer.toByteArray()
                    val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    if (bmp != null) _liveviewFrame.value = bmp
                    inFrame = false
                } else if (buffer.size() > MJPEG_MAX_FRAME) {
                    buffer.reset()
                    inFrame = false
                }
            }
            prev = next
        }
    }

    /** Skip exactly [n] bytes, tolerating short skips (DataInputStream has no skipFully). */
    private fun skipFully(dis: DataInputStream, n: Int) {
        var remaining = n.toLong()
        while (remaining > 0) {
            val skipped = dis.skip(remaining)
            if (skipped <= 0) {
                val peek = dis.read()
                if (peek < 0) break
                remaining -= 1
            } else {
                remaining -= skipped
            }
        }
    }

    // ─── Network discovery + diagnostics ──────────────────────────────────

    /**
     * Find the camera's JSON-RPC endpoint on the CURRENT network:
     *  1. Direct probes in priority order — 192.168.122.1:8080 (AlphaBooth,
     *     new-gen) then 10.0.0.1:10000 (old-gen) then cross combos
     *  2. SSDP M-SEARCH every 15 s → description URLs → probe hosts
     *  3. Full /24 subnet scan every 30 s (cooldown) — ports 8080/10000/10010
     * Updates [diagnostics] + [_newGenHost] for the UI. Returns the verified
     * endpoint, or null (nothing classic found → caller may try WebSocket).
     */
    private suspend fun resolveCameraEndpoint(): SonyEndpoint? = withContext(Dispatchers.IO) {
        var found: SonyEndpoint? = null
        val newGenHosts = LinkedHashSet<String>()
        val notes = StringBuilder()

        for ((h, p) in PROBE_ENDPOINTS) {
            if (probePort(h, p, 400)) {
                if (verifySonyApi(h, p)) {
                    if (found == null) found = SonyEndpoint(h, p)
                    notes.append("$h:$p API✓ ")
                } else {
                    notes.append("$h:$p open(API✗) ")
                }
            } else {
                notes.append("$h:$p ✗ ")
            }
        }

        // SSDP — every 15 s (cameras joined to the router LAN advertise here)
        if (currentTimeMillis() - lastSsdpMs > 15_000) {
            lastSsdpMs = currentTimeMillis()
            val locations = ssdpSearch()
            if (locations.isNotEmpty()) {
                notes.append("SSDP:${locations.size} ")
                for (u in locations.take(4)) {
                    val desc = fetchDescription(u) ?: continue
                    val seen = LinkedHashSet<Pair<String, Int>>()  // host+port parsed from the description
                    Regex("http://(\\d+\\.\\d+\\.\\d+\\.\\d+):(\\d+)").findAll(desc).forEach { m ->
                        val host = m.groupValues[1]
                        val port = m.groupValues[2].toIntOrNull() ?: return@forEach
                        seen.add(host to port)
                    }
                    for ((dh, dp) in seen) {
                        when {
                            found == null && dp in listOf(SMART_PORT, DEFAULT_PORT) && verifySonyApi(dh, dp) ->
                                found = SonyEndpoint(dh, dp)
                            dp == SOUP_PORT -> newGenHosts.add(dh)
                        }
                    }
                }
            }
        }

        // Last resort: full subnet scan (camera on router LAN, SSDP blocked)
        if (found == null && currentTimeMillis() - lastScanMs > 30_000) {
            lastScanMs = currentTimeMillis()
            for (s in localSubnets()) {
                val scanned = scanSubnet(s, newGenHosts) ?: continue
                if (found == null) found = scanned
            }
        }

        _newGenHost.value = newGenHosts.firstOrNull { it == NEWGEN_HOST } ?: newGenHosts.firstOrNull()
        _diagnostics.value = notes.toString().trim().ifEmpty { "-" }
        found
    }

    /** TCP-connect probe — true if the port is open (routes via bound WiFi). */
    private fun probePort(host: String, port: Int, timeoutMs: Int = 350): Boolean {
        return try {
            val sock = probeSocket()
            try {
                sock.connect(InetSocketAddress(host, port), timeoutMs)
                true
            } finally {
                try { sock.close() } catch (_: Exception) {}
            }
        } catch (_: Exception) {
            false
        }
    }

    /** Verify the host speaks the Sony JSON-RPC Camera Remote API. */
    private fun verifySonyApi(host: String, port: Int): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            conn = openHttp(URL("http://$host:$port/sony/camera")).apply {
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

    /** SSDP M-SEARCH — returns LOCATION URLs from responding devices. */
    private fun ssdpSearch(): List<String> {
        val locations = LinkedHashSet<String>()
        try {
            val msearch = "M-SEARCH * HTTP/1.1\r\n" +
                "HOST: $SSDP_GROUP:$SSDP_PORT\r\n" +
                "MAN: \"ssdp:discover\"\r\n" +
                "MX: 2\r\n" +
                "ST: ssdp:all\r\n\r\n"
            val payload = msearch.toByteArray()
            val sock = MulticastSocket()
            sock.soTimeout = SSDP_TIMEOUT_MS
            val target = InetAddress.getByName(SSDP_GROUP)
            for (ni in wifiInterfaces()) {
                try { sock.networkInterface = ni } catch (_: Exception) {}
                try { sock.send(DatagramPacket(payload, payload.size, target, SSDP_PORT)) } catch (_: Exception) {}
            }
            val buf = ByteArray(4096)
            repeat(8) {
                try {
                    val rp = DatagramPacket(buf, buf.size)
                    sock.receive(rp)
                    val s = String(buf, 0, rp.length, Charsets.ISO_8859_1)
                    Regex("(?i)^LOCATION:\\s*(\\S+)", RegexOption.MULTILINE).find(s)?.let {
                        locations.add(it.groupValues[1])
                    }
                } catch (_: Exception) {
                    return@repeat
                }
            }
            sock.close()
        } catch (_: Exception) {
        }
        return locations.toList()
    }

    /** GET a device description (SSDP LOCATION) — used to find API endpoints. */
    private fun fetchDescription(url: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = openHttp(URL(url)).apply {
                requestMethod = "GET"
                connectTimeout = 2000
                readTimeout = 2000
            }
            if (conn.responseCode != 200) return null
            conn.inputStream.bufferedReader().use { it.readText() }.take(30000)
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun wifiInterfaces(): List<NetworkInterface> {
        val out = ArrayList<NetworkInterface>()
        try {
            val enums = NetworkInterface.getNetworkInterfaces()
            while (enums.hasMoreElements()) {
                val ni = enums.nextElement() ?: continue
                if (!ni.isUp || ni.isLoopback || !ni.name.startsWith("wlan")) continue
                out.add(ni)
            }
        } catch (_: Exception) {
        }
        return out
    }

    /** The phone's IPv4 subnets (e.g. "192.168.0"). */
    private fun localSubnets(): List<String> {
        val out = LinkedHashSet<String>()
        for (ni in wifiInterfaces()) {
            for (ia in ni.interfaceAddresses) {
                val ip = (ia.address as? Inet4Address)?.hostAddress ?: continue
                if (!ip.startsWith("127.")) out.add(ip.substringBeforeLast('.'))
            }
        }
        return out.toList()
    }

    /** Scan a /24 subnet: probe ports 8080 + 10000 (JSON-RPC) + 10010 (WebSocket). */
    private suspend fun scanSubnet(subnet: String, newGenOut: MutableSet<String>): SonyEndpoint? = withContext(Dispatchers.IO) {
        var found: SonyEndpoint? = null
        val hosts = (1..254).map { "$subnet.$it" }
        hosts.chunked(32).forEach { batch ->
            if (found != null) return@forEach
            coroutineScope {
                batch.map { h ->
                    async(Dispatchers.IO) {
                        if (found == null && probePort(h, SMART_PORT, 300)) {
                            if (verifySonyApi(h, SMART_PORT)) found = SonyEndpoint(h, SMART_PORT)
                        }
                        if (found == null && probePort(h, DEFAULT_PORT, 300)) {
                            if (verifySonyApi(h, DEFAULT_PORT)) found = SonyEndpoint(h, DEFAULT_PORT)
                        }
                        if (probePort(h, SOUP_PORT, 300)) newGenOut.add(h)
                    }
                }.forEach { it.await() }
            }
        }
        found
    }

    /** The phone's current WiFi IPv4 address. */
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

    /** Rewrite a live view URL's host to the host that actually answered. */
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

    // ─── NEW-GENERATION WebSocket (port 10010) — LAST-RESORT FALLBACK ─────
    // Kept from the previous iteration. The classic JSON-RPC API at
    // 192.168.122.1:8080 (above) is the proven path for the A7 IV; this
    // WebSocket attempt only runs when no JSON-RPC endpoint answers.

    private var soupWs: WebSocket? = null
    @Volatile private var soupConnected = false
    @Volatile private var soupApiConfirmed = false
    private var soupShotDeferred: CompletableDeferred<List<String>>? = null

    private fun okhttpClient(): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS) // stream forever
        boundNetwork?.let { builder.socketFactory(it.socketFactory) }
        return builder.build()
    }

    private suspend fun connectSoup(host: String) {
        Log.i(TAG, "soup: connecting WebSocket to $host:$SOUP_PORT")
        for (path in SOUP_PATHS) {
            if (soupOpen(host, path)) {
                _soupLog.value = "WS $host$path terbuka — probing protokol..."
                return
            }
        }
        Log.w(TAG, "soup: all WS paths failed on $host")
        _soupLog.value = "ws $host gagal"
    }

    /** Open one WebSocket path; true if the handshake completed. */
    private suspend fun soupOpen(host: String, path: String): Boolean = withContext(Dispatchers.IO) {
        val latch = CountDownLatch(1)
        var opened = false
        try {
            val client = okhttpClient()
            val req = Request.Builder().url("ws://$host:$SOUP_PORT$path").build()
            soupWs = client.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    opened = true
                    latch.countDown()
                    onSoupOpen(webSocket)
                }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (!opened) latch.countDown()
                    Log.w(TAG, "soup: failure on $path: ${t.message} (HTTP ${response?.code})")
                }
                override fun onMessage(webSocket: WebSocket, text: String) {
                    onSoupText(text)
                }
                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    onSoupBytes(bytes)
                }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    soupConnected = false
                }
            })
        } catch (e: Exception) {
            Log.w(TAG, "soup: open error ${e.message}")
            latch.countDown()
        }
        latch.await(6, TimeUnit.SECONDS)
        opened
    }

    private fun soupSend(id: Int, method: String, params: JSONArray?, extra: String? = null) {
        val ws = soupWs ?: return
        val msg = JSONObject().apply {
            put("id", id)
            put("method", method)
            if (params != null) put("params", params)
            if (extra != null) put("type", extra)
        }
        try { ws.send(msg.toString()) } catch (_: Exception) {}
    }

    private fun onSoupOpen(ws: WebSocket) {
        soupConnected = true
        Log.i(TAG, "soup: WebSocket OPEN — probing methods")
        // Probe in 3 message shapes (whichever the camera accepts, it answers)
        soupSend(1, "getVersions", JSONArray().put(0))                    // plain JSON-RPC
        soupSend(2, "getCameraStatus", JSONArray().put(0), "request")     // with type field
        soupSend(3, "getVersions", JSONArray().put(0), "request")         // variant combo
        // Connection sequence — mirrors the classic API (same method names):
        soupSend(10, "startRecMode", JSONArray(), "request")
        soupSend(11, "startLiveview", JSONArray(), "request")
    }

    private fun onSoupText(text: String) {
        _soupLog.value = text.take(200)
        soupApiConfirmed = true
        try {
            val json = JSONObject(text)
            val id = json.optInt("id", -1)
            when (id) {
                11 -> {
                    // startLiveview response — classic API returns a stream URL
                    val res = json.opt("result")
                    if (res is JSONArray && res.length() > 0) {
                        val u = res.opt(0)
                        if (u is String && u.startsWith("http")) {
                            liveviewStreamUrl = rewriteHost(u)
                            Log.i(TAG, "soup: liveview URL $liveviewStreamUrl")
                            startLiveviewStream()
                            _connectionState.value = SonyConnectionState.LIVEVIEW_ACTIVE
                        }
                    }
                }
                20 -> {
                    // actTakePicture response — collect photo URLs
                    val urls = ArrayList<String>()
                    val res = json.opt("result")
                    if (res is JSONArray) {
                        for (i in 0 until res.length()) {
                            when (val e = res.opt(i)) {
                                is String -> urls.add(e)
                                is JSONArray -> for (j in 0 until e.length()) {
                                    (e.opt(j) as? String)?.let { urls.add(it) }
                                }
                            }
                        }
                    }
                    soupShotDeferred?.complete(urls)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "soup: non-JSON message: ${text.take(60)}")
        }
    }

    private fun onSoupBytes(b: ByteString) {
        // Binary frames = live view images (new-gen cameras stream via the WS)
        val data = b.toByteArray()
        val bitmap = when {
            data.size > 2 && data[0] == 0xFF.toByte() && data[1] == 0xD8.toByte() ->
                BitmapFactory.decodeByteArray(data, 0, data.size)               // raw JPEG
            data.size > LV_PAYLOAD_HEADER_SIZE + 100 && data[0] == 0xFF.toByte() -> {
                // Sony liveview packet: 8-byte common header + 128-byte payload header + JPEG
                decodeSonyPacketPayload(data)
            }
            else -> null
        }
        if (bitmap != null) {
            soupApiConfirmed = true
            _liveviewFrame.value = bitmap
            if (_connectionState.value != SonyConnectionState.LIVEVIEW_ACTIVE) {
                Log.i(TAG, "soup: live view frames arriving (${data.size} bytes)")
                _connectionState.value = SonyConnectionState.LIVEVIEW_ACTIVE
            }
        }
    }

    /** Decode a full Sony liveview packet (common header + payload header + JPEG + padding). */
    private fun decodeSonyPacketPayload(data: ByteArray): Bitmap? {
        if (data.size <= 8 + LV_PAYLOAD_HEADER_SIZE) return null
        val ph = data
        val off = 8 // skip common header
        val valid =
            (ph[off].toInt() and 0xFF) == LV_START_CODE_0 &&
                (ph[off + 1].toInt() and 0xFF) == LV_START_CODE_1 &&
                (ph[off + 2].toInt() and 0xFF) == LV_START_CODE_2 &&
                (ph[off + 3].toInt() and 0xFF) == LV_START_CODE_3
        if (!valid) return null
        val jpegSize = ((ph[off + 4].toInt() and 0xFF) shl 16) or
            ((ph[off + 5].toInt() and 0xFF) shl 8) or
            (ph[off + 6].toInt() and 0xFF)
        if (jpegSize !in 1..LV_MAX_JPEG) return null
        if (off + LV_PAYLOAD_HEADER_SIZE + jpegSize > data.size) return null
        return BitmapFactory.decodeByteArray(data, off + LV_PAYLOAD_HEADER_SIZE, jpegSize)
    }

    /** New-gen shutter: actTakePicture over the WebSocket, then HTTP download. */
    private suspend fun soupCapturePhoto(): Bitmap? {
        if (!soupConnected || soupWs == null) return null
        val deferred = CompletableDeferred<List<String>>()
        soupShotDeferred = deferred
        soupSend(20, "actTakePicture", JSONArray().put(0), "request")
        val urls = withTimeoutOrNull(20000) { deferred.await() } ?: return null
        val url = urls.firstOrNull() ?: return null
        Log.i(TAG, "soupCapturePhoto: shutter fired → $url")
        return downloadPhoto(url)
    }

    // ─── Shutter + photo download ─────────────────────────────────────────

    suspend fun actTakePicture(): List<String> {
        val result = rpcCall("actTakePicture")
        val resultArray = result.getJSONArray("result")
        if (resultArray.length() == 0) return emptyList()
        val urls = resultArray.getJSONArray(0)
        return (0 until urls.length()).map { urls.getString(it) }
    }

    suspend fun downloadPhoto(url: String): Bitmap? {
        return withContext(Dispatchers.IO) {
            val conn = openHttp(URL(url)).apply {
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
     * Trigger the shutter + download the photo. Handles BOTH generations:
     * new-gen (WebSocket) first, then the classic JSON-RPC API.
     */
    suspend fun capturePhoto(): Bitmap? {
        if (soupConnected) {
            val bmp = soupCapturePhoto()
            if (bmp != null) return bmp
            Log.w(TAG, "capturePhoto: new-gen capture returned nothing — trying classic API")
        }
        val urls = actTakePicture()
        if (urls.isEmpty()) {
            Log.w(TAG, "capturePhoto: no photo URLs returned")
            return null
        }
        Log.i(TAG, "capturePhoto: shutter fired, downloading ${urls.size} photo(s)")
        return downloadPhoto(urls.first())
    }

    // ─── Settings (optional — for future UI) ──────────────────────────────

    suspend fun getShootMode(): String? {
        return try {
            val r = rpcCall("getShootMode")
            r.getJSONArray("result").getString(0)
        } catch (_: Exception) { null }
    }

    suspend fun setShootMode(mode: String): Boolean {
        return try {
            rpcCall("setShootMode", JSONArray().put(mode))
            true
        } catch (_: Exception) { false }
    }
}

// ─── Helpers ───────────────────────────────────────────────────────────────

/** A discovered Sony JSON-RPC endpoint (host + port). */
private data class SonyEndpoint(val host: String, val port: Int)

/** Sony camera connection state. */
enum class SonyConnectionState {
    DISCONNECTED,
    CONNECTING,
    LIVEVIEW_ACTIVE,
    ERROR,
}

/** Sony API returned an error code. */
class SonyApiException(val code: Int, override val message: String, val method: String) : Exception(message)
