package com.api.danmaku

import com.api.danmaku.sources.BilibiliSource
import com.api.danmaku.sources.DanmakuSource
import com.api.danmaku.sources.IqiyiSource
import com.api.danmaku.sources.MangoSource
import com.api.danmaku.sources.TencentSource
import com.api.danmaku.sources.YoukuSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap

private suspend fun active(): Boolean = currentCoroutineContext().isActive

private const val CACHE_TTL_MS = 15 * 60_000L
private const val TV_SEARCH_BUDGET_MS = 7_000L
private const val TV_CANDIDATE_BUDGET_MS = 15_000L

private class TtlLruCache<T>(private val maxSize: Int, private val ttlMs: Long = CACHE_TTL_MS) {
    private data class Entry<T>(val value: T, val expiresAt: Long)

    private val map = object : LinkedHashMap<String, Entry<T>>(maxSize, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry<T>>?): Boolean = size > maxSize
    }

    @Synchronized
    fun get(key: String): T? {
        val entry = map[key] ?: return null
        if (entry.expiresAt <= System.currentTimeMillis()) {
            map.remove(key)
            return null
        }
        return entry.value
    }

    @Synchronized
    fun put(key: String, value: T) {
        map[key] = Entry(value, System.currentTimeMillis() + ttlMs)
    }

    @Synchronized
    fun clear() = map.clear()

    @Synchronized
    fun size(): Int = map.size
}

/**
 * Cross-platform danmaku aggregation service: candidate search, title matching,
 * platform fallback, LRU caching, bounded concurrency and range-based fetching.
 */
