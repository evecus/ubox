package com.me.ubox.data

import com.github.catvod.parser.JsonParallel
import com.github.catvod.parser.ParseBean
import com.github.catvod.parser.ParseConfig
import com.github.catvod.parser.SuperParse
import com.github.catvod.server.WebSniffer
import com.me.ubox.engine.EngineClient
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.resume

/** 播放信息 (对照 Flutter 版 PlayInfo). */
class PlayInfo(
    val url: String,
    val headers: Map<String, String>,
    /** 爬虫 playerContent 自带的弹幕地址 (原版 info.optString("danmaku", "")). */
    val danmaku: String = "",
)

/**
 * 点播播放链完整解析 (对齐 NovaTV PlayFragment.initParse/doParse/parseMix).
 *
 * 覆盖:
 *  - 直链 (parse=0 或 http 直链)
 *  - proxy://do=js (js spider 自带代理, 经本地 server 转发)
 *  - parse=1 + jx / VIP 线路 → 解析接口链 (json:/parse: 前缀, json 接口, web 嗅探, 超级解析)
 *  - 网盘分享链接 → WebView 嗅探真实地址
 *
 * 解析接口来自配置 JSON 的 "parses"/"flags" 字段 (见 [ParseConfig]), 由 Config 加载时填充.
 */
object PlayResolver {

