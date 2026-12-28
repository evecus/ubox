package com.me.ubox.danmaku

import com.api.danmaku.DanmakuCandidate
import com.api.danmaku.DanmakuComment
import com.api.danmaku.DanmakuEpisodeLink
import com.api.danmaku.DanmakuFetchRequest
import com.api.danmaku.DanmakuService
import com.api.danmaku.MediaType
import com.api.danmaku.scoreCandidate
import com.me.ubox.data.ConfigStore
import com.mobile.js.Trans
import com.me.ubox.data.Http
import com.me.ubox.data.JsonUtil
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** 云搜候选弹幕结果 (对照 Flutter 版 DanmuSearchResult). */
class DanmuSearchResult(
    val name: String,
    val url: String,
    /** true = 内置来源的条目; false = 自定义接口直接返回的弹幕地址. */
    val builtIn: Boolean = false,
    /** 内置弹幕库候选 ID; 非空时由 :danmaku 库直接抓取弹幕, [url] 可为空. */
    val candidateId: String? = null,
    /** 内置弹幕库抓取时使用的片名 / 集数信息. */
    val title: String = "",
    val episode: Int = 1,
    val episodeTitle: String = "",
    /** 内置弹幕库的具体分集链接; 非空时直接抓取该集弹幕. */
    val episodeUrl: String = "",
)

/**
 * 云搜结果包装: 区分"成功(可能为空列表)"与"失败", 便于弹窗给出准确提示
 * (对齐 UBox DanmakuApi.SearchListCallback 的 onSuccess/onError).
 */
class DanmuSearchListResult private constructor(
    val results: List<DanmuSearchResult>,
    /** 失败原因; 空串表示成功. */
    val error: String,
) {
    val isError: Boolean get() = error.isNotEmpty()

    companion object {
        fun ok(results: List<DanmuSearchResult>) = DanmuSearchListResult(results, "")

        fun error(error: String) = DanmuSearchListResult(emptyList(), error)
    }
}

/**
 * 弹幕搜索 API (移植自 UBox DanmakuApi, 对照 Flutter 版 danmaku_api.dart):
 *   - 内置弹幕库 (:danmaku / com.api.danmaku): 腾讯/爱奇艺/优酷/芒果/B站五平台候选搜索、
 *     分集匹配与弹幕抓取, 结果转成 bilibili XML 交给原加载/渲染链路;
 *   - 自定义接口: 支持 {name}/{episode} 占位 GET, 或 POST name/episode 表单,
 *     也兼容旧的 echo-danmaku 服务地址 (search/episodes → comment JSON → XML);
 *   - 云搜 (searchList): 返回候选列表供用户手动选择.
 */
object DanmakuApi {

    /** 内置弹幕库标识: 不再依赖外部 HTTP 弹幕服务. */
    const val BUILTIN_API = "builtin:com.api.danmaku"

    private const val LIBRARY_REQUEST_KEY = "ubox"
    private val builtinService = DanmakuService()

    /** 与 UBox BUILTIN_MAX_RETRY / 1500ms * (retry + 1) 对齐. */
    private const val MAX_RETRY = 2
    private const val RETRY_BASE_DELAY_MS = 1500L
    private const val COMMENT_MAX_RETRY = 3
    private const val COMMENT_RETRY_DELAY_MS = 2000L

    /** 集数查询模式: 先带数字, 再不带. */
    private const val QUERY_NUMBER = 0
    private const val QUERY_EMPTY = 1

    /** 取消标记: 每次搜索前自增, 回调里比对以丢弃过期响应. */
    @Volatile
    private var searchSeq = 0

    fun cancel() {
        searchSeq++
        builtinService.cancel(LIBRARY_REQUEST_KEY)
    }

    /** 是否具备弹幕搜索条件 (对齐 UBox DanmakuApi.canSearch). */
    fun canSearch(): Boolean = DanmuSettings.open && getApiUrl().trim().isNotEmpty()

    /** 当前生效的弹幕来源: 自定义 > 配置里的 danmaku 字段 > 内置弹幕库. */
    fun getApiUrl(): String {
        if (!DanmuSettings.useDefaultApi) {
            val custom = DanmuSettings.customApi.trim()
            if (custom.isNotEmpty()) return custom
            val fromConfig = ConfigStore.danmakuApi.value.trim()
            if (fromConfig.isNotEmpty()) return fromConfig
        }
        return BUILTIN_API
    }

