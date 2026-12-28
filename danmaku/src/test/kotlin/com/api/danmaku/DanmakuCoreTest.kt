package com.api.danmaku

import com.api.danmaku.sources.BilibiliSource
import com.api.danmaku.sources.DanmakuSource
import com.api.danmaku.sources.IqiyiSource
import com.api.danmaku.sources.MangoSource
import com.api.danmaku.sources.TencentSource
import com.api.danmaku.sources.YoukuSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

private fun encodeVarint(value: Int): List<Int> {
    var v = value
    val out = mutableListOf<Int>()
    while (v >= 0x80) {
        out.add((v and 0x7F) or 0x80)
        v = v ushr 7
    }
    out.add(v)
    return out
}

private fun encodeVarintField(fieldNo: Int, value: Int): List<Int> =
    encodeVarint((fieldNo shl 3) or 0) + encodeVarint(value)

private fun encodeStringField(fieldNo: Int, text: String): List<Int> {
    val bytes = text.toByteArray(Charsets.UTF_8)
    return encodeVarint((fieldNo shl 3) or 2) + encodeVarint(bytes.size) + bytes.map { it.toInt() and 0xFF }
}

private fun encodeBytesField(fieldNo: Int, payload: List<Int>): List<Int> =
    encodeVarint((fieldNo shl 3) or 2) + encodeVarint(payload.size) + payload

private fun List<Int>.toByteArray(): ByteArray = ByteArray(size) { this[it].toByte() }

private fun hexToBytes(hex: String): ByteArray =
    ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

private fun jsonArrayOf(vararg objects: JSONObject): JSONArray =
    JSONArray().apply { objects.forEach { put(it) } }

class DanmakuCoreTest {

    @Test
    fun `decodes Bilibili protobuf comments`() {
        val elem1 = encodeVarintField(2, 12500) +
            encodeVarintField(3, 5) +
            encodeVarintField(5, 0xFF6600) +
            encodeStringField(7, "前方高能！") +
            encodeVarintField(15, 42)
        val elem2 = encodeVarintField(2, 30000) +
            encodeVarintField(3, 1) +
            encodeVarintField(5, 0xFFFFFF) +
            encodeStringField(7, "神作留名")
        val reply = (encodeBytesField(1, elem1) + encodeBytesField(1, elem2)).toByteArray()
        assertEquals(
            listOf(
                RawDanmakuComment(12.5, 5, 0xFF6600, "前方高能！", 42),
                RawDanmakuComment(30.0, 1, 0xFFFFFF, "神作留名", 0),
            ),
            parseBilibiliDanmakuBytes(reply),
        )
    }

    @Test
    fun `decodes iQiyi Brotli XML and Protobuf segments and builds signed URLs`() {
        val xml = "<danmu><bulletInfo><content>名场面 &amp; 好看</content><showTime>45.5</showTime>" +
            "<color>ffaa00</color><likeCount>18</likeCount></bulletInfo></danmu>"
        val compressedXml = hexToBytes(
            "1b970050ac0e782e8b1fc9d1bb8ae3d550f3b89ca7af455da8c9a10674e42f595966256d099" +
                "62f64e5cd134363366b70787472609af0b3774d304edac1833a5978a998225e31a2d844266514" +
                "4e6618d270c4b7ddf4cf56d9f76b449443db663215ee7297cc3002729740f1200403",
        )
        assertEquals(
            listOf(RawDanmakuComment(45.5, 1, 0xFFAA00, "名场面 & 好看", 18)),
            IqiyiSource.parseIqiyiSegmentBuffer(compressedXml),
        )

        val item = encodeStringField(2, "反转太绝了") +
            encodeStringField(6, "102.25") +
            encodeStringField(8, "00ffcc") +
            encodeStringField(14, "9")
        val block = encodeStringField(1, "100") + encodeBytesField(2, item)
        val proto = encodeBytesField(6, block).toByteArray()
        assertEquals(
            listOf(RawDanmakuComment(102.25, 1, 0x00FFCC, "反转太绝了", 9)),
            parseIqiyiProtoDanmaku(proto),
        )
        assertEquals(1, parseIqiyiXmlDanmaku(xml).size)
        assertTrue(
            Regex("^https://cmts\\.iqiyi\\.com/bullet/34/56/123456_60_1_[0-9a-f]{8}\\.br$")
                .matches(IqiyiSource.buildIqiyiSegmentUrl("123456", 1)),
        )
    }

