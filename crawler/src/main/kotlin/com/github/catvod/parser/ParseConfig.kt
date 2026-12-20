package com.github.catvod.parser

import com.mobile.js.App
import org.json.JSONArray
import org.json.JSONObject

/**
 * 全局解析配置 (对齐 NovaTV ApiConfig 里的 parses/flags/rules 部分).
 *
 * 由 app 模块在配置加载成功后调用 [apply] 填充; PlayResolver / SuperParse / WebSniffer
 * 从这里读取解析接口列表与 VIP 解析标记.
 */
object ParseConfig {

    /** 解析接口列表 (不含超级解析伪项时也可能为空). */
    @Volatile
    var parseBeans: List<ParseBean> = emptyList()
        private set

    /** 需要使用 vip 解析的线路标记 (配置 JSON 的 "flags"). */
    @Volatile
    var vipParseFlags: List<String> = emptyList()
        private set

    /** 默认解析接口名. */
    @Volatile
    var defaultParseName: String = ""
        private set

    /** 配置里是否声明了解析接口 (没有则不做解析链). */
    val hasParses: Boolean get() = parseBeans.isNotEmpty()

    /** 从配置 JSON 文本构建 (对齐 NovaTV ApiConfig.parseConfig 的 parses/flags/rules 段). */
    fun apply(map: JSONObject) {
        // VIP 解析线路标记.
        vipParseFlags = jsonStringList(map.optJSONArray("flags"))

        // 解析接口列表.
        val list = mutableListOf<ParseBean>()
        val parses = map.optJSONArray("parses")
        if (parses != null) {
            for (i in 0 until parses.length()) {
                val obj = parses.optJSONObject(i) ?: continue
                val name = obj.optString("name", "").trim()
                val url = obj.optString("url", "").trim()
                if (name.isEmpty() || url.isEmpty()) continue
                val extObj = obj.optJSONObject("ext")
                val ext = extObj?.toString() ?: ""
                val type = obj.optInt("type", 0)
                list.add(ParseBean(name, url, ext, type))
            }
            // 对齐 NovaTV addSuperParse: 超级解析插在最前面.
            if (list.isNotEmpty()) list.add(0, ParseBean.superParse())
        }
        parseBeans = list

        // 默认解析: 优先用户选中项 (持久化), 否则第一个.
        if (list.isNotEmpty()) {
            val saved = loadDefaultName()
            val found = list.firstOrNull { it.name == saved }
            if (found == null) {
                defaultParseName = list[0].name
                list[0].isDefault = true
            } else {
                defaultParseName = found.name
                found.isDefault = true
            }
        } else {
            defaultParseName = ""
        }

        // 视频识别/过滤/点击规则.
        applyRules(map.optJSONArray("rules"))

        // 解析配置变了, SuperParse 的 flag 映射缓存需失效.
        SuperParse.resetConfig()
    }

    fun setDefault(name: String) {
        defaultParseName = name
        parseBeans = parseBeans.map { it.copy(isDefault = it.name == name) }
        saveDefaultName(name)
    }

    private const val PREF_DEFAULT_PARSE = "defaultParseName"

    private fun loadDefaultName(): String = try {
        App.prefs("ubox").getString(PREF_DEFAULT_PARSE, "") ?: ""
    } catch (_: Throwable) {
        ""
    }

    private fun saveDefaultName(name: String) {
        try {
            App.prefs("ubox").edit().putString(PREF_DEFAULT_PARSE, name).apply()
        } catch (_: Throwable) {
        }
    }

    fun getDefault(): ParseBean? = parseBeans.firstOrNull { it.isDefault } ?: parseBeans.firstOrNull()

    fun byName(name: String): ParseBean? = parseBeans.firstOrNull { it.name == name }

    /** 清空 (配置清除时). */
    fun clear() {
        parseBeans = emptyList()
        vipParseFlags = emptyList()
        defaultParseName = ""
        VideoParseRuler.clear()
        SuperParse.resetConfig()
    }

    /**
     * 对齐 NovaTV ApiConfig 的 rules 段 —— "rules" 是数组, 每项:
     *  - {host, rule:[..], filter:[..]}   某 host 的视频识别 / 过滤规则 (一条 rule 内所有正则须同时命中)
     *  - {hosts:[..], regex:[..]}         regex 里属于广告标签的进广告规则, 其余当视频识别规则
     *  - {hosts:[..], script:[..]}        嗅探页面加载完后注入的点击脚本
     */
    private fun applyRules(rules: JSONArray?) {
        VideoParseRuler.clear()
        if (rules == null) return
        for (i in 0 until rules.length()) {
            val obj = rules.optJSONObject(i) ?: continue
            val host = obj.optString("host", "")
            if (host.isNotEmpty()) {
                val rule = jsonStringList(obj.optJSONArray("rule"))
                if (rule.isNotEmpty()) VideoParseRuler.addHostRule(host, rule)
                val filter = jsonStringList(obj.optJSONArray("filter"))
                if (filter.isNotEmpty()) VideoParseRuler.addHostFilter(host, filter)
            }
            val hosts = jsonStringList(obj.optJSONArray("hosts"))
            if (hosts.isNotEmpty() && obj.has("regex")) {
                val rule = mutableListOf<String>()
                val ads = mutableListOf<String>()
                for (r in jsonStringList(obj.optJSONArray("regex"))) {
                    if (isAdRegex(r)) ads.add(r) else rule.add(r)
                }
                for (h in hosts) {
                    VideoParseRuler.addHostRule(h, rule)
                    VideoParseRuler.addHostRegex(h, ads)
                }
            }
            if (hosts.isNotEmpty() && obj.has("script")) {
                val scripts = jsonStringList(obj.optJSONArray("script"))
                for (h in hosts) VideoParseRuler.addHostScript(h, scripts)
            }
        }
    }

    /** 对齐 NovaTV M3u8.isAd: 正则里带 m3u8 广告标签的算广告规则. */
    private fun isAdRegex(regex: String): Boolean = AD_TAGS.any { regex.contains(it) }

    private val AD_TAGS = listOf(
        "#EXT-X-DISCONTINUITY", "#EXTINF", "#EXT-X-ENDLIST", "#EXT-X-KEY",
        "#EXT-X-CUE-OUT", "#EXT-X-CUE-IN", "#EXT-X-DATERANGE",
    )

    private fun jsonStringList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val s = arr.optString(i) ?: continue
            if (s.isNotEmpty()) out.add(s)
        }
        return out
    }
}
