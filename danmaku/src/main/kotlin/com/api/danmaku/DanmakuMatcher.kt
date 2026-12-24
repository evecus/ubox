package com.api.danmaku

import java.text.Normalizer
import kotlin.math.abs

/**
 * Title normalization, season/episode parsing, and candidate ranking,
 * adapted from huangxd-/danmu_api (utils/common-util.js).
 */

private val DIGITS = mapOf(
    '零' to 0, '一' to 1, '二' to 2, '两' to 2, '三' to 3, '四' to 4, '五' to 5,
    '六' to 6, '七' to 7, '八' to 8, '九' to 9,
    '壹' to 1, '貳' to 2, '參' to 3, '肆' to 4, '伍' to 5, '陸' to 6, '柒' to 7,
    '捌' to 8, '玖' to 9,
)
private val UNITS = mapOf('十' to 10, '百' to 100, '千' to 1000, '拾' to 10, '佰' to 100, '仟' to 1000)

fun convertChineseNumber(raw: String): Int {
    if (raw.matches(Regex("^\\d+$"))) return raw.toIntOrNull() ?: 0
    var result = 0
    var current = 0
    var lastUnit = 1
    for (char in raw) {
        val digit = DIGITS[char]
        val unit = UNITS[char]
        if (digit != null) {
            current = digit
        } else if (unit != null) {
            if (current == 0) current = 1
            result = if (unit >= lastUnit) current * unit else result + current * unit
            lastUnit = unit
            current = 0
        }
    }
    if (current > 0) result += current
    return result
}

fun sanitizeSearchKeyword(str: String): String =
    str.replace(Regex("[\\u200B-\\u200F\\uFEFF]"), "").trim()

fun stripNonTitleChars(str: String): String {
    if (str.isEmpty()) return ""
    val nfkc = Normalizer.normalize(str, Normalizer.Form.NFKC)
    return nfkc.replace(Regex("[^\\u4e00-\\u9fa5\\u3400-\\u4DBF\\u3040-\\u30ff\\uAC00-\\uD7AFa-zA-Z0-9]"), "")
        .lowercase()
}

private val EXPLICIT_SEASON_REGEX =
    Regex("(?:第\\s*([0-9一二两三四五六七八九十百千万]+)\\s*[季期部])|(?:S(?:eason)?\\s*(\\d+))|(?:Part\\s*(\\d+))", RegexOption.IGNORE_CASE)

fun getExplicitSeasonNumber(text: String): Int? {
    if (text.isEmpty()) return null
    val match = EXPLICIT_SEASON_REGEX.find(text) ?: return null
    val token = match.groupValues[1].ifEmpty { match.groupValues[2] }.ifEmpty { match.groupValues[3] }
    if (token.isEmpty()) return null
    val num = convertChineseNumber(token)
    return if (num > 0) num else null
}

fun stripSeasonSuffix(text: String): String =
    text.replace(Regex("(?:season|s|第)\\s*[0-9一二两三四五六七八九十]+\\s*(?:季|期|部(?!分))?", RegexOption.IGNORE_CASE), "").trim()

private val CN_EPISODE_REGEX = Regex("第\\s*0*(\\d{1,4})\\s*[集话回期]")
private val EN_EPISODE_REGEX = Regex("(?:^|\\b)(?:EP|E)\\s*0*(\\d{1,4})(?:\\b|$)", RegexOption.IGNORE_CASE)
private val TRAILING_EPISODE_REGEX = Regex("_0*(\\d{1,4})$")

fun extractEpisodeNumberFromTitle(title: String): Int? {
    if (title.isEmpty()) return null
    val clean = title.trim()
    if (clean.matches(Regex("^\\d{1,4}$"))) return clean.toIntOrNull()
    CN_EPISODE_REGEX.find(clean)?.let { return it.groupValues[1].toIntOrNull() }
    EN_EPISODE_REGEX.find(clean)?.let { return it.groupValues[1].toIntOrNull() }
    TRAILING_EPISODE_REGEX.find(clean)?.let { return it.groupValues[1].toIntOrNull() }
    return null
}

