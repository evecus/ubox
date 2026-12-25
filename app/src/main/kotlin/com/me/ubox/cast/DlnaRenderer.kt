package com.me.ubox.cast

import com.me.ubox.cast.Dlna.all
import com.me.ubox.cast.Dlna.text
import java.io.BufferedInputStream
import java.io.InputStream
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** 被投屏端的播放状态, 供控制端查询. */
data class PlaybackStatus(
    /** UPnP TransportState: NO_MEDIA_PRESENT / STOPPED / TRANSITIONING / PLAYING / PAUSED_PLAYBACK. */
    val state: String = "NO_MEDIA_PRESENT",
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
)

/** 播放侧实现; 回调来自网络线程. */
interface RendererHandler {
    fun onSetMedia(media: CastMedia)
    fun onPlay()
    fun onPause()
    fun onStop()
    fun onSeek(positionMs: Long)
    fun status(): PlaybackStatus
    fun volume(): Int
    fun setVolume(percent: Int)
}

/**
 * DLNA MediaRenderer: 响应 SSDP 搜索, 提供设备描述与 SOAP 控制接口.
 * [start] / [stop] 是阻塞调用, 放后台线程; 一个实例只启动一次.
 */
class DlnaRenderer(
    private val uuid: String,
    private val friendlyName: String,
    private val handler: RendererHandler,
) {
    @Volatile private var running = false
    private var server: ServerSocket? = null
    private var ssdp: MulticastSocket? = null
    private val workers = ThreadPoolExecutor(
        4, 4, 10, TimeUnit.SECONDS, ArrayBlockingQueue(16),
        ThreadPoolExecutor.DiscardPolicy(),
    )

    @Volatile private var currentMedia: CastMedia? = null

    val port: Int get() = server?.localPort ?: 0

    fun start() {
        val http = ServerSocket(0)
        server = http
        running = true
        daemon("dlna-http") {
            while (running) {
                val client = try {
                    http.accept()
                } catch (_: Exception) {
                    break
                }
                workers.execute { handle(client) }
            }
        }
        try {
            val socket = MulticastSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(Dlna.SSDP_PORT))
                soTimeout = 1000
            }
            ssdp = socket
            daemon("dlna-ssdp") { ssdpLoop(socket) }
        } catch (e: Exception) {
            stop()
            throw e
        }
    }

    fun stop() {
        if (!running) return
        running = false
        runCatching { notifyAll("ssdp:byebye") }
        runCatching { ssdp?.close() }
        runCatching { server?.close() }
        workers.shutdownNow()
    }

    private fun daemon(name: String, block: () -> Unit) {
        Thread({ runCatching(block) }, name).apply { isDaemon = true }.start()
    }

    // ---------------------------------------------------------------- SSDP

    private val targets: List<String>
        get() = listOf(
            "upnp:rootdevice", "uuid:$uuid", Dlna.DEVICE_RENDERER,
            Dlna.AV_TRANSPORT, Dlna.RENDERING_CONTROL, Dlna.CONNECTION_MANAGER,
        )

    private fun usn(target: String) = if (target == "uuid:$uuid") target else "uuid:$uuid::$target"

    private fun location(ip: String) = "http://$ip:$port/description.xml"

    private fun ssdpLoop(socket: MulticastSocket) {
        val group = InetAddress.getByName(Dlna.SSDP_HOST)
        var nextAnnounce = 0L
        val buffer = ByteArray(4096)
        while (running) {
            if (System.currentTimeMillis() >= nextAnnounce) {
                nextAnnounce = System.currentTimeMillis() + 60_000
                // 网络可能重连过: 每轮重新加入组播组 (已加入会抛异常, 忽略).
                for ((nif, _) in Dlna.lanInterfaces()) {
                    runCatching { socket.joinGroup(InetSocketAddress(group, Dlna.SSDP_PORT), nif) }
                }
                runCatching { notifyAll("ssdp:alive") }
            }
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                socket.receive(packet)
            } catch (_: SocketTimeoutException) {
                continue
            } catch (_: Exception) {
                if (socket.isClosed) return
                continue
            }
            runCatching { reply(socket, packet) }
        }
    }

    private fun reply(socket: MulticastSocket, packet: DatagramPacket) {
        val lines = String(packet.data, 0, packet.length).split("\r\n")
        if (lines.firstOrNull()?.startsWith("M-SEARCH") != true) return
        val st = lines.firstOrNull { it.startsWith("ST:", true) }?.substringAfter(':')?.trim() ?: return
        val matched = if (st == "ssdp:all") targets else targets.filter { it == st }
        if (matched.isEmpty()) return
        val ip = Dlna.localAddressFor(packet.address, packet.port) ?: return
        for (target in matched) {
            val msg = "HTTP/1.1 200 OK\r\nCACHE-CONTROL: max-age=1800\r\nEXT:\r\n" +
                "LOCATION: ${location(ip)}\r\nSERVER: Android UPnP/1.0 UBox/1.0\r\n" +
                "ST: $target\r\nUSN: ${usn(target)}\r\n\r\n"
            val bytes = msg.toByteArray()
            socket.send(DatagramPacket(bytes, bytes.size, packet.socketAddress))
        }
    }

    private fun notifyAll(type: String) {
        val group = InetAddress.getByName(Dlna.SSDP_HOST)
        for ((nif, addr) in Dlna.lanInterfaces()) {
            runCatching {
                MulticastSocket(InetSocketAddress(addr, 0)).use { socket ->
                    socket.networkInterface = nif
                    socket.timeToLive = 4
                    for (target in targets) {
                        val msg = "NOTIFY * HTTP/1.1\r\nHOST: ${Dlna.SSDP_HOST}:${Dlna.SSDP_PORT}\r\n" +
                            "CACHE-CONTROL: max-age=1800\r\nLOCATION: ${location(addr.hostAddress!!)}\r\n" +
                            "NT: $target\r\nNTS: $type\r\nSERVER: Android UPnP/1.0 UBox/1.0\r\n" +
                            "USN: ${usn(target)}\r\n\r\n"
                        val bytes = msg.toByteArray()
                        socket.send(DatagramPacket(bytes, bytes.size, group, Dlna.SSDP_PORT))
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------- HTTP

    private class HttpRequest(val method: String, val path: String, val headers: Map<String, String>, val body: String)

    private fun handle(client: Socket) {
        client.use {
            runCatching {
                it.soTimeout = 5000
                val request = readRequest(BufferedInputStream(it.getInputStream())) ?: return
                val (status, body, extra) = route(request)
                val bytes = body.toByteArray(Charsets.UTF_8)
                val head = StringBuilder("HTTP/1.1 $status\r\nContent-Type: text/xml; charset=\"utf-8\"\r\n")
                    .append("Content-Length: ${bytes.size}\r\nConnection: close\r\n")
                extra.forEach { (k, v) -> head.append("$k: $v\r\n") }
                head.append("\r\n")
                it.getOutputStream().apply {
                    write(head.toString().toByteArray())
                    write(bytes)
                    flush()
                }
            }
        }
    }

    private fun readRequest(input: InputStream): HttpRequest? {
        var budget = 32 * 1024
        fun line(): String? {
            val out = java.io.ByteArrayOutputStream()
            while (budget-- > 0) {
                val c = input.read()
                if (c < 0) return null
                if (c == '\n'.code) return out.toString("UTF-8").trimEnd('\r')
                out.write(c)
            }
            return null
        }
        val first = line()?.split(' ') ?: return null
        if (first.size < 2) return null
        val headers = HashMap<String, String>()
        while (true) {
            val l = line() ?: return null
            if (l.isEmpty()) break
            headers[l.substringBefore(':').trim().lowercase()] = l.substringAfter(':', "").trim()
        }
        val length = headers["content-length"]?.toIntOrNull() ?: 0
        if (length < 0 || length > 256 * 1024) return null
        val body = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(body, read, length - read)
            if (n < 0) return null
            read += n
        }
        return HttpRequest(first[0], first[1], headers, String(body, Charsets.UTF_8))
    }

    private data class Reply(val status: String, val body: String = "", val headers: Map<String, String> = emptyMap())

    private fun route(r: HttpRequest): Reply = when {
        r.method == "GET" && r.path == "/description.xml" -> Reply("200 OK", description())
        r.method == "GET" && r.path == "/avt.xml" -> Reply("200 OK", scpd(AVT_ACTIONS))
        r.method == "GET" && r.path == "/rc.xml" -> Reply("200 OK", scpd(RC_ACTIONS))
        r.method == "GET" && r.path == "/cm.xml" -> Reply("200 OK", scpd(CM_ACTIONS))
        // 部分控制端要求能订阅事件; 这里只应答订阅, 状态靠控制端轮询.
        r.method == "SUBSCRIBE" -> Reply("200 OK", headers = mapOf("SID" to "uuid:$uuid-event", "TIMEOUT" to "Second-1800"))
        r.method == "UNSUBSCRIBE" -> Reply("200 OK")
        r.method == "POST" && r.path.startsWith("/control/") -> soap(r)
        else -> Reply("404 Not Found")
    }

    private fun soap(r: HttpRequest): Reply {
        val call = Dlna.parseXml(r.body)?.all("Body")?.firstOrNull()?.let { body ->
            val nodes = body.childNodes
            (0 until nodes.length).mapNotNull { nodes.item(it) as? org.w3c.dom.Element }.firstOrNull()
        } ?: return fault(401, "Invalid Action")
        val action = call.localName ?: call.tagName.substringAfter(':')
        val service = when (r.path) {
            "/control/avt" -> Dlna.AV_TRANSPORT
            "/control/rc" -> Dlna.RENDERING_CONTROL
            "/control/cm" -> Dlna.CONNECTION_MANAGER
            else -> return fault(401, "Invalid Action")
        }
        fun ok(vararg out: Pair<String, String>): Reply = Reply(
            "200 OK",
            envelope(
                "<u:${action}Response xmlns:u=\"$service\">" +
                    out.joinToString("") { "<${it.first}>${Dlna.escape(it.second)}</${it.first}>" } +
                    "</u:${action}Response>"
            ),
        )
        return when (action) {
            "SetAVTransportURI" -> {
                val url = call.text("CurrentURI")
                // 只接受网络地址: file:// 之类会让局域网里的人读本机文件.
                if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) {
                    return fault(716, "Resource not found")
                }
                val meta = Dlna.parseXml(call.text("CurrentURIMetaData"))
                val mime = meta?.all("res")?.firstOrNull()?.getAttribute("protocolInfo")?.split(':')?.getOrNull(2)
                val media = CastMedia(
                    url = url,
                    title = meta?.text("title").orEmpty(),
                    headers = Dlna.decodeHeaders(r.headers[Dlna.HEADER_MEDIA_HEADERS].orEmpty()),
                    mimeType = mime?.takeIf { it.contains("mpegurl", true) },
                    startMs = r.headers[Dlna.HEADER_START_MS]?.toLongOrNull() ?: 0L,
                    live = r.headers[Dlna.HEADER_LIVE] == "1",
                )
                currentMedia = media
                handler.onSetMedia(media)
                ok()
            }
            "Play" -> { handler.onPlay(); ok() }
            "Pause" -> { handler.onPause(); ok() }
            "Stop" -> { handler.onStop(); ok() }
            "Seek" -> {
                if (call.text("Unit") !in listOf("REL_TIME", "ABS_TIME")) return fault(710, "Seek mode not supported")
                val target = Dlna.parseTime(call.text("Target")) ?: return fault(711, "Illegal seek target")
                handler.onSeek(target)
                ok()
            }
            "GetTransportInfo" -> ok(
                "CurrentTransportState" to handler.status().state,
                "CurrentTransportStatus" to "OK",
                "CurrentSpeed" to "1",
            )
            "GetPositionInfo" -> {
                val s = handler.status()
                ok(
                    "Track" to "1",
                    "TrackDuration" to Dlna.formatTime(s.durationMs),
                    "TrackMetaData" to "",
                    "TrackURI" to currentMedia?.url.orEmpty(),
                    "RelTime" to Dlna.formatTime(s.positionMs),
                    "AbsTime" to Dlna.formatTime(s.positionMs),
                    "RelCount" to "2147483647",
                    "AbsCount" to "2147483647",
                )
            }
            "GetMediaInfo" -> ok(
                "NrTracks" to "1",
                "MediaDuration" to Dlna.formatTime(handler.status().durationMs),
                "CurrentURI" to currentMedia?.url.orEmpty(),
                "CurrentURIMetaData" to "",
                "NextURI" to "", "NextURIMetaData" to "",
                "PlayMedium" to "NETWORK", "RecordMedium" to "NOT_IMPLEMENTED", "WriteStatus" to "NOT_IMPLEMENTED",
            )
            "GetVolume" -> ok("CurrentVolume" to handler.volume().toString())
            "SetVolume" -> {
                val v = call.text("DesiredVolume").toIntOrNull() ?: return fault(402, "Invalid Args")
                handler.setVolume(v.coerceIn(0, 100))
                ok()
            }
            "GetMute" -> ok("CurrentMute" to "0")
            "GetProtocolInfo" -> ok(
                "Source" to "",
                "Sink" to "http-get:*:video/mp4:*,http-get:*:application/vnd.apple.mpegurl:*," +
                    "http-get:*:application/x-mpegURL:*,http-get:*:video/x-matroska:*,http-get:*:video/*:*",
            )
            "GetCurrentConnectionIDs" -> ok("ConnectionIDs" to "0")
            else -> fault(401, "Invalid Action")
        }
    }

    private fun envelope(body: String) =
        "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
            "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>$body</s:Body></s:Envelope>"

    private fun fault(code: Int, description: String) = Reply(
        "500 Internal Server Error",
        envelope(
            "<s:Fault><faultcode>s:Client</faultcode><faultstring>UPnPError</faultstring><detail>" +
                "<UPnPError xmlns=\"urn:schemas-upnp-org:control-1-0\"><errorCode>$code</errorCode>" +
                "<errorDescription>$description</errorDescription></UPnPError></detail></s:Fault>"
        ),
    )

    private fun description(): String {
        fun service(type: String, id: String, key: String) =
            "<service><serviceType>$type</serviceType><serviceId>urn:upnp-org:serviceId:$id</serviceId>" +
                "<SCPDURL>/$key.xml</SCPDURL><controlURL>/control/$key</controlURL>" +
                "<eventSubURL>/event/$key</eventSubURL></service>"
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<root xmlns=\"urn:schemas-upnp-org:device-1-0\"><specVersion><major>1</major><minor>0</minor></specVersion>" +
            "<device><deviceType>${Dlna.DEVICE_RENDERER}</deviceType>" +
            "<friendlyName>${Dlna.escape(friendlyName)}</friendlyName>" +
            "<manufacturer>UBox</manufacturer><modelName>${Dlna.MODEL_NAME}</modelName>" +
            "<UDN>uuid:$uuid</UDN><serviceList>" +
            service(Dlna.AV_TRANSPORT, "AVTransport", "avt") +
            service(Dlna.RENDERING_CONTROL, "RenderingControl", "rc") +
            service(Dlna.CONNECTION_MANAGER, "ConnectionManager", "cm") +
            "</serviceList></device></root>"
    }

    private fun scpd(actions: List<String>) =
        "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<scpd xmlns=\"urn:schemas-upnp-org:service-1-0\"><specVersion><major>1</major><minor>0</minor></specVersion>" +
            "<actionList>" + actions.joinToString("") { "<action><name>$it</name></action>" } +
            "</actionList><serviceStateTable/></scpd>"

    private companion object {
        val AVT_ACTIONS = listOf(
            "SetAVTransportURI", "Play", "Pause", "Stop", "Seek",
            "GetTransportInfo", "GetPositionInfo", "GetMediaInfo",
        )
        val RC_ACTIONS = listOf("GetVolume", "SetVolume", "GetMute")
        val CM_ACTIONS = listOf("GetProtocolInfo", "GetCurrentConnectionIDs")
    }
}
