package com.example.webvideocaster

import android.content.Context
import android.net.wifi.WifiManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

data class DlnaDevice(
    val udn: String,
    val friendlyName: String,
    val locationUrl: String,
    val avTransportControlUrl: String,
    val avTransportServiceType: String,
    val renderingControlUrl: String?,
    val renderingServiceType: String?
)

class DlnaManager(private val context: Context) {

    suspend fun discoverDevices(scanDurationMs: Long = 3500L): List<DlnaDevice> =
        withContext(Dispatchers.IO) {
            val wifiManager =
                context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val multicastLock = wifiManager.createMulticastLock("WebVideoCasterSSDP").apply {
                setReferenceCounted(true)
                acquire()
            }

            val locationUrls = linkedSetOf<String>()
            var socket: DatagramSocket? = null

            try {
                val activeSocket = DatagramSocket(0).apply {
                    broadcast = true
                    soTimeout = 750
                }
                socket = activeSocket

                val multicastAddr = InetAddress.getByName("239.255.255.250")
                val searchTargets = listOf(
                    "urn:schemas-upnp-org:device:MediaRenderer:1",
                    "ssdp:all"
                )

                sendSearchPackets(activeSocket, multicastAddr, searchTargets)
                val startTime = System.currentTimeMillis()
                var sentSecondWave = false
                val buffer = ByteArray(4096)

                while (System.currentTimeMillis() - startTime < scanDurationMs) {
                    if (!sentSecondWave && System.currentTimeMillis() - startTime > 700) {
                        sendSearchPackets(activeSocket, multicastAddr, searchTargets)
                        sentSecondWave = true
                    }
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
                if (multicastLock.isHeld) {
                    try {
                        multicastLock.release()
                    } catch (_: Exception) {
                    }
                }
            }

            val devicesByKey = linkedMapOf<String, DlnaDevice>()
            for (loc in locationUrls) {
                val device = fetchAndParseDeviceDescription(loc)
                if (device != null) {
                    val key = device.udn.ifBlank { device.avTransportControlUrl }
                    if (!devicesByKey.containsKey(key)) {
                        devicesByKey[key] = device
                    }
                }
            }
            devicesByKey.values.toList()
        }

    private fun sendSearchPackets(
        socket: DatagramSocket,
        multicastAddr: InetAddress,
        searchTargets: List<String>
    ) {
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
                socket.send(packet)
            } catch (_: Exception) {
            }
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
                connectTimeout = 3000
                readTimeout = 3000
            }
            if (conn.responseCode !in 200..299) return null
            val xml = conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }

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
                renderingServiceType = if (rcControlUrl != null) rcServiceType else null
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

    suspend fun castVideo(device: DlnaDevice, videoUrl: String, title: String): Result<Unit> =
        withContext(Dispatchers.IO) {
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