    suspend fun resolve(site: Site, flag: String, id: String): PlayInfo? {
        return try {
            // 对照原版播放页 initData: 先声明当前播放源, 再 playerContent.
            EngineClient.setPlaySource(site.key)
            val json = SpiderData.play(site.key, flag, id)
            if (json.length() == 0) return null

            val headers = headerMap(json)
            val danmaku = normalizeDanmaku(JsonUtil.optStringOrNull(json, "danmaku") ?: "")
            val proxyAddress = EngineClient.proxyUrl(true)
            val serverAddress = if (proxyAddress.contains("/proxy")) {
                proxyAddress.substring(0, proxyAddress.indexOf("/proxy"))
            } else ""

            // 解析 playerContent 字段 (对齐 NovaTV: parse 默认 "1", jx 默认 "0").
            val parse = json.optString("parse", "1") == "1"
            val jx = json.optString("jx", "0") == "1"
            val playUrl = JsonUtil.optStringOrNull(json, "playUrl") ?: ""
            var url = JsonUtil.optStringOrNull(json, "url") ?: ""

            // url 可能是数组字符串, 取第一个.
            if (url.startsWith("[")) url = firstUrlOfArray(url)
            if (url.isEmpty()) return null

            // js spider 自带代理: proxy:// → 本地 server.
            if (url.startsWith("proxy://")) {
                if (serverAddress.isEmpty()) return null
                url = replaceProxy(url, serverAddress)
            }

            // 是否需要走解析链: parse=1 且 (非直链 / VIP线路 / jx / 带 playUrl 前缀).
            val needParse = parse && (
                !url.startsWith("http") ||
                    jx ||
                    playUrl.isNotEmpty() ||
                    ParseConfig.vipParseFlags.contains(flag)
                )

            val finalUrl: String
            val finalHeaders: Map<String, String>
            if (needParse) {
                val parsed = runParseChain(flag, playUrl, url, headers, serverAddress)
                    ?: return null
                finalUrl = parsed.first
                finalHeaders = parsed.second
            } else {
                finalUrl = url
                finalHeaders = headers
            }

            if (!finalUrl.startsWith("http")) return null
            val outHeaders = finalHeaders.toMutableMap()
            if (!outHeaders.keys.any { it.equals("User-Agent", ignoreCase = true) }) {
                outHeaders["User-Agent"] = Http.DEFAULT_UA
            }
            PlayInfo(finalUrl, outHeaders, danmaku = danmaku)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 解析链 (对齐 NovaTV initParse → doParse).
     * @return Pair(真实播放地址, headers)
     */
    private suspend fun runParseChain(
        flag: String,
        playUrl: String,
        url: String,
        baseHeaders: Map<String, String>,
        serverAddress: String,
    ): Pair<String, Map<String, String>>? {
        // 确定 ParseBean (对齐 NovaTV initParse).
        val bean: ParseBean = when {
            playUrl.startsWith("json:") ->
                ParseBean("json", playUrl.substring(5), "", ParseBean.TYPE_JSON)
            playUrl.startsWith("parse:") -> {
                val name = playUrl.substring(6)
                ParseConfig.byName(name) ?: ParseConfig.getDefault() ?: ParseBean("web", playUrl, "", ParseBean.TYPE_WEB)
            }
            jxByName(flag) != null -> jxByName(flag)!!
            playUrl.startsWith("http") -> ParseBean("web", playUrl, "", ParseBean.TYPE_WEB)
            else -> ParseConfig.getDefault() ?: ParseBean("web", "", "", ParseBean.TYPE_WEB)
        }

        return when (bean.type) {
            ParseBean.TYPE_WEB -> sniffWeb(bean.url + url, flag, baseHeaders, serverAddress)
            ParseBean.TYPE_JSON -> parseJson(bean, url, baseHeaders)
            ParseBean.TYPE_JSON_EXT -> parseJsonExt(bean, url, baseHeaders)
            ParseBean.TYPE_MIX -> parseMix(bean, flag, url, baseHeaders, serverAddress, superParse = false)
            ParseBean.TYPE_SUPER -> parseMix(bean, flag, url, baseHeaders, serverAddress, superParse = true)
            else -> sniffWeb(bean.url + url, flag, baseHeaders, serverAddress)
        }
    }

    /** type 0: WebView 嗅探 (对齐 NovaTV doParse type 0). */
    private suspend fun sniffWeb(
        target: String,
        flag: String,
        headers: Map<String, String>,
        serverAddress: String,
    ): Pair<String, Map<String, String>>? {
        val finalTarget = if (target.startsWith("proxy://")) replaceProxy(target, serverAddress) else target
        if (!finalTarget.startsWith("http")) return null
        return suspendCancellableCoroutine { cont ->
            var done = false
            WebSniffer.sniff(finalTarget, flag, headers, timeoutMs = 20_000, cb = object : WebSniffer.SniffCallback {
                override fun onFound(result: WebSniffer.Found) {
                    if (done) return
                    done = true
                    if (cont.isActive) cont.resume(Pair(result.url, result.headers))
                }

                override fun onTimeout() {
                    if (done) return
                    done = true
                    if (cont.isActive) cont.resume(null)
                }
            })
            cont.invokeOnCancellation { WebSniffer.cancel() }
        }
    }

    /** type 1: json 解析接口 (对齐 NovaTV doParse type 1). */
    private suspend fun parseJson(
        bean: ParseBean,
        url: String,
        baseHeaders: Map<String, String>,
    ): Pair<String, Map<String, String>>? {
        val jx = linkedMapOf(bean.name to bean.mixUrl())
        val result = JsonParallel.parse(jx, url)
        return resultToPlay(result, baseHeaders)
    }

    /** type 2: json 扩展解析 (对齐 NovaTV doParse type 2). */
    private suspend fun parseJsonExt(
        bean: ParseBean,
        url: String,
        baseHeaders: Map<String, String>,
    ): Pair<String, Map<String, String>>? {
        val jx = LinkedHashMap<String, String>()
        ParseConfig.parseBeans.filter { it.type == ParseBean.TYPE_JSON }.forEach { jx[it.name] = it.mixUrl() }
        if (jx.isEmpty()) jx[bean.name] = bean.mixUrl()
        val result = JsonParallel.parse(jx, url)
        return resultToPlay(result, baseHeaders)
    }

    /** type 3/4: 聚合解析 (对齐 NovaTV parseMix). */
    private suspend fun parseMix(
        bean: ParseBean,
        flag: String,
        url: String,
        baseHeaders: Map<String, String>,
        serverAddress: String,
        superParse: Boolean,
    ): Pair<String, Map<String, String>>? {
        val jx = LinkedHashMap<String, HashMap<String, String>>()
        ParseConfig.parseBeans.forEach { pb ->
            val m = HashMap<String, String>()
            m["url"] = pb.url
            m["type"] = pb.type.toString()
            m["ext"] = pb.ext
            jx[pb.name] = m
        }
        if (jx.isEmpty()) {
            return sniffWeb(url, flag, baseHeaders, serverAddress)
        }

        val mixFlag = flag + if (superParse) "123" else "111"
        val result = SuperParse.parse(jx, mixFlag, url)

        // 超级解析可能返回 proxy://go=SuperParse → WebView 嗅探.
        val resultUrl = JsonUtil.optStringOrNull(result, "url") ?: ""
        if (result.optInt("parse", 0) == 1 && resultUrl.startsWith("proxy://")) {
            val target = replaceProxy(resultUrl, serverAddress)
            val ua = result.optString("ua", "")
            val h = baseHeaders.toMutableMap()
            if (ua.isNotBlank()) h["User-Agent"] = ua
            return sniffWeb(target, flag, h, serverAddress)
        }

        val play = resultToPlay(result, baseHeaders)
        if (play != null && result.optInt("parse", 0) == 1) {
            return sniffWeb(play.first, flag, play.second, serverAddress)
        }
        return play
    }

    /** JsonParallel / SuperParse 结果 → PlayInfo 二元组. */
    private fun resultToPlay(
        result: JSONObject,
        baseHeaders: Map<String, String>,
    ): Pair<String, Map<String, String>>? {
        val u = JsonUtil.optStringOrNull(result, "url") ?: return null
        if (!u.startsWith("http")) return null
        val h = baseHeaders.toMutableMap()
        result.opt("header")?.let { hv ->
            when (hv) {
                is JSONObject -> hv.keys().forEach { h[it] = hv.optString(it) }
                is String -> {
                    val decoded = decodeJsonObject(hv)
                    decoded?.keys()?.forEach { h[it] = decoded.optString(it) }
                }
            }
        }
        result.optString("ua", "").takeIf { it.isNotBlank() }?.let { h["User-Agent"] = it }
        return Pair(u, h)
    }

    private fun jxByName(flag: String): ParseBean? =
        ParseConfig.parseBeans.firstOrNull { it.name == flag }

    private fun replaceProxy(url: String, serverAddress: String): String {
        if (serverAddress.isEmpty()) return url
        return "$serverAddress/proxy?${url.substring("proxy://".length)}"
    }

    private fun firstUrlOfArray(raw: String): String {
        return try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val item = arr.opt(i)
                val u = if (item is String) {
                    item
                } else if (item is JSONObject) {
                    item.optString("url", "")
                } else ""
                val picked = if (u.contains("$")) u.substringAfterLast("$") else u
                if (picked.startsWith("http") || picked.contains("://")) return picked
            }
            ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun headerMap(json: JSONObject): MutableMap<String, String> {
        val out = mutableMapOf<String, String>()
        var header: Any? = json.opt("header")
        if (header is String && header.isNotEmpty()) {
            val decoded = decodeJsonObject(header)
            if (decoded != null) {
                header = decoded
            } else {
                for (pair in header.split(';')) {
                    val eq = pair.indexOf('=')
                    if (eq > 0) out[pair.substring(0, eq).trim()] = pair.substring(eq + 1).trim()
                }
                return out
            }
        }
        if (header is JSONObject) {
            for (k in header.keys()) {
                val v = header.opt(k)
                if (v is JSONObject && v.length() > 0) {
                    for (k2 in v.keys()) out[k2] = (v.opt(k2)?.toString() ?: "")
                } else {
                    out[k] = (v?.toString() ?: "")
                }
            }
        }
        return out
    }

    private fun normalizeDanmaku(raw: String): String {
        val t = raw.trim()
        if (t.isEmpty()) return ""
        return try {
            when {
                t.startsWith("[") -> {
                    val arr = JSONArray(t)
                    for (i in 0 until arr.length()) {
                        val u = when (val item = arr.opt(i)) {
                            is String -> item
                            is JSONObject -> item.optString("url").ifEmpty { item.optString("danmaku") }
                            else -> ""
                        }
                        if (u.isNotBlank()) return u.trim()
                    }
                    ""
                }
                t.startsWith("{") -> {
                    val o = JSONObject(t)
                    o.optString("url").ifEmpty { o.optString("danmaku") }.trim()
                }
                else -> t
            }
        } catch (_: Exception) {
            t
        }
    }

    private fun decodeJsonObject(text: String): JSONObject? {
        val t = text.trim()
        val start = t.indexOf('{')
        val end = t.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return try {
            JSONObject(t.substring(start, end + 1))
        } catch (_: Exception) {
            null
        }
    }
}
