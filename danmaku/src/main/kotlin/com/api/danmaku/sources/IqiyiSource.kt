package com.api.danmaku.sources

import com.api.danmaku.DanmakuCandidate
import com.api.danmaku.DanmakuEpisodeLink
import com.api.danmaku.DanmakuHttpClient
import com.api.danmaku.DanmakuHttpOptions
import com.api.danmaku.DanmakuPlatform
import com.api.danmaku.DanmakuRange
import com.api.danmaku.RawDanmakuComment
import com.api.danmaku.buildQueryString
import com.api.danmaku.decodeHtmlEntities
import com.api.danmaku.decompressBrotli
import com.api.danmaku.encodeQueryComponent
import com.api.danmaku.extractEpisodeNumberFromTitle
import com.api.danmaku.md5Hex
import com.api.danmaku.parseIqiyiDecompressedPayload
import com.api.danmaku.runPool
import com.api.danmaku.segmentIndices
import org.json.JSONObject
import kotlin.math.ceil

/** Core iQiyi danmaku provider adapted from huangxd-/danmu_api/sources/iqiyi.js. */
class IqiyiSource(private val http: DanmakuHttpClient) : DanmakuSource {
    override val platform = DanmakuPlatform.IQIYI

    override suspend fun search(keyword: String): List<DanmakuCandidate> {
        val params = mapOf(
            "key" to keyword,
            "current_page" to "1",
            "mode" to "1",
            "source" to "input",
            "suggest" to "",
            "pcv" to "13.074.22699",
            "version" to "13.074.22699",
            "pageNum" to "1",
            "pageSize" to "20",
            "pu" to "",
            "u" to "f6440fc5d919dca1aea12b6aff56e1c7",
            "scale" to "200",
            "token" to "",
            "userVip" to "0",
            "conduit" to "",
            "vipType" to "-1",
            "os" to "",
            "osShortName" to "win10",
            "dataType" to "",
            "appMode" to "",
            "ad" to JSONObject().apply {
                put("lm", 3); put("azd", 1000000000951L); put("azt", 733); put("position", "feed")
            }.toString(),
            "adExt" to JSONObject().apply { put("r", "2.1.5-ares6-pure") }.toString(),
        )
        return try {
            val data = http.getJson(
                "https://mesh.if.iqiyi.com/portal/lw/search/homePageV3?${buildQueryString(params)}",
                DanmakuHttpOptions(
                    timeoutMs = 6000,
                    headers = mapOf("Origin" to "https://www.iqiyi.com", "Referer" to "https://www.iqiyi.com/"),
                ),
            ).data ?: return emptyList()
            if (data.optString("code") == "-1") return emptyList()
            val templates = data.optJSONObject("data")?.optJSONArray("templates") ?: return emptyList()
            val results = mutableListOf<DanmakuCandidate>()
            val seen = mutableSetOf<String>()
            for (i in 0 until templates.length()) {
                val tpl = templates.optJSONObject(i) ?: continue
                val template = tpl.optInt("template")
                val albums: List<JSONObject> = when {
                    template == 112 -> tpl.optJSONArray("intentAlbumInfos").orEmpty()
                    template in setOf(101, 102, 103) -> listOfNotNull(tpl.optJSONObject("albumInfo"))
                    else -> emptyList()
                }
                for (album in albums) {
                    val rawTitle = album.optString("title")
                    if (rawTitle.isEmpty() || album.optString("btnText") == "外站付费播放") continue
                    val mediaType = mapIqiyiChannel(album.optString("channel")) ?: continue
                    val title = rawTitle.replace(Regex("<[^>]+>"), "").replace(":", "：").trim()
                    val yearObj = album.optJSONObject("year")
                    val yearStr = yearObj?.optString("value").orEmpty()
                        .ifEmpty { yearObj?.optString("name").orEmpty() }
                        .ifEmpty { album.optString("superscript") }
                    val year = if (yearStr.matches(Regex("^\\d{4}$"))) yearStr.toIntOrNull() else null

                    if (mediaType == "电影") {
                        val qipuId = album.optString("qipuId").ifEmpty { album.optString("playQipuId") }
                        if (qipuId.isEmpty() || !seen.add("movie_$qipuId")) continue
                        results.add(DanmakuCandidate(
                            id = "iqiyi:movie_$qipuId",
                            platform = platform,
                            title = title,
                            year = year,
                            type = mediaType,
                            episodeCount = 1,
                            mediaId = "movie_$qipuId",
                        ))
                    } else {
                        val m = Regex("v_(\\w+?)\\.html").find(album.optString("pageUrl"))
                        val linkId = m?.groupValues?.get(1) ?: continue
                        if (!seen.add(linkId)) continue
                        val videoCount = album.optJSONArray("videos")?.length()?.takeIf { it > 0 }
                        val extra = mutableMapOf<String, String>()
                        album.opt("playQipuId")?.toString()?.let { extra["playQipuId"] = it }
                        album.opt("qipuId")?.toString()?.let { extra["qipuId"] = it }
                        results.add(DanmakuCandidate(
                            id = "iqiyi:$linkId",
                            platform = platform,
                            title = title,
                            year = year,
                            type = mediaType,
                            episodeCount = videoCount,
                            mediaId = linkId,
                            extra = extra,
                        ))
                    }
                }
            }
            results
        } catch (_: Exception) {
            emptyList()
        }
    }

