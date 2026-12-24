package com.api.danmaku

const val MAX_COMMENTS_PER_EPISODE = 6000
const val MAX_SEGMENTS_PER_EPISODE = 180
const val MAX_COMMENT_TEXT_LENGTH = 80

enum class DanmakuPlatform(val label: String, val id: String) {
    TENCENT("腾讯视频", "tencent"),
    IQIYI("爱奇艺", "iqiyi"),
    YOUKU("优酷", "youku"),
    MANGO("芒果TV", "mango"),
    BILIBILI("哔哩哔哩", "bilibili");

    companion object {
        fun fromId(id: String?): DanmakuPlatform? = entries.firstOrNull { it.id == id }
    }
}

enum class MediaType {
    MOVIE, TV, ANIME, VARIETY, DOC
}

/** mode: 1 = scroll, 4 = bottom, 5 = top; color = 0xRRGGBB; time = seconds. */
data class DanmakuComment(
    val time: Double,
    val mode: Int,
    val color: Int,
    val text: String,
) {
    fun toTuple(): List<Any> = listOf(time, mode, color, text)
}

data class RawDanmakuComment(
    val time: Double,
    val mode: Int,
    val color: Int,
    val text: String,
    val likes: Int = 0,
)

data class DanmakuCandidate(
    val id: String,
    val platform: DanmakuPlatform,
    val title: String,
    val year: Int? = null,
    val type: String? = null,
    val episodeCount: Int? = null,
    val mediaId: String,
    val aliases: List<String> = emptyList(),
    val extra: Map<String, String> = emptyMap(),
) {
    val platformLabel: String get() = platform.label
}

data class DanmakuCandidateSummary(
    val id: String,
    val platform: DanmakuPlatform,
    val platformLabel: String,
    val title: String,
    val year: Int? = null,
    val type: String? = null,
    val episodeCount: Int? = null,
)

data class DanmakuEpisodeLink(
    val number: Int?,
    val title: String,
    val url: String,
)

data class DanmakuFetchRequest(
    val title: String,
    val episode: Int,
    val workId: String? = null,
    val originalTitle: String? = null,
    val aliases: List<String> = emptyList(),
    val year: Int? = null,
    val type: MediaType? = null,
    val episodeTitle: String? = null,
    val keyword: String? = null,
    val platform: DanmakuPlatform? = null,
    val candidateId: String? = null,
    /** 指定分集弹幕链接 (云搜点选具体某集时使用), 非空时跳过分集标题匹配. */
    val episodeUrl: String? = null,
    val requestKey: String? = null,
)

data class DanmakuFetchResult(
    val comments: List<DanmakuComment> = emptyList(),
    val platform: DanmakuPlatform? = null,
    val platformLabel: String? = null,
    val matchedTitle: String? = null,
    val candidateId: String? = null,
    val candidates: List<DanmakuCandidateSummary> = emptyList(),
    val totalRaw: Int = 0,
)

/** Half-open interval on the video clock. Null means the whole episode. */
data class DanmakuRange(val startMs: Long, val endMs: Long)