fun titleMatches(
    title: String,
    query: String,
    parsedSeason: Int? = null,
    threshold: Double = 0.8,
): Boolean {
    if (title.isEmpty() || query.isEmpty()) return false
    val t = stripNonTitleChars(title)
    val q = stripNonTitleChars(query)
    if (t.isEmpty() || q.isEmpty()) return false

    val querySeason = parsedSeason ?: getExplicitSeasonNumber(query)
    if (querySeason != null) {
        val titleSeason = getExplicitSeasonNumber(title)
        if (querySeason > 1 && titleSeason != null && titleSeason != querySeason) return false
        if (querySeason == 1 && titleSeason != null && titleSeason != 1) return false
    }

    val qList = mutableListOf(q)
    if (querySeason != null && parsedSeason == null) {
        val stripped = stripNonTitleChars(stripSeasonSuffix(query))
        if (stripped.isNotEmpty() && stripped != q) qList.add(stripped)
    }

    if (qList.any { kw -> t.contains(kw) || kw.contains(t) }) return true

    return qList.any { kw ->
        if (abs(t.length - kw.length) > maxOf(t.length, kw.length) * 0.7 || kw.matches(Regex("^[a-z0-9]+$"))) {
            return@any false
        }
        var matched = 0
        var idx = 0
        for (ch in kw) {
            val found = t.indexOf(ch, idx)
            if (found != -1) {
                matched++
                idx = found + 1
            }
        }
        if (kw.isEmpty()) false else matched.toDouble() / kw.length >= threshold
    }
}

fun mapMediaTypeToChinese(type: MediaType?): String? = when (type) {
    MediaType.MOVIE -> "电影"
    MediaType.TV -> "电视剧"
    MediaType.ANIME -> "动漫"
    MediaType.VARIETY -> "综艺"
    MediaType.DOC -> "纪录片"
    null -> null
}

fun scoreCandidate(
    candidate: DanmakuCandidate,
    queryTitle: String,
    aliases: List<String>,
    year: Int? = null,
    type: MediaType? = null,
    preferredPlatform: DanmakuPlatform? = null,
): Int {
    val normCand = stripNonTitleChars(candidate.title)
    val normQuery = stripNonTitleChars(queryTitle)
    var score = 0

    if (normCand == normQuery) score += 100
    else if (normCand.startsWith(normQuery) || normQuery.startsWith(normCand)) score += 75
    else if (titleMatches(candidate.title, queryTitle)) score += 55
    else if (aliases.any { titleMatches(candidate.title, it) }) score += 45
    else if (candidate.aliases.any { titleMatches(it, queryTitle) }) score += 45
    else return -1

    val querySeason = getExplicitSeasonNumber(queryTitle)
    val candSeason = getExplicitSeasonNumber(candidate.title)
    if (querySeason != null) {
        if (candSeason == querySeason) score += 25
        else if (querySeason == 1 && candSeason == null) score += 15
        else if (candSeason != null && candSeason != querySeason) score -= 60
    } else if (candSeason != null && candSeason > 1) {
        score -= 20
    }

    if (year != null && candidate.year != null) {
        val diff = abs(year - candidate.year)
        if (diff == 0) score += 30
        else if (diff == 1) score += 10
        else score -= minOf(40, diff * 10)
    }

    val wantedType = mapMediaTypeToChinese(type)
    if (wantedType != null && candidate.type != null) {
        if (candidate.type.contains(wantedType)) score += 20
        else if (type == MediaType.MOVIE && !candidate.type.contains("电影")) score -= 35
        else if (type != MediaType.MOVIE && candidate.type.contains("电影")) score -= 35
    }

    if (preferredPlatform != null && candidate.platform == preferredPlatform) score += 12
    return score
}

fun pickEpisodeLink(
    links: List<DanmakuEpisodeLink>,
    episode: Int,
    episodeTitle: String? = null,
    isMovie: Boolean = false,
): DanmakuEpisodeLink? {
    if (links.isEmpty()) return null
    if (isMovie || (episode == 1 && links.size == 1)) return links.first()

    if (episodeTitle != null) {
        val cleanTarget = stripNonTitleChars(episodeTitle)
        val dateMatch = Regex("(20\\d{2}[-./]?\\d{2}[-./]?\\d{2})").find(episodeTitle)
        if (dateMatch != null) {
            val compactDate = dateMatch.groupValues[1].replace(Regex("[-./]"), "")
            val byDate = links.firstOrNull { it.title.replace(Regex("[-./]"), "").contains(compactDate) }
            if (byDate != null) return byDate
        }
        if (cleanTarget.length >= 3) {
            val byTitle = links.firstOrNull { link ->
                val norm = stripNonTitleChars(link.title)
                norm == cleanTarget || norm.contains(cleanTarget) || cleanTarget.contains(norm)
            }
            if (byTitle != null) return byTitle
        }
    }

    links.firstOrNull { it.number == episode }?.let { return it }
    links.firstOrNull { extractEpisodeNumberFromTitle(it.title) == episode }?.let { return it }
    return links.getOrNull(episode - 1)
}