    override suspend fun episodes(candidate: DanmakuCandidate): List<DanmakuEpisodeLink> {
        return try {
            if (candidate.mediaId.startsWith("movie_")) {
                val qipuId = candidate.mediaId.removePrefix("movie_")
                return listOf(DanmakuEpisodeLink(1, "正片", "https://www.iqiyi.com/v_$qipuId.html"))
            }

            suspend fun fetchEpisodesByEntityId(entityId: String): List<DanmakuEpisodeLink> {
                val params = linkedMapOf(
                    "entity_id" to entityId,
                    "device_id" to "qd5fwuaj4hunxxdgzwkcqmefeb3ww5hx",
                    "auth_cookie" to "",
                    "user_id" to "0",
                    "vip_type" to "-1",
                    "vip_status" to "0",
                    "conduit_id" to "",
                    "pcv" to "13.082.22866",
                    "app_version" to "13.082.22866",
                    "ext" to "",
                    "app_mode" to "standard",
                    "scale" to "100",
                    "timestamp" to System.currentTimeMillis().toString(),
                    "src" to "pca_tvg",
                    "os" to "",
                    "ad_ext" to "{\"r\":\"2.2.0-ares6-pure\"}",
                )
                params["sign"] = createIqiyiSign(params)
                val data = http.getJson(
                    "https://www.iqiyi.com/prelw/tvg/v2/lw/base_info?${buildQueryString(params)}",
                    DanmakuHttpOptions(timeoutMs = 6000, headers = mapOf("Referer" to "https://www.iqiyi.com/")),
                ).data ?: return emptyList()
                if (data.optInt("status_code", -1) != 0) return emptyList()
                val blocks = (data.optJSONObject("data")?.optJSONObject("template")
                    ?.optJSONArray("tabs")?.optJSONObject(0)?.optJSONArray("blocks")).orEmpty()
                val out = mutableListOf<DanmakuEpisodeLink>()
                val seen = mutableSetOf<String>()

                fun pushEpisode(ep: JSONObject) {
                    if (jsonNumber(ep, "content_type")?.toInt() != 1) return
                    val playUrl = ep.optString("play_url")
                    val numericId = Regex("tvid=(\\d+)").find(playUrl)?.groupValues?.get(1)
                        ?: ep.optString("qipu_id").takeIf { it.matches(Regex("^\\d+$")) }
                    val pageUrl = ep.optString("page_url")
                    val id = numericId ?: Regex("v_(\\w+)").find(pageUrl)?.groupValues?.get(1) ?: return
                    if (!seen.add(id)) return
                    val title = ep.optString("short_display_name").ifEmpty { ep.optString("title") }
                    val orderNum = jsonNumber(ep, "album_order")?.toInt()
                    val num = orderNum?.takeIf { it > 0 } ?: extractEpisodeNumberFromTitle(title)
                    out.add(DanmakuEpisodeLink(
                        number = num,
                        title = title.ifEmpty { if (num != null) "第${num}集" else "第${out.size + 1}集" },
                        url = if (numericId != null) "https://www.iqiyi.com/v_$numericId.html" else pageUrl,
                    ))
                }

                for (block in blocks) {
                    val bkType = block.optString("bk_type")
                    val blockData = block.optJSONObject("data")?.optJSONArray("data") ?: continue
                    if (bkType == "video_list" && block.optString("tag").contains("episodes")) {
                        for (i in 0 until blockData.length()) {
                            val group = blockData.optJSONObject(i) ?: continue
                            for (vg in group.optJSONArray("videos").orEmpty()) {
                                for (ep in vg.optJSONArray("data").orEmpty()) pushEpisode(ep)
                            }
                        }
                    } else if (bkType == "album_episodes") {
                        for (i in 0 until blockData.length()) {
                            val videos = blockData.optJSONObject(i)?.opt("videos")
                            if (videos !is JSONObject) continue
                            val paged = videos.optJSONObject("feature_paged") ?: continue
                            val keys = paged.keys()
                            while (keys.hasNext()) {
                                val arr = paged.optJSONArray(keys.next()) ?: continue
                                for (j in 0 until arr.length()) arr.optJSONObject(j)?.let { pushEpisode(it) }
                            }
                        }
                    }
                }
                return out
            }

            val extra = candidate.extra
            val tried = mutableSetOf<String>()
            for (id in listOfNotNull(extra["playQipuId"], candidate.mediaId, extra["qipuId"])) {
                val entityId = decodeIqiyiTvid(id) ?: continue
                if (!tried.add(entityId)) continue
                val episodes = try { fetchEpisodesByEntityId(entityId) } catch (_: Exception) { emptyList() }
                if (episodes.isNotEmpty()) return episodes
            }
            emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    override suspend fun comments(episodeUrl: String, range: DanmakuRange?): List<RawDanmakuComment> {
        val idMatch = Regex("v_(\\w+)").find(episodeUrl) ?: return emptyList()
        val originalId = idMatch.groupValues[1]
        return try {
            var tvid = decodeIqiyiTvid(originalId) ?: originalId
            suspend fun fetchInfo(id: String): JSONObject? {
                return try {
                    http.getJson(
                        "https://pcw-api.iqiyi.com/video/video/baseinfo/${encodeQueryComponent(id)}",
                        DanmakuHttpOptions(timeoutMs = 5000),
                    ).data?.optJSONObject("data")
                } catch (_: Exception) {
                    null
                }
            }
            var info = fetchInfo(tvid)
            var duration = jsonNumber(info, "durationSec")?.toInt() ?: 0
            if (duration == 0 && originalId != tvid && originalId.matches(Regex("^\\d+$"))) {
                info = fetchInfo(originalId)
                duration = jsonNumber(info, "durationSec")?.toInt() ?: 0
                if (duration > 0) tvid = originalId
            }
            if (duration == 0 || info?.optBoolean("displayBarrage", true) == false) return emptyList()

            val segmentDuration = 60
            val pages = segmentIndices(ceil(duration / segmentDuration.toDouble()).toInt(), segmentDuration * 1000L, range)
            val urls = pages.map { buildIqiyiSegmentUrl(tvid, it + 1, segmentDuration) }
            val chunks = runPool(urls, 6) { url, _ ->
                try {
                    val res = http.request(url, DanmakuHttpOptions(
                        timeoutMs = 5000,
                        rawBinary = true,
                        decompressBrotli = true,
                        headers = mapOf("Accept-Encoding" to "br", "Content-Type" to "application/octet-stream"),
                    ))
                    if (res.status != 200 || res.body.isEmpty()) emptyList()
                    else parseIqiyiDecompressedPayload(res.body)
                } catch (_: Exception) {
                    emptyList()
                }
            }
            chunks.filterNotNull().flatten()
        } catch (_: Exception) {
            emptyList()
        }
    }

    private suspend fun decodeIqiyiTvid(rawId: String): String? {
        if (rawId.matches(Regex("^\\d+$"))) return rawId
        return try {
            val data = http.getJson(
                "https://pcw-api.iq.com/api/decode/${encodeQueryComponent(rawId)}?platformId=3&modeCode=intl&langCode=sg",
                DanmakuHttpOptions(timeoutMs = 5000),
            ).data?.opt("data")?.toString().orEmpty()
            if (data.matches(Regex("^\\d+$"))) data else null
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private const val IQIYI_SECRET = "howcuteitis"

        fun createIqiyiSign(params: Map<String, String>): String {
            val sorted = params.filterKeys { it != "sign" }.toSortedMap()
                .map { (k, v) -> "$k=${v}" }.joinToString("&")
            return md5Hex("$sorted&secret_key=$IQIYI_SECRET").uppercase()
        }

        private fun mapIqiyiChannel(channel: String): String? = when {
            channel.contains("电影") -> "电影"
            channel.contains("动漫") -> "动漫"
            channel.contains("综艺") -> "综艺"
            channel.contains("纪录片") -> "纪录片"
            channel.contains("电视剧") -> "电视剧"
            else -> null
        }

        fun buildIqiyiSegmentUrl(tvid: String, pageNo: Int, segmentDuration: Int = 60): String {
            val padded = "0000$tvid"
            val bulletPath = "${padded.substring(padded.length - 4, padded.length - 2)}/${padded.substring(padded.length - 2)}"
            val sign = md5Hex("${tvid}_${segmentDuration}_${pageNo}cbzuw1259a").takeLast(8)
            return "https://cmts.iqiyi.com/bullet/$bulletPath/${tvid}_${segmentDuration}_${pageNo}_${sign}.br"
        }

        fun parseIqiyiSegmentBuffer(compressed: ByteArray): List<RawDanmakuComment> =
            parseIqiyiDecompressedPayload(decompressBrotli(compressed))
    }
}