    private fun isBuiltinLibrary(url: String): Boolean = url.trim() == BUILTIN_API

    /** 设置页展示用: 未自定义时为空. */
    fun getDisplayApiUrl(): String {
        if (DanmuSettings.useDefaultApi) return ""
        val custom = DanmuSettings.customApi.trim()
        if (custom.isNotEmpty()) return custom
        return ConfigStore.danmakuApi.value.trim()
    }

    private fun hasPlaceholder(url: String): Boolean =
        url.contains("{name}") || url.contains("{episode}")

    private fun isDanmakuSearchApi(url: String): Boolean {
        var u = url.trim()
        while (u.endsWith("/")) u = u.substring(0, u.length - 1)
        return u.endsWith("/danmaku")
    }

    private fun normalizeBaseUrl(url: String): String {
        var u = url.trim()
        while (u.endsWith("/")) u = u.substring(0, u.length - 1)
        return u
    }

    private fun encode(text: String): String =
        java.net.URLEncoder.encode(text, "UTF-8")

    /** 自动搜索弹幕: 返回弹幕内容 (bilibili XML 或可下载地址), 失败返回 null. */
    suspend fun search(name: String, episode: String): String? {
        val apiUrl = getApiUrl()
        if (apiUrl.trim().isEmpty()) return null
        val seq = ++searchSeq
        return try {
            if (isBuiltinLibrary(apiUrl)) {
                return searchBuiltinLibrary(name, episode, seq)
            }
            if (hasPlaceholder(apiUrl)) {
                val url = apiUrl
                    .replace("{name}", encode(name))
                    .replace("{episode}", encode(episode))
                val body = getString(url) ?: return null
                if (seq != searchSeq) return null
                val found = parseUrl(body)
                return found.ifEmpty { null }
            }
            if (isDanmakuSearchApi(apiUrl)) {
                // 自定义检索接口: POST name/episode, 响应里取 url.
                val body = postForm(apiUrl, mapOf("name" to name, "episode" to episode)) ?: return null
                if (seq != searchSeq) return null
                val found = parseUrl(body)
                return found.ifEmpty { null }
            }
            searchBuiltin(apiUrl, name, episode, seq)
        } catch (_: Exception) {
            null
        }
    }

    // ---------------- 内置弹幕库 (:danmaku / com.api.danmaku) ----------------

    /** 由内置弹幕库自动搜索候选、匹配分集并抓取弹幕, 转成 bilibili XML 交给既有加载链路. */
    private suspend fun searchBuiltinLibrary(rawName: String, rawEpisode: String, seq: Int): String? {
        val (title, year) = cleanSearchTitle(rawName)
        if (title.isEmpty()) return null
        val episode = Trans.t2s(rawEpisode).trim()
        val result = builtinService.fetch(buildLibraryRequest(title, year, rawName, episode))
        if (seq != searchSeq) return null
        return commentsToXml(result.comments).ifEmpty { null }
    }

    /**
     * 云搜展开作品下的全部分集: 先按片名搜索多平台候选作品, 再并发拉取每个作品的分集列表,
     * 产出「平台 · 片名 · 第N集」集级条目 (对齐原网络弹幕 API 的 search/episodes 粒度).
     */
    private suspend fun searchListBuiltinLibrary(rawName: String, rawEpisode: String): DanmuSearchListResult {
        val (title, year) = cleanSearchTitle(rawName)
        if (title.isEmpty()) return DanmuSearchListResult.ok(emptyList())
        val type = guessMediaType(title, Trans.t2s(rawEpisode))
        val candidates = builtinService.searchCandidates(title, type = type)
        val ranked = candidates.mapNotNull { cand ->
            val score = scoreCandidate(cand, title, emptyList(), year, type, null)
            if (score < 0) null else score to cand
        }.sortedWith(
            compareByDescending<Pair<Int, DanmakuCandidate>> { it.first }
                .thenBy { it.second.platform.ordinal }
        ).map { it.second }

        val seen = HashSet<String>()
        val topCandidates = ranked.filter { seen.add(it.id) }.take(3)
        val results = coroutineScope {
            topCandidates.map { cand ->
                async {
                    val links = try {
                        withTimeout(8000) { builtinService.getEpisodes(cand) }
                    } catch (_: Exception) {
                        emptyList()
                    }
                    val prefix = buildString {
                        append(cand.platform.label)
                        append(" · ")
                        append(cand.title)
                        cand.year?.let { append(" ($it)") }
                    }
                    // 分集列表为空时至少保留作品本身 (电影/单集特殊情形).
                    val effective = links.ifEmpty { listOf(DanmakuEpisodeLink(1, "", "")) }
                    effective.mapIndexed { idx, link ->
                        val epNo = link.number ?: (idx + 1)
                        val epTitle = link.title.ifEmpty { "第${epNo}集" }
                        DanmuSearchResult(
                            name = "$prefix · $epTitle",
                            url = "",
                            builtIn = true,
                            candidateId = cand.id,
                            title = title,
                            episode = epNo,
                            episodeTitle = epTitle,
                            episodeUrl = link.url,
                        )
                    }
                }
            }.awaitAll().flatten()
        }
        return DanmuSearchListResult.ok(results)
    }

