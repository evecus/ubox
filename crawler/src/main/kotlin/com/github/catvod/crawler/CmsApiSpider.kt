package com.github.catvod.crawler

import android.content.Context
import com.github.catvod.net.OkHttp
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder
import java.util.Locale
import java.util.regex.Pattern

/**
 * 苹果 CMS V10 采集站通用爬虫（搜索与播放语义对齐 libretv 的 cms.rs / api/search.rs）。
 *
 * 站点约定：type = 5，api = 采集接口基址（如 https://xxx/api.php/provide/vod），
 * ext 可选 JSON（如 {"detail":"https://xxx"}）指定详情页 HTML 降级根地址。
 *
 * 搜索：?ac=videolist&wd=<词>&pg=<页>，读 pagecount 后并行补抓后续页（最多 5 页），
 *       整源 10s 死线；相关性过滤 + 精确命中优先排序。
 * 详情：?ac=videolist&ids=<vod_id>，无直链时降级抓 {origin}/index.php/vod/detail/id/{id}.html；
 *       多线路中优先把含 .m3u8 直链的线路排到最前。
 * 播放：直链 + 源站 Referer/UA；m3u8 经本地 GoProxy 重写分片与 KEY 地址。
 */
class CmsApiSpider : Spider() {

    companion object {
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"
        private const val SEARCH_TIMEOUT_MS = 8000L
        private const val DETAIL_TIMEOUT_MS = 10000L
        private const val SEARCH_DEADLINE_MS = 10000L
        private const val MAX_SEARCH_PAGES = 5
        private val M3U8_IN_HTML = Pattern.compile("\\$(https?://[^\"'\\s]+?\\.m3u8)")
    }

    private var base = ""
    private var origin = ""
    private var detailRoot = ""

    fun initCms(api: String, extend: String?) {
        base = api.trim().trimEnd('/')
        origin = try {
            val u = URI(base)
            if (!u.scheme.isNullOrEmpty() && !u.authority.isNullOrEmpty()) "${u.scheme}://${u.authority}" else ""
        } catch (_: Exception) {
            ""
        }
        detailRoot = try {
            val d = JSONObject(extend ?: "").optString("detail", "")
            if (d.startsWith("http")) d.trim().trimEnd('/') else origin
        } catch (_: Exception) {
            origin
        }
    }

    override fun init(context: Context?, extend: String?) {
        mContext = context
        val d = try {
            JSONObject(extend ?: "").optString("detail", "")
        } catch (_: Exception) {
            ""
        }
        if (d.startsWith("http")) detailRoot = d.trim().trimEnd('/')
    }

    override fun searchContent(key: String?, quick: Boolean, pg: String?): String {
        val wd = key?.trim().orEmpty()
        if (base.isEmpty() || wd.isEmpty() || wd.length > 100) return JSONObject().put("list", JSONArray()).toString()
        val startPage = pg?.toIntOrNull()?.coerceAtLeast(1) ?: 1
        val deadline = System.currentTimeMillis() + SEARCH_DEADLINE_MS
        val first = fetchJson("$base?ac=videolist&wd=${enc(wd)}&pg=$startPage", SEARCH_TIMEOUT_MS) ?: return ""
        val list = JSONArray()
        first.optJSONArray("list")?.let { appendAll(list, it) }
        val pagecount = first.optInt("pagecount", 1).coerceAtLeast(1)
        val lastPage = minOf(pagecount, MAX_SEARCH_PAGES, startPage + MAX_SEARCH_PAGES - 1)
        // 后续页串行但在调用线程执行: 搜索线程名带 ubox-search 前缀,
        // EngineClient.cancelSearch() 可通过 CallTracker 直接取消在途请求.
        for (p in (startPage + 1)..lastPage) {
            if (System.currentTimeMillis() >= deadline) break
            val more = fetchJson("$base?ac=videolist&wd=${enc(wd)}&pg=$p", SEARCH_TIMEOUT_MS) ?: continue
            more.optJSONArray("list")?.let { appendAll(list, it) }
        }
        // 对齐 libretv aggregate: 归一化相关性过滤 + 精确命中优先排序（不做默认成人过滤）
        val kept = JSONArray()
        val normalizedQuery = normalizeTitle(wd)
        for (i in 0 until list.length()) {
            val vod = list.optJSONObject(i) ?: continue
            val name = vod.optString("vod_name", "")
            if (isRelevant(name, normalizedQuery, wd)) kept.put(vod)
        }
        val sorted = JSONArray()
        val exact = mutableListOf<JSONObject>()
        val rest = mutableListOf<JSONObject>()
        for (i in 0 until kept.length()) {
            val vod = kept.optJSONObject(i) ?: continue
            if (normalizeTitle(vod.optString("vod_name", "")) == normalizedQuery) exact.add(vod)
            else rest.add(vod)
        }
        exact.sortBy { it.optString("vod_name", "") }
        rest.sortBy { it.optString("vod_name", "") }
        exact.forEach { sorted.put(it) }
        rest.forEach { sorted.put(it) }
        return JSONObject().put("list", sorted).toString()
    }