    @Test
    fun `parses Tencent Youku and Mango comment payloads`() {
        assertEquals("abc123", TencentSource.extractTencentVid("https://v.qq.com/x/cover/mzc00200/abc123.html"))
        val style = JSONObject().put("color", "#79d4a1").put("position", 2).toString()
        assertEquals(
            listOf(RawDanmakuComment(8.4, 5, 0x79D4A1, "腾讯弹幕", 15)),
            TencentSource.parseTencentBarrageList(
                listOf(JSONObject().put("time_offset", 8400).put("content", "腾讯弹幕").put("content_style", style).put("up_count", "15")),
            ),
        )

        assertEquals("XNjQ4MTIwOTE2NA==", YoukuSource.extractYoukuVideoId("https://v.youku.com/v_show/id_XNjQ4MTIwOTE2NA==.html"))
        val prop = JSONObject().put("color", 65280).put("pos", 2).toString()
        assertEquals(
            listOf(RawDanmakuComment(19.2, 4, 65280, "优酷弹幕", 7)),
            YoukuSource.parseYoukuDanmakuList(
                listOf(
                    JSONObject().put("playat", 19200).put("content", "优酷弹幕")
                        .put("propertis", prop).put("extFields", JSONObject().put("voteUp", 7)),
                ),
            ),
        )

        val red = JSONObject().put("color_left", JSONObject().put("r", 255).put("g", 0).put("b", 0))
            .put("color_right", JSONObject().put("r", 255).put("g", 0).put("b", 0))
        val gradient = JSONObject().put("color_left", JSONObject().put("r", 0).put("g", 255).put("b", 0))
            .put("color_right", JSONObject().put("r", 255).put("g", 0).put("b", 0))
        assertEquals(
            listOf(
                RawDanmakuComment(5.2, 5, 0xFF0000, "芒果弹幕", 3),
                RawDanmakuComment(6.0, 1, 0x7F7F00, "芒果渐变", 1),
            ),
            MangoSource.parseMangoItems(
                listOf(
                    JSONObject().put("time", 5200).put("content", "芒果弹幕").put("v2_position", 1)
                        .put("v2_color", red).put("v2_up_count", 3),
                    JSONObject().put("time", 6000).put("content", "芒果渐变").put("v2_position", 0)
                        .put("v2_color", gradient).put("v2_up_count", 1),
                ),
            ),
        )

        assertEquals(0xFFAA33, parseColorInt("#ffaa33"))
        assertEquals(0xFFAA33, parseColorInt("#80ffaa33"))
        assertEquals(0x7CE8FF, parseColorInt("0x7ce8ff"))
        assertEquals(0xFF8040, parseColorInt("rgb(255, 128, 64)"))
        assertEquals(0x102030, parseColorInt("rgba(16, 32, 48, 0.9)"))
        assertEquals("A < B & 中", decodeHtmlEntities("A &lt; B &amp; &#x4e2d;"))
        assertEquals(3723.0, timeToSeconds("01:02:03"), 0.0)
    }

    @Test
    fun `selects only overlapping provider segments even beyond whole-episode limit`() {
        val range = DanmakuRange(7_200_000L, 7_320_000L)
        assertEquals(180, segmentIndices(347, 30_000L).size)
        assertEquals(listOf(240, 241, 242, 243), segmentIndices(347, 30_000L, range))
        assertEquals(listOf(120), segmentIndices(121, 60_000L, range))
        assertEquals(listOf(20), segmentIndices(Int.MAX_VALUE, 360_000L, range, 25))
    }

    @Test
    fun `deduplicates within 30s buckets and caps total comments without losing chronological order`() {
        val raw = listOf(
            RawDanmakuComment(12.0, 1, 0xFFFFFF, "重复弹幕", 1),
            RawDanmakuComment(10.0, 1, 0x00FF00, "重复弹幕", 50),
            RawDanmakuComment(45.0, 1, 0xFFFFFF, "重复弹幕", 2),
        )
        val (dedup, totalRaw) = normalizeAndThinDanmaku(raw, 100)
        assertEquals(3, totalRaw)
        assertEquals(
            listOf(
                DanmakuComment(10.0, 1, 0x00FF00, "重复弹幕"),
                DanmakuComment(45.0, 1, 0xFFFFFF, "重复弹幕"),
            ),
            dedup,
        )

        val huge = (0 until 12000).map { RawDanmakuComment(it * 0.25, 1, 0xFFFFFF, "弹幕-$it") }
        val (capped, _) = normalizeAndThinDanmaku(huge, 1000)
        assertEquals(1000, capped.size)
        assertEquals(0.0, capped.first().time, 0.0)
        assertTrue(capped.last().time > 2900.0)
    }

