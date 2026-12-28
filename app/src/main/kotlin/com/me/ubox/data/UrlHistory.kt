package com.me.ubox.data

import com.me.ubox.data.Ctx.prefs
import org.json.JSONArray
import org.json.JSONObject

/**
 * 设置页"配置 / 直播"地址历史: 最新在前, 同址去重, 每类最多 30 条.
 * 保存成功后记录; 设置页"历史"按钮弹出, 点选回填输入框, 可逐条删除.
 */
object UrlHistory {

    const val KIND_CONFIG = "config"
    const val KIND_LIVE = "live"
    const val KIND_API = "api"

    private const val MAX_ENTRIES = 30
    /** 超长内容 (直接粘贴的配置 JSON) 不记录, 避免撑大 prefs. */
    private const val MAX_LEN = 2000

    private fun key(kind: String) = "url_history_$kind"

    fun list(kind: String): List<String> {
        val raw = prefs.getString(key(kind), null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotEmpty() }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun record(kind: String, value: String) {
        val v = value.trim()
        if (v.isEmpty() || v.length > MAX_LEN) return
        val items = list(kind).toMutableList()
        items.removeAll { it == v }
        items.add(0, v)
        saveAll(kind, items.take(MAX_ENTRIES))
    }

    fun remove(kind: String, value: String) {
        saveAll(kind, list(kind).filter { it != value })
        setName(kind, value, "")
    }

    // ---- 名称 (选填): 链接 -> 自定义名称, 与历史列表独立存放 ----

    private fun nameKey(kind: String) = "url_names_$kind"

    private fun nameMap(kind: String): JSONObject {
        val raw = prefs.getString(nameKey(kind), null) ?: return JSONObject()
        return try {
            JSONObject(raw)
        } catch (_: Exception) {
            JSONObject()
        }
    }

    /** 该链接保存过的名称, 没有则返回空串. */
    fun nameOf(kind: String, url: String): String {
        val u = url.trim()
        if (u.isEmpty()) return ""
        return nameMap(kind).optString(u, "").trim()
    }

    /** 设置名称; name 为空 = 删除该链接的名称. 超长内容 (粘贴的 JSON) 不记录. */
    fun setName(kind: String, url: String, name: String) {
        val u = url.trim()
        if (u.isEmpty() || u.length > MAX_LEN) return
        val n = name.trim()
        val map = nameMap(kind)
        if (n.isEmpty()) {
            if (!map.has(u)) return
            map.remove(u)
        } else {
            if (map.optString(u, "") == n) return
            map.put(u, n)
        }
        prefs.edit().putString(nameKey(kind), map.toString()).apply()
    }

    /** 展示用文案: 有名称显示名称, 否则显示链接. */
    fun displayOf(kind: String, url: String): String =
        nameOf(kind, url).ifEmpty { url }

    private fun saveAll(kind: String, items: List<String>) {
        val arr = JSONArray()
        for (s in items) arr.put(s)
        prefs.edit().putString(key(kind), arr.toString()).apply()
    }
}
