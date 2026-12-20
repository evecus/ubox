package com.me.ubox.data

import com.github.catvod.parser.JsonParallel
import com.github.catvod.parser.ParseBean
import com.github.catvod.parser.ParseConfig
import com.github.catvod.parser.SuperParse
import com.github.catvod.parser.VideoParseRuler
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

            // 解析 playerContent 字段.
            // parse 用"实际类型"判断 (对齐原始版: opt("parse") == 1 || == true),
            // 不用 optString("parse","1")——后者把缺省当 true, 会把普通直链误判为需要解析.
            val parseVal = json.opt("parse")
            val parse = parseVal == 1 || parseVal == true
            // jx 保留原始字符串: 部分源把它当解析接口 URL (原始版语义), 部分当 "1" 开关.
            val jxRaw = JsonUtil.optStringOrNull(json, "jx") ?: ""
            val jxFlag = jxRaw == "1"
            val playUrl = JsonUtil.optStringOrNull(json, "playUrl") ?: ""
            var url = JsonUtil.optStringOrNull(json, "url") ?: ""

            // url 可能是数组字符串, 取第一个.
            if (url.startsWith("[")) url = firstUrlOfArray(url)
            if (url.isEmpty()) return null

            // video:// 前缀 = 交给嗅探/直链, 去掉前缀后按直链播放 (对齐 NovaTV normalizePlayerResult);
            // "//host/path" 协议相对地址补 http:. 两者缺失都会让直链源误入解析/兜底分支.
            if (url.startsWith("video://")) url = url.substring("video://".length)
            if (url.startsWith("//")) url = "http:$url"

            // js spider / jar webParse 自带代理: proxy:// → 本地 server.
            if (url.startsWith("proxy://")) {
                if (serverAddress.isEmpty()) return null
                url = replaceProxy(url, serverAddress)
                // do=js 代理地址必须带 siteKey (对齐 NovaTV attachProxySiteKey):
                // 网盘源 getProxy 自产地址不带 siteKey, 缺了会回退"最近访问的 js 源"路由到
                // 错误爬虫 → 500 → 播放转圈. go=SuperParse 走 go 分支无需 siteKey.
                if (url.contains("do=js")) {
                    url = "$serverAddress/proxy?" + attachSiteKey(
                        url.substring("$serverAddress/proxy?".length), site.key
                    )
                }
            }

            // 显式解析接口前缀 (json:/parse:) 或 vip 线路 —— 强解析信号.
            val explicitParse = playUrl.startsWith("json:") || playUrl.startsWith("parse:")
            val vipLine = ParseConfig.vipParseFlags.contains(flag)
            // jar 源 webParse 生成的嗅探页地址: 交给 WebView 嗅探链 (对齐 NovaTV initParse),
            // 否则播放器会把解析 HTML 当视频流去播, 必然失败.
            val webParseUrl = url.contains("/proxy?go=SuperParse") || url.contains("go=SuperParse&")

            // 是否已是"可直接播放的 http 直链".
            // 视频格式 (m3u8/mp4/...) 必是直链; 其它 http 地址若无任何解析信号也当直链直通,
            // 避免把普通源拖进 WebView 嗅探 (嗅探对直链无效, 会 20s 超时后播放失败).
            val isHttp = url.startsWith("http")
            val isVideoDirect = isHttp && VideoParseRuler.isVideoFormat(url)

            // 是否需要走"网盘解析链". 严格收紧, 保护普通源:
            //  - 显式 json:/parse: 前缀 → 解析
            //  - vip 线路 → 解析
            //  - go=SuperParse 嗅探页地址 → 嗅探
            //  - jx=1 且非视频直链 → 解析 (网盘分享地址)
            //  - 非 http 地址 → 交给下方兜底 (jx 直链 / js proxy), 不进网盘链
            //  - http 视频直链 / 其它无强信号的 http 地址 → 直通
            val needParse = when {
                explicitParse -> true
                vipLine -> true
                webParseUrl -> true
                isHttp && !isVideoDirect && jxFlag -> true
                isHttp && !isVideoDirect && parse && playUrl.isNotEmpty() -> true
                else -> false
            }

            val finalUrl: String
            val finalHeaders: Map<String, String>
            if (needParse) {
                val parsed = runParseChain(flag, playUrl, url, headers, serverAddress)
                    ?: return null
                finalUrl = parsed.first
                finalHeaders = parsed.second
            } else {
                // 非 http 且未进网盘链: 恢复原始版本兜底 (jx 直链 / js proxy),
                // 否则相对路径 / 伪协议 url 会直接判失败.
                var plain = url
                if (!plain.startsWith("http")) {
                    if (jxRaw.startsWith("http") && parse) {
                        plain = jxRaw
                    } else if (serverAddress.isNotEmpty() && plain.isNotEmpty()) {
                        plain = "$serverAddress/proxy?do=js&siteType=${site.type}" +
                            "&siteKey=${java.net.URLEncoder.encode(site.key, "UTF-8")}" +
                            "&url=${java.net.URLEncoder.encode(plain, "UTF-8")}"
                    }
                }
                finalUrl = plain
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
        // jar webParse 生成的嗅探页地址 (go=SuperParse) 已是最终嗅探目标,
        // 直接交给 WebView 嗅探, 不再叠加解析接口前缀.
        if (url.contains("go=SuperParse")) {
            return sniffWeb(url, flag, baseHeaders, serverAddress)
        }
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

    /// 对照 NovaTV PlayFragment.attachProxySiteKey: 本机代理地址缺 siteKey 时补上当前源 key.
    private fun attachSiteKey(query: String, siteKey: String): String {
        if (siteKey.isEmpty() || query.contains("siteKey=")) return query
        return query + "&siteKey=" + java.net.URLEncoder.encode(siteKey, "UTF-8")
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

    /** 同时支持 "header" 与 "headers" 两种字段 (对齐 NovaTV getHeaders, 部分源只写 headers). */
    private fun headerMap(json: JSONObject): MutableMap<String, String> {
        val out = headerMapOf(json.opt("header"))
        out.putAll(headerMapOf(json.opt("headers")))
        return out
    }

    private fun headerMapOf(raw: Any?): MutableMap<String, String> {
        val out = mutableMapOf<String, String>()
        var header: Any? = raw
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
