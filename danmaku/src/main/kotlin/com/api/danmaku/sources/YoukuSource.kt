package com.api.danmaku.sources

import com.api.danmaku.DanmakuCandidate
import com.api.danmaku.DanmakuEpisodeLink
import com.api.danmaku.DanmakuHttpClient
import com.api.danmaku.DanmakuHttpOptions
import com.api.danmaku.DanmakuPlatform
import com.api.danmaku.DanmakuRange
import com.api.danmaku.RawDanmakuComment
import com.api.danmaku.buildQueryString
import com.api.danmaku.extractEpisodeNumberFromTitle
import com.api.danmaku.md5Hex
import com.api.danmaku.parseColorInt
import com.api.danmaku.runPool
import com.api.danmaku.segmentIndices
import com.api.danmaku.utf8ToBase64
import org.json.JSONObject
import kotlin.math.ceil
import kotlin.random.Random

/** Core Youku danmaku provider adapted from huangxd-/danmu_api/sources/youku.js. */
class YoukuSource(private val http: DanmakuHttpClient) : DanmakuSource {
    override val platform = DanmakuPlatform.YOUKU

    override suspend fun search(keyword: String): List<DanmakuCandidate> {
        val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
        val url = "https://search.youku.com/api/search?" + buildQueryString(mapOf(
            "keyword" to keyword,
            "userAgent" to ua,
            "site" to 1,
            "categories" to 0,
            "ftype" to 0,
            "ob" to 0,
            "pg" to 1,
        ))
        return try {
            val data = http.getJson(url, DanmakuHttpOptions(
                timeoutMs = 6000,
                headers = mapOf("Referer" to "https://www.youku.com/"),
            )).data ?: return emptyList()
            val components = data.optJSONArray("pageComponentList") ?: return emptyList()
            val results = mutableListOf<DanmakuCandidate>()
            val seen = mutableSetOf<String>()
            for (i in 0 until components.length()) {
                val cd = components.optJSONObject(i)?.optJSONObject("commonData") ?: continue
                val showId = cd.optString("showId")
                val displayName = cd.optJSONObject("titleDTO")?.optString("displayName").orEmpty()
                if (showId.isEmpty() || displayName.isEmpty() || !seen.add(showId)) continue
                if (cd.optInt("isYouku") != 1 && cd.optInt("hasYouku") != 1) continue
                if (SKIP_KEYWORDS.any { displayName.contains(it) }) continue
                val title = displayName.replace(Regex("<[^>]+>"), "")
                    .replace(Regex("【.+?】"), "").trim().replace(":", "：")
                if (title.isEmpty()) continue
                val yearMatch = Regex("[12][890][0-9][0-9]").find(cd.optString("feature"))
                results.add(DanmakuCandidate(
                    id = "youku:$showId",
                    platform = platform,
                    title = title,
                    year = yearMatch?.value?.toIntOrNull(),
                    type = mapYoukuType(cd.optString("cats"), cd.optString("feature")),
                    episodeCount = jsonNumber(cd, "episodeTotal")?.toInt()?.takeIf { it > 0 },
                    mediaId = showId,
                ))
            }
            results
        } catch (_: Exception) {
            emptyList()
        }
    }

