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

    // 视频后缀识别 (对齐 NovaTV DefaultConfig.snifferMatch + Utils.RULE 的综合).
    private val VIDEO_RE = Pattern.compile(
        "(http((?!http).){12,}\\.(m3u8|mp4|flv|avi|mkv|rm|wmv|mpg|m4a|mp3|m4s|ts)(\\?.*)?)|" +
            "(http((?!http).)*?video/tos)",
        Pattern.CASE_INSENSITIVE,
    )

    fun clear() {
        HOSTS_RULE.clear()
        HOSTS_FILTER.clear()
        HOSTS_REGEX.clear()
        HOSTS_SCRIPT.clear()
    }

    fun addHostRule(host: String, rule: List<String>) {
        HOSTS_RULE.getOrPut(host) { mutableListOf() }.add(rule.toMutableList())
    }

    fun addHostFilter(host: String, rule: List<String>) {
        HOSTS_FILTER.getOrPut(host) { mutableListOf() }.add(rule.toMutableList())
    }

    fun addHostRegex(host: String, regex: List<String>) {
        if (regex.isEmpty()) return
        HOSTS_REGEX.getOrPut(host) { mutableListOf() }.addAll(regex)
    }

    fun addHostScript(host: String, script: List<String>) {
        if (script.isEmpty()) return
        HOSTS_SCRIPT.getOrPut(host) { mutableListOf() }.addAll(script)
    }

    /** 对齐 NovaTV checkIsVideoForParse: 先看后缀, 再看 host 规则. */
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
    fun getHostScript(url: String): String {
        for ((host, scripts) in HOSTS_SCRIPT) {
            if (url.contains(host) && scripts.isNotEmpty()) return scripts[0]
        }
        return ""
    }

    fun isVideoFormat(url: String): Boolean {
        if (url.contains("url=http") || url.contains(".js") || url.contains(".css") || url.contains(".html")) {
            return false
        }
        return VIDEO_RE.matcher(url).find()
    }

    private fun checkOneHostRules(rules: List<List<String>>, url: String): Boolean {
        for (rule in rules) {
            if (rule.isEmpty()) continue
            var allMatch = true
            for (r in rule) {
                if (!Pattern.compile(r).matcher(url).find()) {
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
