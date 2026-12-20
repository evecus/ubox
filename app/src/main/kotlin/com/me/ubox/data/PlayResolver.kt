package com.me.ubox.data

import com.github.catvod.crawler.SpiderLoader
import com.github.catvod.parser.JsonParallel
import com.github.catvod.parser.ParseBean
import com.github.catvod.parser.ParseConfig
import com.github.catvod.parser.SuperParse
import com.github.catvod.parser.VideoParseRuler
import com.github.catvod.server.WebSniffer
import com.me.ubox.engine.EngineClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

/** 解析链结果: (可播放直链, 请求头). null = 解析失败. */
private typealias Resolved = Pair<String, Map<String, String>>

/** 播放信息 (对照 Flutter 版 PlayInfo). */
class PlayInfo(
    val url: String,
    val headers: Map<String, String>,
    /** 爬虫 playerContent 自带的弹幕地址 (原版 info.optString("danmaku", "")). */
    val danmaku: String = "",
)

/**
 * M2: full play chain resolution for js/jar sources (对照 Flutter 版 play_resolver.dart).
 *  - direct url
 *  - proxy://do=js&... (js spider own proxy, muxed through local server)
 *  - parse == 1 + jx fallback
 *  - headers from spider playerContent (UA / Referer / etc.)
 */
object PlayResolver {