    @Test
    fun `matches titles seasons and episodes accurately`() {
        assertEquals(12, convertChineseNumber("十二"))
        assertEquals(2, getExplicitSeasonNumber("庆余年 第二季"))
        assertEquals(8, extractEpisodeNumberFromTitle("三体 第08集"))
        assertTrue(titleMatches("庆余年第二季", "庆余年 第二季"))
        assertFalse(titleMatches("庆余年第二季", "庆余年 第一季"))

        val c1 = DanmakuCandidate("tencent:1", DanmakuPlatform.TENCENT, "三体", 2023, "电视剧", mediaId = "1")
        val c2 = DanmakuCandidate("iqiyi:2", DanmakuPlatform.IQIYI, "三体动画版", 2022, "动漫", mediaId = "2")
        assertTrue(scoreCandidate(c1, "三体", emptyList(), 2023, MediaType.TV) > scoreCandidate(c2, "三体", emptyList(), 2023, MediaType.TV))

        val ep = pickEpisodeLink(
            listOf(
                DanmakuEpisodeLink(1, "第1集", "https://v.qq.com/1"),
                DanmakuEpisodeLink(5, "第5集", "https://v.qq.com/5"),
            ),
            5,
        )
        assertEquals("https://v.qq.com/5", ep?.url)
    }

    @Test
    fun `rejects private URLs in the SSRF guard`() {
        assertNotNull(validatePublicUrl("https://api.bilibili.com/x/web-interface/nav"))
        for (bad in listOf("http://127.0.0.1/a", "http://10.0.0.1/a", "http://192.168.1.2/a", "http://localhost/a", "file:///etc/passwd")) {
            assertFalse(runCatching { validatePublicUrl(bad) }.isSuccess)
        }
    }

    @Test
    fun `keeps adjacent TV windows and the full episode separate when one segment spans both windows`() = runBlocking {
        val calls = mutableListOf<Pair<String, DanmakuRange?>>()
        suspend fun comments(url: String, range: DanmakuRange?): List<RawDanmakuComment> {
            calls.add(url to range)
            return listOf(119.99, 120.0, 121.0, 240.0).map {
                RawDanmakuComment(it, 1, 0xFFFFFF, it.toString())
            }
        }
        val service = danmakuServiceWith(
            comments = ::comments,
            search = { title -> listOf(candidate("tencent:1", DanmakuPlatform.TENCENT, title, mediaId = "1")) },
        )
        val request = DanmakuFetchRequest("流浪地球2", 1)
        val first = DanmakuRange(0L, 120_000L)
        val second = DanmakuRange(120_000L, 240_000L)
        assertEquals(listOf(119.99), service.fetch(request, first).comments.map { it.time })
        assertEquals(listOf(120.0, 121.0), service.fetch(request, second).comments.map { it.time })
        assertEquals(4, service.fetch(request).comments.size)
        assertEquals(1, service.fetch(request, first).comments.size)
        assertEquals(3, calls.size)
        assertEquals(second, calls[1].second)
    }

    @Test
    fun `tries the next source on provider failure and lets an explicit retry recover`() = runBlocking {
        var failing = true
        val service = danmakuServiceWith(
            search = { title ->
                listOf("1", "2").map { id -> candidate("tencent:$id", DanmakuPlatform.TENCENT, title, mediaId = id) }
            },
            episodes = { cand -> listOf(DanmakuEpisodeLink(1, "第1集", cand.mediaId)) },
            comments = { url, _ ->
                if (failing && url == "1") throw IllegalStateException("unavailable")
                listOf(RawDanmakuComment(1.0, 1, 0xFFFFFF, "成功"))
            },
        )
        val request = DanmakuFetchRequest("三体", 1, workId = "db-41")
        assertEquals("tencent:2", service.fetch(request).candidateId)
        val manual = request.copy(candidateId = "tencent:1")
        assertEquals(emptyList<DanmakuComment>(), service.fetch(manual).comments)
        failing = false
        assertEquals("tencent:1", service.fetch(manual).candidateId)
    }

