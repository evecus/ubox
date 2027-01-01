package com.api.danmaku.sources

import com.api.danmaku.DanmakuCandidate
import com.api.danmaku.DanmakuEpisodeLink
import com.api.danmaku.DanmakuHttpClient
import com.api.danmaku.DanmakuHttpOptions
import com.api.danmaku.DanmakuPlatform
import com.api.danmaku.DanmakuRange
import com.api.danmaku.MAX_SEGMENTS_PER_EPISODE
import com.api.danmaku.RawDanmakuComment
import com.api.danmaku.encodeQueryComponent
import com.api.danmaku.extractEpisodeNumberFromTitle
import com.api.danmaku.parseColorInt
import com.api.danmaku.runPool
import org.json.JSONArray
import org.json.JSONObject

/** Core Tencent Video danmaku provider adapted from huangxd-/danmu_api/sources/tencent.js. */
class TencentSource(private val http: DanmakuHttpClient) : DanmakuSource {
    override val platform = DanmakuPlatform.TENCENT

    private data class EpisodeMeta(
        val vid: String,
        val title: String,
        val playTitle: String,
        val unionTitle: String,
        val subtitle: String,
    )

    override suspend fun search(keyword: String): List<DanmakuCandidate> {
        val payload = JSONObject().apply {
            put("version", "25071701")
            put("clientType", 1)
            put("filterValue", "")
            put("uuid", "0379274D-05A0-4EB6-A89C-878C9A460426")
            put("query", keyword)
            put("retry", 0)
            put("pagenum", 0)
            put("isPrefetch", true)
            put("pagesize", 20)
            put("queryFrom", 0)
            put("searchDatakey", "")
            put("transInfo", "")
            put("isneedQc", true)
            put("preQid", "")
            put("adClientInfo", "")
            put("extraInfo", JSONObject().apply {
                put("multi_terminal_pc", "1")
                put("themeType", "1")
                put("sugRelatedIds", "{}")
                put("appVersion", "")
            })
        }
        return try {
            val res = http.postJson(
                "https://pbaccess.video.qq.com/trpc.videosearch.mobile_search.MultiTerminalSearch/MbSearch?vplatform=2",
                payload.toString(),
                DanmakuHttpOptions(
                    timeoutMs = 6000,
                    headers = mapOf(
                        "Content-Type" to "application/json",
                        "Origin" to "https://v.qq.com",
                        "Referer" to "https://v.qq.com/x/search/?q=${encodeQueryComponent(keyword)}",
                        "Cookie" to "tvfe_boss_uuid=ee8f05103d59226f; pgv_pvid=3155633511; video_platform=2; ptag=v_qq_com; main_login=qq",
                    ),
                ),
            )
            val data = res.data ?: return emptyList()
            if (data.optInt("ret", -1) != 0) return emptyList()
            val root = data.optJSONObject("data") ?: return emptyList()
            var items: JSONArray? = null
            for (box in root.optJSONArray("areaBoxList").orEmpty()) {
                if (box?.optString("boxId") == "MainNeed") {
                    items = box.optJSONArray("itemList")
                    if (items != null) break
                }
            }
            if (items == null || items.length() == 0) {
                items = root.optJSONObject("normalList")?.optJSONArray("itemList")
            }
            val results = mutableListOf<DanmakuCandidate>()
            val seen = mutableSetOf<String>()
            for (i in 0 until (items?.length() ?: 0)) {
                val row = items?.optJSONObject(i) ?: continue
                val mediaId = row.optJSONObject("doc")?.optString("id").orEmpty()
                val info = row.optJSONObject("videoInfo") ?: continue
                if (mediaId.isEmpty() || seen.contains(mediaId)) continue
                val year = jsonNumber(info, "year")?.toInt() ?: 0
                if (year == 0 || info.optString("subTitle") == "全网搜" || info.optInt("playFlag") == 2) continue
                val title = info.optString("title").replace(Regex("</?em>"), "").trim()
                val typeName = info.optString("typeName")
                if (title.isEmpty() || typeName !in ALLOWED_TYPES || typeName.contains("短剧")) continue
                val allSites = info.optJSONArray("playSites").orEmpty() + info.optJSONArray("episodeSites").orEmpty()
                if (allSites.isNotEmpty() && allSites.none { it?.optString("enName") == "qq" }) continue
                if (typeName == "电影" && MOVIE_NOISE.any { title.contains(it) }) continue

                seen.add(mediaId)
                results.add(DanmakuCandidate(
                    id = "tencent:$mediaId",
                    platform = platform,
                    title = title,
                    year = year,
                    type = typeName,
                    episodeCount = if (typeName == "电影") 1 else jsonInt(info.optJSONObject("subjectDoc"), "videoNum").takeIf { it > 0 },
                    mediaId = mediaId,
                    aliases = extractAliases(info.optString("hintWords")).filter { it != title },
                ))
            }
            results
        } catch (_: Exception) {
            emptyList()
        }
    }

