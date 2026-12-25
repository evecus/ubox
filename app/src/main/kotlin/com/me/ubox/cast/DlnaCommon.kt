package com.me.ubox.cast

import java.io.ByteArrayInputStream
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URLDecoder
import java.net.URLEncoder
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

/*
 * DLNA / UPnP AV 投屏的公共部分 (纯 JVM, 不依赖 Android API).
 * 发送端见 DlnaSender, 被投屏端见 DlnaRenderer.
 */

/** 一条投屏内容. [headers] / [startMs] / [mimeType] 只有 UBox 接收端能完整识别. */
data class CastMedia(
    val url: String,
    val title: String = "",
    val headers: Map<String, String> = emptyMap(),
    val mimeType: String? = null,
    val startMs: Long = 0L,
    /** 直链被普通电视拒播时的本机代理兜底地址; 投屏时会换成局域网 IP. */
    val proxyUrl: String = "",
    /** 直播流: 接收端不显示进度/跳转. */
    val live: Boolean = false,
)

object Dlna {
    const val SSDP_HOST = "239.255.255.250"
    const val SSDP_PORT = 1900

    const val DEVICE_RENDERER = "urn:schemas-upnp-org:device:MediaRenderer:1"
    const val AV_TRANSPORT = "urn:schemas-upnp-org:service:AVTransport:1"
    const val RENDERING_CONTROL = "urn:schemas-upnp-org:service:RenderingControl:1"
    const val CONNECTION_MANAGER = "urn:schemas-upnp-org:service:ConnectionManager:1"

    /** UBox 之间的扩展请求头 (随 SetAVTransportURI 发送, 其它设备会忽略). */
    const val HEADER_MEDIA_HEADERS = "x-ubox-headers"
    const val HEADER_START_MS = "x-ubox-start"
    const val HEADER_LIVE = "x-ubox-live"
    const val MODEL_NAME = "UBox"

    private const val MAX_XML = 256 * 1024

    private val LOOPBACK = Regex("^(https?://)(127\\.0\\.0\\.1|localhost)(?=[:/]|$)", RegexOption.IGNORE_CASE)

    fun escape(s: String): String = buildString(s.length) {
        for (c in s) when (c) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&apos;")
            else -> if (c >= ' ' || c == '\n' || c == '\t' || c == '\r') append(c)
        }
    }

    /** 解析来自局域网的 XML; 拒绝 DTD (防实体展开 / 外部实体). */
    fun parseXml(text: String): Element? {
        val t = text.trim().removePrefix("\uFEFF")
        if (t.isEmpty() || t.length > MAX_XML || t.contains("<!DOCTYPE", ignoreCase = true)) return null
        return try {
            val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            factory.newDocumentBuilder()
                .parse(ByteArrayInputStream(t.toByteArray(Charsets.UTF_8)))
                .documentElement
        } catch (_: Exception) {
            null
        }
    }

    /** 按本地名 (忽略命名空间前缀) 找全部后代元素. */
    fun Element.all(name: String): List<Element> {
        val nodes = getElementsByTagName("*")
        val out = ArrayList<Element>()
        for (i in 0 until nodes.length) {
            val e = nodes.item(i) as? Element ?: continue
            if ((e.localName ?: e.tagName.substringAfter(':')) == name) out.add(e)
        }
        return out
    }

    fun Element.text(name: String): String = all(name).firstOrNull()?.textContent?.trim().orEmpty()

    fun formatTime(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        return "%02d:%02d:%02d".format(java.util.Locale.US, s / 3600, s / 60 % 60, s % 60)
    }

    /** "H:MM:SS[.xxx]" → 毫秒; 无法解析返回 null. */
    fun parseTime(text: String): Long? {
        val parts = text.trim().substringBefore('.').split(':')
        if (parts.size != 3) return null
        val n = parts.map { it.toLongOrNull() ?: return null }
        return (n[0] * 3600 + n[1] * 60 + n[2]) * 1000
    }

    fun encodeHeaders(headers: Map<String, String>): String =
        headers.entries.joinToString("&") {
            URLEncoder.encode(it.key, "UTF-8") + "=" + URLEncoder.encode(it.value, "UTF-8")
        }

    fun decodeHeaders(text: String): Map<String, String> = try {
        text.split('&').filter { it.contains('=') }.associate {
            URLDecoder.decode(it.substringBefore('='), "UTF-8") to
                URLDecoder.decode(it.substringAfter('='), "UTF-8")
        }
    } catch (_: Exception) {
        emptyMap()
    }

    /** 手机本机代理地址 (127.0.0.1) 换成局域网 IP, 否则电视访问不到. */
    fun rewriteLoopback(url: String, lanIp: String): String {
        val host = LOOPBACK.find(url)?.groups?.get(2) ?: return url
        return url.replaceRange(host.range, lanIp)
    }

    fun isLoopback(url: String): Boolean = rewriteLoopback(url, "lan") != url

    /** 可用于组播的网卡及其 IPv4 地址 (Wi-Fi / 有线). */
    fun lanInterfaces(): List<Pair<NetworkInterface, Inet4Address>> = try {
        val out = ArrayList<Pair<NetworkInterface, Inet4Address>>()
        val en = NetworkInterface.getNetworkInterfaces()
        while (en != null && en.hasMoreElements()) {
            val nif = en.nextElement()
            if (!nif.isUp || nif.isLoopback || nif.isPointToPoint || !nif.supportsMulticast()) continue
            val addr = nif.inetAddresses.toList().filterIsInstance<Inet4Address>().firstOrNull() ?: continue
            out.add(nif to addr)
        }
        out
    } catch (_: Exception) {
        emptyList()
    }

    /** 本机与 [target] 通信时使用的源地址 (UDP connect 不发包, 只查路由). */
    fun localAddressFor(target: InetAddress, port: Int): String? = try {
        DatagramSocket().use {
            it.connect(target, port.coerceIn(1, 65535))
            it.localAddress.takeIf { a -> a is Inet4Address && !a.isAnyLocalAddress }?.hostAddress
        }
    } catch (_: Exception) {
        null
    }
}