    @Test
    fun `uses an exact TV candidate without waiting for slower platform searches`() = runBlocking {
        val slowCalls = AtomicInteger(0)
        val slowSearch: suspend (String) -> List<DanmakuCandidate> = { _ ->
            slowCalls.incrementAndGet()
            delay(3000)
            emptyList()
        }
        val service = DanmakuService(
            maxComments = 100,
            adapters = mapOf(
                DanmakuPlatform.TENCENT to object : DanmakuSource {
                    override val platform = DanmakuPlatform.TENCENT
                    override suspend fun search(keyword: String) = listOf(
                        DanmakuCandidate("tencent:exact", platform, keyword, 2023, "电视剧", mediaId = "exact"),
                    )
                    override suspend fun episodes(candidate: DanmakuCandidate) = listOf(DanmakuEpisodeLink(1, "第1集", "episode"))
                    override suspend fun comments(episodeUrl: String, range: DanmakuRange?) =
                        listOf(RawDanmakuComment(1.0, 1, 0xFFFFFF, "快速弹幕"))
                },
                DanmakuPlatform.IQIYI to slowAdapter(DanmakuPlatform.IQIYI, slowSearch),
                DanmakuPlatform.YOUKU to slowAdapter(DanmakuPlatform.YOUKU, slowSearch),
                DanmakuPlatform.MANGO to slowAdapter(DanmakuPlatform.MANGO, slowSearch),
                DanmakuPlatform.BILIBILI to slowAdapter(DanmakuPlatform.BILIBILI, slowSearch),
            ),
        )
        val result = service.fetch(
            DanmakuFetchRequest("三体", 1, workId = "db-fast", year = 2023, type = MediaType.TV),
            DanmakuRange(0L, 120_000L),
        )
        assertEquals("tencent:exact", result.candidateId)
        assertEquals(listOf(DanmakuComment(1.0, 1, 0xFFFFFF, "快速弹幕")), result.comments)
        assertEquals(4, slowCalls.get())
    }

    @Test
    fun `enforces bounded LRU cache and request cancellation`() = runBlocking {
        val fetchCalls = AtomicInteger(0)
        val service = danmakuServiceWith(
            maxComments = 50,
            search = { keyword -> listOf(candidate("tencent:$keyword", DanmakuPlatform.TENCENT, keyword, mediaId = keyword, year = 2024)) },
            episodes = { cand -> listOf(DanmakuEpisodeLink(1, "第1集", "https://v.qq.com/x/cover/${cand.mediaId}/v1.html")) },
            comments = { _, _ ->
                fetchCalls.incrementAndGet()
                (0 until 120).map { RawDanmakuComment(it.toDouble(), 1, 0xFFFFFF, "comment-$it") }
            },
        )
        for (i in 0 until 12) {
            val res = service.fetch(DanmakuFetchRequest("剧集$i", 1, workId = "db-$i", year = 2024, type = MediaType.TV))
            assertEquals(50, res.comments.size)
            assertEquals(DanmakuPlatform.TENCENT, res.platform)
        }
        assertTrue(service.cacheStats().getValue("episodes") <= 8)
        val before = fetchCalls.get()
        service.fetch(DanmakuFetchRequest("剧集11", 1, workId = "db-11", year = 2024, type = MediaType.TV))
        assertEquals(before, fetchCalls.get())
    }

