package com.me.ubox.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Calendar
import java.util.Locale

/**
 * PandaTv 分类片库数据源 (豆瓣 rexxar 非公开接口, 独立于首页的 DoubanHot / 采集站).
 *
 * 五个频道对应 PandaTv 频道页除"推荐"外的 5 个 Tab: 剧集 / 电影 / 综艺 / 动漫 / 纪录片.
 * 每个频道由一条或多条 lane 组成 (如动漫 = 剧集动画 + 电影动画), 排序 U/R/S,
 * 类型/地区/年份作为豆瓣 tags 逗号拼接, 并做本地年份/地区复核.
 * 主接口失败或冷启动空页时, 降级到 subject_collection 榜单.
 */
object DoubanLibrary {

    const val PAGE_SIZE = 30
    private const val BASE = "https://m.douban.com/rexxar/api/v2"
    private const val MAX_OFFSET = 500
    private const val CACHE_TTL_MS = 10 * 60 * 1000L
    private const val CACHE_MAX = 32

    private val HEADERS = mapOf(
        "User-Agent" to K_DOUBAN_UA,
        "Referer" to "https://m.douban.com/",
    )

    enum class Sort(val code: String, val label: String) {
        HOT("U", "最热"),
        NEW("R", "最新"),
        SCORE("S", "高分"),
    }

    data class Lane(val kind: String, val tags: List<String>)
    data class Channel(
        val id: String,
        val label: String,
        val lanes: List<Lane>,
        val fallback: List<String>,
    )

    /** 顺序与 PandaTv 频道 Tab 一致: 剧集 / 电影 / 综艺 / 动漫 / 纪录片. */
    val CHANNELS: List<Channel> = listOf(
        Channel("tv", "剧集", listOf(Lane("tv", listOf("电视剧"))), listOf("tv_hot")),
        Channel("movie", "电影", listOf(Lane("movie", emptyList())), listOf("movie_hot_gaia", "movie_latest")),
        Channel("variety", "综艺", listOf(Lane("tv", listOf("综艺"))), listOf("tv_variety_show")),
        Channel(
            "anime", "动漫",
            listOf(Lane("tv", listOf("动画")), Lane("movie", listOf("动画"))),
            listOf("tv_animation"),
        ),
        Channel(
            "doc", "纪录片",
            listOf(Lane("tv", listOf("纪录片")), Lane("movie", listOf("纪录片"))),
            listOf("tv_documentary"),
        ),
    )

    data class Query(
        val channel: String = "tv",
        val sort: Sort = Sort.HOT,
        val genre: String = "",
        val region: String = "",
        val year: String = "",
    ) {
        val key: String get() = "$channel|${sort.code}|$genre|$region|$year"
    }

    data class Page(
        val items: List<VodItem> = emptyList(),
        val hasMore: Boolean = false,
    )

    private data class Row(
        val item: VodItem,
        val year: Int,
        val region: String,
        val score: Double,
    )