    override fun detailContent(ids: List<String>?): String {
        val id = ids?.firstOrNull()?.trim().orEmpty()
        if (base.isEmpty() || id.isEmpty()) return ""
        val data = fetchJson("$base?ac=videolist&ids=${enc(id)}", DETAIL_TIMEOUT_MS) ?: return ""
        val list = data.optJSONArray("list") ?: return ""
        val vod = list.optJSONObject(0) ?: return ""
        val playUrl = vod.optString("vod_play_url", "")
        if (!hasHttpUrl(playUrl)) {
            // 降级: 部分采集站不在列表接口里给播放地址, 需抓详情页 HTML 提取 m3u8
            val htmlRoot = detailRoot.ifEmpty { origin }
            if (htmlRoot.isNotEmpty()) {
                val html = fetchText("$htmlRoot/index.php/vod/detail/id/$id.html", DETAIL_TIMEOUT_MS)
                if (!html.isNullOrEmpty()) {
                    val urls = extractM3u8(html)
                    if (urls.isNotEmpty()) {
                        vod.put("vod_play_from", "解析")
                        vod.put("vod_play_url", urls.joinToString("#") { "正片$it" })
                    }
                }
            }
        }
        preferM3u8Group(vod)
        return JSONObject().put("list", JSONArray().put(vod)).toString()
    }

    override fun playerContent(flag: String?, id: String?, vipFlags: List<String>?): String {
        var url = id?.trim().orEmpty()
        if (url.startsWith("video://")) url = url.substring("video://".length)
        if (url.startsWith("//")) url = "https:$url"
        if (url.isNotEmpty() && !url.startsWith("http://") && !url.startsWith("https://")) {
            url = if (origin.isNotEmpty()) "$origin/${url.trimStart('/')}" else ""
        }
        if (!url.startsWith("http://") && !url.startsWith("https://")) return ""
        val referer = if (origin.isNotEmpty()) "$origin/" else ""
        val header = JSONObject().put("User-Agent", UA)
        if (referer.isNotEmpty()) header.put("Referer", referer)
        val result = JSONObject().put("header", header).put("parse", 0)
        // m3u8 走本地 GoProxy: 重写分片与 EXT-X-KEY 地址为带同源请求头的代理地址
        // (等价于 libretv 的 /api/proxy?url= 重写), 避免相对分片 / 防盗链导致播放失败.
        val path = url.substringBefore('?').lowercase(Locale.ROOT)
        if (path.endsWith(".m3u8") || path.endsWith(".m3u")) {
            val proxy = StringBuilder("proxy://go=live&type=m3u8&url=").append(enc(url))
            if (referer.isNotEmpty()) proxy.append("&referer=").append(enc(referer))
            proxy.append("&ua=").append(enc(UA))
            result.put("url", proxy.toString())
        } else {
            result.put("url", url)
        }
        return result.toString()
    }

    // ---------------------------------------------------------------- 内部实现