    private fun buildLibraryRequest(
        title: String,
        year: Int?,
        rawName: String,
        episode: String,
        candidateId: String? = null,
    ): DanmakuFetchRequest = DanmakuFetchRequest(
        title = title,
        episode = extractNumber(episode).takeIf { it > 0 } ?: 1,
        year = year,
        type = guessMediaType(title, episode),
        episodeTitle = episode,
        keyword = cleanSearchTitle(rawName).first.ifEmpty { title },
        candidateId = candidateId,
        requestKey = LIBRARY_REQUEST_KEY,
    )

    /** 从片名中剥离年份与集数后缀, 保留季名, 供库按片名匹配候选. */
    private fun cleanSearchTitle(raw: String): Pair<String, Int?> {
        var name = Trans.t2s(raw).trim()
        val year = Regex("(?:^|\\s)((?:19|20)\\d{2})(?:\\s|$)").find(name)
            ?.groupValues?.get(1)?.toIntOrNull()
        if (year != null) name = name.replace(Regex("(?:^|\\s)${year}(?:\\s|$)"), " ")
        name = name.replace(
            Regex("(?:第\\s*0*\\d+\\s*[集话回期]|\\bEP\\s*0*\\d+\\b|\\bE\\s*0*\\d+\\b)\\s*$", RegexOption.IGNORE_CASE),
            "",
        )
        return name.trim().trim(' ', '-', '_', '·') to year
    }

    private fun guessMediaType(title: String, episode: String): MediaType? = when {
        title.contains("综艺") || episode.contains("综艺") -> MediaType.VARIETY
        title.contains("动画") || title.contains("动漫") || title.contains("番剧") -> MediaType.ANIME
        title.contains("纪录") -> MediaType.DOC
        title.contains("电影") -> MediaType.MOVIE
        episode.contains("第") && episode.contains("集") -> MediaType.TV
        else -> null
    }

    /** 内置库的结构化弹幕 → bilibili XML (mode/color 与 DanmakuFlameMaster 一致). */
    private fun commentsToXml(comments: List<DanmakuComment>): String {
        if (comments.isEmpty()) return ""
        return buildString(comments.size * 64 + 8) {
            append("<i>")
            for (c in comments) {
                append("<d p=\"")
                append(String.format(Locale.US, "%.3f", c.time))
                append(',')
                append(c.mode)
                append(",25,")
                append(c.color and 0x00FFFFFF)
                append("\">")
                append(escapeXml(c.text))
                append("</d>")
            }
            append("</i>")
        }
    }