    @Test
    fun `cancels an in-flight fallback search without starting candidates`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val iqiyiComments = AtomicInteger(0)
        val service = DanmakuService(
            maxComments = 100,
            adapters = mapOf(
                DanmakuPlatform.TENCENT to object : DanmakuSource {
                    override val platform = DanmakuPlatform.TENCENT
                    override suspend fun search(keyword: String) = listOf(
                        DanmakuCandidate("tencent:exact", platform, "三体", 2023, "电视剧", mediaId = "exact"),
                    )
                    override suspend fun episodes(candidate: DanmakuCandidate) = listOf(DanmakuEpisodeLink(1, "第1集", "episode"))
                    override suspend fun comments(episodeUrl: String, range: DanmakuRange?) = emptyList<RawDanmakuComment>()
                },
                DanmakuPlatform.IQIYI to object : DanmakuSource {
                    override val platform = DanmakuPlatform.IQIYI
                    var calls = 0
                    override suspend fun search(keyword: String): List<DanmakuCandidate> {
                        calls++
                        if (calls == 2) started.complete(Unit)
                        delay(3000)
                        return emptyList()
                    }
                    override suspend fun episodes(candidate: DanmakuCandidate) = emptyList<DanmakuEpisodeLink>()
                    override suspend fun comments(episodeUrl: String, range: DanmakuRange?): List<RawDanmakuComment> {
                        iqiyiComments.incrementAndGet()
                        return emptyList()
                    }
                },
                DanmakuPlatform.YOUKU to emptyAdapter(DanmakuPlatform.YOUKU),
                DanmakuPlatform.MANGO to emptyAdapter(DanmakuPlatform.MANGO),
                DanmakuPlatform.BILIBILI to emptyAdapter(DanmakuPlatform.BILIBILI),
            ),
        )
        val pending = async {
            service.fetch(
                DanmakuFetchRequest("三体", 1, workId = "db-cancel", year = 2023, type = MediaType.TV, requestKey = "fallback"),
                DanmakuRange(0L, 120_000L),
            )
        }
        kotlinx.coroutines.withTimeout(5000) { started.await() }
        service.cancel("fallback")
        assertEquals(emptyList<DanmakuComment>(), pending.await().comments)
        assertEquals(0, iqiyiComments.get())
    }

    @Test
    fun `signs WBI and iQiyi parameters consistently`() {
        val qs = BilibiliSource.signWbiParams(mapOf("keyword" to "三体", "search_type" to "media_bangumi"), "testkey")
        assertTrue(qs.startsWith("keyword=%E4%B8%89%E4%BD%93&search_type=media_bangumi&wts="))
        assertTrue(Regex("&w_rid=[0-9a-f]{32}$").containsMatchIn(qs))
        val sorted = "ad_ext={\"r\":\"2.2.0-ares6-pure\"}&app_mode=standard"
        assertEquals(md5Hex("$sorted&secret_key=howcuteitis").uppercase(), IqiyiSource.createIqiyiSign(mapOf(
            "app_mode" to "standard", "sign" to "ignored", "ad_ext" to "{\"r\":\"2.2.0-ares6-pure\"}",
        )))
    }

    private fun candidate(
        id: String,
        platform: DanmakuPlatform,
        title: String,
        mediaId: String = "1",
        year: Int? = null,
    ): DanmakuCandidate = DanmakuCandidate(id, platform, title, year, "电视剧", mediaId = mediaId)

    private fun emptyAdapter(platform: DanmakuPlatform): DanmakuSource = object : DanmakuSource {
        override val platform = platform
        override suspend fun search(keyword: String) = emptyList<DanmakuCandidate>()
        override suspend fun episodes(candidate: DanmakuCandidate) = emptyList<DanmakuEpisodeLink>()
        override suspend fun comments(episodeUrl: String, range: DanmakuRange?) = emptyList<RawDanmakuComment>()
    }

    private fun slowAdapter(platform: DanmakuPlatform, search: suspend (String) -> List<DanmakuCandidate>): DanmakuSource =
        object : DanmakuSource {
            override val platform = platform
            override suspend fun search(keyword: String) = search(keyword)
            override suspend fun episodes(candidate: DanmakuCandidate) = emptyList<DanmakuEpisodeLink>()
            override suspend fun comments(episodeUrl: String, range: DanmakuRange?) = emptyList<RawDanmakuComment>()
        }

    private fun danmakuServiceWith(
        maxComments: Int = MAX_COMMENTS_PER_EPISODE,
        search: suspend (String) -> List<DanmakuCandidate> = { title -> listOf(candidate("tencent:1", DanmakuPlatform.TENCENT, title)) },
        episodes: suspend (DanmakuCandidate) -> List<DanmakuEpisodeLink> = { listOf(DanmakuEpisodeLink(1, "第1集", "movie")) },
        comments: suspend (String, DanmakuRange?) -> List<RawDanmakuComment> = { _, _ -> emptyList() },
    ): DanmakuService = DanmakuService(
        maxComments = maxComments,
        adapters = DanmakuPlatform.entries.associateWith { platform ->
            object : DanmakuSource {
                override val platform = platform
                override suspend fun search(keyword: String) =
                    if (platform == DanmakuPlatform.TENCENT) search(keyword) else emptyList()
                override suspend fun episodes(candidate: DanmakuCandidate) =
                    if (platform == DanmakuPlatform.TENCENT) episodes(candidate) else emptyList()
                override suspend fun comments(episodeUrl: String, range: DanmakuRange?) =
                    if (platform == DanmakuPlatform.TENCENT) comments(episodeUrl, range) else emptyList()
            }
        },
    )
}