    override suspend fun episodes(candidate: DanmakuCandidate): List<DanmakuEpisodeLink> {
        suspend fun fetchPage(page: Int): JSONObject? {
            val url = "https://openapi.youku.com/v2/shows/videos.json?" + buildQueryString(mapOf(
                "client_id" to YOUKU_CLIENT_ID,
                "package" to "com.huawei.hwvplayer.youku",
                "ext" to "show",
                "show_id" to candidate.mediaId,
                "page" to page,
                "count" to 100,
            ))
            return try {
                http.getJson(url, DanmakuHttpOptions(timeoutMs = 6000)).data
            } catch (_: Exception) {
                null
            }
        }
        return try {
            val first = fetchPage(1) ?: return emptyList()
            val firstVideos = first.optJSONArray("videos") ?: return emptyList()
            val all = mutableListOf<JSONObject>()
            for (i in 0 until firstVideos.length()) firstVideos.optJSONObject(i)?.let { all.add(it) }
            val totalPages = minOf(4, ceil((jsonNumber(first, "total") ?: all.size.toDouble()) / 100.0).toInt())
            if (totalPages > 1) {
                val pages = (2..totalPages).toList()
                val rest = runPool(pages, 3) { p, _ -> fetchPage(p) }
                for (page in rest) {
                    val arr = page?.optJSONArray("videos") ?: continue
                    for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { all.add(it) }
                }
            }
            all.filter { it.optString("id").isNotEmpty() }.mapIndexed { idx, v ->
                val title = (v.optString("displayName").ifEmpty { v.optString("title") }.ifEmpty { "第${idx + 1}集" }).trim()
                val seqRaw = v.optString("seq")
                val seq = if (seqRaw.matches(Regex("^\\d+$"))) seqRaw.toIntOrNull() else null
                DanmakuEpisodeLink(
                    number = (seq?.takeIf { it > 0 }) ?: extractEpisodeNumberFromTitle(title) ?: (idx + 1),
                    title = title,
                    url = v.optString("link").ifEmpty { "https://v.youku.com/v_show/id_${v.optString("id")}.html" },
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    override suspend fun comments(episodeUrl: String, range: DanmakuRange?): List<RawDanmakuComment> {
        val videoId = extractYoukuVideoId(episodeUrl) ?: return emptyList()
        return try {
            val infoRes = http.getJson(
                "https://openapi.youku.com/v2/videos/show.json?" + buildQueryString(mapOf(
                    "client_id" to YOUKU_CLIENT_ID,
                    "video_id" to videoId,
                    "package" to "com.huawei.hwvplayer.youku",
                    "ext" to "show",
                )),
                DanmakuHttpOptions(timeoutMs = 5000, followRedirects = false),
            )
            val duration = (jsonNumber(infoRes.data, "duration") ?: 0.0).toInt()
            if (duration <= 0) return emptyList()

            val tkRes = http.request(
                "https://acs.youku.com/h5/mtop.com.youku.aplatform.weakget/1.0/?jsv=2.5.1&appKey=$YOUKU_APP_KEY",
                DanmakuHttpOptions(timeoutMs = 5000, followRedirects = false),
            )
            val cookieHeader = tkRes.headers["set-cookie"] ?: ""
            val tk = Regex("_m_h5_tk=([^;]+)").find(cookieHeader)?.groupValues?.get(1) ?: return emptyList()
            val tkEnc = Regex("_m_h5_tk_enc=([^;]+)").find(cookieHeader)?.groupValues?.get(1) ?: return emptyList()

            val cna = generateLocalCna()
            val step = 60
            val mats = segmentIndices(duration / step + 1, step * 1000L, range)
            val chunks = runPool(mats, 5) { mat, _ ->
                try {
                    val msg = JSONObject().apply {
                        put("ctime", System.currentTimeMillis())
                        put("ctype", 10004)
                        put("cver", "v1.0")
                        put("guid", cna)
                        put("mat", mat)
                        put("mcount", 1)
                        put("pid", 0)
                        put("sver", "3.1.0")
                        put("type", 1)
                        put("vid", videoId)
                    }
                    val msgBase64 = utf8ToBase64(msg.toString())
                    msg.put("msg", msgBase64)
                    msg.put("sign", md5Hex(msgBase64 + YOUKU_SALT))
                    val payloadStr = msg.toString()
                    val t = System.currentTimeMillis()
                    val sign = md5Hex(listOf(tk.take(32), t.toString(), YOUKU_APP_KEY, payloadStr).joinToString("&"))
                    val qs = buildQueryString(mapOf(
                        "jsv" to "2.5.6",
                        "appKey" to YOUKU_APP_KEY,
                        "t" to t,
                        "sign" to sign,
                        "api" to "mopen.youku.danmu.list",
                        "v" to "1.0",
                        "type" to "originaljson",
                        "dataType" to "jsonp",
                        "timeout" to "20000",
                        "jsonpIncPrefix" to "utility",
                    ))
                    val res = http.postJson(
                        "https://acs.youku.com/h5/mopen.youku.danmu.list/1.0/?$qs",
                        buildQueryString(mapOf("data" to payloadStr)),
                        DanmakuHttpOptions(
                            timeoutMs = 5000,
                            followRedirects = false,
                            headers = mapOf(
                                "Cookie" to "_m_h5_tk=$tk;_m_h5_tk_enc=$tkEnc;",
                                "Referer" to "https://v.youku.com",
                                "Content-Type" to "application/x-www-form-urlencoded",
                            ),
                        ),
                    )
                    val result = res.data?.optJSONObject("data")?.optString("result").orEmpty()
                    if (result.isEmpty()) return@runPool emptyList()
                    val inner = JSONObject(result)
                    if (inner.optString("code") == "-1") return@runPool emptyList()
                    parseYoukuDanmakuList((inner.optJSONObject("data")?.optJSONArray("result")).orEmpty())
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
        private val SKIP_KEYWORDS = listOf("中配版", "抢先看", "非正片", "解读", "揭秘", "赏析", "《")
        private const val YOUKU_SALT = "MkmC9SoIw6xCkSKHhJ7b5D2r51kBiREr"
        private const val YOUKU_APP_KEY = "24679788"
        private const val YOUKU_CLIENT_ID = "53e6cc67237fc59a"
        private const val CNA_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"

        private fun generateLocalCna(): String =
            (0 until 24).map { CNA_CHARS[Random.nextInt(CNA_CHARS.length)] }.joinToString("")

        private fun mapYoukuType(cats: String, feature: String): String {
            val combined = "$cats $feature".lowercase()
            return when {
                combined.contains("动漫") || combined.contains("anime") -> "动漫"
                combined.contains("电影") || combined.contains("movie") -> "电影"
                combined.contains("综艺") || combined.contains("variety") -> "综艺"
                else -> "电视剧"
            }
        }

        fun extractYoukuVideoId(url: String): String? {
            Regex("[?&]vid=([^&#]+)").find(url)?.let { return it.groupValues[1] }
            return Regex("id_([^.?#/]+)").find(url)?.groupValues?.get(1)
        }

        fun parseYoukuDanmakuList(list: List<JSONObject>): List<RawDanmakuComment> {
            val out = mutableListOf<RawDanmakuComment>()
            for (item in list) {
                val content = item.optString("content").trim()
                if (content.isEmpty()) continue
                val playat = jsonNumber(item, "playat") ?: continue
                val time = playat / 1000.0
                if (time < 0) continue
                var color = 0xFFFFFF
                var mode = 1
                val propRaw = item.optString("propertis")
                if (propRaw.isNotEmpty()) {
                    try {
                        val prop = JSONObject(propRaw)
                        if (prop.has("color")) color = parseColorInt(prop.opt("color"))
                        if (prop.optInt("pos") == 1) mode = 5
                        else if (prop.optInt("pos") == 2) mode = 4
                    } catch (_: Exception) { /* Keep defaults. */ }
                }
                val likes = (item.optJSONObject("extFields")?.let { jsonNumber(it, "voteUp") } ?: 0.0).toInt()
                out.add(RawDanmakuComment(time, mode, color, content, likes))
            }
            return out
        }
    }
}
