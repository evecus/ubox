package com.api.danmaku.sources

import com.api.danmaku.DanmakuCandidate
import com.api.danmaku.DanmakuEpisodeLink
import com.api.danmaku.DanmakuHttpClient
import com.api.danmaku.DanmakuHttpOptions
import com.api.danmaku.DanmakuPlatform
import com.api.danmaku.DanmakuRange
import com.api.danmaku.RawDanmakuComment
import com.api.danmaku.buildQueryString
import com.api.danmaku.encodeQueryComponent
import com.api.danmaku.extractEpisodeNumberFromTitle
import com.api.danmaku.md5Hex
import com.api.danmaku.rgbToInt
import com.api.danmaku.runPool
import com.api.danmaku.segmentIndices
import com.api.danmaku.timeToSeconds
import org.json.JSONObject
import kotlin.math.ceil

/** Core MangoTV danmaku provider adapted from huangxd-/danmu_api/sources/mango.js. */
class MangoSource(private val http: DanmakuHttpClient) : DanmakuSource {
    override val platform = DanmakuPlatform.MANGO

    override suspend fun search(keyword: String): List<DanmakuCandidate> {
        val deviceId = md5Hex("panda-danmaku-mango-${System.currentTimeMillis() / 3_600_000L}")
        val seqId = md5Hex("$deviceId.${System.currentTimeMillis()}")
        val url = "https://mobileso.bz.mgtv.com/aphone/search/rebirth/v2?q=${encodeQueryComponent(keyword)}" +
            "&_support=10100001&device=23127PN0CC&osVersion=16&appVersion=9.3.3&did=$deviceId" +
            "&mac=$deviceId&seqId=$seqId&ticket=&userId=0&osType=android&type=10&abroad=0"
        return try {
            val data = http.getJson(url, DanmakuHttpOptions(
                timeoutMs = 6000,
                headers = mapOf("User-Agent" to "Dalvik/2.1.0 (Linux; U; Android 16; 23127PN0CC Build/AP1A.240505.003)"),
            )).data
            val contents = data?.optJSONObject("data")?.optJSONArray("contents") ?: return emptyList()
            val results = mutableListOf<DanmakuCandidate>()
            val seen = mutableSetOf<String>()
            for (i in 0 until contents.length()) {
                val block = contents.optJSONObject(i) ?: continue
                if (block.optString("type") != "mediaRebirthV2") continue
                val items = block.optJSONArray("data") ?: continue
                for (j in 0 until items.length()) {
                    val item = items.optJSONObject(j) ?: continue
                    val source = item.optString("source")
                    if (source.isNotEmpty() && source != "imgo") continue
                    val clipId = item.opt("clipId") ?: continue
                    val mediaId = clipId.toString()
                    if (!seen.add(mediaId)) continue
                    val title = item.optString("title").replace(Regex("<[^>]+>"), "")
                        .replace(":", "：").trim()
                    if (title.isEmpty()) continue
                    val descArray = item.optJSONArray("desc")
                    val descText = if (descArray != null) (descArray.optString(0)) else item.optString("desc")
                    val yearMatch = Regex("[12][890][0-9][0-9]").find(descText)
                    val typeStr = descText.split('/').firstOrNull()?.replace("类型:", "")?.trim() ?: ""
                    results.add(DanmakuCandidate(
                        id = "mango:$mediaId",
                        platform = platform,
                        title = title,
                        year = yearMatch?.value?.toIntOrNull(),
                        type = mapMangoType(typeStr),
                        episodeCount = jsonNumber(item, "videoCount")?.toInt()?.takeIf { it > 0 },
                        mediaId = mediaId,
                    ))
                }
            }
            results
        } catch (_: Exception) {
            emptyList()
        }
    }