    /** 与 PandaTv taxonomy.ts 对齐的类型词表 (仅保留实测豆瓣有内容的常用项). */
    private val GENRES: Map<String, List<String>> = mapOf(
        "tv" to listOf(
            "剧情", "爱情", "喜剧", "悬疑", "古装", "都市", "家庭", "犯罪", "奇幻", "科幻",
            "武侠", "仙侠", "历史", "战争", "年代", "青春", "职场", "动作", "谍战", "刑侦",
            "恐怖", "冒险", "警匪", "民国", "穿越", "重生", "甜宠", "治愈", "现实", "短剧",
        ),
        "movie" to listOf(
            "剧情", "喜剧", "爱情", "动作", "科幻", "悬疑", "犯罪", "惊悚", "恐怖", "冒险",
            "奇幻", "动画", "战争", "历史", "传记", "音乐", "歌舞", "武侠", "古装", "灾难",
            "家庭", "青春", "文艺", "纪录片", "短片", "黑色幽默", "公路", "警匪", "推理", "烧脑",
            "温情", "励志", "超级英雄", "丧尸", "赛博朋克", "经典",
        ),
        "anime" to listOf(
            "热血", "冒险", "搞笑", "恋爱", "校园", "日常", "治愈", "奇幻", "科幻", "悬疑",
            "战斗", "机甲", "运动", "竞技", "音乐", "魔法", "穿越", "历史", "神话", "武侠",
            "仙侠", "古风", "少女", "儿童", "亲子", "恐怖", "推理", "特摄", "漫画改编", "吉卜力",
        ),
        "variety" to listOf(
            "真人秀", "脱口秀", "音乐", "喜剧", "搞笑", "旅行", "竞技", "选秀", "访谈", "舞蹈",
            "说唱", "乐队", "亲子", "萌娃", "恋爱", "情感", "文化", "生活", "游戏", "推理",
            "密室", "生存", "偶像", "明星", "时尚", "运动", "相声", "歌舞", "家庭", "纪实",
        ),
        "doc" to listOf(
            "自然", "人文", "社会", "历史", "美食", "地理", "科学", "宇宙", "天文", "太空",
            "动物", "植物", "海洋", "生态", "环保", "艺术", "音乐", "传记", "人物", "运动",
            "军事", "战争", "考古", "文物", "博物馆", "建筑", "科技", "文化", "旅行", "探险",
        ),
    )

    private val REGION_GROUPS = setOf("华语", "欧美")
    private val REGIONS = listOf(
        "华语", "欧美", "中国大陆", "中国香港", "中国台湾", "日本", "韩国", "美国", "英国",
        "法国", "德国", "意大利", "西班牙", "印度", "泰国", "俄罗斯", "加拿大", "澳大利亚",
        "新加坡", "马来西亚", "爱尔兰", "瑞典", "荷兰", "新西兰", "巴西", "墨西哥",
    )
    private val DECADES = listOf(
        "2000年代" to 2000, "90年代" to 1990, "80年代" to 1980, "70年代" to 1970, "60年代" to 1960,
    )
    private const val EARLIER = "更早"
    private const val FIRST_SINGLE_YEAR = 2010

    fun genres(channel: String): List<String> = GENRES[channel].orEmpty()
    val regions: List<String> get() = REGIONS

    fun years(): List<String> {
        val current = Calendar.getInstance().get(Calendar.YEAR)
        val single = (current downTo FIRST_SINGLE_YEAR).map { it.toString() }
        return single + DECADES.map { it.first } + EARLIER
    }

    private fun yearSpan(selected: String): IntRange? {
        if (selected.isEmpty()) return null
        if (Regex("^(?:19|20)\\d{2}$").matches(selected)) {
            val n = selected.toIntOrNull() ?: return null
            return n..n
        }
        val decade = DECADES.firstOrNull { it.first == selected } ?: return null
        return decade.second..(decade.second + 9)
    }

    private fun matchesYear(year: Int, selected: String): Boolean {
        val span = yearSpan(selected) ?: return true
        return year in span
    }

    private fun matchesRegion(region: String, selected: String): Boolean {
        if (selected.isEmpty() || selected in REGION_GROUPS) return true
        if (region.isEmpty()) return false
        return region.split(Regex("[\\s/]+")).any { it == selected }
    }

    /** 内存缓存: 同一次会话切 tab/翻页不重复打豆瓣. */
    private val cache = LinkedHashMap<String, Pair<Long, Page>>()

    @Synchronized
    private fun cached(key: String): Page? {
        val entry = cache[key] ?: return null
        if (System.currentTimeMillis() - entry.first > CACHE_TTL_MS) {
            cache.remove(key)
            return null
        }
        // LRU 命中提到队尾
        cache.remove(key)
        cache[key] = entry
        return entry.second
    }

    @Synchronized
    private fun putCache(key: String, page: Page) {
        if (page.items.isEmpty()) return
        cache.remove(key)
        cache[key] = System.currentTimeMillis() to page
        while (cache.size > CACHE_MAX) cache.remove(cache.keys.first())
    }

