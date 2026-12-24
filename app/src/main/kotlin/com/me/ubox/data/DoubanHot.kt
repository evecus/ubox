package com.me.ubox.data

import com.me.ubox.engine.EngineClient
import com.me.ubox.data.Ctx.prefs
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 原版 UserFragment.setDouBanData: 首页"豆瓣热播"直连豆瓣抓取当年热播
 * (对照 Flutter 版 douban_hot.dart).
 * - URL: https://movie.douban.com/j/new_search_subjects?sort=U&range=0,10&playable=1&year_range=YYYY,YYYY
 * - tags 为空 = 综合热播; 可传 电影 / 电视剧 / 综艺 / 动漫 作为首页内置分类 Tab 的数据源
 * - start 从 0 开始, 豆瓣每页 20 条
 * - 按天缓存 (原版 Hawk home_hot / home_hot_day), 同一天同分类同页不重复请求
 * - 抓取失败返回空列表, 由调用方处理降级/重试
 */
object DoubanHot {

    private const val DAY_KEY = "home_hot_day"
    private const val JSON_KEY = "home_hot"
    private const val MAX_ITEMS = 25

    /** 桌面 UA (原版 UA.randomOne() 的等价物; 豆瓣对 okhttp UA 返回 418). */
    private const val UA = K_DOUBAN_UA

    private fun today(): String =
        SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())

    /** 缓存键后缀: 综合热播首页沿用旧 key, 兼容老版本缓存. */
    private fun cacheSuffix(tag: String, start: Int): String =
        if (tag.isEmpty() && start == 0) "" else "_${URLEncoder.encode(tag, "UTF-8")}_$start"

    private fun url(tag: String, start: Int): String {
        val y = SimpleDateFormat("yyyy", Locale.US).format(Date())
        val tags = if (tag.isEmpty()) "" else URLEncoder.encode(tag, "UTF-8")
        return "https://movie.douban.com/j/new_search_subjects" +
            "?sort=U&range=0,10&tags=$tags&playable=1&start=$start&year_range=$y,$y"
    }

    /** 取热播列表: 先按天缓存, 再网络 (Compose OkHttp → 引擎 OkHttp 兜底). 失败返回空列表. */
    suspend fun fetch(tag: String = "", start: Int = 0): List<VodItem> {
        val suffix = cacheSuffix(tag, start)
        val dayKey = DAY_KEY + suffix
        val jsonKey = JSON_KEY + suffix
        val today = today()
        if (prefs.getString(dayKey, "") == today) {
            val cached = prefs.getString(jsonKey, "") ?: ""
            if (cached.isNotEmpty()) {
                val items = parse(cached)
                if (items.isNotEmpty()) return items
            }
        }
        val target = url(tag, start)
        var body = Http.getText(target, UA) ?: ""
        if (body.isEmpty()) {
            // 引擎 OkHttp 兜底 (IDN/证书等场景).
            body = EngineClient.getText(target)
        }
        val items = parse(body)
        if (items.isNotEmpty()) {
            prefs.edit()
                .putString(dayKey, today)
                .putString(jsonKey, body)
                .apply()
        }
        return items
    }

    private fun parse(body: String): List<VodItem> {
        if (body.isEmpty()) return emptyList()
        return try {
            val map = JSONObject(body)
            val data = map.optJSONArray("data") ?: return emptyList()
            val take = minOf(data.length(), MAX_ITEMS)
            val limited = JSONArray()
            for (i in 0 until take) limited.put(data.get(i))
            doubanHotList(limited)
        } catch (_: Exception) {
            emptyList()
        }
    }
}
