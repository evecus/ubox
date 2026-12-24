package com.github.catvod.server

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * 网页解析聚合页, 对照 NovaTV com.github.tvbox.osc.util.parser.SuperParse.
 *
 * SpiderApi.webParse() / SuperParse.parse() 产出:
 *   proxy://go=SuperParse&flag=<flag>&url=<Base64(URL_SAFE|NO_WRAP, 原始播放地址)>
 * PlayResolver 把 proxy:// 改写成 http://127.0.0.1:9978/proxy?...,
 * LocalServer.serveProxy 按 go=SuperParse 分发到 [loadHtml], 返回内嵌各 web 解析 iframe 的 HTML.
 */
object SuperParse {

    const val UA_WIN_CHROME =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    private const val HTML_TEMPLATE = "\n" +
        "<!doctype html>\n" +
        "<html>\n" +
        "<head>\n" +
        "<title>解析</title>\n" +
        "<meta http-equiv=\"Content-Type\" content=\"text/html; charset=utf-8\" />\n" +
        "<meta http-equiv=\"X-UA-Compatible\" content=\"IE=EmulateIE10\" />\n" +
        "<meta name=\"renderer\" content=\"webkit|ie-comp|ie-stand\">\n" +
        "<meta name=\"viewport\" content=\"width=device-width\">\n" +
        "</head>\n" +
        "<body>\n" +
        "<script>\n" +
        "var apiArray=[#jxs#];\n" +
        "var urlPs=\"#url#\";\n" +
        "var iframeHtml=\"\";\n" +
        "for(var i=0;i<apiArray.length;i++){\n" +
        "var URL=apiArray[i]+urlPs;\n" +
        "iframeHtml=iframeHtml+\"<iframe sandbox='allow-scripts allow-same-origin allow-forms' frameborder='0' allowfullscreen='true' webkitallowfullscreen='true' mozallowfullscreen='true' src=\"+URL+\"></iframe>\";\n" +
        "}\n" +
        "document.write(iframeHtml);\n" +
        "</script>\n" +
        "</body>\n" +
        "</html>"

    /** flag -> 该 flag 对应的 web 解析接口地址列表 (对齐 NovaTV SuperParse.flagWebJx). */
    @Volatile
    var flagWebJx: MutableMap<String, MutableList<String>> = ConcurrentHashMap()
        private set

    /** 配置里全部 type=0 的 web 解析接口, 当 flag 未命中时兜底. */
    private val allWebJx = mutableListOf<String>()

    /** flag -> 解析接口 key (对齐 NovaTV SuperParse.configs). */
    private var configs: MutableMap<String, MutableList<String>>? = null

    /** 与 NovaTV SuperParse.jsonJx 对齐, 供 json 解析链路读取. */
    @Volatile
    var jsonJx: LinkedHashMap<String, String>? = null
        private set

    /**
     * 从 TVBox 配置的 "parses" 数组初始化 web/json 解析接口.
     * 对齐 NovaTV ApiConfig.getParseBeanList + PlayFragment 构建 jxs 的逻辑:
     *   type=0 -> 网页解析 (iframe), type=1 -> json 解析, type=4 -> 超级解析入口.
     */
    fun configure(parses: JSONArray?) {
        val byFlag = ConcurrentHashMap<String, MutableList<String>>()
        val all = mutableListOf<String>()
        val json = LinkedHashMap<String, String>()
        if (parses != null) {
            for (i in 0 until parses.length()) {
                val item = parses.optJSONObject(i) ?: continue
                val name = item.optString("name", "")
                val url = item.optString("url", "")
                val ext = item.optString("ext", "")
                val type = item.optString("type", "-1")
                if (url.isEmpty()) continue
                if (type == "0") {
                    if (all.none { it == url }) all.add(url)
                    val flags = parseFlags(ext)
                    if (flags.isEmpty()) {
                        byFlag.getOrPut("") { mutableListOf() }.addUnique(url)
                    } else {
                        for (flag in flags) byFlag.getOrPut(flag) { mutableListOf() }.addUnique(url)
                    }
                } else if (type == "1") {
                    json[name] = mixUrl(url, ext)
                }
            }
        }
        flagWebJx = byFlag
        allWebJx.clear()
        allWebJx.addAll(all)
        jsonJx = json
        configs = null
    }

