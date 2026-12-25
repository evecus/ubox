package com.me.ubox.data

import com.me.ubox.data.Ctx.prefs
import com.me.ubox.engine.EngineClient
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * 采集站配置（独立第三项，与点播/直播配置互不干扰）。
 *
 * 导入形如 https://f.166001.xyz/api_source.json 的 JSON 数组：
 *   [{"key":"...","name":"...","api":"https://.../api.php/provide/vod"}, ...]
 * 解析为 type=5 的虚拟 Site（key 加 "cms_" 前缀避免与点播站点冲突），
 * 由引擎侧 CmsApiSpider 统一处理搜索 / 详情 / 播放（对齐 libretv）。
 *
 * 默认启用搜索（独立开关默认开启，用户可在设置页关闭）；开启后采集站并入搜索源列表。
 * 不内置任何默认过滤规则，仅受用户设置的站源黑名单（SiteFilter）约束。
 */
object ApiSourceStore {

    const val TYPE_CMS = 5
    private const val KEY_PREFIX = "cms_"
    private const val PREF_URL = "apiSourceUrl"
    private const val PREF_ENABLED = "apiSourceEnabled"
    /** 已解析的源列表本地快照，保证重启后无需联网也能立即使用。 */
    private const val PREF_SITES = "apiSourceSites"

    private val _url = MutableStateFlow("")
    val url: StateFlow<String> = _url.asStateFlow()

    private val _enabled = MutableStateFlow(true)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _sites = MutableStateFlow<List<Site>>(emptyList())
    val sites: StateFlow<List<Site>> = _sites.asStateFlow()

    /** 启动时从本地恢复地址、开关与已解析源列表，并立即登记到引擎站点表。 */
    fun load() {
        _url.value = prefs.getString(PREF_URL, "") ?: ""
        _enabled.value = prefs.getBoolean(PREF_ENABLED, true)
        _sites.value = parseSites(prefs.getString(PREF_SITES, "") ?: "")
        // 不依赖点播配置加载: 纯采集站模式重启后搜索/详情/播放直接可用.
        EngineClient.registerCmsSites(_sites.value.map { it.toJson() })
    }

    fun setEnabled(on: Boolean) {
        _enabled.value = on
        prefs.edit().putBoolean(PREF_ENABLED, on).apply()
    }

    /** 拉取 / 解析并应用采集站 JSON（支持远程 URL 或直接粘贴的 JSON 文本）。 */
    suspend fun applyInput(input: String): Pair<Boolean, String> {
        val raw = input.trim()
        if (raw.isEmpty()) {
            clear()
            return Pair(false, "采集站配置已清除")
        }
        val isPasted = raw.startsWith("[") || raw.startsWith("{")
        val target = if (isPasted) raw else Config.normalizeUrl(raw)
        val text = if (isPasted) raw else {
            var body = Http.getText(target)
            if (body.isNullOrEmpty()) body = EngineClient.getText(target).ifEmpty { null }
            body ?: return Pair(false, "拉取采集站配置失败\n(网络错误或地址无效)")
        }
        val parsed = parseSites(text.trimStart('\uFEFF').trim())
        if (parsed.isEmpty()) return Pair(false, "采集站配置解析失败\n(需要包含 key/name/api 的 JSON 数组)")

        _url.value = target
        _sites.value = parsed
        prefs.edit().putString(PREF_URL, target).putString(PREF_SITES, sitesToJson(parsed)).apply()
        ConfigCache.write(ConfigCache.KIND_API, target, text)
        if (!isPasted) UrlHistory.record(UrlHistory.KIND_API, target)
        EngineClient.loadCmsSites(parsed.map { it.toJson() })
        return Pair(true, "成功, 已加载 ${parsed.size} 个采集站")
    }

    suspend fun clear() {
        _url.value = ""
        _sites.value = emptyList()
        prefs.edit().remove(PREF_URL).remove(PREF_SITES).apply()
        EngineClient.loadCmsSites(emptyList())
    }

    /** 当前启用的采集站（已套用用户站源黑名单；无默认过滤规则）。 */
    fun activeSites(): List<Site> {
        if (!_enabled.value) return emptyList()
        return SiteFilter.apply(_sites.value)
    }

    private fun parseSites(text: String): List<Site> {
        val arr = try {
            val obj = JSONObject(text)
            obj.optJSONArray("sources") ?: obj.optJSONArray("sites") ?: return emptyList()
        } catch (_: Exception) {
            try {
                JSONArray(text)
            } catch (_: Exception) {
                return emptyList()
            }
        }
        val out = mutableListOf<Site>()
        val seenKey = HashSet<String>()
        val seenApi = HashSet<String>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val api = (JsonUtil.optStringOrNull(item, "api")
                ?: JsonUtil.optStringOrNull(item, "url") ?: "").trim().trimEnd('/')
            if (!api.startsWith("http://") && !api.startsWith("https://")) continue
            if (!seenApi.add(api)) continue
            var key = (JsonUtil.optStringOrNull(item, "key") ?: "").trim()
            if (key.isEmpty()) key = "api_$i"
            val fullKey = KEY_PREFIX + key
            if (!seenKey.add(fullKey)) continue
            val name = (JsonUtil.optStringOrNull(item, "name") ?: "").trim().ifEmpty { key }
            val detail = (JsonUtil.optStringOrNull(item, "detail") ?: "").trim()
            val ext = if (detail.startsWith("http")) JSONObject().put("detail", detail).toString() else ""
            out.add(Site(key = fullKey, name = name, type = TYPE_CMS, api = api, ext = ext, jar = ""))
        }
        return out
    }

    private fun sitesToJson(list: List<Site>): String {
        val arr = JSONArray()
        for (s in list) arr.put(s.toJson())
        return arr.toString()
    }
}