    private fun cacheKey(query: Query, offset: Int): String = "${query.key}|$offset"

    suspend fun fetch(query: Query, offset: Int = 0): Page {
        val key = cacheKey(query, offset)
        cached(key)?.let { return it }
        val channel = CHANNELS.firstOrNull { it.id == query.channel } ?: CHANNELS.first()
        val tags = listOfNotNull(
            query.genre.ifEmpty { null },
            query.region.ifEmpty { null },
            query.year.ifEmpty { null },
        )
        // 多 lane 频道 (动漫/纪录片) 每页按 lane 均分条数, 交错合并后不重不漏地翻页.
        val laneCount = channel.lanes.size
        val perLaneCount = PAGE_SIZE / laneCount
        val perLaneStart = offset / laneCount
        var failures = 0
        val rows = coroutineScope {
            channel.lanes.map { lane ->
                async(Dispatchers.IO) {
                    val laneTags = (lane.tags + tags).distinct().joinToString(",")
                    val url = "$BASE/${lane.kind}/recommend?sort=${query.sort.code}" +
                        "&tags=${encode(laneTags)}&start=$perLaneStart&count=$perLaneCount"
                    val body = Http.getText(url, K_DOUBAN_UA, HEADERS)
                    val json = body?.let { runCatching { JSONObject(it) }.getOrNull() }
                    val arr = json?.optJSONArray("items")
                    if (arr == null) failures++
                    val parsed = parseRows(arr, lane.kind)
                    val total = json?.optInt("total") ?: 0
                    LaneResult(parsed, total, perLaneStart + perLaneCount < minOf(total, MAX_OFFSET) && total > 0)
                }
            }.map { it.await() }
        }
        var merged = mergeLanes(rows)
            .filter { matchesYear(it.year, query.year) && matchesRegion(it.region, query.region) }
        if (channel.lanes.size > 1) {
            merged = when (query.sort) {
                Sort.SCORE -> merged.sortedByDescending { it.score }
                Sort.NEW -> merged.sortedByDescending { it.year }
                Sort.HOT -> merged
            }
        }
        val hasMore = rows.any { it.hasMore } && perLaneStart + perLaneCount < MAX_OFFSET
        if (merged.isEmpty() && failures == 0 && offset == 0 && rows.none { it.hasMore }) {
            // 筛选条件太窄, 豆瓣给出空页: 明确无更多, 不触发降级榜单 (榜单不带筛选).
            return Page(emptyList(), false).also { putCache(key, it) }
        }
        if (merged.isNotEmpty()) {
            val page = Page(merged.take(PAGE_SIZE).map { it.item }, hasMore)
            putCache(key, page)
            return page
        }
        // 主接口失败/空页: 仅默认首屏 (无筛选) 降级到榜单, 与 PandaTv channelFallback 一致.
        if (offset == 0 && query.genre.isEmpty() && query.region.isEmpty() && query.year.isEmpty()) {
            val fallback = fallback(channel, query.sort)
            if (fallback.items.isNotEmpty()) {
                putCache(key, fallback)
                return fallback
            }
        }
        return Page(emptyList(), false)
    }

    private data class LaneResult(val rows: List<Row>, val total: Int, val hasMore: Boolean)

    /** 多 lane 交错合并去重 (动画/纪录片同时来自剧集和电影两条 lane). */
    private fun mergeLanes(rows: List<LaneResult>): List<Row> {
        val seen = HashSet<String>()
        val out = mutableListOf<Row>()
        val max = rows.maxOfOrNull { it.rows.size } ?: 0
        for (i in 0 until max) {
            for (lane in rows) {
                val row = lane.rows.getOrNull(i) ?: continue
                val dedupKey = row.item.name + "|" + row.year
                if (seen.add(dedupKey)) out.add(row)
            }
        }
        return out
    }

