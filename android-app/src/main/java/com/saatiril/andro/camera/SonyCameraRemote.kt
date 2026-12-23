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
import java.io.DataInputStream
import java.io.IOException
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
 * SonyCameraRemote — Sony camera remote client (BOTH generations)
 * ═════════════════════════════════════════════════════════════════════════
 *
 * Two Sony generations, both supported:
 *
 *  OLD (A7 III era and earlier — "Smart Remote Embedded"):
 *    - Camera AP: DIRECT-xxxx, camera at 10.0.0.1
 *    - JSON-RPC over HTTP: http://10.0.0.1:10000/sony/camera
 *    - startRecMode → startLiveview (HTTP stream) → actTakePicture
 *
 *  NEW (A7 IV / A7R V / A1 era — "Creators' App" protocol):
 *    - Camera AP: DIRECT-xxxx, camera at 192.168.122.1
 *    - WebSocket JSON protocol on port 10010 (probed + attempted here)
 *    - Discovered via SSDP (M-SEARCH) + candidate host probing
 *
 * CRITICAL ANDROID DETAIL — WiFi networks "without internet":
 *   Android routes sockets through MOBILE DATA when the WiFi has no
 *   internet (the camera's WiFi never does). We bind ALL camera traffic
 *   to the WiFi transport via ConnectivityManager.requestNetwork so the
 *   requests actually reach the camera.
 */
class SonyCameraRemote(
    private val context: Context? = null,
    private var cameraHost: String = DEFAULT_HOST,
    private val cameraPort: Int = DEFAULT_PORT,
) {
    companion object {
        private const val TAG = "SonyCameraRemote"

        /** OLD-generation cameras sit here on their DIRECT WiFi. */
        const val DEFAULT_HOST = "10.0.0.1"
        /** NEW-generation cameras (A7 IV+, Creators' App era) sit here. */
        const val NEWGEN_HOST = "192.168.122.1"
        const val DEFAULT_PORT = 10000
        /** New-generation WebSocket service port. */
        const val SOUP_PORT = 10010

        private val PROBE_HOSTS = listOf(DEFAULT_HOST, NEWGEN_HOST)
        private val SOUP_PATHS = listOf("/", "/socket")

        // Sony live view frame header is 8 bytes: marker + type + 2-byte size + 4-byte seq/time
        private const val LV_HEADER_SIZE = 8
        private const val LV_START_BYTE: Byte = 0xFF.toByte()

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

    /** The phone's current WiFi IP — 192.168.x = router, 10.0.x / 192.168.122.x = camera. */
    private val _phoneIp = MutableStateFlow<String?>(null)
    val phoneIp: StateFlow<String?> = _phoneIp.asStateFlow()

    /** Live network probe results, e.g. "192.168.122.1:10010 ✓ 10.0.0.1 ✗" — shown in the UI. */
    private val _diagnostics = MutableStateFlow("")
    val diagnostics: StateFlow<String> = _diagnostics.asStateFlow()

    /** Last message seen from the new-generation WebSocket (camera responses). */
    private val _soupLog = MutableStateFlow<String?>(null)
    val soupLog: StateFlow<String?> = _soupLog.asStateFlow()

    private var liveviewJob: Job? = null
    private var liveviewStreamUrl: String? = null

    // ─── WiFi network binding (camera WiFi has no internet) ───────────────
    // Without this, Android routes our HTTP requests through MOBILE DATA and
    // the camera (10.0.0.1 / 192.168.122.1) is never reachable.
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
     *  2. Probe 10.0.0.1 / 192.168.122.1 on ports 10000 (old API) + 10010 (new WS)
     *  3. SSDP discovery every 15 s for cameras joined to the router LAN
     *  4. Old API found → JSON-RPC connect; new-gen found → WebSocket connect
     */
    fun startAutoConnect() {
        if (autoConnectJob?.isActive == true) return
        bindWifiNetwork()
        autoConnectJob = scope.launch {
            Log.i(TAG, "auto-connect: watching for Sony camera (old API + new-gen WS)")
            while (isActive) {
                _phoneIp.value = readPhoneIp()
                val live = _connectionState.value == SonyConnectionState.LIVEVIEW_ACTIVE
                if (!live) {
                    val oldHost = resolveCameraHost()
                    if (oldHost != null) {
                        if (oldHost != cameraHost) cameraHost = oldHost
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

    // ─── JSON-RPC (old-generation API) ───────────────────────────────────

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

    // ─── Connection lifecycle (old API) ───────────────────────────────────

    suspend fun connect(): Boolean {
        return try {
            _connectionState.value = SonyConnectionState.CONNECTING
            _lastError.value = null
            Log.i(TAG, "connect(old): $cameraHost:$cameraPort")

            try {
                rpcCall("startRecMode")
            } catch (e: SonyApiException) {
                Log.w(TAG, "startRecMode returned ${e.code} (may already be in rec mode): ${e.message}")
            }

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

    // ─── Live view HTTP stream (old API) ───────────────────────────────────

    private fun startLiveviewStream() {
        val streamUrl = liveviewStreamUrl ?: return
        liveviewJob = scope.launch {
            var conn: HttpURLConnection? = null
            try {
                conn = openHttp(URL(streamUrl)).apply {
                    connectTimeout = 5000
                    readTimeout = 0 // no timeout for streaming
                }
                val input = DataInputStream(conn.inputStream)
                Log.i(TAG, "Live view stream connected, reading frames...")

                while (isActive) {
                    val header = ByteArray(LV_HEADER_SIZE)
                    input.readFully(header)

                    if (header[0] != LV_START_BYTE) {
                        Log.w(TAG, "Live view: missed start byte, re-syncing...")
                        var found = false
                        for (i in 1 until header.size) {
                            if (header[i] == LV_START_BYTE) { found = true; break }
                        }
                        if (!found) continue
                    }

                    val payloadSize = ((header[2].toInt() and 0xFF) shl 8) or (header[3].toInt() and 0xFF)
                    if (payloadSize <= 0 || payloadSize > 10 * 1024 * 1024) {
                        Log.w(TAG, "Live view: implausible payload size $payloadSize, skipping")
                        continue
                    }

                    val jpegData = ByteArray(payloadSize)
                    input.readFully(jpegData)

                    val bitmap = BitmapFactory.decodeByteArray(jpegData, 0, jpegData.size)
                    if (bitmap != null) {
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

    // ─── Network discovery + diagnostics ──────────────────────────────────

    /**
     * Find the camera on the CURRENT network:
     *  1. Probe 10.0.0.1 / 192.168.122.1 (both camera generations) on ports
     *     10000 (old JSON-RPC) + 10010 (new-gen WebSocket)
     *  2. SSDP M-SEARCH every 15 s → fetch device descriptions → probe hosts
     *  3. Full /24 subnet scan every 30 s (cooldown) as a last resort
     * Updates [diagnostics] + [_newGenHost] for the UI. Returns the old-API
     * host (verified JSON-RPC), or null (new-gen or nothing).
     */
    private suspend fun resolveCameraHost(): String? = withContext(Dispatchers.IO) {
        var oldHost: String? = null
        val newGenHosts = LinkedHashSet<String>()
        val notes = StringBuilder()

        val candidates = (listOf(cameraHost) + PROBE_HOSTS).distinct()
        for (h in candidates) {
            val tcpOld = probePort(h, DEFAULT_PORT, 400)
            if (tcpOld) {
                if (verifySonyApi(h, DEFAULT_PORT)) {
                    oldHost = h
                    notes.append("$h:10000 API✓ ")
                } else {
                    notes.append("$h:10000 ✓(API✗) ")
                }
            }
            if (probePort(h, SOUP_PORT, 400)) {
                newGenHosts.add(h)
                notes.append("$h:10010 ✓ ")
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
                    val seen = LinkedHashSet<Pair<String, Int>>()
                    Regex("http://(\\d+\\.\\d+\\.\\d+\\.\\d+):(\\d+)").findAll(desc).forEach { m ->
                        val host = m.groupValues[1]
                        val port = m.groupValues[2].toIntOrNull() ?: return@forEach
                        seen.add(host to port)
                    }
                    for ((dh, dp) in seen) {
                        when {
                            dp == DEFAULT_PORT && oldHost == null && verifySonyApi(dh, DEFAULT_PORT) -> oldHost = dh
                            dp == SOUP_PORT -> newGenHosts.add(dh)
                        }
                    }
                }
            }
        }

        // Last resort: full subnet scan (camera on router LAN, SSDP blocked)
        if (oldHost == null && newGenHosts.isEmpty() && currentTimeMillis() - lastScanMs > 30_000) {
            lastScanMs = currentTimeMillis()
            for (s in localSubnets()) {
                val found = scanSubnet(s, newGenHosts) ?: continue
                if (oldHost == null) oldHost = found
            }
        }

        _newGenHost.value = newGenHosts.firstOrNull { it == NEWGEN_HOST } ?: newGenHosts.firstOrNull()
        _diagnostics.value = notes.toString().trim().ifEmpty { "-" }
        oldHost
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

    /** Verify the host speaks the OLD Sony JSON-RPC Camera Remote API. */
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

    /** Scan a /24 subnet: probe port 10000 (old API) + 10010 (new-gen). */
    private suspend fun scanSubnet(subnet: String, newGenOut: MutableSet<String>): String? = withContext(Dispatchers.IO) {
        var found: String? = null
        val hosts = (1..254).map { "$subnet.$it" }
        hosts.chunked(32).forEach { batch ->
            if (found != null) return@forEach
            coroutineScope {
                batch.map { h ->
                    async(Dispatchers.IO) {
                        if (found == null && probePort(h, DEFAULT_PORT, 300)) {
                            if (verifySonyApi(h, DEFAULT_PORT)) found = h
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

    // ─── NEW-GENERATION protocol (WebSocket, port 10010) ──────────────────
    // The A7 IV / A7R V / A1 era cameras speak a WebSocket JSON protocol on
    // port 10010 (used by Sony's Creators' App). We connect and PROBE it:
    //  - Send getVersions / startRecMode / startLiveview in JSON-RPC shape
    //    (the new protocol keeps the old method names) in several formats
    //  - Binary frames are treated as live view JPEGs (with/without header)
    //  - actTakePicture responses are parsed for photo URLs
    // Everything the camera says is published to [soupLog] so the UI can
    // show exactly what worked — and the next iteration can build on it.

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
        // Connection sequence — mirrors the OLD API (same method names):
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
                    // startLiveview response — old-gen style returns a stream URL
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
            data.size > LV_HEADER_SIZE + 100 && data[0] == LV_START_BYTE ->
                BitmapFactory.decodeByteArray(data, LV_HEADER_SIZE, data.size - LV_HEADER_SIZE) // 8-byte header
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
     * new-gen (WebSocket) first, then the old JSON-RPC API.
     */
    suspend fun capturePhoto(): Bitmap? {
        if (soupConnected) {
            val bmp = soupCapturePhoto()
            if (bmp != null) return bmp
            Log.w(TAG, "capturePhoto: new-gen capture returned nothing — trying old API")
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

/** Sony camera connection state. */
enum class SonyConnectionState {
    DISCONNECTED,
    CONNECTING,
    LIVEVIEW_ACTIVE,
    ERROR,
}

/** Sony API returned an error code. */
class SonyApiException(val code: Int, override val message: String, val method: String) : Exception(message)
