package com.example.webvideocaster

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.StringReader
import java.net.DatagramPacket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import javax.xml.parsers.DocumentBuilderFactory

data class DlnaDevice(
    val udn: String,
    val friendlyName: String,
    val locationUrl: String,
    val avTransportControlUrl: String,
    val avTransportServiceType: String,
    val renderingControlUrl: String?,
    val renderingServiceType: String?,
    val isLgWebOs: Boolean = false
)

class DlnaManager(private val context: Context) {

    private data class ActiveWifiInterface(
        val networkInterface: NetworkInterface,
        val address: Inet4Address
    )

    suspend fun discoverDevices(scanDurationMs: Long = 3500L): List<DlnaDevice> =
        withContext(Dispatchers.IO) {
            val wifiManager =
                context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val multicastLock = wifiManager.createMulticastLock("WebVideoCasterSSDP").apply {
                setReferenceCounted(true)
                acquire()
            }

            val activeInterfaces = findActiveWifiInterfaces()
            val localIpStrings = activeInterfaces.mapNotNull { it.address.hostAddress }.toSet()
            val locationUrls = ConcurrentHashMap.newKeySet<String>()
            val openPortsByIp = ConcurrentHashMap<String, MutableSet<Int>>()

            try {
                coroutineScope {
                    val ssdpJobs = activeInterfaces.map { iface ->
                        async {
                            runSsdpOnInterface(iface, scanDurationMs, locationUrls)
                        }
                    }

                    val subnetPrefixes = activeInterfaces
                        .mapNotNull { it.address.hostAddress }
                        .mapNotNull { ip ->
                            val lastDot = ip.lastIndexOf('.')
                            if (lastDot > 0) ip.substring(0, lastDot + 1) else null
                        }
                        .ifEmpty { listOf("192.168.1.") }
                        .distinct()

                    val tcpJob = async {
                        scanSubnetsTcp(subnetPrefixes, localIpStrings, openPortsByIp)
                    }

                    ssdpJobs.awaitAll()
                    tcpJob.await()
                }
            } finally {
                if (multicastLock.isHeld) {
                    try {
                        multicastLock.release()
                    } catch (_: Exception) {
                    }
                }
            }

            val devicesByKey = linkedMapOf<String, DlnaDevice>()
            val discoveredNamesByIp = mutableMapOf<String, String>()
            val coveredIps = mutableSetOf<String>()

            for (loc in locationUrls) {
                val parsed = fetchAndParseLocation(loc)
                if (parsed != null) {
                    val hostIp = extractHost(loc)
                    if (!hostIp.isNullOrBlank() && parsed.friendlyName.isNotBlank()) {
                        discoveredNamesByIp.putIfAbsent(hostIp, parsed.friendlyName)
                    }
                    val hasLgPorts = hostIp != null && (
                        openPortsByIp[hostIp]?.contains(3000) == true ||
                            openPortsByIp[hostIp]?.contains(3001) == true
                        )
                    if (parsed.device != null && !hasLgPorts) {
                        val key = parsed.device.udn.ifBlank { parsed.device.avTransportControlUrl }
                        if (!devicesByKey.containsKey(key)) {
                            devicesByKey[key] = parsed.device
                            if (!hostIp.isNullOrBlank()) coveredIps.add(hostIp)
                        }
                    }
                }
            }

            for ((ip, ports) in openPortsByIp) {
                if (ports.contains(3000) || ports.contains(3001)) {
                    val port = if (ports.contains(3000)) 3000 else 3001
                    val tvName = discoveredNamesByIp[ip] ?: "LG webOS TV ($ip)"
                    val lgDevice = DlnaDevice(
                        udn = "lg-webos-$ip",
                        friendlyName = tvName,
                        locationUrl = "http://$ip:$port",
                        avTransportControlUrl = "lg-webos://$ip:$port",
                        avTransportServiceType = "urn:lge-com:service:webos-ssap:1",
                        renderingControlUrl = null,
                        renderingServiceType = null,
                        isLgWebOs = true
                    )
                    devicesByKey[lgDevice.udn] = lgDevice
                    coveredIps.add(ip)
                    continue
                }

                if (coveredIps.contains(ip)) continue

                val upnpCandidateUrls = buildList {
                    if (ports.contains(1400)) add("http://$ip:1400/xml/device_description.xml")
                    if (ports.contains(9197)) add("http://$ip:9197/dmr")
                    if (ports.contains(8080)) {
                        add("http://$ip:8080/description.xml")
                        add("http://$ip:8080/dmr.xml")
                    }
                }

                for (candidateUrl in upnpCandidateUrls) {
                    val parsed = fetchAndParseLocation(candidateUrl)
                    if (parsed?.device != null) {
                        val key = parsed.device.udn.ifBlank { parsed.device.avTransportControlUrl }
                        if (!devicesByKey.containsKey(key)) {
                            devicesByKey[key] = parsed.device
                            coveredIps.add(ip)
                        }
                        break
                    }
                }
            }

            devicesByKey.values.sortedByDescending { it.isLgWebOs }
        }