    /** 内置 echo-danmaku 全流程. */
    private suspend fun searchBuiltin(apiUrl: String, rawName: String, rawEpisode: String, seq: Int): String? {
        val base = normalizeBaseUrl(apiUrl)
        // 对照原版 searchBuiltin: 片名与集名先过 Trans.t2s. 注意 Trans 与原版一致, 只在系统区域为 TW 时才
        // 真正转换, 其它区域是原样返回 (所以对大陆设备是空操作, 这里只是保持与原版行为一致).
        val name = Trans.t2s(rawName)
        val episode = Trans.t2s(rawEpisode)

        // 1) search/episodes: 先带集数数字查; 未命中再用不带集数的全量结果查一次.
        var queryMode = QUERY_NUMBER
        while (true) {
            val epQuery = episodeQuery(episode, queryMode)
            val url = "$base/api/v2/search/episodes?anime=${encode(name)}" +
                if (epQuery.isEmpty()) "" else "&episode=${encode(epQuery)}"
            val body = try {
                getWithRetry(url)
            } catch (_: Exception) {
                null
            }
            if (seq != searchSeq) return null
            if (body != null) {
                val match = findEpisodeFromSearchEpisodes(body, episode)
                if (match != null && match.id.isNotEmpty()) {
                    return loadBuiltinComment(base, match.id, seq)
                }
                // 返回的是电影但没匹配上: 不再回落到 search/anime.
                if (isSearchEpisodesMovieResult(body)) return null
            }
            val next = nextQueryMode(episode, queryMode)
            if (next < 0) break
            queryMode = next
        }

        // 2) 兜底: search/anime → bangumi
        try {
            val body = getWithRetry("$base/api/v2/search/anime?keyword=${encode(name)}")
            if (seq != searchSeq) return null
            val animeId = findAnimeId(body)
            if (animeId.isEmpty()) return null
            val bangumi = getWithRetry("$base/api/v2/bangumi/$animeId")
            if (seq != searchSeq) return null
            val match = findEpisode(bangumi, episode)
            if (match != null && match.id.isNotEmpty()) {
                return loadBuiltinComment(base, match.id, seq)
            }
        } catch (_: Exception) {
        }
        return null
    }

    /** 带重试的 comment 拉取 (对齐 UBox loadBuiltinComment 的重试路径). */
    private suspend fun loadBuiltinComment(base: String, episodeId: String, seq: Int): String? {
        return try {
            val body = getCommentWithRetry("$base/api/v2/comment/$episodeId?format=json")
            if (seq != searchSeq) return null
            val xml = commentJsonToXml(body)
            xml.ifEmpty { null }
        } catch (_: Exception) {
            null
        }
    }

    /** 云搜: 返回候选弹幕列表. */
    suspend fun searchList(name: String, episode: String): DanmuSearchListResult {
        val apiUrl = getApiUrl()
        if (apiUrl.trim().isEmpty()) {
            return DanmuSearchListResult.error("弹幕搜索接口为空")
        }
        return try {
            if (isBuiltinLibrary(apiUrl)) {
                return searchListBuiltinLibrary(name, episode)
            }
            if (!hasPlaceholder(apiUrl) && !isDanmakuSearchApi(apiUrl)) {
                val base = normalizeBaseUrl(apiUrl)
                val body = getWithRetry("$base/api/v2/search/episodes?anime=${encode(Trans.t2s(name))}")
                return DanmuSearchListResult.ok(parseBuiltinSearchList(body, base))
            }
            val body: String = if (hasPlaceholder(apiUrl)) {
                val url = apiUrl
                    .replace("{name}", encode(name))
                    .replace("{episode}", encode(episode))
                // 网络失败按 Dart 语义走异常分支 (HttpException) → error 结果,
                // 不能静默当成"搜索成功但无结果".
                getString(url) ?: throw httpError()
            } else {
                postForm(apiUrl, mapOf("name" to name, "episode" to episode)) ?: throw httpError()
            }
            DanmuSearchListResult.ok(parseSearchList(body))
        } catch (e: Exception) {
            DanmuSearchListResult.error(errorMessage(e))
        }
    }

    /** [loadSearchResult] 的结果: [source] 非空 = 成功; 否则 [error] 是给用户看的中文原因. */
    class LoadOutcome(val source: String, val error: String = "")

    /** 加载云搜中用户选中的条目: 内置库候选按 candidateId 抓取, 旧内置条目取 comment JSON, 自定义条目即地址. */
    suspend fun loadSearchResult(result: DanmuSearchResult): LoadOutcome {
        if (result.candidateId != null) {
            return try {
                val (title, year) = cleanSearchTitle(result.title.ifEmpty { result.name })
                val epTitle = result.episodeTitle.ifEmpty { "第${result.episode}集" }
                val req = buildLibraryRequest(title, year, result.title.ifEmpty { result.name }, epTitle)
                    .copy(
                        episode = result.episode,
                        episodeTitle = epTitle,
                        candidateId = result.candidateId,
                        episodeUrl = result.episodeUrl.ifEmpty { null },
                    )
                val xml = commentsToXml(builtinService.fetch(req).comments)
                if (xml.isEmpty()) LoadOutcome("", "该弹幕源没有可用弹幕") else LoadOutcome(xml)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                LoadOutcome("", loadErrorText(e))
            }
        }
        if (result.url.trim().isEmpty()) return LoadOutcome("", "弹幕地址为空")
        if (!result.builtIn) return LoadOutcome(result.url)
        return try {
            val xml = commentJsonToXml(getCommentWithRetry(result.url))
            if (xml.isEmpty()) LoadOutcome("", "弹幕服务器返回的弹幕为空") else LoadOutcome(xml)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            LoadOutcome("", loadErrorText(e))
        }
    }