    suspend fun resolve(site: Site, flag: String, id: String): PlayInfo? {
        return try {
            // 对照原版播放页 initData: 先声明当前播放源, 再 playerContent.
            // jar 源 playerContent 内部会同步探测 http://127.0.0.1:9978/proxy?do=ck (不带 siteKey),
            // 引擎靠 currentPlaySourceKey 回退定位到本源的 spider 实例, 探测才能 200.
            EngineClient.setPlaySource(site.key)
            val json = SpiderData.play(site.key, flag, id)
            if (json.length() == 0) return null
            var url = JsonUtil.optStringOrNull(json, "url") ?: ""

            val proxyAddress = EngineClient.proxyUrl(true)
            val serverAddress = if (proxyAddress.contains("/proxy")) {
                proxyAddress.substring(0, proxyAddress.indexOf("/proxy"))
            } else ""

            // 对照 NovaTV SourceViewModel.normalizePlayerResult / PlayFragment:
            // 网盘源 (夸克/UC/阿里/百度...) 的 url 常是 JSON 数组 ["原画","http://..","超清","http://.."]
            // (清晰度名称与地址交替). 数组里每项先做 proxy:// / video:// 替换, 再取第一个含 http 的地址.
            val trimmed = url.trim()
            if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                url = firstUrlOfArray(trimmed, serverAddress)
            }
            url = url.trim()

            // video:// 前缀 = 要求按网页嗅探取直链 (对齐 NovaTV: parse=1).
            var videoPrefix = false
            if (url.startsWith("video://")) {
                url = url.substring("video://".length)
                videoPrefix = true
            }
            if (url.startsWith("//")) url = "http:$url"

            // 原版 DefaultConfig.checkReplaceProxy: proxy:// → http://127.0.0.1:9978/proxy?
            // 引擎未就绪时 serverAddress 为空, 此时拼出来的是相对地址必然转圈, 直接判失败.
            if (url.startsWith("proxy://")) {
                if (serverAddress.isEmpty()) return null
                url = replaceProxy(url, serverAddress)
            }

            val headers = headerMap(json)
            val danmaku = normalizeDanmaku(JsonUtil.optStringOrNull(json, "danmaku") ?: "")

            val parseVal = json.opt("parse")
            val parse = parseVal == 1 || parseVal == true || parseVal == "1"
            val jxFlag = (JsonUtil.optStringOrNull(json, "jx") ?: "") == "1" ||
                json.opt("jx") == 1 || json.opt("jx") == true
            val playUrl = (JsonUtil.optStringOrNull(json, "playUrl") ?: "").trim()

            val isHttp = url.startsWith("http")
            // 本机代理地址 (网盘 jar / 引擎自己的 proxy) 一律是直链; 唯一例外是 go=SuperParse 嗅探页.
            val isLocalProxy = serverAddress.isNotEmpty() && url.startsWith(serverAddress)
            val superSniff = isLocalProxy && url.contains("go=SuperParse")
            val isVideoDirect = isHttp && VideoParseRuler.isVideoFormat(url)
            val explicitParse = playUrl.startsWith("json:") || playUrl.startsWith("parse:")

            val needParse = when {
                superSniff -> true
                isLocalProxy -> false
                videoPrefix -> isHttp && !isVideoDirect
                // 爬虫明确要求解析 (playUrl 前缀) 且返回的不是直链
                explicitParse -> isHttp && !isVideoDirect
                // parse=1 / jx=1: 返回的是网盘分享页 / 视频页, 必须走解析链才能拿到直链
                (parse || jxFlag) -> isHttp && !isVideoDirect
                else -> false
            }

            if (needParse) {
                val chainResult: Resolved? = if (superSniff) {
                    sniffWeb(url, flag, headers)
                } else {
                    runParseChain(flag, playUrl, url, headers, serverAddress, jxFlag)
                }
                val resolved = chainResult ?: return null
                val merged = headers.toMutableMap().apply { putAll(resolved.second) }
                if (!merged.keys.any { it.equals("User-Agent", ignoreCase = true) }) {
                    merged["User-Agent"] = Http.DEFAULT_UA
                }
                return PlayInfo(resolved.first, merged, danmaku = danmaku)
            }

            // 非 http 的伪协议地址: 仅 js 源可交给自己的 do=js 代理, jar 源没有这条代理.
            if (!isHttp) {
                val jx = JsonUtil.optStringOrNull(json, "jx") ?: ""
                if (jx.startsWith("http") && parse) {
                    url = jx
                } else if (serverAddress.isNotEmpty() && url.isNotEmpty() &&
                    (site.api.endsWith(".js") || site.api.contains(".js?"))
                ) {
                    url = "$serverAddress/proxy?do=js&siteType=${site.type}" +
                        "&siteKey=${java.net.URLEncoder.encode(site.key, "UTF-8")}" +
                        "&url=${java.net.URLEncoder.encode(url, "UTF-8")}"
                }
            }

            if (!url.startsWith("http")) return null

            if (!headers.keys.any { it.equals("User-Agent", ignoreCase = true) }) {
                headers["User-Agent"] = Http.DEFAULT_UA
            }
            PlayInfo(url, headers, danmaku = danmaku)
        } catch (_: Exception) {
            null
        }
    }

    /** 数组形式的 url: 逐项替换 proxy:// / video:// 后取第一个含 http 的地址. */
    private fun firstUrlOfArray(text: String, serverAddress: String): String {
        return try {
            val arr = org.json.JSONArray(text)
            for (i in 0 until arr.length()) {
                var item = arr.optString(i, "")
                if (item.startsWith("proxy://") && serverAddress.isNotEmpty()) {
                    item = "$serverAddress/proxy?${item.substring("proxy://".length)}"
                } else if (item.startsWith("video://")) {
                    item = item.substring("video://".length)
                }
                if (item.contains("http")) return item
            }
            ""
        } catch (_: Exception) {
            text
        }
    }

    /** 同时支持 "header" 与 "headers" 两种字段 (NovaTV getHeaders). */
    private fun headerMap(json: JSONObject): MutableMap<String, String> {
        val out = headerMapOf(json.opt("header"))
        out.putAll(headerMapOf(json.opt("headers")))
        return out
    }

    private fun headerMapOf(raw: Any?): MutableMap<String, String> {
        val out = mutableMapOf<String, String>()
        var header: Any? = raw
        if (header is String && header.isNotEmpty()) {
            val decoded = decodeJson(header)
            if (decoded != null) {
                header = decoded
            } else {
                // "k1=v1;k2=v2" blob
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
                    for (k2 in v.keys()) {
                        out[k2] = (v.opt(k2)?.toString() ?: "")
                    }
                } else {
                    out[k] = (v?.toString() ?: "")
                }
            }
        }
        return out
    }

    /**
     * playerContent 的 danmaku 字段可能是: 地址 / 内联 XML 字符串 (原版只支持这种),
     * 也可能是 [{"name":..,"url":..}] 数组或 {"url":..} 对象 (部分站源/新版规范).
     * 上游用 optString 取值, 数组/对象会变成一段 JSON 文本, 原样当弹幕源只会解析出 0 条;
     * 这里统一取出首个可用地址.
     */
    private fun normalizeDanmaku(raw: String): String {
        val t = raw.trim()
        if (t.isEmpty()) return ""
        return try {
            when {
                t.startsWith("[") -> {
                    val arr = org.json.JSONArray(t)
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

    // ───────────────────────── 解析链 (对齐 NovaTV PlayFragment.initParse / doParse / parseMix) ─────────────────────────

    private fun replaceProxy(url: String, serverAddress: String): String =
        if (url.startsWith("proxy://") && serverAddress.isNotEmpty()) {
            "$serverAddress/proxy?${url.substring("proxy://".length)}"
        } else url

    private suspend fun runParseChain(
        flag: String,
        playUrl: String,
        url: String,
        headers: Map<String, String>,
        serverAddress: String,
        jxFlag: Boolean,
    ): Resolved? {
        // 对齐 initParse: 走默认解析 (vip 线路 / jx=1) 还是爬虫给的 playUrl.
        val useDefault = (playUrl.isEmpty() && ParseConfig.vipParseFlags.contains(flag)) || jxFlag
        val picked: ParseBean? = if (useDefault) {
            ParseConfig.getDefault()
        } else {
            when {
                playUrl.startsWith("json:") ->
                    ParseBean("json", playUrl.substring(5), "", ParseBean.TYPE_JSON)
                playUrl.startsWith("parse:") ->
                    ParseConfig.byName(playUrl.substring(6)) ?: ParseConfig.getDefault()
                else -> null
            }
        }
        // 没有任何解析接口时退化为"直接嗅探 playUrl + 页面地址" (对齐 initParse 的兜底 web 解析).
        val bean: ParseBean = picked ?: ParseBean("web", playUrl, "", ParseBean.TYPE_WEB)

        return when (bean.type) {
            ParseBean.TYPE_JSON -> {
                val jx = linkedMapOf(bean.name to replaceProxy(bean.mixUrl(), serverAddress))
                finishJsonResult(JsonParallel.parse(LinkedHashMap(jx), url), headers, serverAddress)
            }
            ParseBean.TYPE_JSON_EXT -> {
                val jxs = LinkedHashMap<String, String>()
                for (p in ParseConfig.parseBeans) {
                    if (p.type == ParseBean.TYPE_JSON) jxs[p.name] = replaceProxy(p.mixUrl(), serverAddress)
                }
                val rs = withContext(Dispatchers.IO) {
                    try { SpiderLoader.jsonExt(bean.url, jxs, url) } catch (_: Throwable) { null }
                } ?: JsonParallel.parse(jxs, url)
                finishJsonResult(rs, headers, serverAddress)
            }
            ParseBean.TYPE_MIX -> {
                val jxs = mixTable(serverAddress)
                var extendName = ""
                for (p in ParseConfig.parseBeans) if (p.url == bean.url) extendName = p.name
                val rs = withContext(Dispatchers.IO) {
                    try { SpiderLoader.jsonExtMix(flag + "111", bean.url, extendName, jxs, url) } catch (_: Throwable) { null }
                } ?: JsonParallel.parse(jsonOnly(serverAddress), url)
                finishJsonResult(rs, headers, serverAddress)
            }
            ParseBean.TYPE_SUPER -> superParse(flag, url, headers, serverAddress)
            else -> sniffWeb(replaceProxy(bean.url, serverAddress) + url, flag, headers)
        }
    }

    /** 超级解析: 有网页嗅探接口时, 嗅探与 JSON 接口并发, 谁先拿到直链用谁 (对齐 NovaTV parseMix(isSuper)). */
    private suspend fun superParse(
        flag: String,
        url: String,
        headers: Map<String, String>,
        serverAddress: String,
    ): Resolved? {
        val rs = SuperParse.parse(mixTable(serverAddress), flag + "123", url)
        val rsUrl = rs.optString("url", "")
        if (rsUrl.isEmpty()) return null
        if (rs.optInt("parse", 0) != 1) return finishJsonResult(rs, headers, serverAddress)

        val sniffHeaders = headers.toMutableMap()
        rs.optString("ua", "").trim().takeIf { it.isNotEmpty() }?.let { sniffHeaders["User-Agent"] = it }
        val sniffUrl = replaceProxy(rsUrl, serverAddress)
        val jsonJx = jsonOnly(serverAddress)

        val winner = CompletableDeferred<Resolved?>()
        val pending = AtomicInteger(2)
        fun report(v: Resolved?) {
            if (v != null) winner.complete(v) else if (pending.decrementAndGet() == 0) winner.complete(null)
        }
        // 独立作用域: 取消后不等待阻塞中的 JSON 请求线程退出.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            scope.launch { report(sniffWeb(sniffUrl, flag, sniffHeaders)) }
            scope.launch {
                val r = if (jsonJx.isEmpty()) null
                else finishJsonResult(SuperParse.doJsonJx(jsonJx, url), headers, serverAddress, allowSniff = false)
                report(r)
            }
            return winner.await()
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            JsonParallel.cancel()
            WebSniffer.cancel()
        }
    }

    /** name -> {url, type, ext}: 对齐 NovaTV parseMix 的 jxs 表. */
    private fun mixTable(serverAddress: String): LinkedHashMap<String, HashMap<String, String>> {
        val out = LinkedHashMap<String, HashMap<String, String>>()
        for (p in ParseConfig.parseBeans) {
            out[p.name] = hashMapOf(
                "url" to replaceProxy(p.url, serverAddress),
                "type" to p.type.toString(),
                "ext" to p.ext,
            )
        }
        return out
    }

    private fun jsonOnly(serverAddress: String): LinkedHashMap<String, String> {
        val out = LinkedHashMap<String, String>()
        for (p in ParseConfig.parseBeans) {
            if (p.type == ParseBean.TYPE_JSON) out[p.name] = replaceProxy(p.mixUrl(), serverAddress)
        }
        return out
    }

    /**
     * JSON 解析接口的结果: 有 url 才算成功; 接口返回 parse=1 表示给的是网页, 还要再嗅探一次.
     */
    private suspend fun finishJsonResult(
        rs: JSONObject?,
        headers: Map<String, String>,
        serverAddress: String,
        allowSniff: Boolean = true,
    ): Resolved? {
        if (rs == null) return null
        var u = rs.optString("url", "")
        if (u.isEmpty()) return null
        u = replaceProxy(u, serverAddress)
        if (u.startsWith("//")) u = "http:$u"
        val h = headerMapOf(rs.opt("header"))
        if (rs.optInt("parse", 0) == 1) {
            if (!allowSniff) return null
            return sniffWeb(u, "", headers + h)
        }
        return if (u.startsWith("http")) u to h else null
    }

    /** WebView 嗅探页面里的视频直链; 协程取消时同步取消嗅探. */
    private suspend fun sniffWeb(url: String, flag: String, headers: Map<String, String>): Resolved? {
        if (!url.startsWith("http")) return null
        return suspendCancellableCoroutine { cont ->
            val resumed = java.util.concurrent.atomic.AtomicBoolean(false)
            WebSniffer.sniff(url, flag, headers, 20_000, object : WebSniffer.SniffCallback {
                override fun onFound(result: WebSniffer.Found) {
                    if (resumed.compareAndSet(false, true)) cont.resume(result.url to result.headers)
                }

                override fun onTimeout() {
                    if (resumed.compareAndSet(false, true)) cont.resume(null)
                }
            })
            cont.invokeOnCancellation { WebSniffer.cancel() }
        }
    }

    private fun decodeJson(text: String): JSONObject? {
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
