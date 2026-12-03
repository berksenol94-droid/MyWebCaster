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

    @Volatile
    private var activeStreamUrl: String = ""

    @Volatile
    private var activeStreamReferer: String = ""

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

    fun setWatchMedia(originalVideoUrl: String, referer: String, title: String, isHls: Boolean) {
        if (referer.isNotBlank()) {
            refererMap[originalVideoUrl] = referer
        }
        activeStreamUrl = originalVideoUrl
        activeStreamReferer = referer
        val streamUrl = buildStreamUrl(originalVideoUrl, referer)
        receiverMediaUrl = streamUrl
        receiverMediaTitle = title
        receiverIsHls = isHls || originalVideoUrl.lowercase().contains(".m3u8")
        lastCommand = ""
        lastCommandValue = 0.0
        playbackIdCounter.incrementAndGet()
    }

    fun sendWatchCommand(command: String, value: Double = 0.0) {
        if (command == "stop") {
            receiverMediaUrl = ""
            receiverMediaTitle = ""
        }
        lastCommand = command
        lastCommandValue = value
        commandSeqCounter.incrementAndGet()
    }

    fun getWatchUrl(): String = "http://${getLocalIpAddress()}:$port/watch"

    fun getStreamUrl(): String = "http://${getLocalIpAddress()}:$port/stream"

    fun buildStreamUrl(targetUrl: String, referer: String?): String {
        val ext = if (targetUrl.lowercase().substringBefore('?').endsWith(".m3u8")) {
            "playlist.m3u8"
        } else {
            "video.mp4"
        }
        val base = "http://${getLocalIpAddress()}:$port/stream/$ext"
        val encodedUrl = URLEncoder.encode(targetUrl, "UTF-8")
        val refToUse = referer?.takeIf { it.isNotBlank() } ?: refererMap[targetUrl]
        return if (!refToUse.isNullOrBlank()) {
            val encodedRef = URLEncoder.encode(refToUse, "UTF-8")
            "$base?url=$encodedUrl&ref=$encodedRef"
        } else {
            "$base?url=$encodedUrl"
        }
    }

    fun buildProxyUrl(targetUrl: String, referer: String?): String {
        return buildStreamUrl(targetUrl, referer)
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
            socket.soTimeout = 20000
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
                sendSimpleResponse(output, "204 No Content", "text/plain", ByteArray(0))
                return
            }

            val path = fullTarget.substringBefore('?')
            val query = fullTarget.substringAfter('?', "")

            when {
                path == "/" || path == "/watch" -> {
                    val html = buildWatchHtml().toByteArray(StandardCharsets.UTF_8)
                    sendSimpleResponse(
                        output = output,
                        status = "200 OK",
                        contentType = "text/html; charset=utf-8",
                        body = if (method == "HEAD") ByteArray(0) else html,
                        contentLengthOverride = html.size.toLong()
                    )
                }

                path == "/status" -> {
                    val json = JSONObject().apply {
                        put("playbackId", playbackIdCounter.get())
                        put("url", receiverMediaUrl)
                        put("title", receiverMediaTitle)
                        put("isHls", receiverIsHls)
                        put("commandSeq", commandSeqCounter.get())
                        put("command", lastCommand)
                        put("commandValue", lastCommandValue)
                    }.toString().toByteArray(StandardCharsets.UTF_8)
                    sendSimpleResponse(output, "200 OK", "application/json; charset=utf-8", json)
                }

                path == "/proxy" || path == "/stream" || path.startsWith("/stream/") -> {
                    val params = parseQueryParams(query)
                    val targetUrl = params["url"]?.takeIf { it.isNotBlank() } ?: activeStreamUrl
                    if (targetUrl.isBlank()) {
                        sendSimpleResponse(
                            output,
                            "404 Not Found",
                            "text/plain; charset=utf-8",
                            "No active stream URL".toByteArray(StandardCharsets.UTF_8)
                        )
                        return
                    }
                    val refParam = params["ref"]?.takeIf { it.isNotBlank() }
                        ?: refererMap[targetUrl]
                        ?: activeStreamReferer
                    handleDlnaStreamRequest(
                        method = method,
                        targetUrl = targetUrl,
                        referer = refParam,
                        rangeHeader = clientHeaders["range"],
                        transferModeHeader = clientHeaders["transfermode.dlna.org"],
                        getContentFeatures = clientHeaders["getcontentfeatures.dlna.org"],
                        output = output
                    )
                }

                else -> {
                    sendSimpleResponse(
                        output,
                        "404 Not Found",
                        "text/plain; charset=utf-8",
                        "Not Found".toByteArray(StandardCharsets.UTF_8)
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

    private fun openUpstreamConnection(
        url: String,
        method: String,
        referer: String?,
        rangeHeader: String?
    ): HttpURLConnection {
        var currentUrl = url
        for (hop in 0 until 6) {
            val connection = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                instanceFollowRedirects = false
                connectTimeout = 10000
                readTimeout = 25000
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
                        ?: CookieManager.getInstance().getCookie(url)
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
                if (location.isNullOrBlank()) return connection
                currentUrl = URL(URL(currentUrl), location).toString()
                continue
            }
            return connection
        }
        throw IllegalStateException("Too many redirects")
    }

    private fun handleDlnaStreamRequest(
        method: String,
        targetUrl: String,
        referer: String?,
        rangeHeader: String?,
        transferModeHeader: String?,
        getContentFeatures: String?,
        output: OutputStream
    ) {
        var conn: HttpURLConnection? = null
        try {
            val upstreamMethod = if (method == "HEAD") "HEAD" else "GET"
            conn = openUpstreamConnection(targetUrl, upstreamMethod, referer, rangeHeader)

            // Bazı video sunucuları HEAD isteğini 405 ile reddeder; bu durumda 1 baytlık GET ile başlıkları al
            if (method == "HEAD" && conn.responseCode == 405) {
                conn.disconnect()
                conn = openUpstreamConnection(targetUrl, "GET", referer, "bytes=0-0")
            }

            val finalConn = conn
            val finalUrl = finalConn.url.toString()
            var code = finalConn.responseCode
            var statusMessage = finalConn.responseMessage ?: "OK"

            val rawType = finalConn.contentType
            val resolvedContentType = resolveMediaContentType(finalUrl, rawType)
            val isM3u8 = finalUrl.lowercase().substringBefore('?').endsWith(".m3u8") ||
                resolvedContentType.contains("mpegurl", ignoreCase = true)

            if (isM3u8 && code in 200..299 && method != "HEAD") {
                val rawPlaylist = finalConn.inputStream.bufferedReader(StandardCharsets.UTF_8).use {
                    it.readText()
                }
                val rewritten = rewriteM3u8Playlist(rawPlaylist, finalUrl, referer)
                val bytes = rewritten.toByteArray(StandardCharsets.UTF_8)
                sendDlnaOkResponse(
                    output = output,
                    contentType = "application/vnd.apple.mpegurl; charset=utf-8",
                    body = bytes,
                    isSeekable = false
                )
                return
            }

            var contentLengthHeader = finalConn.getHeaderField("Content-Length")
            var contentRangeHeader = finalConn.getHeaderField("Content-Range")
            var skipBytes = 0L

            // İstemci HEAD attıysa ve 405 fallback nedeniyle 206 geldiyse 200 + tam dosya boyutu dön
            if (method == "HEAD" && code == 206 && !contentRangeHeader.isNullOrBlank()) {
                val totalLen = contentRangeHeader.substringAfter('/', "").trim()
                if (totalLen.toLongOrNull() != null) {
                    code = 200
                    statusMessage = "OK"
                    contentLengthHeader = totalLen
                    contentRangeHeader = null
                }
            }

            // İstemci Range (ör. bytes=1024-) istediyse ancak uzak sunucu 200 döndüyse 206 Partial Content sentezle
            if (method != "HEAD" && code == 200 && !rangeHeader.isNullOrBlank()) {
                val parsedRange = parseByteRange(rangeHeader)
                val totalLen = contentLengthHeader?.toLongOrNull() ?: -1L
                if (parsedRange != null && totalLen > 0L) {
                    val start = parsedRange.first.coerceIn(0L, totalLen - 1)
                    val end = (parsedRange.second ?: (totalLen - 1)).coerceIn(start, totalLen - 1)
                    skipBytes = start
                    code = 206
                    statusMessage = "Partial Content"
                    contentLengthHeader = (end - start + 1).toString()
                    contentRangeHeader = "bytes $start-$end/$totalLen"
                }
            }

            val dlnaMode = transferModeHeader?.takeIf { it.isNotBlank() } ?: "Streaming"
            val dlnaFeatures = if (isM3u8) {
                "DLNA.ORG_OP=00;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
            } else {
                "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
            }

            val headerBuilder = StringBuilder().apply {
                append("HTTP/1.1 $code $statusMessage\r\n")
                append("Content-Type: $resolvedContentType\r\n")
                if (!contentLengthHeader.isNullOrBlank()) {
                    append("Content-Length: $contentLengthHeader\r\n")
                }
                if (!contentRangeHeader.isNullOrBlank()) {
                    append("Content-Range: $contentRangeHeader\r\n")
                }
                append("Accept-Ranges: bytes\r\n")
                append("transferMode.dlna.org: $dlnaMode\r\n")
                if (getContentFeatures == null || getContentFeatures == "1") {
                    append("contentFeatures.dlna.org: $dlnaFeatures\r\n")
                } else {
                    append("contentFeatures.dlna.org: $dlnaFeatures\r\n")
                }
                append("realTimeInfo.dlna.org: DLNA.ORG_TLAG=*\r\n")
                append("Access-Control-Allow-Origin: *\r\n")
                append("Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n")
                append("Access-Control-Allow-Headers: *\r\n")
                append("Connection: close\r\n\r\n")
            }

            output.write(headerBuilder.toString().toByteArray(StandardCharsets.UTF_8))
            output.flush()

            if (method == "HEAD") return

            val upstreamStream = if (code in 200..299) finalConn.inputStream else finalConn.errorStream
            if (upstreamStream != null) {
                if (skipBytes > 0L) {
                    var remainingToSkip = skipBytes
                    val skipBuf = ByteArray(8192)
                    while (remainingToSkip > 0L) {
                        val toRead = minOf(remainingToSkip, skipBuf.size.toLong()).toInt()
                        val skipped = upstreamStream.read(skipBuf, 0, toRead)
                        if (skipped == -1) break
                        remainingToSkip -= skipped
                    }
                }

                val maxBytesToSend = if (code == 206) contentLengthHeader?.toLongOrNull() else null
                var sentSoFar = 0L
                val buffer = ByteArray(32768)

                while (true) {
                    val allowed = if (maxBytesToSend != null) {
                        val rem = maxBytesToSend - sentSoFar
                        if (rem <= 0L) break
                        minOf(rem, buffer.size.toLong()).toInt()
                    } else {
                        buffer.size
                    }
                    val read = upstreamStream.read(buffer, 0, allowed)
                    if (read == -1) break
                    output.write(buffer, 0, read)
                    sentSoFar += read
                }
                output.flush()
            }
        } catch (_: Exception) {
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    private fun parseByteRange(rangeHeader: String): Pair<Long, Long?>? {
        val value = rangeHeader.trim()
        if (!value.startsWith("bytes=", ignoreCase = true)) return null
        val spec = value.substring(6).substringBefore(',').trim()
        val dashIdx = spec.indexOf('-')
        if (dashIdx < 0) return null
        val startPart = spec.substring(0, dashIdx).trim()
        val endPart = spec.substring(dashIdx + 1).trim()
        val start = startPart.toLongOrNull() ?: return null
        val end = if (endPart.isNotEmpty()) endPart.toLongOrNull() else null
        return start to end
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
                        val proxied = buildStreamUrl(abs, referer)
                        "URI=\"$proxied\""
                    }
                }
                else -> {
                    val abs = URL(base, trimmed).toString()
                    buildStreamUrl(abs, referer)
                }
            }
        }
    }

    private fun resolveMediaContentType(url: String, upstreamContentType: String?): String {
        val cleanUpstream = upstreamContentType?.substringBefore(';')?.trim()?.lowercase()
        val lowerUrl = url.lowercase().substringBefore('?')
        return when {
            lowerUrl.endsWith(".m3u8") -> "application/vnd.apple.mpegurl"
            lowerUrl.endsWith(".ts") -> "video/MP2T"
            lowerUrl.endsWith(".mp4") -> "video/mp4"
            cleanUpstream.isNullOrBlank() || cleanUpstream == "application/octet-stream" -> "video/mp4"
            else -> upstreamContentType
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

    private fun sendDlnaOkResponse(
        output: OutputStream,
        contentType: String,
        body: ByteArray,
        isSeekable: Boolean
    ) {
        val opFlag = if (isSeekable) "01" else "00"
        val headers = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("transferMode.dlna.org: Streaming\r\n")
            append("contentFeatures.dlna.org: DLNA.ORG_OP=$opFlag;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Cache-Control: no-cache\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(headers.toByteArray(StandardCharsets.UTF_8))
        if (body.isNotEmpty()) {
            output.write(body)
        }
        output.flush()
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

    private fun buildWatchHtml(): String {
        val initialUrlJs = JSONObject.quote(receiverMediaUrl)
        val initialTitleJs = JSONObject.quote(receiverMediaTitle)
        val initialIsHlsJs = receiverIsHls.toString()
        val initialPlaybackId = playbackIdCounter.get()
        val watchAddr = getWatchUrl()

        return """
<!DOCTYPE html>
<html lang="tr">
<head>
  <meta charset="UTF-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1.0" />
  <title>Web Video Caster TV</title>
  <script src="https://cdn.jsdelivr.net/npm/hls.js@1/dist/hls.min.js"></script>
  <style>
    * { box-sizing: border-box; margin: 0; padding: 0; }
    html, body { width: 100%; height: 100%; background: #000000; color: #ffffff; overflow: hidden; }
    #player { position: fixed; inset: 0; width: 100vw; height: 100vh; background: #000000; object-fit: contain; }
    #waiting { position: fixed; inset: 0; display: flex; flex-direction: column; align-items: center; justify-content: center; text-align: center; background: #000000; padding: 24px; z-index: 10; font-family: sans-serif; }
  </style>
</head>
<body>
  <div id="waiting">
    <h1>Web Video Caster TV</h1>
    <p>$watchAddr</p>
  </div>
  <video id="player" autoplay playsinline controls></video>
  <script>
    const video = document.getElementById('player');
    const waiting = document.getElementById('waiting');
    let hls = null;
    let lastPlaybackId = $initialPlaybackId;
    let lastCommandSeq = -1;

    function playStream(url, title, isHls) {
      if (hls) { hls.destroy(); hls = null; }
      if (!url) { video.removeAttribute('src'); video.load(); waiting.style.display = 'flex'; return; }
      waiting.style.display = 'none';
      if ((isHls || url.toLowerCase().includes('.m3u8')) && window.Hls && Hls.isSupported()) {
        hls = new Hls(); hls.loadSource(url); hls.attachMedia(video);
        hls.on(Hls.Events.MANIFEST_PARSED, () => video.play().catch(() => {}));
      } else {
        video.src = url; video.play().catch(() => {});
      }
    }

    async function pollStatus() {
      try {
        const res = await fetch('/status?_=' + Date.now());
        if (!res.ok) return;
        const data = await res.json();
        if (data.playbackId !== lastPlaybackId) {
          lastPlaybackId = data.playbackId;
          playStream(data.url, data.title, data.isHls);
        }
        if (data.commandSeq !== lastCommandSeq) {
          if (lastCommandSeq !== -1) {
            if (data.command === 'play') video.play().catch(() => {});
            else if (data.command === 'pause') video.pause();
            else if (data.command === 'seek_delta') video.currentTime = Math.max(0, (video.currentTime || 0) + (data.commandValue || 0));
            else if (data.command === 'stop') playStream('', '', false);
          }
          lastCommandSeq = data.commandSeq;
        }
      } catch (e) {}
    }

    playStream($initialUrlJs, $initialTitleJs, $initialIsHlsJs);
    setInterval(pollStatus, 1000);
    pollStatus();
  </script>
</body>
</html>
        """.trimIndent()
    }
}
