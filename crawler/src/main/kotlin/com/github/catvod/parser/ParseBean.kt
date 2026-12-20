package com.github.catvod.parser

import android.util.Base64

/**
 * 解析接口 (对齐 NovaTV com.github.tvbox.osc.bean.ParseBean).
 *
 * type: 0 普通嗅探(WebView) / 1 json 解析 / 2 json 扩展 / 3 聚合 / 4 超级解析(SuperParse).
 * 由配置 JSON 的 "parses" 数组构建; 超级解析项由 [ParseConfig.addSuperParse] 补充.
 */
data class ParseBean(
    val name: String,
    val url: String,
    val ext: String = "",
    val type: Int = 0,
    var isDefault: Boolean = false,
) {
    /** 对齐原版 getUrl(): proxy:// 转成 http://127.0.0.1:9978/proxy?. */
    fun effectiveUrl(replaceProxy: (String) -> String): String = replaceProxy(url)

    /** 对齐原版 mixUrl(): 把 ext 以 base64 塞进 cat_ext 查询参数. */
    fun mixUrl(): String {
        if (ext.isEmpty()) return url
        val idx = url.indexOf('?')
        if (idx > 0) {
            val enc = Base64.encodeToString(ext.toByteArray(), Base64.DEFAULT or Base64.URL_SAFE or Base64.NO_WRAP)
            return url.substring(0, idx + 1) + "cat_ext=" + enc + "&" + url.substring(idx + 1)
        }
        return url
    }

    companion object {
        const val TYPE_WEB = 0
        const val TYPE_JSON = 1
        const val TYPE_JSON_EXT = 2
        const val TYPE_MIX = 3
        const val TYPE_SUPER = 4

        /** 超级解析伪项 (对齐 NovaTV addSuperParse). */
        fun superParse(): ParseBean = ParseBean("超级解析", "SuperParse", "", TYPE_SUPER)
    }
}