    override suspend fun episodes(candidate: DanmakuCandidate): List<DanmakuEpisodeLink> {
        suspend fun fetchMonth(month: String): JSONObject? {
            val url = "https://pcweb.api.mgtv.com/variety/showlist?" + buildQueryString(mapOf(
                "allowedRC" to 1,
                "collection_id" to candidate.mediaId,
                "month" to month,
                "page" to 1,
                "_support" to "10000000",
            ))
            return try {
                http.getJson(url, DanmakuHttpOptions(
                    timeoutMs = 6000,
                    headers = mapOf("Referer" to "https://www.mgtv.com/"),
                )).data?.optJSONObject("data")
            } catch (_: Exception) {
                null
            }
        }

        return try {
            val first = fetchMonth("") ?: return emptyList()
            val firstList = first.optJSONArray("list") ?: return emptyList()
            if (firstList.length() == 0) return emptyList()

            if (candidate.type == "电影") {
                val main = (0 until firstList.length()).mapNotNull { firstList.optJSONObject(it) }
                    .firstOrNull { it.optString("isIntact") == "1" }
                    ?: (0 until firstList.length()).mapNotNull { firstList.optJSONObject(it) }
                        .firstOrNull { it.optString("isnew") != "2" }
                    ?: firstList.optJSONObject(0)
                val videoId = main?.opt("video_id")?.toString().orEmpty()
                if (videoId.isEmpty()) return emptyList()
                return listOf(DanmakuEpisodeLink(
                    number = 1,
                    title = main.optString("t3").ifEmpty { main.optString("t1") }.ifEmpty { "正片" },
                    url = "https://www.mgtv.com/b/${candidate.mediaId}/$videoId.html",
                ))
            }

            val all = mutableListOf<JSONObject>()
            fun matchesCollection(ep: JSONObject): Boolean {
                val src = ep.opt("src_clip_id")?.toString().orEmpty()
                return src.isEmpty() || src == candidate.mediaId
            }
            for (i in 0 until firstList.length()) {
                firstList.optJSONObject(i)?.takeIf(::matchesCollection)?.let { all.add(it) }
            }
            val months = (first.optJSONArray("tab_m").orEmpty().drop(1).take(5))
                .mapNotNull { it.optString("m").takeIf { s -> s.isNotEmpty() } }
            if (months.isNotEmpty()) {
                val rest = runPool(months, 3) { m, _ -> fetchMonth(m) }
                for (page in rest) {
                    val list = page?.optJSONArray("list") ?: continue
                    for (i in 0 until list.length()) {
                        list.optJSONObject(i)?.takeIf(::matchesCollection)?.let { all.add(it) }
                    }
                }
            }
            val seen = mutableSetOf<String>()
            val filtered = mutableListOf<DanmakuEpisodeLink>()
            for (ep in all) {
                val vid = ep.opt("video_id")?.toString().orEmpty()
                if (vid.isEmpty() || !seen.add(vid) || ep.optString("isnew") == "2") continue
                val fullTitle = "${ep.optString("t2")} ${ep.optString("t1")}".trim()
                if (MANGO_BLACKLIST.containsMatchIn(fullTitle)) continue
                val number = extractEpisodeNumberFromTitle(fullTitle) ?: (filtered.size + 1)
                filtered.add(DanmakuEpisodeLink(
                    number = number,
                    title = fullTitle.ifEmpty { "第${filtered.size + 1}集" },
                    url = "https://www.mgtv.com/b/${candidate.mediaId}/$vid.html",
                ))
            }
            filtered
        } catch (_: Exception) {
            emptyList()
        }
    }