    private fun findActiveWifiInterfaces(): List<ActiveWifiInterface> {
        val all = mutableListOf<ActiveWifiInterface>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val name = nif.name.lowercase()
                if (name.startsWith("rmnet") || name.startsWith("ccmni") ||
                    name.startsWith("tun") || name.startsWith("dummy")
                ) {
                    continue
                }
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                        all.add(ActiveWifiInterface(nif, addr))
                    }
                }
            }
        } catch (_: Exception) {
        }

        val wifiOnly = all.filter {
            val name = it.networkInterface.name.lowercase()
            name.startsWith("wlan") || name.startsWith("ap") || name.startsWith("eth")
        }
        return wifiOnly.ifEmpty { all }
    }

    private fun runSsdpOnInterface(
        iface: ActiveWifiInterface,
        scanDurationMs: Long,
        locationUrls: MutableSet<String>
    ) {
        var socket: MulticastSocket? = null
        try {
            val activeSocket = MulticastSocket(InetSocketAddress(iface.address, 0)).apply {
                reuseAddress = true
                broadcast = true
                timeToLive = 4
                soTimeout = 450
                try {
                    networkInterface = iface.networkInterface
                } catch (_: Exception) {
                }
            }
            socket = activeSocket

            val multicastAddr = InetAddress.getByName("239.255.255.250")
            val searchTargets = listOf(
                "ssdp:all",
                "urn:schemas-upnp-org:device:MediaRenderer:1",
                "urn:dial-multiscreen-org:service:dial:1"
            )

            repeat(3) { round ->
                for (st in searchTargets) {
                    val query = buildString {
                        append("M-SEARCH * HTTP/1.1\r\n")
                        append("HOST: 239.255.255.250:1900\r\n")
                        append("MAN: \"ssdp:discover\"\r\n")
                        append("MX: 2\r\n")
                        append("ST: ")
                        append(st)
                        append("\r\n\r\n")
                    }
                    val bytes = query.toByteArray(StandardCharsets.UTF_8)
                    val packet = DatagramPacket(bytes, bytes.size, multicastAddr, 1900)
                    try {
                        activeSocket.send(packet)
                    } catch (_: Exception) {
                    }
                }
                if (round < 2) {
                    try {
                        Thread.sleep(120)
                    } catch (_: InterruptedException) {
                    }
                }
            }

            val startTime = System.currentTimeMillis()
            val buffer = ByteArray(4096)
            while (System.currentTimeMillis() - startTime < scanDurationMs) {
                try {
                    val responsePacket = DatagramPacket(buffer, buffer.size)
                    activeSocket.receive(responsePacket)
                    val responseText = String(
                        responsePacket.data,
                        0,
                        responsePacket.length,
                        StandardCharsets.UTF_8
                    )
                    parseLocationHeader(responseText)?.let { loc ->
                        locationUrls.add(loc)
                    }
                } catch (_: SocketTimeoutException) {
                } catch (_: Exception) {
                    break
                }
            }
        } catch (_: Exception) {
        } finally {
            try {
                socket?.close()
            } catch (_: Exception) {
            }
        }
    }

    private suspend fun scanSubnetsTcp(
        subnetPrefixes: List<String>,
        localIpStrings: Set<String>,
        openPortsByIp: ConcurrentHashMap<String, MutableSet<Int>>
    ) = coroutineScope {
        val targetPorts = listOf(3000, 3001, 8008, 1400, 8080, 9197)
        val semaphore = Semaphore(64)
        val jobs = mutableListOf<kotlinx.coroutines.Deferred<Unit>>()

        for (prefix in subnetPrefixes) {
            for (host in 1..254) {
                val ip = "$prefix$host"
                if (localIpStrings.contains(ip)) continue
                for (port in targetPorts) {
                    jobs.add(
                        async(Dispatchers.IO) {
                            semaphore.withPermit {
                                if (isTcpPortOpen(ip, port, 150)) {
                                    val set = openPortsByIp.computeIfAbsent(ip) {
                                        ConcurrentHashMap.newKeySet()
                                    }
                                    set.add(port)
                                }
                            }
                        }
                    )
                }
            }
        }
        jobs.awaitAll()
    }

    private fun isTcpPortOpen(ip: String, port: Int, timeoutMs: Int): Boolean {
        var sock: Socket? = null
        return try {
            sock = Socket()
            sock.connect(InetSocketAddress(ip, port), timeoutMs)
            true
        } catch (_: Exception) {
            false
        } finally {
            try {
                sock?.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun extractHost(urlString: String): String? {
        return try {
            URL(urlString).host
        } catch (_: Exception) {
            null
        }
    }

    private fun parseLocationHeader(ssdpResponse: String): String? {
        val lines = ssdpResponse.split("\r\n", "\n")
        for (line in lines) {
            val idx = line.indexOf(':')
            if (idx > 0) {
                val name = line.substring(0, idx).trim()
                if (name.equals("LOCATION", ignoreCase = true)) {
                    val value = line.substring(idx + 1).trim()
                    if (value.startsWith("http://") || value.startsWith("https://")) {
                        return value
                    }
                }
            }
        }
        return null
    }

    private data class ParsedXmlLocation(
        val friendlyName: String,
        val device: DlnaDevice?
    )

    private fun fetchAndParseLocation(locationUrl: String): ParsedXmlLocation? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(locationUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 2500
                readTimeout = 2500
            }
            if (conn.responseCode !in 200..299) return null
            val xml = conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            if (!xml.contains("<")) return null

            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
            }
            val builder = factory.newDocumentBuilder()
            val document = builder.parse(InputSource(StringReader(xml)))
            val root = document.documentElement ?: return null

            val friendlyName = findFirstTagText(root, "friendlyName") ?: "DLNA TV"
            val udn = findFirstTagText(root, "UDN") ?: ""

            var avControlUrl: String? = null
            var avServiceType = "urn:schemas-upnp-org:service:AVTransport:1"
            var rcControlUrl: String? = null
            var rcServiceType = "urn:schemas-upnp-org:service:RenderingControl:1"

            val allElements = root.getElementsByTagName("*")
            for (i in 0 until allElements.length) {
                val elem = allElements.item(i) as? Element ?: continue
                val local = elem.localName ?: elem.nodeName.substringAfter(':')
                if (local.equals("service", ignoreCase = true)) {
                    val sType = findFirstTagText(elem, "serviceType") ?: continue
                    val cUrlRaw = findFirstTagText(elem, "controlURL") ?: continue
                    val resolvedControl = URL(URL(locationUrl), cUrlRaw).toString()

                    if (sType.contains("AVTransport", ignoreCase = true) && avControlUrl == null) {
                        avControlUrl = resolvedControl
                        avServiceType = sType
                    } else if (sType.contains("RenderingControl", ignoreCase = true) && rcControlUrl == null) {
                        rcControlUrl = resolvedControl
                        rcServiceType = sType
                    }
                }
            }

            val dlnaDevice = if (avControlUrl != null) {
                DlnaDevice(
                    udn = udn,
                    friendlyName = friendlyName,
                    locationUrl = locationUrl,
                    avTransportControlUrl = avControlUrl,
                    avTransportServiceType = avServiceType,
                    renderingControlUrl = rcControlUrl,
                    renderingServiceType = if (rcControlUrl != null) rcServiceType else null,
                    isLgWebOs = false
                )
            } else {
                null
            }

            ParsedXmlLocation(friendlyName = friendlyName, device = dlnaDevice)
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun findFirstTagText(parent: Element, tagName: String): String? {
        val nodes = parent.getElementsByTagName("*")
        for (i in 0 until nodes.length) {
            val node = nodes.item(i) as? Element ?: continue
            val local = node.localName ?: node.nodeName.substringAfter(':')
            if (local.equals(tagName, ignoreCase = true)) {
                val text = node.textContent?.trim()
                if (!text.isNullOrEmpty()) return text
            }
        }
        return null
    }

    suspend fun castWatchPageToLgTv(device: DlnaDevice, watchUrl: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            if (!device.avTransportControlUrl.startsWith("lg-webos://")) {
                return@withContext Result.failure(IllegalStateException("Cihaz LG webOS değil"))
            }
            val hostPort = device.avTransportControlUrl.removePrefix("lg-webos://")
            val ip = hostPort.substringBefore(':')
            val primaryPort = hostPort.substringAfter(':', "3000").toIntOrNull() ?: 3000

            val firstTry = openUrlOnLgWebOs(ip, primaryPort, watchUrl)
            if (firstTry.isSuccess) return@withContext firstTry

            val fallbackPort = if (primaryPort == 3000) 3001 else 3000
            openUrlOnLgWebOs(ip, fallbackPort, watchUrl)
        }

    suspend fun castVideo(device: DlnaDevice, videoUrl: String, title: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            if (device.avTransportControlUrl.startsWith("lg-webos://")) {
                return@withContext castWatchPageToLgTv(device, videoUrl)
            }

            val isHls = videoUrl.lowercase().contains(".m3u8")
            val protocolInfo = if (isHls) {
                "http-get:*:application/x-mpegurl:*"
            } else {
                "http-get:*:video/mp4:*"
            }
            val safeTitle = escapeXml(title)
            val safeUrl = escapeXml(videoUrl)
            val didl = """
                <DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/">
                <item id="0" parentID="-1" restricted="1">
                <dc:title>$safeTitle</dc:title>
                <upnp:class>object.item.videoItem</upnp:class>
                <res protocolInfo="$protocolInfo">$safeUrl</res>
                </item>
                </DIDL-Lite>
            """.trimIndent()

            val setUriBody = buildSoapEnvelope(
                serviceType = device.avTransportServiceType,
                action = "SetAVTransportURI",
                innerXml = """
                    <InstanceID>0</InstanceID>
                    <CurrentURI>$safeUrl</CurrentURI>
                    <CurrentURIMetaData>${escapeXml(didl)}</CurrentURIMetaData>
                """.trimIndent()
            )

            val setResult = sendSoapAction(
                controlUrl = device.avTransportControlUrl,
                serviceType = device.avTransportServiceType,
                action = "SetAVTransportURI",
                soapXml = setUriBody
            )
            if (setResult.isFailure) return@withContext setResult.map { }

            val playBody = buildSoapEnvelope(
                serviceType = device.avTransportServiceType,
                action = "Play",
                innerXml = """
                    <InstanceID>0</InstanceID>
                    <Speed>1</Speed>
                """.trimIndent()
            )
            sendSoapAction(
                controlUrl = device.avTransportControlUrl,
                serviceType = device.avTransportServiceType,
                action = "Play",
                soapXml = playBody
            ).map { }
        }

    private fun createLgSocket(ip: String, port: Int): Socket {
        if (port == 3001) {
            val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            })
            val sslContext = SSLContext.getInstance("TLS").apply {
                init(null, trustAll, SecureRandom())
            }
            return sslContext.socketFactory.createSocket().apply {
                connect(InetSocketAddress(ip, port), 2500)
                soTimeout = 15000
            }
        }
        return Socket().apply {
            connect(InetSocketAddress(ip, port), 2500)
            soTimeout = 15000
        }
    }

    private fun openUrlOnLgWebOs(ip: String, port: Int, watchUrl: String): Result<Unit> {
        var socket: Socket? = null
        return try {
            socket = createLgSocket(ip, port)
            val output = socket.getOutputStream()
            val input = socket.getInputStream()

            val keyBytes = ByteArray(16)
            SecureRandom().nextBytes(keyBytes)
            val wsKey = Base64.encodeToString(keyBytes, Base64.NO_WRAP)

            val handshake = buildString {
                append("GET / HTTP/1.1\r\n")
                append("Host: $ip:$port\r\n")
                append("Upgrade: websocket\r\n")
                append("Connection: Upgrade\r\n")
                append("Sec-WebSocket-Key: $wsKey\r\n")
                append("Sec-WebSocket-Version: 13\r\n\r\n")
            }
            output.write(handshake.toByteArray(StandardCharsets.UTF_8))
            output.flush()

            val headerText = readHttpHandshakeHeaders(input)
            if (!headerText.contains("101")) {
                return Result.failure(IllegalStateException("LG webOS WebSocket reddedildi"))
            }

            val prefs = context.getSharedPreferences("lg_webos_keys", Context.MODE_PRIVATE)
            val savedClientKey = prefs.getString("key_$ip", null)

            val payloadObj = JSONObject().apply {
                put("forcePairing", false)
                put("pairingType", "PROMPT")
                if (!savedClientKey.isNullOrBlank()) {
                    put("client-key", savedClientKey)
                }
                put("manifest", JSONObject().apply {
                    put("manifestVersion", 1)
                    put("appVersion", "1.1")
                    put("signed", JSONObject().apply {
                        put("created", "20140509")
                        put("appId", "com.example.webvideocaster")
                        put("vendorId", "com.lge")
                    })
                    put("permissions", JSONArray().apply {
                        put("LAUNCH")
                        put("LAUNCH_WEBAPP")
                        put("CONTROL_AUDIO")
                        put("CONTROL_PLAYBACK")
                    })
                })
            }

            val registerMsg = JSONObject().apply {
                put("type", "register")
                put("id", "reg_0")
                put("payload", payloadObj)
            }.toString()

            sendWsTextFrame(output, registerMsg)

            var registered = false
            for (step in 0 until 8) {
                val frame = readWsTextFrame(input) ?: break
                val json = JSONObject(frame)
                val type = json.optString("type")
                if (type == "registered") {
                    val newKey = json.optJSONObject("payload")?.optString("client-key")
                    if (!newKey.isNullOrBlank()) {
                        prefs.edit().putString("key_$ip", newKey).apply()
                    }
                    registered = true
                    break
                } else if (type == "error") {
                    return Result.failure(
                        IllegalStateException(json.optString("error", "TV eşleşmeyi reddetti"))
                    )
                }
            }

            if (!registered) {
                return Result.failure(IllegalStateException("TV ekranındaki izin onayını kabul edin"))
            }

            val openMsg = JSONObject().apply {
                put("type", "request")
                put("id", "open_watch")
                put("uri", "ssap://system.launcher/open")
                put("payload", JSONObject().apply {
                    put("target", watchUrl)
                })
            }.toString()

            sendWsTextFrame(output, openMsg)
            try {
                readWsTextFrame(input)
            } catch (_: Exception) {
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(IllegalStateException("LG TV ($ip:$port): ${e.message}"))
        } finally {
            try {
                socket?.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun readHttpHandshakeHeaders(input: InputStream): String {
        val baos = ByteArrayOutputStream()
        var state = 0
        while (true) {
            val b = input.read()
            if (b == -1) break
            baos.write(b)
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> 4
                b == '\r'.code -> 1
                else -> 0
            }
            if (state == 4) break
        }
        return baos.toString("UTF-8")
    }

    private fun sendWsTextFrame(output: OutputStream, text: String) {
        val payload = text.toByteArray(StandardCharsets.UTF_8)
        val out = ByteArrayOutputStream()
        out.write(0x81)
        when {
            payload.size <= 125 -> out.write(0x80 or payload.size)
            payload.size <= 65535 -> {
                out.write(0x80 or 126)
                out.write((payload.size shr 8) and 0xFF)
                out.write(payload.size and 0xFF)
            }
            else -> {
                out.write(0x80 or 127)
                for (shift in 56 downTo 0 step 8) {
                    out.write(((payload.size.toLong() shr shift) and 0xFF).toInt())
                }
            }
        }
        val mask = ByteArray(4)
        SecureRandom().nextBytes(mask)
        out.write(mask)
        for (i in payload.indices) {
            out.write(payload[i].toInt() xor mask[i % 4].toInt())
        }
        output.write(out.toByteArray())
        output.flush()
    }

    private fun readWsTextFrame(input: InputStream): String? {
        val b0 = input.read()
        if (b0 == -1) return null
        val b1 = input.read()
        if (b1 == -1) return null
        val masked = (b1 and 0x80) != 0
        var length = (b1 and 0x7F).toLong()
        if (length == 126L) {
            val hi = input.read()
            val lo = input.read()
            if (hi == -1 || lo == -1) return null
            length = ((hi shl 8) or lo).toLong()
        } else if (length == 127L) {
            length = 0L
            for (i in 0 until 8) {
                val b = input.read()
                if (b == -1) return null
                length = (length shl 8) or (b.toLong() and 0xFFL)
            }
        }
        val mask = if (masked) {
            ByteArray(4).also { m ->
                for (i in 0 until 4) {
                    val b = input.read()
                    if (b == -1) return null
                    m[i] = b.toByte()
                }
            }
        } else {
            null
        }
        val safeLen = length.toInt().coerceAtMost(65536)
        val data = ByteArray(safeLen)
        var readTotal = 0
        while (readTotal < safeLen) {
            val r = input.read(data, readTotal, safeLen - readTotal)
            if (r == -1) break
            readTotal += r
        }
        if (mask != null) {
            for (i in 0 until readTotal) {
                data[i] = (data[i].toInt() xor mask[i % 4].toInt()).toByte()
            }
        }
        return String(data, 0, readTotal, StandardCharsets.UTF_8)
    }

    suspend fun play(device: DlnaDevice): Result<Unit> = withContext(Dispatchers.IO) {
        if (device.avTransportControlUrl.startsWith("lg-webos://")) {
            return@withContext Result.success(Unit)
        }
        val body = buildSoapEnvelope(
            device.avTransportServiceType,
            "Play",
            "<InstanceID>0</InstanceID><Speed>1</Speed>"
        )
        sendSoapAction(device.avTransportControlUrl, device.avTransportServiceType, "Play", body).map { }
    }

    suspend fun pause(device: DlnaDevice): Result<Unit> = withContext(Dispatchers.IO) {
        if (device.avTransportControlUrl.startsWith("lg-webos://")) {
            return@withContext Result.success(Unit)
        }
        val body = buildSoapEnvelope(
            device.avTransportServiceType,
            "Pause",
            "<InstanceID>0</InstanceID>"
        )
        sendSoapAction(device.avTransportControlUrl, device.avTransportServiceType, "Pause", body).map { }
    }

    suspend fun stop(device: DlnaDevice): Result<Unit> = withContext(Dispatchers.IO) {
        if (device.avTransportControlUrl.startsWith("lg-webos://")) {
            return@withContext Result.success(Unit)
        }
        val body = buildSoapEnvelope(
            device.avTransportServiceType,
            "Stop",
            "<InstanceID>0</InstanceID>"
        )
        sendSoapAction(device.avTransportControlUrl, device.avTransportServiceType, "Stop", body).map { }
    }

    suspend fun seekDelta(device: DlnaDevice, deltaSeconds: Int): Result<Unit> =
        withContext(Dispatchers.IO) {
            if (device.avTransportControlUrl.startsWith("lg-webos://")) {
                return@withContext Result.success(Unit)
            }
            val posBody = buildSoapEnvelope(
                device.avTransportServiceType,
                "GetPositionInfo",
                "<InstanceID>0</InstanceID>"
            )
            val posResp = sendSoapAction(
                device.avTransportControlUrl,
                device.avTransportServiceType,
                "GetPositionInfo",
                posBody
            ).getOrElse { return@withContext Result.failure(it) }

            val relTime = extractXmlTagValue(posResp, "RelTime") ?: "00:00:00"
            val duration = extractXmlTagValue(posResp, "TrackDuration")
            val currentSec = parseTimeToSeconds(relTime)
            val maxSec = duration?.let { parseTimeToSeconds(it) }?.takeIf { it > 0 }
            val targetSec = (currentSec + deltaSeconds).let {
                if (maxSec != null) it.coerceIn(0, maxSec) else it.coerceAtLeast(0)
            }
            val formatted = formatSecondsToTime(targetSec)

            val seekBody = buildSoapEnvelope(
                device.avTransportServiceType,
                "Seek",
                """
                    <InstanceID>0</InstanceID>
                    <Unit>REL_TIME</Unit>
                    <Target>$formatted</Target>
                """.trimIndent()
            )
            sendSoapAction(device.avTransportControlUrl, device.avTransportServiceType, "Seek", seekBody).map { }
        }

    suspend fun adjustVolume(device: DlnaDevice, deltaPercent: Int): Result<Int> =
        withContext(Dispatchers.IO) {
            val rcUrl = device.renderingControlUrl
                ?: return@withContext Result.failure(IllegalStateException("TV ses kontrolünü desteklemiyor"))
            val rcType = device.renderingServiceType
                ?: "urn:schemas-upnp-org:service:RenderingControl:1"

            val getVolBody = buildSoapEnvelope(
                rcType,
                "GetVolume",
                "<InstanceID>0</InstanceID><Channel>Master</Channel>"
            )
            val volResp = sendSoapAction(rcUrl, rcType, "GetVolume", getVolBody)
                .getOrElse { return@withContext Result.failure(it) }

            val currentVol = extractXmlTagValue(volResp, "CurrentVolume")?.toIntOrNull() ?: 20
            val newVol = (currentVol + deltaPercent).coerceIn(0, 100)

            val setVolBody = buildSoapEnvelope(
                rcType,
                "SetVolume",
                "<InstanceID>0</InstanceID><Channel>Master</Channel><DesiredVolume>$newVol</DesiredVolume>"
            )
            sendSoapAction(rcUrl, rcType, "SetVolume", setVolBody)
                .map { newVol }
        }

    private fun buildSoapEnvelope(serviceType: String, action: String, innerXml: String): String {
        return """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
<s:Body>
<u:$action xmlns:u="$serviceType">
$innerXml
</u:$action>
</s:Body>
</s:Envelope>"""
    }

    private fun sendSoapAction(
        controlUrl: String,
        serviceType: String,
        action: String,
        soapXml: String
    ): Result<String> {
        var conn: HttpURLConnection? = null
        return try {
            val payload = soapXml.toByteArray(StandardCharsets.UTF_8)
            conn = (URL(controlUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 4000
                readTimeout = 4000
                setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
                setRequestProperty("SOAPACTION", "\"$serviceType#$action\"")
                setFixedLengthStreamingMode(payload.size)
            }
            conn.outputStream.use { it.write(payload) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code in 200..299) {
                Result.success(text)
            } else {
                Result.failure(IllegalStateException("DLNA HTTP $code"))
            }
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            conn?.disconnect()
        }
    }

    private fun extractXmlTagValue(xml: String, tag: String): String? {
        val pattern = "<(?:\\w+:)?$tag[^>]*>(.*?)</(?:\\w+:)?$tag>"
        val regex = Regex(pattern, RegexOption.DOT_MATCHES_ALL)
        return regex.find(xml)?.groupValues?.getOrNull(1)?.trim()
    }

    private fun parseTimeToSeconds(time: String): Int {
        val parts = time.substringBefore('.').split(':')
        if (parts.size != 3) return 0
        val h = parts[0].toIntOrNull() ?: 0
        val m = parts[1].toIntOrNull() ?: 0
        val s = parts[2].toIntOrNull() ?: 0
        return h * 3600 + m * 60 + s
    }

    private fun formatSecondsToTime(totalSeconds: Int): String {
        val safe = totalSeconds.coerceAtLeast(0)
        val h = safe / 3600
        val m = (safe % 3600) / 60
        val s = safe % 60
        return String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
    }

    private fun escapeXml(input: String): String {
        return input
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")
    }
}
