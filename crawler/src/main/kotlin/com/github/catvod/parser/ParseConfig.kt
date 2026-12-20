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
            if (list.isNotEmpty()) list.add(ParseBean.superParse())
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
        applyRules(map.optJSONObject("rules"))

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

    private fun applyRules(rules: JSONObject?) {
        VideoParseRuler.clear()
        if (rules == null) return
        // 规则结构: { "host": { "rule": [[...]], "filter": [[...]], "regex": [...], "script": [...] } }
        for (key in rules.keys()) {
            val host = rules.optJSONObject(key) ?: continue
            jsonNestedList(host.optJSONArray("rule")).forEach { VideoParseRuler.addHostRule(key, it) }
            jsonNestedList(host.optJSONArray("filter")).forEach { VideoParseRuler.addHostFilter(key, it) }
            val regex = jsonStringList(host.optJSONArray("regex"))
            if (regex.isNotEmpty()) VideoParseRuler.addHostRegex(key, regex)
            val script = jsonStringList(host.optJSONArray("script"))
            if (script.isNotEmpty()) VideoParseRuler.addHostScript(key, script)
        }
    }

    private fun jsonStringList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val s = arr.optString(i) ?: continue
            if (s.isNotEmpty()) out.add(s)
        }
        return out
    }

    /** 兼容 rule/filter 的两种写法: [[a,b],[c]] 或 [a,b] (整体当一条). */
    private fun jsonNestedList(arr: JSONArray?): List<List<String>> {
        if (arr == null || arr.length() == 0) return emptyList()
        val out = mutableListOf<List<String>>()
        for (i in 0 until arr.length()) {
            val elem = arr.opt(i)
            when (elem) {
                is JSONArray -> {
                    val inner = jsonStringList(elem)
                    if (inner.isNotEmpty()) out.add(inner)
                }
                is String -> {
                    // 单条规则用分隔符拆 (TVBox 规则常见 "a&&b" / "a,b").
                    val parts = elem.split("&&", ",").map { it.trim() }.filter { it.isNotEmpty() }
                    if (parts.isNotEmpty()) out.add(parts)
                }
            }
        }
        return out
    }
}
