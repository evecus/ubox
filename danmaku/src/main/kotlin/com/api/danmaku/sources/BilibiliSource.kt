package com.api.danmaku.sources

import com.api.danmaku.DanmakuCandidate
import com.api.danmaku.DanmakuEpisodeLink
import com.api.danmaku.DanmakuHttpClient
import com.api.danmaku.DanmakuHttpOptions
import com.api.danmaku.DanmakuPlatform
import com.api.danmaku.DanmakuRange
import com.api.danmaku.RawDanmakuComment
import com.api.danmaku.decodeHtmlEntities
import com.api.danmaku.encodeQueryComponent
import com.api.danmaku.extractEpisodeNumberFromTitle
import com.api.danmaku.md5Hex
import com.api.danmaku.parseBilibiliDanmakuBytes
import com.api.danmaku.runPool
import com.api.danmaku.segmentIndices
import org.json.JSONObject
import java.net.URI
import java.time.Instant
import java.time.ZoneId
import kotlin.math.ceil

/** Core Bilibili danmaku provider adapted from huangxd-/danmu_api/sources/bilibili.js. */
class BilibiliSource(private val http: DanmakuHttpClient) : DanmakuSource {
    override val platform = DanmakuPlatform.BILIBILI

    private var wbiKey: String? = null
    private var wbiExpiresAt: Long = 0L

    private suspend fun getWbiMixinKey(): String {
        val now = System.currentTimeMillis()
        wbiKey?.let { cached -> if (now < wbiExpiresAt) return cached }
        return try {
            val data = http.getJson(
                "https://api.bilibili.com/x/web-interface/nav",
                DanmakuHttpOptions(
                    timeoutMs = 5000,
                    headers = mapOf("Referer" to "https://www.bilibili.com/"),
                ),
            ).data
            val wbi = data?.optJSONObject("data")?.optJSONObject("wbi_img")
            val imgUrl = wbi?.optString("img_url").orEmpty()
            val subUrl = wbi?.optString("sub_url").orEmpty()
            val imgPart = imgUrl.substringBeforeLast('.').substringAfterLast('/')
            val subPart = subUrl.substringBeforeLast('.').substringAfterLast('/')
            val raw = imgPart + subPart
            if (raw.length >= 64) {
                val key = WBI_MIXIN_KEY_TABLE.map { raw.getOrNull(it) ?: ' ' }.joinToString("").take(32)
                wbiKey = key
                wbiExpiresAt = now + 3_600_000L
                key
            } else DEFAULT_WBI_MIXIN_KEY
        } catch (_: Exception) {
            DEFAULT_WBI_MIXIN_KEY
        }
    }

    override suspend fun search(keyword: String): List<DanmakuCandidate> {
        return try {
            val mixinKey = getWbiMixinKey()
            suspend fun searchType(type: String): List<JSONObject> {
                val qs = signWbiParams(mapOf("keyword" to keyword, "search_type" to type), mixinKey)
                val data = http.getJson(
                    "https://api.bilibili.com/x/web-interface/wbi/search/type?$qs",
                    DanmakuHttpOptions(
                        timeoutMs = 6000,
                        headers = mapOf("Referer" to "https://www.bilibili.com/"),
                    ),
                ).data ?: return emptyList()
                if (data.optInt("code", -1) != 0) return emptyList()
                return (data.optJSONObject("data")?.optJSONArray("result")).orEmpty()
            }
            val bangumi = searchType("media_bangumi")
            val ft = searchType("media_ft")
            val results = mutableListOf<DanmakuCandidate>()
            val seen = mutableSetOf<String>()
            for (item in bangumi + ft) {
                val seasonId = item.opt("season_id")?.toString().orEmpty()
                val bvid = item.optString("bvid")
                val mediaId = when {
                    seasonId.isNotEmpty() && seasonId != "null" -> "ss$seasonId"
                    bvid.isNotEmpty() -> "bv$bvid"
                    else -> ""
                }
                if (mediaId.isEmpty() || !seen.add(mediaId)) continue
                val title = decodeHtmlEntities(item.optString("title").replace(Regex("<[^>]+>"), ""))
                    .replace(":", "：").trim()
                if (title.isEmpty()) continue
                val orgTitle = decodeHtmlEntities(item.optString("org_title").replace(Regex("<[^>]+>"), "")).trim()
                val pubtime = jsonNumber(item, "pubtime")?.takeIf { it > 0 }
                val pubdate = jsonNumber(item, "pubdate")?.takeIf { it > 0 }
                val pubdateStr = item.optString("pubdate")
                val year = when {
                    pubtime != null -> Instant.ofEpochSecond(pubtime.toLong()).atZone(ZoneId.systemDefault()).year
                    pubdate != null -> Instant.ofEpochSecond(pubdate.toLong()).atZone(ZoneId.systemDefault()).year
                    pubdateStr.matches(Regex("^\\d{4}")) -> pubdateStr.take(4).toIntOrNull()
                    else -> null
                }
                val mediaType = mapBilibiliType(item.optString("season_type_name"))
                results.add(DanmakuCandidate(
                    id = "bilibili:$mediaId",
                    platform = platform,
                    title = title,
                    year = year,
                    type = mediaType,
                    episodeCount = if (mediaType == "电影") 1 else jsonNumber(item, "ep_size")?.toInt()?.takeIf { it > 0 },
                    mediaId = mediaId,
                    aliases = if (orgTitle.isNotEmpty() && orgTitle != title) listOf(orgTitle) else emptyList(),
                ))
            }
            results
        } catch (_: Exception) {
            emptyList()
        }
    }