    private fun fetchJson(url: String, timeout: Long): JSONObject? {
        val text = fetchText(url, timeout) ?: return null
        return try {
            val t = text.trimStart('\uFEFF').trim()
            JSONObject(t.substring(t.indexOf('{'), t.lastIndexOf('}') + 1))
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchText(url: String, timeout: Long): String? {
        return try {
            val request = Request.Builder().url(url)
                .header("User-Agent", UA)
                .header("Accept", "application/json, text/plain, */*")
                .build()
            OkHttp.client(timeout).newCall(request).execute().use { res ->
                if (!res.isSuccessful) return null
                val body = res.body ?: return null
                val ct = body.contentType()?.charset()?.name() ?: "UTF-8"
                String(body.bytes(), java.nio.charset.Charset.forName(ct))
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun appendAll(dst: JSONArray, src: JSONArray) {
        for (i in 0 until src.length()) dst.put(src.opt(i))
    }

    private fun hasHttpUrl(playUrl: String): Boolean {
        if (playUrl.isEmpty()) return false
        for (group in playUrl.split("$$$")) {
            for (ep in group.split('#')) {
                val u = ep.substringAfter('$', "")
                if (u.startsWith("http://") || u.startsWith("https://")) return true
            }
        }
        return false
    }

    /** 对齐 libretv extract_episodes_from_play_url: 把第一个含 m3u8 直链的线路移到最前, 保留全部线路. */
    private fun preferM3u8Group(vod: JSONObject) {
        val flags = vod.optString("vod_play_from", "").split("$$$").toMutableList()
        val groups = vod.optString("vod_play_url", "").split("$$$").toMutableList()
        if (groups.size < 2) return
        val m3u8Idx = groups.indexOfFirst { group ->
            group.split('#').any {
                val u = it.substringAfter('$', "")
                (u.startsWith("http://") || u.startsWith("https://")) && u.substringBefore('?').contains(".m3u8", true)
            }
        }
        if (m3u8Idx > 0 && m3u8Idx < groups.size) {
            val g = groups.removeAt(m3u8Idx)
            groups.add(0, g)
            if (m3u8Idx < flags.size) {
                val f = flags.removeAt(m3u8Idx)
                flags.add(0, f)
            }
            vod.put("vod_play_from", flags.joinToString("$$$"))
            vod.put("vod_play_url", groups.joinToString("$$$"))
        }
    }

    private fun extractM3u8(html: String): List<String> {
        val m = M3U8_IN_HTML.matcher(html)
        val out = LinkedHashSet<String>()
        while (m.find()) {
            var u = m.group(1) ?: continue
            val p = u.indexOf('(')
            if (p > 0) u = u.substring(0, p)
            out.add(u)
        }
        return out.toList()
    }

    /** 对齐 libretv normalize_title: 去除空白与标点/符号并转小写. */
    private fun normalizeTitle(text: String): String {
        val sb = StringBuilder()
        for (c in text.lowercase(Locale.ROOT)) {
            if (!c.isWhitespace() && !isPunctOrSymbol(c)) sb.append(c)
        }
        return sb.toString()
    }

    private fun isPunctOrSymbol(c: Char): Boolean {
        if (c.code < 128) return c.isASCIIPunctuation()
        val cp = c.code
        return cp in 0x00A1..0x00BF || cp in 0x2000..0x206F || cp in 0x3000..0x303F ||
            cp in 0xFE10..0xFE1F || cp in 0xFE30..0xFE4F || cp in 0xFF01..0xFF0F ||
            cp in 0xFF1A..0xFF20 || cp in 0xFF3B..0xFF40 || cp in 0xFF5B..0xFF65 ||
            cp in 0x2100..0x2BFF
    }

    /** 对齐 libretv is_relevant: 归一化后完整命中, 多词查询要求每词命中, 数字边界避免 "第2季" 误匹配 "12". */
    private fun isRelevant(name: String, normalizedQuery: String, rawQuery: String): Boolean {
        if (normalizedQuery.isEmpty()) return true
        val nName = normalizeTitle(name)
        if (nName.isEmpty()) return false
        if (includesKeyword(nName, normalizedQuery)) return true
        val tokens = rawQuery.split(' ').map { normalizeTitle(it) }.filter { it.isNotEmpty() }
        return tokens.size > 1 && tokens.all { includesKeyword(nName, it) }
    }

    private fun includesKeyword(title: String, keyword: String): Boolean {
        if (keyword.isEmpty() || keyword.length > title.length) return false
        val firstDigit = keyword.first().isAsciiDigit()
        val lastDigit = keyword.last().isAsciiDigit()
        var start = 0
        while (start <= title.length - keyword.length) {
            if (!title.regionMatches(start, keyword, 0, keyword.length)) {
                start++
                continue
            }
            val before = if (start > 0) title[start - 1] else ' '
            val after = if (start + keyword.length < title.length) title[start + keyword.length] else ' '
            if (firstDigit && before.isAsciiDigit()) {
                start++
                continue
            }
            if (lastDigit && after.isAsciiDigit()) {
                start++
                continue
            }
            return true
        }
        return false
    }

    private fun Char.isASCIIPunctuation(): Boolean = this in '!'..'/' || this in ':'..'@' || this in '['..'`' || this in '{'..'~'
    private fun Char.isAsciiDigit(): Boolean = this in '0'..'9'
    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
}
