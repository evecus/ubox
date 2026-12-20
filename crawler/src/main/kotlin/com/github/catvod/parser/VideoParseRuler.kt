package com.github.catvod.parser

import java.util.regex.Pattern

/**
 * 视频地址识别/过滤规则 (对齐 NovaTV VideoParseRuler).
 * 规则由配置 JSON 的 "rules" 字段注入 (host -> rule/filter/regex/script).
 */
object VideoParseRuler {

    private val HOSTS_RULE = HashMap<String, MutableList<MutableList<String>>>()
    private val HOSTS_FILTER = HashMap<String, MutableList<MutableList<String>>>()
    private val HOSTS_REGEX = HashMap<String, MutableList<String>>()
    private val HOSTS_SCRIPT = HashMap<String, MutableList<String>>()

    // 对齐 NovaTV DefaultConfig.snifferMatch (嗅探 / 播放判定).
    private val SNIFFER_MATCH = Pattern.compile(
        "http((?!http).){12,}?\\.(m3u8|mp4|flv|avi|mkv|rm|wmv|mpg|m4a)\\?.*|" +
            "http((?!http).){12,}\\.(m3u8|mp4|flv|avi|mkv|rm|wmv|mpg|m4a)|" +
            "http((?!http).)*?video/tos*|" +
            "http((?!http).){20,}?/m3u8\\?pt=m3u8.*|" +
            "http((?!http).)*?default\\.ixigua\\.com/.*|" +
            "http((?!http).)*?dycdn-tos\\.pstatp[^\\?]*|" +
            "http.*?/player/m3u8play\\.php\\?url=.*|" +
            "http.*?/player/.*?[pP]lay\\.php\\?url=.*|" +
            "http.*?/playlist/m3u8/\\?vid=.*|" +
            "http.*?\\.php\\?type=m3u8&.*|" +
            "http.*?/download.aspx\\?.*|" +
            "http.*?/api/up_api.php\\?.*|" +
            "https.*?\\.66yk\\.cn.*|" +
            "http((?!http).)*?netease\\.com/file/.*",
    )

    // 对齐 NovaTV parser.Utils.RULE: 解析接口返回地址是否像视频 (jsonParse 用).
    private val JSON_RULE = Pattern.compile(
        "http((?!http).){12,}?\\.(m3u8|mp4|flv|avi|mkv|rm|wmv|mpg|m4a|mp3)\\?.*|" +
            "http((?!http).){12,}\\.(m3u8|mp4|flv|avi|mkv|rm|wmv|mpg|m4a|mp3)|" +
            "http((?!http).)*?video/tos*",
    )

    private val patternCache = java.util.concurrent.ConcurrentHashMap<String, Pattern>()
    private fun pattern(r: String): Pattern = patternCache.getOrPut(r) { Pattern.compile(r) }

    @Synchronized
    fun clear() {
        HOSTS_RULE.clear()
        HOSTS_FILTER.clear()
        HOSTS_REGEX.clear()
        HOSTS_SCRIPT.clear()
    }

    @Synchronized
    fun addHostRule(host: String, rule: List<String>) {
        HOSTS_RULE.getOrPut(host) { mutableListOf() }.add(rule.toMutableList())
    }

    @Synchronized
    fun addHostFilter(host: String, rule: List<String>) {
        HOSTS_FILTER.getOrPut(host) { mutableListOf() }.add(rule.toMutableList())
    }

    @Synchronized
    fun addHostRegex(host: String, regex: List<String>) {
        if (regex.isEmpty()) return
        HOSTS_REGEX.getOrPut(host) { mutableListOf() }.addAll(regex)
    }

    @Synchronized
    fun addHostScript(host: String, script: List<String>) {
        if (script.isEmpty()) return
        HOSTS_SCRIPT.getOrPut(host) { mutableListOf() }.addAll(script)
    }

    /** 对齐 NovaTV checkIsVideoForParse: 先看后缀, 再看 host 规则. */
    @Synchronized
    fun checkIsVideoForParse(webUrl: String?, url: String): Boolean {
        try {
            var isVideo = isVideoFormat(url)
            if (HOSTS_RULE.isNotEmpty() && !isVideo && webUrl != null) {
                val host = hostOf(webUrl)
                val rules = HOSTS_RULE[host] ?: HOSTS_RULE["*"]
                if (rules != null) isVideo = checkOneHostRules(rules, url)
            }
            return isVideo
        } catch (_: Exception) {
            return false
        }
    }

    @Synchronized
    fun isFilter(webUrl: String?, url: String): Boolean {
        try {
            val host = webUrl?.let { hostOf(it) } ?: return false
            val filters = HOSTS_FILTER[host] ?: return false
            return checkOneHostRules(filters, url)
        } catch (_: Exception) {
            return false
        }
    }

    /** 对齐 NovaTV getHostScript(url): 取 host 命中的第一条点击脚本. */
    @Synchronized
    fun getHostScript(url: String): String {
        for ((host, scripts) in HOSTS_SCRIPT) {
            if (url.contains(host) && scripts.isNotEmpty()) return scripts[0]
        }
        return ""
    }

    /** 对齐 NovaTV DefaultConfig.isVideoFormat: 嗅探命中 / 播放链路判定直链. */
    fun isVideoFormat(url: String): Boolean {
        val path = try { java.net.URI(url).path } catch (_: Exception) { null }
        if (path.isNullOrEmpty()) return false
        return SNIFFER_MATCH.matcher(url).find()
    }

    /** 对齐 NovaTV parser.Utils.isVideoFormat (更严格, 排除页面/脚本地址). */
    fun isVideoFormatStrict(url: String): Boolean {
        if (url.contains("url=http") || url.contains(".js") || url.contains(".css") || url.contains(".html")) {
            return false
        }
        return JSON_RULE.matcher(url).find()
    }

    private fun checkOneHostRules(rules: List<List<String>>, url: String): Boolean {
        for (rule in rules) {
            if (rule.isEmpty()) continue
            var allMatch = true
            for (r in rule) {
                if (!pattern(r).matcher(url).find()) {
                    allMatch = false
                    break
                }
            }
            if (allMatch) return true
        }
        return false
    }

    private fun hostOf(url: String): String = try {
        java.net.URI(url).host ?: ""
    } catch (_: Exception) {
        ""
    }
}