    override suspend fun episodes(candidate: DanmakuCandidate): List<DanmakuEpisodeLink> {
        val cid = candidate.mediaId
        val url = "https://pbaccess.video.qq.com/trpc.universal_backend_service.page_server_rpc.PageServer/GetPageData?video_appid=3000010&vversion_name=8.2.96&vversion_platform=2"
        val headers = mapOf(
            "Content-Type" to "application/json",
            "Origin" to "https://v.qq.com",
            "Referer" to "https://v.qq.com/x/cover/$cid.html",
            "User-Agent" to "Mozilla/5.0 (iPhone; CPU iPhone OS 16_6 like Mac OS X) AppleWebKit/537.36 (KHTML, like Gecko) Version/16.6 Mobile/15E148 Safari/604.1",
        )
        suspend fun fetchPage(context: String): JSONObject? {
            val payload = JSONObject().apply {
                put("has_cache", 1)
                put("page_params", JSONObject().apply {
                    put("req_from", "web_vsite")
                    put("page_id", "vsite_episode_list")
                    put("page_type", "detail_operation")
                    put("id_type", "1")
                    put("page_size", "")
                    put("cid", cid)
                    put("vid", "")
                    put("lid", "")
                    put("page_num", "")
                    put("page_context", context)
                    put("detail_page_type", "1")
                })
            }
            val data = http.postJson(url, payload.toString(), DanmakuHttpOptions(timeoutMs = 6000, headers = headers)).data
            return if (data?.optInt("ret", -1) == 0) data.optJSONObject("data") else null
        }

        fun extractFromModules(root: JSONObject?, target: MutableList<EpisodeMeta>, seen: MutableSet<String>) {
            for (mList in (root?.optJSONArray("module_list_datas")).orEmpty()) {
                for (mData in (mList?.optJSONArray("module_datas")).orEmpty()) {
                    for (item in (mData?.optJSONObject("item_data_lists")?.optJSONArray("item_datas")).orEmpty()) {
                        val p = item?.optJSONObject("item_params") ?: continue
                        val vid = p.optString("vid")
                        if (vid.isEmpty() || p.optString("is_trailer") == "1" || !seen.add(vid)) continue
                        target.add(EpisodeMeta(
                            vid = vid,
                            title = p.optString("title"),
                            playTitle = p.optString("play_title"),
                            unionTitle = p.optString("union_title").ifEmpty { p.optString("title") },
                            subtitle = p.optString("video_subtitle"),
                        ))
                    }
                }
            }
        }

        return try {
            val initial = fetchPage("cid=$cid&detail_page_type=1&req_from=web_vsite&req_from_second_type=&req_type=0")
                ?: return emptyList()
            var tabs: List<JSONObject> = emptyList()
            outer@ for (mList in initial.optJSONArray("module_list_datas").orEmpty()) {
                for (mData in (mList?.optJSONArray("module_datas")).orEmpty()) {
                    val rawTabs = mData?.optJSONObject("module_params")?.optString("tabs").orEmpty()
                    if (rawTabs.isEmpty()) continue
                    try {
                        val parsed = JSONArray(rawTabs)
                        if (parsed.length() > 0) {
                            tabs = (0 until parsed.length()).mapNotNull { parsed.optJSONObject(it) }
                            break@outer
                        }
                    } catch (_: Exception) { /* Ignore malformed tabs. */ }
                }
            }
            val collected = mutableListOf<EpisodeMeta>()
            val seen = mutableSetOf<String>()
            if (tabs.isEmpty()) {
                extractFromModules(initial, collected, seen)
            } else {
                val contexts = tabs.mapNotNull { it.optString("page_context").takeIf { s -> s.isNotEmpty() } }.take(12)
                val pages = runPool(contexts, 4) { ctx, _ -> fetchPage(ctx) }
                for (page in pages) extractFromModules(page, collected, seen)
            }
            collected.mapIndexed { idx, ep ->
                val title = buildEpisodeTitle(ep, idx + 1)
                DanmakuEpisodeLink(
                    number = extractEpisodeNumberFromTitle(title) ?: (idx + 1),
                    title = title,
                    url = "https://v.qq.com/x/cover/$cid/${ep.vid}.html",
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    override suspend fun comments(episodeUrl: String, range: DanmakuRange?): List<RawDanmakuComment> {
        val vid = extractTencentVid(episodeUrl)
        if (vid.isEmpty()) return emptyList()
        return try {
            val base = http.getJson(
                "https://dm.video.qq.com/barrage/base/${encodeQueryComponent(vid)}",
                DanmakuHttpOptions(timeoutMs = 6000),
            ).data
            val spanMs = jsonNumber(base, "segment_span")?.toLong()?.takeIf { it > 0 } ?: 30_000L
            val index = base?.optJSONObject("segment_index")
            val entries = mutableListOf<Pair<Int, JSONObject>>()
            if (index != null) {
                val keys = index.keys()
                var i = 0
                while (keys.hasNext()) {
                    val entry = index.optJSONObject(keys.next())
                    if (entry != null) {
                        val start = jsonNumber(entry, "segment_start")?.toLong() ?: (i * spanMs)
                        if (range == null || (start < range.endMs && start + spanMs > range.startMs)) {
                            entries.add(i to entry)
                        }
                    }
                    i++
                }
            }
            val chosen = entries.take(MAX_SEGMENTS_PER_EPISODE).mapNotNull { (_, entry) ->
                entry.optString("segment_name").takeIf { it.isNotEmpty() }
            }
            if (chosen.isEmpty()) return emptyList()
            val chunks = runPool(chosen, 6) { name, _ ->
                try {
                    val seg = http.getJson(
                        "https://dm.video.qq.com/barrage/segment/${encodeQueryComponent(vid)}/$name",
                        DanmakuHttpOptions(timeoutMs = 5000),
                    ).data
                    parseTencentBarrageList((seg?.optJSONArray("barrage_list")).orEmpty())
                } catch (_: Exception) {
                    emptyList()
                }
            }
            chunks.filterNotNull().flatten()
        } catch (_: Exception) {
            emptyList()
        }
    }

    companion object {
        private val ALLOWED_TYPES = setOf("电视剧", "动漫", "电影", "纪录片", "综艺", "综艺节目")
        private val MOVIE_NOISE = listOf("花絮", "彩蛋", "幕后", "独家", "解说", "特辑", "探班", "拍摄", "制作", "导演", "记录", "回顾", "盘点", "混剪", "解析", "抢先")

        fun extractTencentVid(input: String): String {
            Regex("[?&]vid=([^&#]+)").find(input)?.let { return it.groupValues[1] }
            val last = input.substringAfterLast('/', input)
            return last.substringBefore('.').substringBefore('?')
        }

        fun parseTencentBarrageList(list: List<JSONObject>): List<RawDanmakuComment> {
            val out = mutableListOf<RawDanmakuComment>()
            for (item in list) {
                val content = item.optString("content").trim()
                if (content.isEmpty()) continue
                val timeOffset = jsonNumber(item, "time_offset") ?: continue
                if (timeOffset < 0) continue
                var color = 0xFFFFFF
                var mode = 1
                val styleRaw = item.optString("content_style")
                if (styleRaw.isNotEmpty()) {
                    try {
                        val style = JSONObject(styleRaw)
                        val gradient = style.optJSONArray("gradient_colors")
                        if (gradient != null && gradient.length() > 0) {
                            color = parseColorInt(gradient.opt(0))
                        } else if (style.has("color")) {
                            val parsed = parseColorInt(style.opt("color"))
                            if (parsed != 0xFFFFFF) color = parsed
                        }
                        if (style.optInt("position") == 2) mode = 5
                        else if (style.optInt("position") == 3) mode = 4
                    } catch (_: Exception) { /* Keep defaults. */ }
                }
                out.add(RawDanmakuComment(
                    time = timeOffset / 1000.0,
                    mode = mode,
                    color = color,
                    text = content,
                    likes = item.optString("up_count").toIntOrNull() ?: 0,
                ))
            }
            return out
        }

        private fun extractAliases(hintWords: String): List<String> {
            if (hintWords.isEmpty()) return emptyList()
            val m = Regex("(?:又名|别名)\\s*[：:]\\s*(.+)$").find(hintWords) ?: return emptyList()
            return m.groupValues[1].split(Regex("[、,，/|]+"))
                .map { it.replace(Regex("</?em>"), "").trim() }
                .filter { it.isNotEmpty() }
        }

        private fun buildEpisodeTitle(ep: EpisodeMeta, fallbackIndex: Int): String {
            var base = ep.playTitle.trim()
            if (base.isEmpty() && ep.unionTitle.isNotEmpty()) {
                val m = Regex("^(.*?)_0*(\\d+)$").find(ep.unionTitle.trim())
                base = if (m != null) "${m.groupValues[1]} 第${m.groupValues[2]}集" else ep.unionTitle.trim()
            }
            if (base.isEmpty() && ep.title.isNotEmpty()) {
                val t = ep.title.trim()
                base = if (t.matches(Regex("^\\d+$"))) "第${t.toInt()}集" else t
            }
            if (base.isEmpty()) base = "第${fallbackIndex}集"
            base = base.replace(Regex("第0+(\\d+)([集话回期])"), "第${'$'}1${'$'}2")
            if (ep.subtitle.isNotEmpty() && !base.contains(ep.subtitle)) base = "$base ${ep.subtitle}"
            return base
        }
    }
}

internal fun JSONArray?.orEmpty(): List<JSONObject> {
    if (this == null) return emptyList()
    return (0 until length()).mapNotNull { optJSONObject(it) }
}
