package com.me.ubox.cast

import com.me.ubox.cast.Dlna.all
import com.me.ubox.cast.Dlna.text
import java.io.IOException
import java.io.InputStream
import java.net.DatagramPacket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** 搜到的一台可投屏设备. */
data class DlnaDevice(
    val id: String,
    val name: String,
    val controlUrl: String,
    val address: String,
    val isUBox: Boolean,
)

/** 投屏发送端: SSDP 搜索 + AVTransport 控制. 全部是阻塞调用, 放 IO 线程. */
object DlnaSender {

    private const val TIMEOUT = 5000

    /**
     * 搜索局域网内的播放设备, 每发现一台回调一次 (后台线程).
     * 阻塞约 [durationMs]; [isActive] 返回 false 时提前结束.
     */
    fun discover(durationMs: Long = 5000, isActive: () -> Boolean = { true }, onDevice: (DlnaDevice) -> Unit) {
        val interfaces = Dlna.lanInterfaces()
        if (interfaces.isEmpty()) throw IOException("当前没有连接局域网")
        val seen = ConcurrentHashMap.newKeySet<String>()
        val fetchers = Executors.newFixedThreadPool(4)
        val sockets = interfaces.mapNotNull { (nif, addr) ->
            try {
                MulticastSocket(InetSocketAddress(addr, 0)).apply {
                    networkInterface = nif
                    timeToLive = 4
                    soTimeout = 100
                }
            } catch (_: Exception) {
                null
            }
        }
        try {
            val group = InetSocketAddress(InetAddress.getByName(Dlna.SSDP_HOST), Dlna.SSDP_PORT)
            fun search() {
                for (socket in sockets) for (st in listOf(Dlna.DEVICE_RENDERER, Dlna.AV_TRANSPORT)) {
                    val msg = "M-SEARCH * HTTP/1.1\r\n" +
                        "HOST: ${Dlna.SSDP_HOST}:${Dlna.SSDP_PORT}\r\n" +
                        "MAN: \"ssdp:discover\"\r\nMX: 2\r\nST: $st\r\n\r\n"
                    val bytes = msg.toByteArray()
                    runCatching { socket.send(DatagramPacket(bytes, bytes.size, group)) }
                }
            }
            val start = System.currentTimeMillis()
            var rounds = 0
            val buffer = ByteArray(4096)
            while (isActive() && System.currentTimeMillis() - start < durationMs) {
                // UDP 会丢包: 前两秒内发三轮.
                if (rounds < 3 && System.currentTimeMillis() - start >= rounds * 800L) {
                    search()
                    rounds++
                }
                for (socket in sockets) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        socket.receive(packet)
                    } catch (_: SocketTimeoutException) {
                        continue
                    } catch (_: IOException) {
                        continue
                    }
                    val location = header(String(packet.data, 0, packet.length), "location") ?: continue
                    if (!location.startsWith("http://", true) || !seen.add(location)) continue
                    fetchers.execute {
                        val device = describe(location) ?: return@execute
                        if (isActive()) onDevice(device)
                    }
                }
                if (sockets.isEmpty()) break
            }
        } finally {
            sockets.forEach { it.close() }
            fetchers.shutdown()
            runCatching { fetchers.awaitTermination(2, TimeUnit.SECONDS) }
        }
    }

    private fun header(message: String, name: String): String? =
        message.lineSequence()
            .firstOrNull { it.substringBefore(':').trim().equals(name, true) }
            ?.substringAfter(':')?.trim()

    /** 读设备描述 XML, 取出 AVTransport 控制地址. */
    fun describe(location: String): DlnaDevice? = try {
        val url = URL(location)
        val root = Dlna.parseXml(get(url))
        val service = root?.all("service")?.firstOrNull { it.text("serviceType").contains(":AVTransport:") }
        val control = service?.text("controlURL").orEmpty()
        if (root == null || control.isEmpty()) {
            null
        } else {
            val base = root.text("URLBase").takeIf { it.isNotEmpty() }?.let { URL(it) } ?: url
            DlnaDevice(
                id = root.text("UDN").ifEmpty { location },
                name = root.text("friendlyName").ifEmpty { url.host },
                controlUrl = URL(base, control).toString(),
                address = url.host,
                isUBox = root.text("modelName") == Dlna.MODEL_NAME,
            )
        }
    } catch (_: Exception) {
        null
    }

    /**
     * 投屏地址决策:
     *  - 片源直链无防盗链、无需自定义请求头 → 把原始直链交给电视, 不经过手机代理;
     *  - 需要防盗链 / 自定义请求头 → 电视无法携带, 只能用手机上的 ubox 代理播放.
     * 判定按电视的真实请求条件 (不带任何自定义头) 探测主地址及 m3u8 首个分片.
     */
    /**
     * 投屏前判定: 直播不设代理, 直接投原始直链; 点播才按防盗链探测决定是否经手机 ubox 代理.
     */
    fun prepare(device: DlnaDevice, media: CastMedia): CastMedia {
        if (media.proxyUrl.isEmpty()) return media
        val direct = media.url
        if (!direct.contains("/proxy?") && directPlayable(direct)) {
            return media.copy(headers = emptyMap())
        }
        val ip = localIpFor(device) ?: return media
        return media.copy(url = Dlna.rewriteLoopback(media.proxyUrl, ip), headers = emptyMap())
    }

    /** 不带自定义头探测直链 (含 m3u8 首个分片) 是否可直接播放. */
    private fun directPlayable(url: String): Boolean {
        val body = probe(url, range = false) ?: return false
        if (!body.trimStart('\ufeff').startsWith("#EXTM3U")) return true
        val first = body.lineSequence().map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("#") } ?: return true
        val segment = try {
            java.net.URI(url).resolve(first).toString()
        } catch (_: Exception) {
            return false
        }
        if (!segment.startsWith("http://") && !segment.startsWith("https://")) return false
        return probe(segment, range = true) != null
    }

    /** 按普通电视条件 (无自定义请求头) 探测; 200/206/416 视为可达. */
    private fun probe(url: String, range: Boolean): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 1800
            conn.readTimeout = 1800
            conn.requestMethod = "GET"
            if (range) conn.setRequestProperty("Range", "bytes=0-0")
            val code = conn.responseCode
            if (code !in 200..299 && code != 416) return null
            if (code == 416) return ""
            read(conn.inputStream, 16 * 1024)
        } catch (_: Exception) {
            null
        } finally {
            runCatching { conn?.errorStream?.close() }
            conn?.disconnect()
        }
    }

    private fun localIpFor(device: DlnaDevice): String? {
        val target = URL(device.controlUrl)
        return Dlna.localAddressFor(InetAddress.getByName(target.host), target.port)
    }

    /** 把 [media] 投到 [device] 并开始播放; 失败抛 [IOException] (消息可直接展示). */
    fun cast(device: DlnaDevice, media: CastMedia) {
        val url = if (Dlna.isLoopback(media.url)) {
            val ip = localIpFor(device) ?: throw IOException("无法确定本机局域网地址")
            Dlna.rewriteLoopback(media.url, ip)
        } else {
            media.url
        }
        // 请求头可能含 Cookie 等, 只发给 UBox 接收端.
        val extra = if (device.isUBox) {
            mapOf(
                Dlna.HEADER_MEDIA_HEADERS to Dlna.encodeHeaders(media.headers),
                Dlna.HEADER_START_MS to media.startMs.toString(),
                Dlna.HEADER_LIVE to if (media.live) "1" else "0",
            )
        } else {
            emptyMap()
        }
        // 部分电视正在播放时拒绝换地址, 先停一下 (失败无所谓). UBox 端直接切换即可.
        if (!device.isUBox) runCatching { action(device, "Stop") }
        action(
            device, "SetAVTransportURI",
            mapOf("CurrentURI" to url, "CurrentURIMetaData" to didl(url, media)),
            extra,
        )
        try {
            action(device, "Play", mapOf("Speed" to "1"))
        } catch (_: IOException) {
            // 有的电视换地址后要缓一下才能 Play.
            Thread.sleep(1000)
            action(device, "Play", mapOf("Speed" to "1"))
        }
        if (!device.isUBox && media.startMs > 5000) seekWhenPlaying(device, media.startMs)
    }

    /** 通用电视不认扩展头: 等它进入播放态后再跳到续播位置 (尽力而为). */
    private fun seekWhenPlaying(device: DlnaDevice, positionMs: Long) {
        repeat(10) {
            Thread.sleep(700)
            val state = runCatching {
                Dlna.parseXml(action(device, "GetTransportInfo"))?.text("CurrentTransportState")
            }.getOrNull()
            if (state == "PLAYING") {
                runCatching {
                    action(device, "Seek", mapOf("Unit" to "REL_TIME", "Target" to Dlna.formatTime(positionMs)))
                }
                return
            }
        }
    }

    private fun didl(url: String, media: CastMedia): String {
        val mime = media.mimeType ?: "video/mp4"
        return "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" " +
            "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" " +
            "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">" +
            "<item id=\"0\" parentID=\"-1\" restricted=\"1\">" +
            "<dc:title>${Dlna.escape(media.title)}</dc:title>" +
            "<upnp:class>object.item.videoItem</upnp:class>" +
            "<res protocolInfo=\"http-get:*:${Dlna.escape(mime)}:*\">${Dlna.escape(url)}</res>" +
            "</item></DIDL-Lite>"
    }

    /** 发一个 AVTransport SOAP 请求, 返回响应正文. */
    fun action(
        device: DlnaDevice,
        name: String,
        args: Map<String, String> = emptyMap(),
        extraHeaders: Map<String, String> = emptyMap(),
    ): String {
        val body = buildString {
            append("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
            append("<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" ")
            append("s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>")
            append("<u:$name xmlns:u=\"${Dlna.AV_TRANSPORT}\"><InstanceID>0</InstanceID>")
            for ((k, v) in args) append("<$k>${Dlna.escape(v)}</$k>")
            append("</u:$name></s:Body></s:Envelope>")
        }.toByteArray(Charsets.UTF_8)
        val conn = URL(device.controlUrl).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = TIMEOUT
            conn.readTimeout = TIMEOUT
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
            conn.setRequestProperty("SOAPACTION", "\"${Dlna.AV_TRANSPORT}#$name\"")
            extraHeaders.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            conn.setFixedLengthStreamingMode(body.size)
            conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            if (code !in 200..299) {
                val error = conn.errorStream?.let { read(it) }.orEmpty()
                val reason = Dlna.parseXml(error)?.text("errorDescription").orEmpty()
                throw IOException("设备拒绝了请求 ($name ${reason.ifEmpty { "HTTP $code" }})")
            }
            return read(conn.inputStream)
        } finally {
            conn.disconnect()
        }
    }

    private fun get(url: URL): String {
        val conn = url.openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 2000
            conn.readTimeout = 2000
            return read(conn.inputStream)
        } finally {
            conn.disconnect()
        }
    }

    private fun read(input: InputStream, limit: Int = 256 * 1024): String = input.use {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        while (out.size() < limit) {
            val n = it.read(buffer)
            if (n < 0) break
            out.write(buffer, 0, n)
        }
        out.toString("UTF-8")
    }
}
