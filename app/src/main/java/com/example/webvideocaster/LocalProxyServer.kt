package com.example.webvideocaster

import android.content.Context
import android.net.wifi.WifiManager
import android.webkit.CookieManager
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class LocalProxyServer(
    private val context: Context,
    val port: Int = 8080
) {
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var workerPool: ExecutorService? = null

    @Volatile
    private var isRunning = false

    @Volatile
    private var browserUserAgent: String =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

    private val refererMap = ConcurrentHashMap<String, String>()

    private val playbackIdCounter = AtomicInteger(0)
    private val commandSeqCounter = AtomicInteger(0)

    @Volatile
    private var receiverMediaUrl: String = ""

    @Volatile
    private var receiverMediaTitle: String = ""

    @Volatile
    private var receiverIsHls: Boolean = false

    @Volatile
    private var lastCommand: String = ""

    @Volatile
    private var lastCommandValue: Double = 0.0

    fun start() {
        if (isRunning) return
        isRunning = true
        workerPool = Executors.newCachedThreadPool()
        acceptThread = Thread({
            try {
                val socket = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(port))
                }
                serverSocket = socket
                while (isRunning) {
                    try {
                        val client = socket.accept()
                        workerPool?.execute { handleClient(client) }
                    } catch (_: Exception) {
                        if (!isRunning) break
                    }
                }
            } catch (_: Exception) {
                isRunning = false
            }
        }, "LocalProxyServer-Accept").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        isRunning = false
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        workerPool?.shutdownNow()
        workerPool = null
    }

    fun updateUserAgent(userAgent: String) {
        if (userAgent.isNotBlank()) {
            browserUserAgent = userAgent
        }
    }

    fun registerVideoContext(videoUrl: String, referer: String, userAgent: String) {
        if (referer.isNotBlank()) {
            refererMap[videoUrl] = referer
        }
        updateUserAgent(userAgent)
    }

    fun setWebReceiverMedia(url: String, title: String) {
        receiverMediaUrl = url
        receiverMediaTitle = title
        receiverIsHls = url.lowercase().contains(".m3u8")
        lastCommand = ""
        lastCommandValue = 0.0
        playbackIdCounter.incrementAndGet()
    }

    fun sendWebReceiverCommand(command: String, value: Double = 0.0) {
        if (command == "stop") {
            receiverMediaUrl = ""
            receiverMediaTitle = ""
        }
        lastCommand = command
        lastCommandValue = value
        commandSeqCounter.incrementAndGet()
    }

    fun getReceiverUrl(): String = "http://${getLocalIpAddress()}:$port"

    fun buildProxyUrl(targetUrl: String, referer: String?): String {
        val base = "http://${getLocalIpAddress()}:$port/proxy"
        val encodedUrl = URLEncoder.encode(targetUrl, "UTF-8")
        val refToUse = referer?.takeIf { it.isNotBlank() } ?: refererMap[targetUrl]
        return if (!refToUse.isNullOrBlank()) {
            val encodedRef = URLEncoder.encode(refToUse, "UTF-8")
            "$base?url=$encodedUrl&ref=$encodedRef"
        } else {
            "$base?url=$encodedUrl"
        }
    }

    fun getLocalIpAddress(): String {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            val candidates = mutableListOf<Pair<String, String>>()
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                        val hostAddr = addr.hostAddress
                        if (hostAddr != null) {
                            candidates.add(nif.name.lowercase() to hostAddr)
                        }
                    }
                }
            }
            val preferred = candidates.firstOrNull { (name, _) ->
                name.startsWith("wlan") || name.startsWith("ap") || name.startsWith("eth")
            } ?: candidates.firstOrNull { (name, _) ->
                !name.startsWith("tun") && !name.startsWith("rmnet")
            } ?: candidates.firstOrNull()
            if (preferred != null) return preferred.second
        } catch (_: Exception) {
        }

        try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            val ipInt = wm.connectionInfo.ipAddress
            if (ipInt != 0) {
                return String.format(
                    Locale.US,
                    "%d.%d.%d.%d",
                    ipInt and 0xff,
                    ipInt shr 8 and 0xff,
                    ipInt shr 16 and 0xff,
                    ipInt shr 24 and 0xff
                )
            }
        } catch (_: Exception) {
        }
        return "127.0.0.1"
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = 15000
            val input = BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()

            val requestLine = readHttpLine(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val fullTarget = parts[1]

            val clientHeaders = mutableMapOf<String, String>()
            while (true) {
                val line = readHttpLine(input) ?: break
                if (line.isEmpty()) break
                val colonIdx = line.indexOf(':')
                if (colonIdx > 0) {
                    val key = line.substring(0, colonIdx).trim().lowercase()
                    val value = line.substring(colonIdx + 1).trim()
                    clientHeaders[key] = value
                }
            }

            if (method == "OPTIONS") {
                sendSimpleResponse(
                    output = output,
                    status = "204 No Content",
                    contentType = "text/plain",
                    body = ByteArray(0)
                )
                return
            }

            val path = fullTarget.substringBefore('?')
            val query = fullTarget.substringAfter('?', "")

            when (path) {
                "/" -> {
                    val html = buildWebReceiverHtml().toByteArray(StandardCharsets.UTF_8)
                    sendSimpleResponse(
                        output = output,
                        status = "200 OK",
                        contentType = "text/html; charset=utf-8",
                        body = if (method == "HEAD") ByteArray(0) else html,
                        contentLengthOverride = html.size.toLong()
                    )
                }

                "/status" -> {
                    val json = JSONObject().apply {
                        put("playbackId", playbackIdCounter.get())
                        put("url", receiverMediaUrl)
                        put("title", receiverMediaTitle)
                        put("isHls", receiverIsHls)
                        put("commandSeq", commandSeqCounter.get())
                        put("command", lastCommand)
                        put("commandValue", lastCommandValue)
                    }.toString().toByteArray(StandardCharsets.UTF_8)
                    sendSimpleResponse(
                        output = output,
                        status = "200 OK",
                        contentType = "application/json; charset=utf-8",
                        body = json
                    )
                }

                "/proxy" -> {
                    val params = parseQueryParams(query)
                    val targetUrl = params["url"]
                    if (targetUrl.isNullOrBlank()) {
                        sendSimpleResponse(
                            output = output,
                            status = "400 Bad Request",
                            contentType = "text/plain; charset=utf-8",
                            body = "Missing url parameter".toByteArray(StandardCharsets.UTF_8)
                        )
                        return
                    }
                    val refParam = params["ref"] ?: refererMap[targetUrl]
                    handleProxyRequest(
                        method = method,
                        targetUrl = targetUrl,
                        referer = refParam,
                        rangeHeader = clientHeaders["range"],
                        output = output
                    )
                }

                else -> {
                    sendSimpleResponse(
                        output = output,
                        status = "404 Not Found",
                        contentType = "text/plain; charset=utf-8",
                        body = "Not Found".toByteArray(StandardCharsets.UTF_8)
                    )
                }
            }
        } catch (_: Exception) {
        } finally {
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun handleProxyRequest(
        method: String,
        targetUrl: String,
        referer: String?,
        rangeHeader: String?,
        output: OutputStream
    ) {
        var currentUrl = targetUrl
        var conn: HttpURLConnection? = null

        try {
            for (hop in 0 until 6) {
                val connection = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = if (method == "HEAD") "HEAD" else "GET"
                    instanceFollowRedirects = false
                    connectTimeout = 10000
                    readTimeout = 20000
                    setRequestProperty("User-Agent", browserUserAgent)
                    setRequestProperty("Accept", "*/*")
                    if (!referer.isNullOrBlank()) {
                        setRequestProperty("Referer", referer)
                        try {
                            val refUrl = URL(referer)
                            setRequestProperty("Origin", "${refUrl.protocol}://${refUrl.authority}")
                        } catch (_: Exception) {
                        }
                    }
                    val cookie = try {
                        CookieManager.getInstance().getCookie(currentUrl)
                            ?: CookieManager.getInstance().getCookie(targetUrl)
                    } catch (_: Exception) {
                        null
                    }
                    if (!cookie.isNullOrBlank()) {
                        setRequestProperty("Cookie", cookie)
                    }
                    if (!rangeHeader.isNullOrBlank()) {
                        setRequestProperty("Range", rangeHeader)
                    }
                }

                val code = connection.responseCode
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    val location = connection.getHeaderField("Location")
                    connection.disconnect()
                    if (location.isNullOrBlank()) break
                    currentUrl = URL(URL(currentUrl), location).toString()
                    continue
                }
                conn = connection
                break
            }

            val finalConn = conn ?: run {
                sendSimpleResponse(
                    output = output,
                    status = "502 Bad Gateway",
                    contentType = "text/plain",
                    body = "Redirect failed".toByteArray(StandardCharsets.UTF_8)
                )
                return
            }

            val code = finalConn.responseCode
            val statusMessage = finalConn.responseMessage ?: "OK"
            val upstreamContentType = finalConn.contentType ?: inferContentType(currentUrl)
            val isM3u8 = currentUrl.lowercase().substringBefore('?').endsWith(".m3u8") ||
                upstreamContentType.contains("mpegurl", ignoreCase = true)

            if (isM3u8 && code in 200..299 && method != "HEAD") {
                val rawPlaylist = finalConn.inputStream.bufferedReader(StandardCharsets.UTF_8).use {
                    it.readText()
                }
                val rewritten = rewriteM3u8Playlist(rawPlaylist, currentUrl, referer)
                val bytes = rewritten.toByteArray(StandardCharsets.UTF_8)
                sendSimpleResponse(
                    output = output,
                    status = "200 OK",
                    contentType = "application/vnd.apple.mpegurl; charset=utf-8",
                    body = bytes
                )
                return
            }

            val headerBuilder = StringBuilder().apply {
                append("HTTP/1.1 $code $statusMessage\r\n")
                append("Content-Type: $upstreamContentType\r\n")
                val contentLength = finalConn.getHeaderField("Content-Length")
                if (!contentLength.isNullOrBlank()) {
                    append("Content-Length: $contentLength\r\n")
                }
                val contentRange = finalConn.getHeaderField("Content-Range")
                if (!contentRange.isNullOrBlank()) {
                    append("Content-Range: $contentRange\r\n")
                }
                append("Accept-Ranges: bytes\r\n")
                append("Access-Control-Allow-Origin: *\r\n")
                append("Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n")
                append("Access-Control-Allow-Headers: *\r\n")
                append("Cache-Control: no-cache\r\n")
                append("Connection: close\r\n\r\n")
            }

            output.write(headerBuilder.toString().toByteArray(StandardCharsets.UTF_8))
            output.flush()

            if (method == "HEAD") return

            val upstreamStream = if (code in 200..299) finalConn.inputStream else finalConn.errorStream
            if (upstreamStream != null) {
                val buffer = ByteArray(16384)
                while (true) {
                    val read = upstreamStream.read(buffer)
                    if (read == -1) break
                    output.write(buffer, 0, read)
                }
                output.flush()
            }
        } catch (_: Exception) {
        } finally {
            conn?.disconnect()
        }
    }

    private fun rewriteM3u8Playlist(playlist: String, baseUrl: String, referer: String?): String {
        val base = URL(baseUrl)
        val uriRegex = Regex("URI=\"([^\"]+)\"")
        val lines = playlist.split("\n")
        return lines.joinToString("\n") { rawLine ->
            val line = rawLine.trimEnd('\r')
            val trimmed = line.trim()
            when {
                trimmed.isEmpty() -> line
                trimmed.startsWith("#") -> {
                    uriRegex.replace(line) { match ->
                        val rel = match.groupValues[1]
                        val abs = URL(base, rel).toString()
                        val proxied = buildProxyUrl(abs, referer)
                        "URI=\"$proxied\""
                    }
                }
                else -> {
                    val abs = URL(base, trimmed).toString()
                    buildProxyUrl(abs, referer)
                }
            }
        }
    }

    private fun inferContentType(url: String): String {
        val lower = url.lowercase().substringBefore('?')
        return when {
            lower.endsWith(".m3u8") -> "application/vnd.apple.mpegurl"
            lower.endsWith(".ts") -> "video/MP2T"
            lower.endsWith(".mp4") -> "video/mp4"
            else -> "application/octet-stream"
        }
    }

    private fun parseQueryParams(query: String): Map<String, String> {
        if (query.isBlank()) return emptyMap()
        val result = mutableMapOf<String, String>()
        for (pair in query.split('&')) {
            val idx = pair.indexOf('=')
            if (idx > 0) {
                val key = URLDecoder.decode(pair.substring(0, idx), "UTF-8")
                val value = URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                result[key] = value
            }
        }
        return result
    }

    private fun readHttpLine(input: InputStream): String? {
        val baos = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (baos.size() == 0) null else baos.toString("UTF-8")
            }
            if (b == '\n'.code) {
                val bytes = baos.toByteArray()
                val len = if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) {
                    bytes.size - 1
                } else {
                    bytes.size
                }
                return String(bytes, 0, len, StandardCharsets.UTF_8)
            }
            baos.write(b)
        }
    }

    private fun sendSimpleResponse(
        output: OutputStream,
        status: String,
        contentType: String,
        body: ByteArray,
        contentLengthOverride: Long? = null
    ) {
        val len = contentLengthOverride ?: body.size.toLong()
        val headers = buildString {
            append("HTTP/1.1 $status\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: $len\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n")
            append("Access-Control-Allow-Headers: *\r\n")
            append("Cache-Control: no-cache\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(headers.toByteArray(StandardCharsets.UTF_8))
        if (body.isNotEmpty()) {
            output.write(body)
        }
        output.flush()
    }

    private fun buildWebReceiverHtml(): String {
        val receiverAddr = getReceiverUrl()
        return """
<!DOCTYPE html>
<html lang="tr">
<head>
  <meta charset="UTF-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1.0" />
  <title>Web Video Caster TV Receiver</title>
  <script src="https://cdn.jsdelivr.net/npm/hls.js@1/dist/hls.min.js"></script>
  <style>
    * { box-sizing: border-box; margin: 0; padding: 0; }
    html, body {
      width: 100%; height: 100%; background: #000; color: #fff;
      font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
      overflow: hidden;
    }
    #player { width: 100vw; height: 100vh; background: #000; object-fit: contain; }
    #overlay {
      position: fixed; inset: 0; display: flex; flex-direction: column;
      align-items: center; justify-content: center; text-align: center;
      background: radial-gradient(circle at center, #1d1433 0%, #09090d 75%);
      padding: 24px; z-index: 10;
    }
    .badge {
      background: #6200EE; color: #fff; padding: 6px 14px; border-radius: 999px;
      font-size: 13px; font-weight: 600; margin-bottom: 16px; letter-spacing: 0.5px;
    }
    h1 { font-size: 28px; margin-bottom: 10px; }
    p { color: #b5b5c3; font-size: 16px; max-width: 520px; line-height: 1.5; }
    .addr {
      margin-top: 18px; padding: 10px 18px; border-radius: 10px;
      background: rgba(255,255,255,0.08); font-family: monospace; font-size: 18px; color: #03DAC5;
    }
    #titleBar {
      position: fixed; top: 14px; left: 16px; right: 16px; z-index: 5;
      pointer-events: none; opacity: 0; transition: opacity 0.3s;
      text-shadow: 0 2px 6px rgba(0,0,0,0.9); font-size: 18px; font-weight: 600;
    }
  </style>
</head>
<body>
  <div id="overlay">
    <div class="badge">WEB VIDEO CASTER PRO • TV RECEIVER</div>
    <h1>Bağlantı Hazır</h1>
    <p>Telefon veya tabletinizdeki uygulamadan bir video seçip <strong>Web TV Receiver</strong> seçeneğine dokunun.</p>
    <div class="addr">$receiverAddr</div>
  </div>
  <div id="titleBar"></div>
  <video id="player" controls autoplay playsinline></video>

  <script>
    const video = document.getElementById('player');
    const overlay = document.getElementById('overlay');
    const titleBar = document.getElementById('titleBar');
    let hls = null;
    let lastPlaybackId = -1;
    let lastCommandSeq = -1;

    function showTitleBriefly(title) {
      if (!title) return;
      titleBar.textContent = title;
      titleBar.style.opacity = '1';
      setTimeout(() => { titleBar.style.opacity = '0'; }, 4000);
    }

    function loadMedia(url, title, isHls) {
      if (hls) { hls.destroy(); hls = null; }
      if (!url) {
        video.removeAttribute('src');
        video.load();
        overlay.style.display = 'flex';
        return;
      }
      overlay.style.display = 'none';
      showTitleBriefly(title);

      if ((isHls || url.toLowerCase().includes('.m3u8')) && window.Hls && Hls.isSupported()) {
        hls = new Hls();
        hls.loadSource(url);
        hls.attachMedia(video);
        hls.on(Hls.Events.MANIFEST_PARSED, () => {
          video.play().catch(() => {});
        });
      } else {
        video.src = url;
        video.play().catch(() => {});
      }
    }

    function applyCommand(cmd, val) {
      if (cmd === 'play') {
        video.play().catch(() => {});
      } else if (cmd === 'pause') {
        video.pause();
      } else if (cmd === 'seek_delta') {
        video.currentTime = Math.max(0, (video.currentTime || 0) + (val || 0));
      } else if (cmd === 'volume_delta') {
        video.volume = Math.min(1, Math.max(0, (video.volume || 1) + (val || 0)));
      } else if (cmd === 'stop') {
        loadMedia('', '', false);
      }
    }

    async function pollStatus() {
      try {
        const res = await fetch('/status?_=' + Date.now());
        if (!res.ok) return;
        const data = await res.json();
        if (data.playbackId !== lastPlaybackId) {
          lastPlaybackId = data.playbackId;
          loadMedia(data.url, data.title, data.isHls);
        }
        if (data.commandSeq !== lastCommandSeq) {
          if (lastCommandSeq !== -1) {
            applyCommand(data.command, data.commandValue);
          }
          lastCommandSeq = data.commandSeq;
        }
      } catch (e) {}
    }

    setInterval(pollStatus, 1000);
    pollStatus();
  </script>
</body>
</html>
        """.trimIndent()
    }
}