    override suspend fun episodes(candidate: DanmakuCandidate): List<DanmakuEpisodeLink> {
        return try {
            val headers = mapOf("Referer" to "https://www.bilibili.com/")
            if (candidate.mediaId.startsWith("ss")) {
                val seasonId = candidate.mediaId.removePrefix("ss")
                val apis = listOf(
                    "https://api.bilibili.com/pgc/view/web/season?season_id=${encodeQueryComponent(seasonId)}",
                    "https://api.bilibili.com/pgc/web/season/section?season_id=${encodeQueryComponent(seasonId)}",
                )
                for (api in apis) {
                    val data = http.getJson(api, DanmakuHttpOptions(timeoutMs = 6000, headers = headers)).data
                    if (data?.optInt("code", -1) != 0) continue
                    val result = data.optJSONObject("result")
                    val raw = (result?.optJSONObject("main_section")?.optJSONArray("episodes")).orEmpty()
                        .ifEmpty { (result?.optJSONArray("episodes")).orEmpty() }
                    if (raw.isEmpty()) continue
                    return raw.filter { it.opt("id") != null && it.opt("cid") != null }.mapIndexed { idx, ep ->
                        val epTitle = ep.optString("title")
                        val defaultLabel = listOf(
                            if (epTitle.matches(Regex("^\\d+$"))) "第${epTitle}话" else epTitle.ifEmpty { "第${idx + 1}话" },
                            ep.optString("long_title"),
                        ).joinToString(" ").trim()
                        val label = ep.optString("show_title").ifEmpty { defaultLabel }
                        val durSec = (jsonNumber(ep, "duration") ?: 0.0).div(1000.0).let { ceil(it).toInt() }
                        val id = ep.opt("id")?.toString().orEmpty()
                        val cid = ep.opt("cid")?.toString().orEmpty()
                        val aid = ep.opt("aid")?.toString().orEmpty()
                        DanmakuEpisodeLink(
                            number = extractEpisodeNumberFromTitle(epTitle.ifEmpty { label }) ?: (idx + 1),
                            title = label,
                            url = "https://www.bilibili.com/bangumi/play/ep$id?cid=$cid&aid=$aid&dur=$durSec",
                        )
                    }
                }
                return emptyList()
            }
            if (candidate.mediaId.startsWith("bv")) {
                val bvid = candidate.mediaId.removePrefix("bv")
                val data = http.getJson(
                    "https://api.bilibili.com/x/web-interface/view?bvid=${encodeQueryComponent(bvid)}",
                    DanmakuHttpOptions(timeoutMs = 6000, headers = headers),
                ).data
                if (data?.optInt("code", -1) != 0) return emptyList()
                val inner = data.optJSONObject("data")
                val aid = inner?.opt("aid")?.toString().orEmpty()
                val pages = (inner?.optJSONArray("pages")).orEmpty()
                return pages.filter { it.opt("cid") != null }.mapIndexed { idx, p ->
                    val page = jsonNumber(p, "page")?.toInt() ?: (idx + 1)
                    val cid = p.opt("cid")?.toString().orEmpty()
                    val dur = jsonNumber(p, "duration")?.toInt() ?: 0
                    DanmakuEpisodeLink(
                        number = page,
                        title = p.optString("part").ifEmpty { "P$page" }.trim(),
                        url = "https://www.bilibili.com/video/$bvid?cid=$cid&aid=$aid&dur=$dur",
                    )
                }
            }
            emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    override suspend fun comments(episodeUrl: String, range: DanmakuRange?): List<RawDanmakuComment> {
        return try {
            val uri = URI.create(episodeUrl)
            var cid = queryParam(uri, "cid").orEmpty()
            var aid = queryParam(uri, "aid").orEmpty()
            var duration = queryParam(uri, "dur")?.toDoubleOrNull()?.takeIf { it.isFinite() } ?: 0.0

            if (cid.isEmpty() && episodeUrl.contains("/bangumi/play/ep")) {
                val epId = Regex("ep(\\d+)").find(episodeUrl)?.groupValues?.get(1)
                if (epId != null) {
                    val data = http.getJson(
                        "https://api.bilibili.com/pgc/view/web/season?ep_id=$epId",
                        DanmakuHttpOptions(timeoutMs = 5000),
                    ).data
                    val ep = (data?.optJSONObject("result")?.optJSONArray("episodes")).orEmpty()
                        .firstOrNull { it.opt("id")?.toString() == epId }
                    if (ep != null && ep.opt("cid") != null) {
                        cid = ep.opt("cid")?.toString().orEmpty()
                        aid = ep.opt("aid")?.toString().orEmpty()
                        duration = jsonNumber(ep, "duration")?.let { ceil(it / 1000.0) } ?: 0.0
                    }
                }
            }
            if (cid.isEmpty()) return emptyList()

            // seg.so uses one-based, six-minute protobuf segments.
            val count = if (duration > 0) ceil(duration / 360.0).toInt() else if (range != null) Int.MAX_VALUE else 12
            val segments = segmentIndices(count, 360_000L, range, 25)
            val out = mutableListOf<RawDanmakuComment>()
            val batchSize = 4
            var start = 0
            while (start < segments.size) {
                val indices = segments.subList(start, minOf(start + batchSize, segments.size)).map { it + 1 }
                val results = runPool(indices, batchSize) { segIndex, _ ->
                    val url = if (aid.isNotEmpty()) {
                        "https://api.bilibili.com/x/v2/dm/web/seg.so?type=1&oid=${encodeQueryComponent(cid)}&pid=${encodeQueryComponent(aid)}&segment_index=$segIndex"
                    } else {
                        "https://api.bilibili.com/x/v2/dm/web/seg.so?type=1&oid=${encodeQueryComponent(cid)}&segment_index=$segIndex"
                    }
                    try {
                        val res = http.request(url, DanmakuHttpOptions(timeoutMs = 5000, rawBinary = true))
                        if (res.status != 200 || res.body.isEmpty()) null
                        else parseBilibiliDanmakuBytes(res.body)
                    } catch (_: Exception) {
                        null
                    }
                }
                var hitEnd = false
                for (item in results) {
                    if (item != null) out.addAll(item)
                    else hitEnd = true
                }
                if (hitEnd) break
                start += batchSize
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    companion object {
        private const val DEFAULT_WBI_MIXIN_KEY = "dba4a5925b345b4598b7452c75070bca"
        private val WBI_MIXIN_KEY_TABLE = intArrayOf(
            46, 47, 18, 2, 53, 8, 23, 32, 15, 50, 10, 31, 58, 3, 45, 35, 27, 43, 5, 49,
            33, 9, 42, 19, 29, 28, 14, 39, 12, 38, 41, 13, 37, 48, 7, 16, 24, 55, 40,
            61, 26, 17, 0, 1, 60, 51, 30, 4, 22, 25, 54, 21, 56, 59, 6, 63, 57, 62, 11,
            36, 20, 34, 44, 52,
        )

        fun signWbiParams(params: Map<String, Any>, mixinKey: String): String {
            val signed = params.toMutableMap()
            signed["wts"] = (System.currentTimeMillis() / 1000L).toString()
            val query = signed.toSortedMap().map { (k, v) ->
                "${encodeQueryComponent(k)}=${encodeQueryComponent(v.toString())}"
            }.joinToString("&")
            return "$query&w_rid=${md5Hex(query + mixinKey)}"
        }

        private fun mapBilibiliType(raw: String): String {
            val lower = raw.lowercase()
            return when {
                lower.contains("电影") || lower.contains("movie") -> "电影"
                lower.contains("番剧") || lower.contains("国创") || lower.contains("动漫") || lower.contains("anime") -> "动漫"
                lower.contains("纪录片") || lower.contains("documentary") -> "纪录片"
                lower.contains("综艺") || lower.contains("variety") -> "综艺"
                else -> "电视剧"
            }
        }

        private fun queryParam(uri: URI, name: String): String? {
            val raw = uri.rawQuery ?: return null
            for (part in raw.split('&')) {
                val idx = part.indexOf('=')
                if (idx < 0) continue
                val key = java.net.URLDecoder.decode(part.substring(0, idx), Charsets.UTF_8.name())
                if (key == name) return java.net.URLDecoder.decode(part.substring(idx + 1), Charsets.UTF_8.name())
            }
            return null
        }
    }
}
