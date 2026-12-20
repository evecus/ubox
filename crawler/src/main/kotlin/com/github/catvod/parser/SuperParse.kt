package com.github.catvod.parser

import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.InputStream

/**
 * 超级解析 (对齐 NovaTV SuperParse):
 *  - [parse] 从 parses 列表构建 web 嗅探接口 + json 接口, 返回 proxy://go=SuperParse 让 WebView 加载嗅探;
 *  - [loadHtml] 生成内嵌 iframe 的 HTML (供 go=SuperParse 服务端返回, WebView 加载执行);
 *  - [doJsonJx] 并发跑所有 json 接口.
 */
object SuperParse {

    @Volatile
    private var configs: HashMap<String, MutableList<String>>? = null

    /** flag -> 该线路适用的解析接口名. */
    private val flagWebJx = HashMap<String, MutableList<String>>()

    /**
     * 对齐 NovaTV SuperParse.parse.
     * @param jx 解析接口表: name -> {url, type, ext}
     * @return 含 url 的 JSONObject; 若有 web 嗅探接口, url 为 proxy://go=SuperParse&...
     */
    suspend fun parse(jx: LinkedHashMap<String, HashMap<String, String>>, flag: String, url: String): JSONObject {
        // 初始化 flag -> 接口名 映射 (一次性).
        if (configs == null) {
            val c = HashMap<String, MutableList<String>>()
            for ((key, bean) in jx) {
                val type = bean["type"] ?: continue
                if (type == "1" || type == "0") {
                    val ext = bean["ext"] ?: continue
                    try {
                        val flags = org.json.JSONObject(ext).optJSONArray("flag") ?: continue
                        for (i in 0 until flags.length()) {
                            val f = flags.optString(i)
                            c.getOrPut(f) { mutableListOf() }.add(key)
                        }
                    } catch (_: Exception) {
                    }
                }
            }
            configs = c
        }

        val jsonJx = LinkedHashMap<String, String>()
        val webJx = mutableListOf<String>()
        val targetKeys = configs!![flag]
        val keys = if (!targetKeys.isNullOrEmpty()) targetKeys else jx.keys.toList()

        for (key in keys) {
            val bean = jx[key] ?: continue
            when (bean["type"]) {
                "1" -> {
                    val u = bean["url"] ?: continue
                    val ext = bean["ext"] ?: ""
                    jsonJx[key] = mixUrl(u, ext)
                }
                "0" -> bean["url"]?.let { webJx.add(it) }
            }
        }
        if (webJx.isNotEmpty()) flagWebJx[flag] = webJx

        // 有 web 嗅探接口 -> 返回 proxy://go=SuperParse, 交给 WebView 加载.
        if (webJx.isNotEmpty()) {
            val enc = Base64.encodeToString(url.toByteArray(), Base64.DEFAULT or Base64.URL_SAFE or Base64.NO_WRAP)
            return JSONObject().apply {
                put("url", "proxy://go=SuperParse&flag=$flag&url=$enc")
                put("parse", 1)
                put("ua", ParseUtils.UA_WIN_CHROME)
            }
        }

        // 只有 json 接口 -> 直接并发解析.
        return if (jsonJx.isNotEmpty()) JsonParallel.parse(jsonJx, url) else JSONObject()
    }

    /** 并发跑所有 json 接口 (对齐 NovaTV doJsonJx). */
    suspend fun doJsonJx(jx: LinkedHashMap<String, String>, url: String): JSONObject = JsonParallel.parse(jx, url)

    fun stopJson() = JsonParallel.cancel()

    fun resetConfig() {
        configs = null
        flagWebJx.clear()
    }

    /**
     * 生成内嵌 iframe 的嗅探 HTML (对齐 NovaTV loadHtml).
     * @param flag 线路标记
     * @param urlEncoded base64 编码的原始 url
     * @return [status, mime, InputStream]
     */
    fun loadHtml(flag: String?, urlEncoded: String?): Array<Any?>? = try {
        val url = String(Base64.decode(urlEncoded, Base64.DEFAULT or Base64.URL_SAFE or Base64.NO_WRAP), Charsets.UTF_8)
        val jxs = flagWebJx[flag]?.joinToString(",") { "\"$it\"" } ?: ""
        val html = HTML_TEMPLATE
            .replace("#jxs#", jxs)
            .replace("#url#", url)
        arrayOf(200, "text/html; charset=\"UTF-8\"", ByteArrayInputStream(html.toByteArray(Charsets.UTF_8)))
    } catch (_: Throwable) {
        null
    }

    private fun mixUrl(url: String, ext: String): String {
        if (ext.isNotBlank()) {
            val idx = url.indexOf('?')
            if (idx > 0) {
                val enc = Base64.encodeToString(ext.toByteArray(), Base64.DEFAULT or Base64.URL_SAFE or Base64.NO_WRAP)
                return url.substring(0, idx + 1) + "cat_ext=" + enc + "&" + url.substring(idx + 1)
            }
        }
        return url
    }

    private const val HTML_TEMPLATE = """
<!doctype html>
<html><head><title>解析</title>
<meta http-equiv="Content-Type" content="text/html; charset=utf-8" />
<meta http-equiv="X-UA-Compatible" content="IE=EmulateIE10" />
<meta name="viewport" content="width=device-width" />
</head><body>
<script>
var apiArray=[#jxs#];
var urlPs="#url#";
var iframeHtml="";
for(var i=0;i<apiArray.length;i++){
var URL=apiArray[i]+urlPs;
iframeHtml=iframeHtml+"<iframe sandbox='allow-scripts allow-same-origin allow-forms' frameborder='0' allowfullscreen='true' src="+URL+"></iframe>";
}
document.write(iframeHtml);
</script>
</body></html>
"""
}
