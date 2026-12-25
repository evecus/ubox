package com.api.danmaku.sources

import com.api.danmaku.DanmakuCandidate
import com.api.danmaku.DanmakuEpisodeLink
import com.api.danmaku.DanmakuPlatform
import com.api.danmaku.DanmakuRange
import com.api.danmaku.RawDanmakuComment
import org.json.JSONObject

interface DanmakuSource {
    val platform: DanmakuPlatform

    suspend fun search(keyword: String): List<DanmakuCandidate>
    suspend fun episodes(candidate: DanmakuCandidate): List<DanmakuEpisodeLink>
    suspend fun comments(episodeUrl: String, range: DanmakuRange? = null): List<RawDanmakuComment>
}

internal fun jsonNumber(obj: JSONObject?, key: String): Double? {
    val v = obj?.opt(key) ?: return null
    val d = when (v) {
        is Number -> v.toDouble()
        is String -> v.toDoubleOrNull() ?: return null
        else -> return null
    }
    return if (d.isFinite()) d else null
}

internal fun jsonInt(obj: JSONObject?, key: String, default: Int = 0): Int =
    jsonNumber(obj, key)?.toInt() ?: default