    override suspend fun comments(episodeUrl: String, range: DanmakuRange?): List<RawDanmakuComment> {
        val m = Regex("/b/(\\d+)/(\\d+)\\.html").find(episodeUrl) ?: return emptyList()
        val cid = m.groupValues[1]
        val vid = m.groupValues[2]
        return try {
            val infoRes = http.getJson(
                "https://pcweb.api.mgtv.com/video/info?cid=$cid&vid=$vid",
                DanmakuHttpOptions(timeoutMs = 5000),
            )
            val duration = timeToSeconds(infoRes.data?.optJSONObject("data")?.optJSONObject("info")?.optString("time").orEmpty())
            if (duration <= 0) return emptyList()

            val ctlRes = http.getJson(
                "https://galaxy.bz.mgtv.com/getctlbarrage?version=8.1.39&abroad=0&uuid=&os=10.15.7&platform=0&mac=&vid=$vid&pid=&cid=$cid&ticket=",
                DanmakuHttpOptions(timeoutMs = 5000),
            )
            val segments = segmentIndices(ceil(duration / 60.0).toInt(), 60_000L, range)
            val ctlData = ctlRes.data?.optJSONObject("data")
            val cdnHost = ctlData?.optString("cdn_list")?.split(',')?.firstOrNull()?.trim().orEmpty()
            val cdnVersion = ctlData?.optString("cdn_version")?.trim().orEmpty()
            val urls = segments.map { i ->
                if (cdnHost.isNotEmpty() && cdnVersion.isNotEmpty()) {
                    "https://$cdnHost/$cdnVersion/$i.json"
                } else {
                    "https://galaxy.bz.mgtv.com/rdbarrage?vid=$vid&cid=$cid&time=${i * 60_000L}"
                }
            }
            val chunks = runPool(urls, 6) { url, _ ->
                try {
                    val res = http.getJson(url, DanmakuHttpOptions(timeoutMs = 5000))
                    parseMangoItems((res.data?.optJSONObject("data")?.optJSONArray("items")).orEmpty())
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
        private val MANGO_BLACKLIST = Regex(
            "(抢先(看|版)|加更(版)?|花絮|预告|特辑|(特别|惊喜|纳凉)?企划|彩蛋|专访|幕后(花絮)?|直播|纯享|未播|衍生|番外|会员(专享|加长)|片花|精华|看点|速看|解读|reaction|超前营业|超前(vlog)?|陪看(记)?|影评)",
            RegexOption.IGNORE_CASE,
        )

        private fun mapMangoType(raw: String): String {
            val lower = raw.lowercase()
            return when {
                lower.contains("电影") || lower.contains("movie") -> "电影"
                lower.contains("动漫") || lower.contains("动画") || lower.contains("anime") -> "动漫"
                lower.contains("综艺") || lower.contains("真人秀") || lower.contains("variety") -> "综艺"
                lower.contains("纪录片") || lower.contains("documentary") -> "纪录片"
                else -> "电视剧"
            }
        }

        private fun transformMangoColor(v2Color: JSONObject?): Int {
            if (v2Color == null) return 0xFFFFFF
            val left = rgbToInt(v2Color.optJSONObject("color_left"))
            val right = rgbToInt(v2Color.optJSONObject("color_right"))
            if (left < 0 && right < 0) return 0xFFFFFF
            if (left < 0) return right
            if (right < 0) return left
            val r = (((left shr 16) and 0xFF) + ((right shr 16) and 0xFF)) shr 1
            val g = (((left shr 8) and 0xFF) + ((right shr 8) and 0xFF)) shr 1
            val b = ((left and 0xFF) + (right and 0xFF)) shr 1
            return (r shl 16) or (g shl 8) or b
        }

        fun parseMangoItems(items: List<JSONObject>): List<RawDanmakuComment> {
            val out = mutableListOf<RawDanmakuComment>()
            for (item in items) {
                val text = item.optString("content").trim()
                val time = (jsonNumber(item, "time") ?: continue) / 1000.0
                if (text.isEmpty() || time < 0) continue
                val mode = when (item.optInt("v2_position")) {
                    1 -> 5
                    2 -> 4
                    else -> 1
                }
                out.add(RawDanmakuComment(
                    time = time,
                    mode = mode,
                    color = transformMangoColor(item.optJSONObject("v2_color")),
                    text = text,
                    likes = jsonNumber(item, "v2_up_count")?.toInt() ?: 0,
                ))
            }
            return out
        }
    }
}