    private suspend fun fallback(channel: Channel, sort: Sort): Page {
        for (collection in channel.fallback) {
            val url = "$BASE/subject_collection/$collection/items?start=0&count=$PAGE_SIZE"
            val body = Http.getText(url, K_DOUBAN_UA, HEADERS) ?: continue
            val json = runCatching { JSONObject(body) }.getOrNull() ?: continue
            val arr = json.optJSONArray("subject_collection_items")
                ?: json.optJSONArray("items") ?: continue
            val rows = parseRows(arr, "movie")
            if (rows.isEmpty()) continue
            val sorted = when (sort) {
                Sort.SCORE -> rows.sortedByDescending { it.score }
                Sort.NEW -> rows.sortedByDescending { it.year }
                Sort.HOT -> rows
            }
            return Page(sorted.take(PAGE_SIZE).map { it.item }, false)
        }
        return Page(emptyList(), false)
    }

    private fun parseRows(arr: JSONArray?, fallbackKind: String): List<Row> {
        if (arr == null) return emptyList()
        val out = mutableListOf<Row>()
        for (i in 0 until arr.length()) {
            val raw = arr.opt(i) as? JSONObject ?: continue
            val card = if (raw.isNull("card")) "" else raw.optString("card", "")
            if (card.isNotEmpty() && card != "subject") continue
            val target = raw.optJSONObject("target") ?: raw
            val type = target.optString("type", "").ifEmpty { fallbackKind }
            if (type != "movie" && type != "tv") continue
            val id = target.optString("id", "").ifEmpty { target.opt("id")?.toString().orEmpty() }
            if (!Regex("^\\d{1,16}$").matches(id)) continue
            val title = target.optString("title", "").trim()
            if (title.isEmpty() || title.length > 300) continue
            val genres = target.optJSONArray("genres")?.stringList().orEmpty()
            if ("情色" in genres) continue
            val pic = target.optJSONObject("pic")
            val cover = pic?.optString("large", "").orEmpty()
                .ifEmpty { pic?.optString("normal", "").orEmpty() }
                .ifEmpty { target.optString("cover_url", "") }
                .ifEmpty { target.optString("cover", "") }
                .ifEmpty { target.optJSONObject("cover")?.optString("url", "").orEmpty() }
                .ifEmpty { raw.optJSONObject("cover")?.optString("url", "").orEmpty() }
            val rating = target.optJSONObject("rating")?.optDouble("value") ?: 0.0
            val scoreText = if (rating > 0 && rating <= 10) {
                String.format(Locale.US, "%.1f", rating).removeSuffix(".0")
            } else {
                ""
            }
            val subtitle = target.optString("card_subtitle", "")
            val parts = subtitle.split("/").map { it.trim() }
            val year = target.opt("year")?.toString()?.toIntOrNull()
                ?: parts.firstOrNull()?.takeIf { Regex("^\\d{4}$").matches(it) }?.toIntOrNull()
                ?: 0
            val countries = target.optJSONArray("countries")?.stringList().orEmpty()
            val region = countries.joinToString(" / ").ifEmpty { parts.getOrNull(1).orEmpty() }
            val episodesInfo = target.optString("episodes_info", "").trim()
            val remark = when {
                scoreText.isNotEmpty() -> "$scoreText 分"
                episodesInfo.isNotEmpty() -> episodesInfo
                else -> null
            }
            out.add(
                Row(
                    item = VodItem(
                        id = "", // 片库条目没有采集站 vod_id, 点击按片名搜索 (与首页豆瓣热播一致)
                        name = title,
                        cover = if (cover.isEmpty()) "" else "$cover@User-Agent=$K_DOUBAN_UA@Referer=https://www.douban.com/",
                        remark = remark,
                        score = scoreText.ifEmpty { null },
                        year = if (year > 0) year.toString() else null,
                    ),
                    year = year,
                    region = region,
                    score = rating,
                )
            )
        }
        return out
    }

    private fun JSONArray.stringList(): List<String> = (0 until length()).mapNotNull {
        optString(it, "").takeIf { s -> s.isNotEmpty() }
    }

    private fun encode(s: String): String = URLEncoder.encode(s, "UTF-8")
}
