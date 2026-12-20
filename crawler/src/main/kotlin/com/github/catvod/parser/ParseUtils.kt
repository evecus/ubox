package com.github.catvod.parser

import org.json.JSONObject
import java.util.regex.Pattern

/** 解析工具 (对齐 NovaTV com.github.tvbox.osc.util.parser.Utils). */
object ParseUtils {

    const val UA_WIN_CHROME =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/94.0.4606.54 Safari/537.36"
    const val UA_MOBILE = "AppleWebKit/605.1.15 (KHTML, like Gecko) Version/15.1 Mobile/15E148 Safari/604.1"

    private val VIP_HOSTS = listOf(
        "iqiyi.com", "v.qq.com", "youku.com", "le.com", "tudou.com", "mgtv.com",
        "sohu.com", "acfun.cn", "bilibili.com", "baofeng.com", "pptv.com",
    )

    fun isVip(url: String): Boolean = VIP_HOSTS.any { url.contains(it) }

    /**
     * 解析 json 解析接口的返回 (对齐 NovaTV Utils.jsonParse).
     * 返回含 url/header 的 JSONObject, 失败返回 null.
     */
    fun jsonParse(input: String, json: String): JSONObject? {
        return try {
            val root = JSONObject(json)
            val data = root.optJSONObject("data")
            var url = (data ?: root).optString("url", root.optString("url", ""))
            if (url.startsWith("//")) url = "https:$url"
            if (!url.startsWith("http")) return null
            if (url == input && (isVip(url) || !VideoParseRuler.isVideoFormatStrict(url))) return null
            if (isBlackVodUrl(url)) return null

            val headers = JSONObject()
            root.optString("user-agent", "").trim().let { if (it.isNotEmpty()) headers.put("User-Agent", " $it") }
            root.optString("referer", "").trim().let { if (it.isNotEmpty()) headers.put("Referer", " $it") }
            fixJsonVodHeader(headers, input, url)

            JSONObject().apply {
                put("header", headers)
                put("url", url)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun isBlackVodUrl(url: String): Boolean =
        url.contains("973973.xyz") || url.contains(".fit:")

    private fun fixJsonVodHeader(headers: JSONObject, input: String, url: String) {
        when {
            input.contains("www.mgtv.com") || url.contains("titan.mgtv") -> {
                headers.put("Referer", " ")
                headers.put("User-Agent", " Mozilla/5.0")
            }
            input.contains("bilibili") -> {
                headers.put("Referer", " https://www.bilibili.com/")
                headers.put("User-Agent", " $UA_WIN_CHROME")
            }
        }
    }
}