    /** 弹幕下载失败原因 -> 简短中文. */
    private fun loadErrorText(e: Exception): String {
        if (e is Http.HttpFailure) {
            return when {
                e.code == 0 -> "弹幕服务器返回空内容"
                e.code == 404 -> "弹幕不存在 (404)"
                e.code in 500..599 -> "弹幕服务器出错 (${e.code}), 请稍后重试"
                else -> "弹幕服务器返回异常 (${e.code})"
            }
        }
        if (e is java.io.InterruptedIOException) return "下载弹幕超时, 网络较慢, 请稍后重试"
        return "弹幕下载失败: " + com.me.ubox.ui.ErrorText.of(e, "网络异常")
    }

    // ---------------- HTTP ----------------

    /** 网络失败 / HTTP 非 2xx 都按可重试错误处理, 退避 1.5s * (retry + 1), 最多 2 次.
     *  重试耗尽后原样抛出原始异常 (对照 Dart `rethrow`), 不包装成统一文案. */
    private suspend fun getWithRetry(url: String): String {
        var retry = 0
        while (true) {
            try {
                return getString(url) ?: throw httpError()
            } catch (e: Exception) {
                if (retry >= MAX_RETRY) throw e
                delay(RETRY_BASE_DELAY_MS * (retry + 1))
                retry++
            }
        }
    }

    /**
     * 弹幕正文 (几 MB) 专用: 长超时 + 更多重试, 退避 2s * (n+1).
     * 线路差时单次下载可能中途超时, 多给几次机会; 异常原样抛出, 由调用方翻译成具体原因.
     */
    private suspend fun getCommentWithRetry(url: String): String {
        var retry = 0
        while (true) {
            try {
                return Http.getTextLongOrThrow(url)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // 4xx (除 408/429) 重试没有意义, 直接失败.
                val code = (e as? Http.HttpFailure)?.code ?: 0
                val fatal = code in 400..499 && code != 408 && code != 429
                if (fatal || retry >= COMMENT_MAX_RETRY) throw e
                delay(COMMENT_RETRY_DELAY_MS * (retry + 1))
                retry++
            }
        }
    }

    /** Http.getText/postForm 失败返回 null (网络错误/非 2xx/空 body), 对齐 Dart 的 HttpException 抛出. */
    private fun httpError(): Exception = IllegalStateException("HTTP error")

    private suspend fun getString(url: String): String? = Http.getText(url)

    private suspend fun postForm(url: String, fields: Map<String, String>): String? =
        Http.postForm(url, fields)

    private fun errorMessage(e: Any?): String {
        // 异常类名 / 英文信息不给用户看, 统一中文.
        val t = e as? Throwable
        return com.me.ubox.ui.ErrorText.of(t, "弹幕搜索失败")
    }

    // ---------------- 响应解析 ----------------