class DanmakuService(
    http: DanmakuHttpClient = DanmakuHttpClient(),
    adapters: Map<DanmakuPlatform, DanmakuSource> = defaultAdapters(http),
    private val maxComments: Int = MAX_COMMENTS_PER_EPISODE,
) {
    private val adapters: Map<DanmakuPlatform, DanmakuSource> = adapters
    private val episodeCache = TtlLruCache<DanmakuFetchResult>(8)
    private val searchCache = TtlLruCache<List<DanmakuCandidate>>(24)
    private val episodeListCache = TtlLruCache<List<DanmakuEpisodeLink>>(24)
    private val candidateIndex = TtlLruCache<DanmakuCandidate>(128)
    private val inflight = ConcurrentHashMap<String, Job>()

    fun cancel(requestKey: String = "default") {
        inflight.remove(requestKey)?.cancel()
    }

    fun clear() {
        inflight.values.forEach { it.cancel() }
        inflight.clear()
        episodeCache.clear()
        searchCache.clear()
        episodeListCache.clear()
        candidateIndex.clear()
    }

    fun cacheStats(): Map<String, Int> = mapOf(
        "episodes" to episodeCache.size(),
        "searches" to searchCache.size(),
        "episodeLists" to episodeListCache.size(),
    )

    suspend fun searchCandidates(
        keyword: String,
        type: MediaType? = null,
        preferredPlatform: DanmakuPlatform? = null,
    ): List<DanmakuCandidate> {
        val clean = sanitizeSearchKeyword(keyword)
        if (clean.isEmpty()) return emptyList()
        val order = platformOrderFor(type, preferredPlatform)
        val cacheKey = "$clean|${order.joinToString(",") { it.id }}"
        searchCache.get(cacheKey)?.let { return it }

        val results = coroutineScope {
            order.map { platform ->
                async {
                    try {
                        adapters[platform]?.search(clean) ?: emptyList()
                    } catch (_: Exception) {
                        emptyList()
                    }
                }
            }.awaitAll().flatten()
        }
        if (!active()) return emptyList()
        for (cand in results) candidateIndex.put(cand.id, cand)
        if (results.isNotEmpty()) searchCache.put(cacheKey, results)
        return results
    }

    suspend fun fetch(request: DanmakuFetchRequest, range: DanmakuRange? = null): DanmakuFetchResult {
        val slot = request.requestKey ?: "default"
        cancel(slot)
        val job = Job()
        inflight[slot] = job
        return try {
            withContext(currentCoroutineContext() + job) {
                fetchCore(request, range)
            }
        } catch (_: CancellationException) {
            DanmakuFetchResult()
        } finally {
            if (inflight[slot] === job) inflight.remove(slot)
        }
    }

    private suspend fun fetchCore(request: DanmakuFetchRequest, range: DanmakuRange?): DanmakuFetchResult {
        val queryTitle = sanitizeSearchKeyword(request.keyword ?: request.title)
        if (queryTitle.isEmpty()) return DanmakuFetchResult()

        val cacheKey = listOf(
            request.workId ?: queryTitle,
            request.keyword ?: "",
            request.episode.toString(),
            request.episodeTitle ?: "",
            request.platform?.id ?: "",
            request.candidateId ?: "",
            request.episodeUrl ?: "",
            range?.startMs?.toString() ?: "",
            range?.endMs?.toString() ?: "",
        ).joinToString("|")
        episodeCache.get(cacheKey)?.let { return it }

        val aliases = listOfNotNull(request.originalTitle) + request.aliases
        val order = platformOrderFor(request.type, request.platform)
        val explicitCandidate = request.candidateId?.let { candidateIndex.get(it) }

        var searchTitle = queryTitle
        var primarySearch: List<DanmakuCandidate> = when {
            range != null && explicitCandidate != null -> listOf(explicitCandidate)
            range != null -> searchCandidatesFast(queryTitle, aliases, request.year, request.type, request.platform)
            else -> searchCandidates(queryTitle, request.type, request.platform)
        }
        if (!active()) return DanmakuFetchResult()
        if (explicitCandidate == null && primarySearch.isEmpty()) {
            val seasonless = stripSeasonSuffix(queryTitle)
            if (seasonless.isNotEmpty() && seasonless != queryTitle) {
                searchTitle = seasonless
                primarySearch = if (range != null) {
                    searchCandidatesFast(seasonless, aliases, request.year, request.type, request.platform)
                } else {
                    searchCandidates(seasonless, request.type, request.platform)
                }
            }
        }
        if (!active()) return DanmakuFetchResult()

        val rankCandidates = { values: List<DanmakuCandidate> ->
            val scored = values.mapNotNull { cand ->
                val score = scoreCandidate(cand, queryTitle, aliases, request.year, request.type, request.platform)
                if (score < 0) null else score to cand
            }.sortedWith(compareByDescending<Pair<Int, DanmakuCandidate>> { it.first }
                .thenBy { order.indexOf(it.second.platform) })

            val candidates = mutableListOf<DanmakuCandidate>()
            val seenIds = mutableSetOf<String>()
            if (explicitCandidate != null && seenIds.add(explicitCandidate.id)) candidates.add(explicitCandidate)
            for ((_, cand) in scored) {
                if (seenIds.add(cand.id)) candidates.add(cand)
                if (candidates.size >= 15) break
            }
            candidates
        }
        val preferredFirst = { candidates: List<DanmakuCandidate> ->
            if (request.platform == null) candidates
            else candidates.filter { it.platform == request.platform } + candidates.filter { it.platform != request.platform }
        }
        val tried = mutableSetOf<String>()
        suspend fun attempt(candidates: List<DanmakuCandidate>): DanmakuFetchResult? {
            candidates.forEach { tried.add(it.id) }
            if (range != null && explicitCandidate == null && candidates.size > 1) {
                return firstCandidate(candidates, request, range)
            }
            for (candidate in candidates) {
                if (!active()) return null
                tryCandidate(candidate, request, range)?.let { return it }
            }
            return null
        }

        var uniqueCandidates = rankCandidates(primarySearch)
        var found = attempt(explicitCandidate?.let { listOf(it) } ?: preferredFirst(uniqueCandidates).take(3))
        if (found == null && range != null && tried.isNotEmpty() && active()) {
            val fallback = searchCandidatesFast(searchTitle, aliases, request.year, request.type, request.platform, false)
            uniqueCandidates = rankCandidates(primarySearch + fallback)
            val alternatives = preferredFirst(uniqueCandidates).filterNot { tried.contains(it.id) }
            found = attempt(alternatives.take(3))
        }
        val summaries = uniqueCandidates.map(::toSummary)
        if (!active()) return DanmakuFetchResult(candidates = summaries)
        if (found != null) {
            val result = found.copy(candidates = summaries)
            episodeCache.put(cacheKey, result)
            return result
        }
        return DanmakuFetchResult(candidates = summaries, totalRaw = 0)
    }

    private suspend fun tryCandidate(
        candidate: DanmakuCandidate,
        request: DanmakuFetchRequest,
        range: DanmakuRange?,
    ): DanmakuFetchResult? {
        return try {
        val link = request.episodeUrl?.let { DanmakuEpisodeLink(request.episode, request.episodeTitle ?: "", it) }
            ?: pickEpisodeLink(
                getCandidateEpisodes(candidate),
                request.episode,
                request.episodeTitle,
                request.type == MediaType.MOVIE,
            )
            ?: return null
            var raw = adapters[candidate.platform]?.comments(link.url, range) ?: return null
            if (range != null) {
                raw = raw.filter { item ->
                    val ms = (item.time * 100.0).let { kotlin.math.round(it) * 10L }
                    ms >= range.startMs && ms < range.endMs
                }
            }
            if (raw.isEmpty()) return null
            val (comments, totalRaw) = normalizeAndThinDanmaku(raw, maxComments)
            if (comments.isEmpty()) return null
            DanmakuFetchResult(
                comments = comments,
                platform = candidate.platform,
                platformLabel = candidate.platform.label,
                matchedTitle = candidate.title,
                candidateId = candidate.id,
                candidates = emptyList(),
                totalRaw = totalRaw,
            )
        } catch (_: Exception) {
            null
        }
    }

    /** 获取候选作品的全部分集链接 (带缓存); 供调用方展开集级弹幕列表. */
    suspend fun getEpisodes(candidate: DanmakuCandidate): List<DanmakuEpisodeLink> {
        episodeListCache.get(candidate.id)?.let { return it }
        val links = try { adapters[candidate.platform]?.episodes(candidate) ?: emptyList() } catch (_: Exception) { emptyList() }
        if (links.isNotEmpty()) episodeListCache.put(candidate.id, links)
        return links
    }

    private suspend fun getCandidateEpisodes(candidate: DanmakuCandidate): List<DanmakuEpisodeLink> =
        getEpisodes(candidate)

    private suspend fun searchCandidatesFast(
        keyword: String,
        aliases: List<String>,
        year: Int?,
        type: MediaType?,
        preferredPlatform: DanmakuPlatform?,
        stopOnStrongMatch: Boolean = true,
    ): List<DanmakuCandidate> {
        val clean = sanitizeSearchKeyword(keyword)
        if (clean.isEmpty() || !active()) return emptyList()
        val order = platformOrderFor(type, preferredPlatform)
        val cacheKey = "$clean|${order.joinToString(",") { it.id }}"
        searchCache.get(cacheKey)?.let { return it }

        return coroutineScope {
            val channel = Channel<PlatformSearch>(Channel.UNLIMITED)
            val jobs = order.map { platform ->
                launch {
                    val event = try {
                        val found = withTimeout(TV_SEARCH_BUDGET_MS) {
                            adapters[platform]?.search(clean) ?: emptyList()
                        }
                        PlatformSearch(platform, found, false)
                    } catch (_: Exception) {
                        PlatformSearch(platform, emptyList(), true)
                    }
                    channel.send(event)
                }
            }
            val results = mutableListOf<DanmakuCandidate>()
            var remaining = order.size
            var failures = 0
            while (remaining > 0 && active()) {
                val event = channel.receive()
                remaining--
                if (event.failed) failures++
                else {
                    for (cand in event.candidates) {
                        candidateIndex.put(cand.id, cand)
                        results.add(cand)
                    }
                    if (stopOnStrongMatch && event.candidates.any {
                        isStrongMatch(it, clean, aliases, year, type, preferredPlatform)
                    }) break
                }
            }
            jobs.forEach { it.cancel() }
            if (remaining == 0 && failures == 0 && results.isNotEmpty()) searchCache.put(cacheKey, results)
            results
        }
    }

    private suspend fun firstCandidate(
        candidates: List<DanmakuCandidate>,
        request: DanmakuFetchRequest,
        range: DanmakuRange,
    ): DanmakuFetchResult? = coroutineScope {
        if (candidates.size == 1) return@coroutineScope tryCandidate(candidates.first(), request, range)
        val channel = Channel<DanmakuFetchResult?>(Channel.UNLIMITED)
        val jobs = candidates.map { candidate ->
            launch { channel.send(tryCandidate(candidate, request, range)) }
        }
        var remaining = candidates.size
        var found: DanmakuFetchResult? = null
        withTimeoutOrNull(TV_CANDIDATE_BUDGET_MS) {
            while (remaining > 0 && active()) {
                val result = channel.receive()
                remaining--
                if (result != null) {
                    found = result
                    break
                }
            }
        }
        jobs.forEach { it.cancel() }
        found
    }

    private data class PlatformSearch(
        val platform: DanmakuPlatform,
        val candidates: List<DanmakuCandidate>,
        val failed: Boolean,
    )

    companion object {
        fun defaultAdapters(http: DanmakuHttpClient): Map<DanmakuPlatform, DanmakuSource> = mapOf(
            DanmakuPlatform.TENCENT to TencentSource(http),
            DanmakuPlatform.IQIYI to IqiyiSource(http),
            DanmakuPlatform.YOUKU to YoukuSource(http),
            DanmakuPlatform.MANGO to MangoSource(http),
            DanmakuPlatform.BILIBILI to BilibiliSource(http),
        )

        private fun platformOrderFor(type: MediaType?, preferred: DanmakuPlatform?): List<DanmakuPlatform> {
            val base: List<DanmakuPlatform> = when (type) {
                MediaType.ANIME, MediaType.DOC -> listOf(
                    DanmakuPlatform.BILIBILI, DanmakuPlatform.TENCENT, DanmakuPlatform.IQIYI,
                    DanmakuPlatform.YOUKU, DanmakuPlatform.MANGO,
                )
                MediaType.VARIETY -> listOf(
                    DanmakuPlatform.MANGO, DanmakuPlatform.TENCENT, DanmakuPlatform.IQIYI,
                    DanmakuPlatform.YOUKU, DanmakuPlatform.BILIBILI,
                )
                else -> listOf(
                    DanmakuPlatform.TENCENT, DanmakuPlatform.IQIYI, DanmakuPlatform.YOUKU,
                    DanmakuPlatform.MANGO, DanmakuPlatform.BILIBILI,
                )
            }
            return if (preferred != null) listOf(preferred) + base.filter { it != preferred } else base
        }

        private fun toSummary(c: DanmakuCandidate): DanmakuCandidateSummary =
            DanmakuCandidateSummary(c.id, c.platform, c.platform.label, c.title, c.year, c.type, c.episodeCount)

        private fun isStrongMatch(
            candidate: DanmakuCandidate,
            queryTitle: String,
            aliases: List<String>,
            year: Int?,
            type: MediaType?,
            preferredPlatform: DanmakuPlatform?,
        ): Boolean {
            val candidateTitle = stripNonTitleChars(candidate.title)
            if (candidateTitle.isEmpty()) return false
            val exactTitle = (listOf(queryTitle) + aliases)
                .map(::stripNonTitleChars)
                .any { it.isNotEmpty() && it == candidateTitle }
            if (!exactTitle) return false
            if (year != null && candidate.year != null && candidate.year != year) return false
            if (type == MediaType.MOVIE && candidate.type != null && !candidate.type.contains("电影")) return false
            if (type != null && type != MediaType.MOVIE && candidate.type?.contains("电影") == true) return false
            return scoreCandidate(candidate, queryTitle, aliases, year, type, preferredPlatform) >= 110
        }
    }
}