    /**
     * 对照 NovaTV SuperParse.parse(jxs, flag, url):
     * 根据 flag 匹配的解析接口构建 proxy://go=SuperParse 地址, 供播放器加载 WebView 解析.
     */
    fun parse(jxs: LinkedHashMap<String, HashMap<String, String>>, flag: String, url: String): JSONObject {
        val result = JSONObject()
        try {
            if (configs == null) {
                val init = HashMap<String, MutableList<String>>()
                for ((key, bean) in jxs) {
                    val type = bean["type"] ?: continue
                    if (type != "1" && type != "0") continue
                    val ext = bean["ext"] ?: continue
                    for (flagKey in parseFlags(ext)) {
                        init.getOrPut(flagKey) { mutableListOf() }.add(key)
                    }
                }
                configs = init
            }
            val json = LinkedHashMap<String, String>()
            val web = mutableListOf<String>()
            val keys = configs?.get(flag)
            val source: Iterable<Pair<String, HashMap<String, String>>> =
                if (keys.isNullOrEmpty()) jxs.entries.map { it.key to it.value }
                else keys.mapNotNull { k -> jxs[k]?.let { k to it } }
            for ((key, bean) in source) {
                when (bean["type"]) {
                    "1" -> {
                        val u = bean["url"]
                        val ext = bean["ext"]
                        if (!u.isNullOrEmpty() && ext != null) json[key] = mixUrl(u, ext)
                    }
                    "0" -> {
                        val u = bean["url"]
                        if (!u.isNullOrEmpty()) web.addUnique(u)
                    }
                }
            }
            jsonJx = json
            if (web.isNotEmpty()) {
                flagWebJx[flag] = web
                result.put("url", "proxy://go=SuperParse&flag=" + flag + "&url=" + encodeUrl(url))
                result.put("parse", 1)
                result.put("ua", UA_WIN_CHROME)
            }
        } catch (ignored: Exception) {
        }
        return result
    }

    /**
     * 对照 NovaTV SuperParse.loadHtml(flag, base64Url):
     * 返回包含所有 web 解析 iframe 的 HTML 页面.
     */
    fun loadHtml(flag: String?, url: String?): Array<Any?>? {
        return try {
            val decodedUrl = url?.let {
                String(Base64.decode(it, Base64.DEFAULT or Base64.URL_SAFE or Base64.NO_WRAP), Charsets.UTF_8)
            } ?: ""
            val jxs = flagWebJx[flag].orEmpty().ifEmpty { allWebJx }
            val jxsJson = StringBuilder()
            for ((i, u) in jxs.withIndex()) {
                if (i > 0) jxsJson.append(",")
                jxsJson.append("\"").append(escapeJs(u)).append("\"")
            }
            val html = HTML_TEMPLATE
                .replace("#url#", escapeJs(decodedUrl))
                .replace("#jxs#", jxsJson.toString())
            arrayOf<Any?>(
                200,
                "text/html; charset=\"UTF-8\"",
                ByteArrayInputStream(html.toByteArray(Charsets.UTF_8))
            )
        } catch (th: Throwable) {
            null
        }
    }

    fun encodeUrl(url: String): String {
        return Base64.encodeToString(url.toByteArray(Charsets.UTF_8), Base64.DEFAULT or Base64.URL_SAFE or Base64.NO_WRAP)
    }

    private fun parseFlags(ext: String): List<String> {
        if (ext.isBlank()) return emptyList()
        return try {
            val arr = JSONObject(ext).optJSONArray("flag") ?: return emptyList()
            val out = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                val f = arr.optString(i, "")
                if (f.isNotEmpty()) out.add(f)
            }
            out
        } catch (ignored: Exception) {
            emptyList()
        }
    }

    private fun mixUrl(url: String, ext: String): String {
        if (ext.isBlank()) return url
        val idx = url.indexOf("?")
        return if (idx > 0) {
            url.substring(0, idx + 1) + "cat_ext=" + encodeUrl(ext) + "&" + url.substring(idx + 1)
        } else url
    }

    private fun escapeJs(value: String): String {
        return value.replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\r", "")
            .replace("\n", "")
            .replace("</", "<\\/")
    }

    private fun MutableList<String>.addUnique(value: String) {
        if (none { it == value }) add(value)
    }
}