    /** 从响应体解析弹幕地址: JSON 数组/对象取 url 字段, 或纯文本地址. */
    private fun parseUrl(body: String): String {
        val text = body.trim()
        if (text.isEmpty()) return ""
        if (text.startsWith("[")) {
            return try {
                val array = JSONArray(text)
                for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val url = (JsonUtil.optStringOrNull(item, "url") ?: "").trim()
                if (url.isNotEmpty()) return url
                }
                ""
            } catch (_: Exception) {
                ""
            }
        }
        if (text.startsWith("{")) {
            return try {
                val obj = JSONObject(text)
                (JsonUtil.optStringOrNull(obj, "url") ?: "").trim()
            } catch (_: Exception) {
                ""
            }
        }
        if (text.startsWith("http") || text.startsWith("file")) return text
        return ""
    }

    private fun parseSearchList(body: String): List<DanmuSearchResult> {
        val results = mutableListOf<DanmuSearchResult>()
        val text = body.trim()
        if (text.isEmpty()) return results
        try {
            if (text.startsWith("[")) {
                appendSearchResults(results, JSONArray(text))
                return results
            }
            if (!text.startsWith("{")) return results
            val obj = JSONObject(text)
            var items = obj.opt("data") ?: obj.opt("list") ?: obj.opt("results")
            if (items is JSONArray) {
                appendSearchResults(results, items)
                return results
            }
            val url = (JsonUtil.optStringOrNull(obj, "url") ?: "").trim()
            if (url.isNotEmpty()) {
                val name = (JsonUtil.optStringOrNull(obj, "name")
                    ?: JsonUtil.optStringOrNull(obj, "title") ?: "")
                results.add(DanmuSearchResult(name, url))
            }
        } catch (_: Exception) {
        }
        return results
    }

    private fun appendSearchResults(results: MutableList<DanmuSearchResult>, items: JSONArray) {
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val url = (JsonUtil.optStringOrNull(item, "url") ?: "").trim()
            if (url.isEmpty()) continue
            val name = firstString(
                item,
                listOf("name", "title", "episode", "vod_name"),
            )
            results.add(DanmuSearchResult(name, url))
        }
    }

    private fun parseBuiltinSearchList(body: String, base: String): List<DanmuSearchResult> {
        val results = mutableListOf<DanmuSearchResult>()
        if (body.trim().isEmpty()) return results
        try {
            val obj = JSONObject(body)
            appendBuiltinResults(results, base, obj, "")
            val bangumi = obj.opt("bangumi")
            if (bangumi is JSONObject) {
                appendBuiltinResults(
                    results, base, bangumi,
                    firstString(bangumi, listOf("animeTitle", "title", "name")),
                )
            }
            // 与 UBox 一致: animes / anime / data 三个键都遍历一遍.
            for (key in listOf("animes", "anime", "data")) {
                appendBuiltinAnimeResults(results, base, obj.opt(key))
            }
        } catch (_: Exception) {
        }
        return results
    }

    private fun appendBuiltinAnimeResults(results: MutableList<DanmuSearchResult>, base: String, animes: Any?) {
        if (animes !is JSONArray) return
        for (i in 0 until animes.length()) {
            val anime = animes.optJSONObject(i) ?: continue
            val animeName = firstString(anime, listOf("animeTitle", "title", "name"))
            appendBuiltinResults(results, base, anime, animeName)
            val bangumi = anime.opt("bangumi")
            if (bangumi is JSONObject) {
                appendBuiltinResults(results, base, bangumi, animeName)
            }
        }
    }

    private fun appendBuiltinResults(
        results: MutableList<DanmuSearchResult>,
        base: String,
        obj: JSONObject,
        animeName: String,
    ) {
        val episodes = obj.opt("episodes")
        if (episodes !is JSONArray) return
        for (i in 0 until episodes.length()) {
            val ep = episodes.optJSONObject(i) ?: continue
            val id = firstString(ep, listOf("episodeId", "id"))
            if (id.isEmpty()) continue
            val epName = firstString(ep, listOf("episodeTitle", "title", "name"))
            var name = if (animeName.isEmpty()) epName else "$animeName $epName"
            if (name.trim().isEmpty()) name = id
            results.add(DanmuSearchResult(name, "$base/api/v2/comment/$id?format=json", builtIn = true))
        }
    }

    private fun findAnimeId(body: String): String {
        return try {
            val obj = JSONObject(body)
            var array = obj.opt("animes") ?: obj.opt("anime") ?: obj.opt("data")
            if (array is JSONArray && array.length() > 0) {
                val item = array.optJSONObject(0)
                if (item != null) {
                    return firstString(item, listOf("animeId", "id"))
                }
            }
            ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun findEpisodeFromSearchEpisodes(body: String, episode: String): EpisodeMatch? {
        findEpisode(body, episode, allowMovieFallback = false)?.let { return it }
        return findMovieFallback(body, episode)
    }

    /** search/episodes 返回的是电影类型时, 说明片名命中了电影库; 若这一轮没匹配上, 不应再回落 search/anime. */
    private fun isSearchEpisodesMovieResult(body: String): Boolean {
        return try {
            val obj = JSONObject(body)
            val animes = obj.opt("animes") ?: obj.opt("anime") ?: obj.opt("data")
            if (animes !is JSONArray) return false
            for (i in 0 until animes.length()) {
                val anime = animes.optJSONObject(i)
                if (anime != null && isMovieType(anime) && anime.has("episodes")) return true
            }
            false
        } catch (_: Exception) {
            false
        }
    }

    private fun findEpisode(body: String, episode: String, allowMovieFallback: Boolean = true): EpisodeMatch? {
        return try {
            val obj = JSONObject(body)
            val episodeList = findEpisodeList(obj) ?: return null
            if (episodeList.episodes.isEmpty()) return null
            val targetNumber = extractNumber(episode)
            var first: EpisodeMatch? = null
            var firstMandarin: EpisodeMatch? = null
            for (item in episodeList.episodes) {
                val id = firstString(item, listOf("episodeId", "id"))
                if (id.isEmpty()) continue
                val title = firstString(item, listOf("episodeTitle", "title", "name"))
                val number = parseEpisodeNumber(firstString(item, listOf("episodeNumber", "number", "sort")))
                val match = EpisodeMatch(id, title, number)
                if (first == null) first = match
                if (firstMandarin == null && isMandarinTitle(title)) firstMandarin = match
                if (episode.isNotEmpty() && title.isNotEmpty() && title.contains(episode)) return match
                if (targetNumber > 0 && number == targetNumber) return match
                if (targetNumber > 0 && extractNumber(title) == targetNumber) return match
            }
            if (episode.isEmpty()) return first
            // 对照原版: 只有"电影"列表才回落到 国语/第一条; 电视剧集数没匹配上就是没匹配上,
            // 回落成第一集会把别的集数的弹幕装进来 (张冠李戴).
            if (allowMovieFallback && episodeList.isMovie) firstMandarin ?: first else null
        } catch (_: Exception) {
            null
        }
    }

    private fun findEpisodeList(obj: JSONObject): EpisodeList? {
        val episodes = obj.opt("episodes")
        if (episodes is JSONArray) {
            return EpisodeList(episodes.toMapList(), isMovieType(obj))
        }
        val bangumi = obj.opt("bangumi")
        if (bangumi is JSONObject) {
            val eps = bangumi.opt("episodes")
            if (eps is JSONArray) {
                return EpisodeList(eps.toMapList(), isMovieType(bangumi))
            }
        }
        val animes = obj.opt("animes") ?: obj.opt("anime") ?: obj.opt("data")
        if (animes is JSONArray) {
            for (i in 0 until animes.length()) {
                val anime = animes.optJSONObject(i) ?: continue
                val eps = anime.opt("episodes")
                if (eps is JSONArray && eps.length() > 0) {
                    return EpisodeList(eps.toMapList(), isMovieType(anime))
                }
            }
        }
        return null
    }

    private fun JSONArray.toMapList(): List<JSONObject> {
        val out = mutableListOf<JSONObject>()
        for (i in 0 until length()) {
            (opt(i) as? JSONObject)?.let { out.add(it) }
        }
        return out
    }

    private fun findMovieFallback(body: String, episode: String): EpisodeMatch? {
        return try {
            val obj = JSONObject(body)
            val animes = obj.opt("animes") ?: obj.opt("anime") ?: obj.opt("data")
            if (animes !is JSONArray) return null
            val preferCantonese = episode.contains("粤语")
            var firstMovie: EpisodeMatch? = null
            for (i in 0 until animes.length()) {
                val anime = animes.optJSONObject(i) ?: continue
                if (!isMovieType(anime)) continue
                val episodes = anime.opt("episodes")
                if (episodes !is JSONArray) continue
                for (j in 0 until episodes.length()) {
                    val ep = episodes.optJSONObject(j) ?: continue
                    val id = firstString(ep, listOf("episodeId", "id"))
                    if (id.isEmpty()) continue
                    val title = firstString(ep, listOf("episodeTitle", "title", "name"))
                    val match = EpisodeMatch(
                        id, title,
                        parseEpisodeNumber(firstString(ep, listOf("episodeNumber", "number", "sort"))),
                    )
                    if (firstMovie == null) firstMovie = match
                    val preferred = if (preferCantonese) title.contains("粤语") else isMandarinTitle(title)
                    if (preferred) return match
                }
            }
            firstMovie
        } catch (_: Exception) {
            null
        }
    }

    private fun isMovieType(obj: JSONObject): Boolean {
        val type = JsonUtil.optStringOrNull(obj, "type") ?: JsonUtil.optStringOrNull(obj, "typeDescription")
        if (type == "电影") return true
        val bangumi = obj.opt("bangumi")
        if (bangumi is JSONObject && JsonUtil.optStringOrNull(bangumi, "type") == "电影") return true
        val animes = obj.opt("animes") ?: obj.opt("anime") ?: obj.opt("data")
        if (animes is JSONArray) {
            for (i in 0 until animes.length()) {
                val anime = animes.optJSONObject(i)
                if (anime != null && JsonUtil.optStringOrNull(anime, "type") == "电影") return true
            }
        }
        return false
    }

    private fun isMandarinTitle(title: String): Boolean =
        title.isNotEmpty() && (title.contains("国语") || title.contains("普通话"))

    /** 集数查询值: QUERY_NUMBER → 取文本里的数字; QUERY_EMPTY → 空 (不带 episode 参数). */
    private fun episodeQuery(episode: String, queryMode: Int): String {
        if (queryMode == QUERY_EMPTY) return ""
        val number = extractNumber(episode)
        return if (number > 0) "$number" else ""
    }

    private fun nextQueryMode(episode: String, queryMode: Int): Int {
        if (queryMode == QUERY_NUMBER && episodeQuery(episode, QUERY_NUMBER).isNotEmpty()) {
            return QUERY_EMPTY
        }
        return -1
    }

    private fun parseEpisodeNumber(value: String): Int {
        if (value.isEmpty()) return -1
        val parsed = value.toDoubleOrNull()
        if (parsed != null) return parsed.toInt()
        return extractNumber(value)
    }

    private fun extractNumber(text: String): Int {
        val digits = text.filter { it.isDigit() }
        if (digits.isEmpty()) return -1
        return digits.toIntOrNull() ?: -1
    }

    private fun firstString(obj: JSONObject, keys: List<String>): String {
        for (key in keys) {
            val value = JsonUtil.optStringOrNull(obj, key) ?: ""
            if (value.isNotEmpty()) return value
        }
        return ""
    }

    // ---------------- comment JSON → bilibili XML ----------------

    /** 将内置接口的 comment JSON ({comments: [{p, m}]}) 转为 bilibili XML. */
    fun commentJsonToXml(body: String): String {
        if (body.trim().isEmpty()) return ""
        return try {
            val obj = JSONObject(body)
            var comments = obj.opt("comments") ?: obj.opt("data")
            if (comments !is JSONArray || comments.length() == 0) return ""
            val sb = StringBuilder("<i>")
            for (i in 0 until comments.length()) {
                val item = comments.optJSONObject(i) ?: continue
                var param = JsonUtil.optStringOrNull(item, "p") ?: ""
                var text = JsonUtil.optStringOrNull(item, "m") ?: ""
                if (text.isEmpty()) text = JsonUtil.optStringOrNull(item, "text") ?: ""
                if (param.isEmpty() || text.isEmpty()) continue
                sb.append("<d p=\"${escapeXml(normalizeDanmakuParam(param))}\">${escapeXml(text)}</d>")
            }
            sb.append("</i>")
            sb.toString()
        } catch (_: Exception) {
            ""
        }
    }

    /** 兼容部分接口把 color 放在 size 位 (或 color 非法) 的情况. */
    private fun normalizeDanmakuParam(param: String): String {
        val values = param.split(',')
        if (values.size < 4) return param
        val time = values[0]
        val type = values[1]
        var size = values[2]
        var color = values[3]
        if (isColorValue(size)) {
            color = size
            size = "25"
        } else if (!isColorValue(color)) {
            color = "16777215"
        }
        return "$time,$type,$size,${normalizeColor(color)}"
    }

    private fun isColorValue(value: String): Boolean {
        val text = value.trim()
        if (text.isEmpty()) return false
        if (text.startsWith("#")) return true
        if (text.startsWith("0x") || text.startsWith("0X")) return true
        val color = text.toIntOrNull() ?: return false
        return color >= 0 && color <= 0x00FFFFFF
    }

    private fun normalizeColor(color: String): String {
        if (color.isEmpty()) return "16777215"
        val text = color.trim()
        return try {
            when {
                text.startsWith("#") -> Integer.parseInt(text.substring(1), 16).toString()
                text.startsWith("0x") || text.startsWith("0X") ->
                    Integer.parseInt(text.substring(2), 16).toString()
                else -> text
            }
        } catch (_: Exception) {
            text
        }
    }

    private fun escapeXml(text: String): String {
        if (text.isEmpty()) return ""
        return text
            .replace("&", "&amp;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")
            .replace(">", "&gt;")
            .replace("<", "&lt;")
    }
}

private class EpisodeMatch(
    val id: String,
    val title: String,
    val number: Int,
)

private class EpisodeList(
    val episodes: List<JSONObject>,
    val isMovie: Boolean,
)
