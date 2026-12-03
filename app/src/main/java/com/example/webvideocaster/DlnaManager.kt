package com.example.webvideocaster

import android.content.Context
import android.net.wifi.WifiManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.w3c.dom.Element
import org.xml.sax.InputSource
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
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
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
                        scanUpnpSubnetsTcp(subnetPrefixes, localIpStrings, openPortsByIp)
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
            val coveredIps = mutableSetOf<String>()

            for (loc in locationUrls) {
                val device = fetchAndParseDeviceDescription(loc)
                if (device != null) {
                    val key = device.udn.ifBlank { device.avTransportControlUrl }
                    if (!devicesByKey.containsKey(key)) {
                        devicesByKey[key] = device
                        extractHost(loc)?.let { coveredIps.add(it) }
                    }
                }
            }

            // SSDP yanıtı kaçan cihazlar için açık UPnP portlarından XML açıklamalarını çek
            for ((ip, ports) in openPortsByIp) {
                if (coveredIps.contains(ip)) continue

                val candidateUrls = buildList {
                    if (ports.contains(1995)) {
                        add("http://$ip:1995/dmr")
                        add("http://$ip:1995/")
                    }
                    if (ports.contains(1567)) {
                        add("http://$ip:1567/dmr")
                        add("http://$ip:1567/")
                    }
                    if (ports.contains(1400)) add("http://$ip:1400/xml/device_description.xml")
                    if (ports.contains(9197)) {
                        add("http://$ip:9197/dmr")
                        add("http://$ip:9197/MediaRenderer/desc.xml")
                    }
                    if (ports.contains(8080)) {
                        add("http://$ip:8080/description.xml")
                        add("http://$ip:8080/dmr.xml")
                    }
                }

                for (candidateUrl in candidateUrls) {
                    val device = fetchAndParseDeviceDescription(candidateUrl)
                    if (device != null) {
                        val key = device.udn.ifBlank { device.avTransportControlUrl }
                        if (!devicesByKey.containsKey(key)) {
                            devicesByKey[key] = device
                            coveredIps.add(ip)
                        }
                        break
                    }
                }
            }

            devicesByKey.values.toList()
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
                "urn:schemas-upnp-org:device:MediaRenderer:1",
                "urn:schemas-upnp-org:service:AVTransport:1",
                "ssdp:all"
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

    private suspend fun scanUpnpSubnetsTcp(
        subnetPrefixes: List<String>,
        localIpStrings: Set<String>,
        openPortsByIp: ConcurrentHashMap<String, MutableSet<Int>>
    ) = coroutineScope {
        val targetPorts = listOf(1400, 1567, 1995, 8080, 9197)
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

    private fun fetchAndParseDeviceDescription(locationUrl: String): DlnaDevice? {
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

            if (avControlUrl == null) return null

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

    // MainActivity.kt uyumluluğu için korunur; web tarayıcısı açmaz, doğrudan DLNA donanım oynatıcısına yönlendirir
    suspend fun castWatchPageToLgTv(device: DlnaDevice, watchUrl: String): Result<Unit> {
        val streamUrl = convertWatchUrlToStreamUrl(watchUrl)
        return castVideo(device, streamUrl, "Web Video")
    }

    suspend fun castVideo(device: DlnaDevice, videoUrl: String, title: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            val streamUrl = convertWatchUrlToStreamUrl(videoUrl)
            val lower = streamUrl.lowercase().substringBefore('?')
            val protocolInfo = if (lower.endsWith(".m3u8") || lower.endsWith(".ts")) {
                "http-get:*:video/MP2T:*"
            } else {
                "http-get:*:video/mp4:*"
            }

            val safeTitle = escapeXml(title.ifBlank { "Web Video" })
            val safeUrl = escapeXml(streamUrl)

            // Kompakt ve standart DLNA DIDL-Lite XML meta verisi
            val didl = "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" " +
                "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" " +
                "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\" " +
                "xmlns:dlna=\"urn:schemas-dlna-org:metadata-1-0/\">" +
                "<item id=\"0\" parentID=\"-1\" restricted=\"1\">" +
                "<dc:title>$safeTitle</dc:title>" +
                "<upnp:class>object.item.videoItem</upnp:class>" +
                "<res protocolInfo=\"$protocolInfo\">$safeUrl</res>" +
                "</item>" +
                "</DIDL-Lite>"

            // Bazı LG TV'lerde önceki oynatma durumunu sıfırlamak için önce sessiz Stop gönder
            try {
                val stopBody = buildSoapEnvelope(
                    device.avTransportServiceType,
                    "Stop",
                    "<InstanceID>0</InstanceID>"
                )
                sendSoapAction(
                    device.avTransportControlUrl,
                    device.avTransportServiceType,
                    "Stop",
                    stopBody
                )
                delay(150)
            } catch (_: Exception) {
            }

            val setUriBody = buildSoapEnvelope(
                serviceType = device.avTransportServiceType,
                action = "SetAVTransportURI",
                innerXml = "<InstanceID>0</InstanceID>" +
                    "<CurrentURI>$safeUrl</CurrentURI>" +
                    "<CurrentURIMetaData>${escapeXml(didl)}</CurrentURIMetaData>"
            )

            val setResult = sendSoapAction(
                controlUrl = device.avTransportControlUrl,
                serviceType = device.avTransportServiceType,
                action = "SetAVTransportURI",
                soapXml = setUriBody
            )
            if (setResult.isFailure) return@withContext setResult.map { }

            delay(150)

            val playBody = buildSoapEnvelope(
                serviceType = device.avTransportServiceType,
                action = "Play",
                innerXml = "<InstanceID>0</InstanceID><Speed>1</Speed>"
            )
            sendSoapAction(
                controlUrl = device.avTransportControlUrl,
                serviceType = device.avTransportServiceType,
                action = "Play",
                soapXml = playBody
            ).map { }
        }

    private fun convertWatchUrlToStreamUrl(url: String): String {
        val clean = url.trim()
        return if (clean.endsWith("/watch", ignoreCase = true)) {
            clean.substring(0, clean.length - 6) + "/stream"
        } else {
            clean
        }
    }

    suspend fun play(device: DlnaDevice): Result<Unit> = withContext(Dispatchers.IO) {
        val body = buildSoapEnvelope(
            device.avTransportServiceType,
            "Play",
            "<InstanceID>0</InstanceID><Speed>1</Speed>"
        )
        sendSoapAction(device.avTransportControlUrl, device.avTransportServiceType, "Play", body).map { }
    }

    suspend fun pause(device: DlnaDevice): Result<Unit> = withContext(Dispatchers.IO) {
        val body = buildSoapEnvelope(
            device.avTransportServiceType,
            "Pause",
            "<InstanceID>0</InstanceID>"
        )
        sendSoapAction(device.avTransportControlUrl, device.avTransportServiceType, "Pause", body).map { }
    }

    suspend fun stop(device: DlnaDevice): Result<Unit> = withContext(Dispatchers.IO) {
        val body = buildSoapEnvelope(
            device.avTransportServiceType,
            "Stop",
            "<InstanceID>0</InstanceID>"
        )
        sendSoapAction(device.avTransportControlUrl, device.avTransportServiceType, "Stop", body).map { }
    }

    suspend fun seekDelta(device: DlnaDevice, deltaSeconds: Int): Result<Unit> =
        withContext(Dispatchers.IO) {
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
                "<InstanceID>0</InstanceID><Unit>REL_TIME</Unit><Target>$formatted</Target>"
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
                connectTimeout = 5000
                readTimeout = 5000
                setRequestProperty("User-Agent", "UPnP/1.0 DLNADOC/1.50")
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
                Result.failure(IllegalStateException("DLNA HTTP $code: $text"))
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
