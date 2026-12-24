package com.api.danmaku

import org.brotli.dec.BrotliInputStream
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.GZIPInputStream
import java.util.zip.InflaterInputStream
import kotlin.math.round
import kotlin.math.roundToInt

fun md5Hex(input: String): String = md5Hex(input.toByteArray(StandardCharsets.UTF_8))

fun md5Hex(input: ByteArray): String {
    val digest = MessageDigest.getInstance("MD5").digest(input)
    val sb = StringBuilder(32)
    for (b in digest) sb.append(HEX[(b.toInt() ushr 4) and 0x0f]).append(HEX[b.toInt() and 0x0f])
    return sb.toString()
}

private const val HEX = "0123456789abcdef"

fun utf8ToBase64(input: String): String =
    Base64.getEncoder().encodeToString(input.toByteArray(StandardCharsets.UTF_8))

private val HTML_ENTITY_MAP = mapOf(
    "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to " ",
)
private val HTML_ENTITY_REGEX = Regex("&(#x?[0-9a-fA-F]+|[a-zA-Z]+);")

fun decodeHtmlEntities(input: String): String {
    if (input.isEmpty() || !input.contains('&')) return input
    return HTML_ENTITY_REGEX.replace(input) { match ->
        val entity = match.groupValues[1]
        if (entity.startsWith("#")) {
            val code = try {
                if (entity[1].lowercaseChar() == 'x') entity.substring(2).toInt(16)
                else entity.substring(1).toInt(10)
            } catch (_: NumberFormatException) {
                return@replace match.value
            }
            if (code > 0 && code <= 0x10FFFF) {
                try { String(Character.toChars(code)) } catch (_: IllegalArgumentException) { match.value }
            } else match.value
        } else {
            HTML_ENTITY_MAP[entity.lowercase()] ?: match.value
        }
    }
}

fun rgbToInt(r: Any?, g: Any?, b: Any?): Int {
    val rv = toFiniteDouble(r) ?: return -1
    val gv = toFiniteDouble(g) ?: return -1
    val bv = toFiniteDouble(b) ?: return -1
    val ri = rv.coerceIn(0.0, 255.0).roundToInt()
    val gi = gv.coerceIn(0.0, 255.0).roundToInt()
    val bi = bv.coerceIn(0.0, 255.0).roundToInt()
    return (ri shl 16) or (gi shl 8) or bi
}

fun rgbToInt(rgb: JSONObject?): Int {
    if (rgb == null) return -1
    return rgbToInt(rgb.opt("r"), rgb.opt("g"), rgb.opt("b"))
}

private fun toFiniteDouble(value: Any?): Double? {
    val d = when (value) {
        is Number -> value.toDouble()
        is String -> value.toDoubleOrNull() ?: return null
        else -> return null
    }
    return if (d.isFinite()) d else null
}

private val RGB_REGEX = Regex("^rgba?\\(\\s*(\\d{1,3})\\s*,\\s*(\\d{1,3})\\s*,\\s*(\\d{1,3})(?:\\s*,\\s*[\\d.]+)?\\s*\\)$", RegexOption.IGNORE_CASE)

fun parseColorInt(value: Any?, fallback: Int = 0xFFFFFF): Int {
    if (value is Number) {
        val d = value.toDouble()
        if (d.isFinite() && d >= 0 && d <= 0xFFFFFF) return floor(d).toInt()
        return fallback
    }
    val trimmed = (value as? String)?.trim() ?: return fallback
    if (trimmed.isEmpty()) return fallback
    val hex = when {
        trimmed.startsWith("#") -> trimmed.substring(1)
        trimmed.startsWith("0x", ignoreCase = true) -> trimmed.substring(2).let {
            if (it.length == 8) it.substring(2) else it
        }
        else -> null
    }
    if (hex != null) {
        if (hex.length == 6 && hex.all(::isHexDigit)) return hex.toInt(16)
        if (hex.length == 8 && hex.all(::isHexDigit)) return hex.substring(2).toInt(16)
        return fallback
    }
    RGB_REGEX.matchEntire(trimmed)?.let { m ->
        val c = rgbToInt(m.groupValues[1], m.groupValues[2], m.groupValues[3])
        if (c >= 0) return c
    }
    if (trimmed.length == 6 && trimmed.all(::isHexDigit)) return trimmed.toInt(16)
    if (trimmed.length == 8 && trimmed.all(::isHexDigit)) return trimmed.substring(2).toInt(16)
    val decimal = trimmed.toIntOrNull() ?: return fallback
    return if (decimal >= 0 && decimal <= 0xFFFFFF) decimal else fallback
}

private fun isHexDigit(c: Char): Boolean = c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

private fun floor(value: Double): Double = kotlin.math.floor(value)

fun normalizeMode(mode: Int): Int = when (mode) {
    4 -> 4
    5 -> 5
    else -> 1
}

fun decompressBrotli(bytes: ByteArray): ByteArray {
    if (bytes.isEmpty()) return bytes
    return BrotliInputStream(ByteArrayInputStream(bytes)).use { it.readBytes() }
}

private fun decompressBody(bytes: ByteArray, contentEncoding: String?): ByteArray {
    val enc = contentEncoding?.lowercase()?.trim() ?: return bytes
    if (enc.isEmpty() || enc == "identity") return bytes
    try {
        return when {
            enc.contains("br") -> decompressBrotli(bytes)
            enc.contains("gzip") -> GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readBytes() }
            enc.contains("deflate") -> try {
                InflaterInputStream(ByteArrayInputStream(bytes)).use { it.readBytes() }
            } catch (_: Exception) {
                InflaterInputStream(ByteArrayInputStream(bytes), java.util.zip.Inflater(true)).use { it.readBytes() }
            }
            else -> bytes
        }
    } catch (_: Exception) {
        return bytes
    }
}

fun decompressByEncoding(bytes: ByteArray, contentEncoding: String?): ByteArray =
    decompressBody(bytes, contentEncoding)

/** Minimal protobuf wire reader: only numeric and length-delimited fields are consumed. */
private fun readVarint(bytes: ByteArray, offset: Int): Pair<Long, Int> {
    var result = 0L
    var factor = 1L
    var pos = offset
    while (pos < bytes.size && pos - offset < 10) {
        val b = bytes[pos++].toInt() and 0x7F
        result += b * factor
        if ((bytes[pos - 1].toInt() and 0x80) == 0) break
        factor *= 128
    }
    return result to pos
}

private fun readLengthDelimited(bytes: ByteArray, offset: Int): Pair<ByteArray, Int> {
    val (length, start) = readVarint(bytes, offset)
    val end = minOf(bytes.size, start + maxOf(0L, length).toInt())
    return bytes.copyOfRange(start, end) to end
}

private fun skipField(bytes: ByteArray, offset: Int, wireType: Int): Int = when (wireType) {
    0 -> readVarint(bytes, offset).second
    1 -> offset + 8
    2 -> readLengthDelimited(bytes, offset).second
    5 -> offset + 4
    else -> -1
}

fun parseBilibiliDanmakuBytes(bytes: ByteArray): List<RawDanmakuComment> {
    val out = mutableListOf<RawDanmakuComment>()
    var offset = 0
    while (offset < bytes.size) {
        val (key, afterKey) = readVarint(bytes, offset)
        val fieldNumber = (key ushr 3).toInt()
        val wireType = (key and 0x07).toInt()
        offset = afterKey
        if (fieldNumber != 1 || wireType != 2) {
            val skipped = skipField(bytes, offset, wireType)
            if (skipped <= offset || skipped > bytes.size) break
            offset = skipped
            continue
        }
        val (msgBytes, nextOffset) = readLengthDelimited(bytes, offset)
        offset = nextOffset
        var inner = 0
        var progress = 0L
        var mode = 1
        var color = 0xFFFFFF
        var content = ""
        var likes = 0
        while (inner < msgBytes.size) {
            val (tag, afterTag) = readVarint(msgBytes, inner)
            val fn = (tag ushr 3).toInt()
            val wt = (tag and 0x07).toInt()
            inner = afterTag
            if (wt == 0) {
                val (value, next) = readVarint(msgBytes, inner)
                inner = next
                when (fn) {
                    2 -> progress = value
                    3 -> mode = value.toInt()
                    5 -> color = value.toInt()
                    15 -> likes = value.toInt()
                }
            } else if (wt == 2) {
                val (valueBytes, next) = readLengthDelimited(msgBytes, inner)
                inner = next
                if (fn == 7) content = String(valueBytes, StandardCharsets.UTF_8)
            } else {
                val skipped = skipField(msgBytes, inner, wt)
                if (skipped <= inner || skipped > msgBytes.size) break
                inner = skipped
            }
        }
        if (content.isNotEmpty()) {
            out.add(RawDanmakuComment(maxOf(0.0, progress / 1000.0), normalizeMode(mode), parseColorInt(color), content, likes))
        }
    }
    return out
}

private data class ProtoField(val number: Int, val wireType: Int, val bytes: ByteArray?, val value: String?)

private fun parseIqiyiProtoFields(bytes: ByteArray): List<ProtoField> {
    val fields = mutableListOf<ProtoField>()
    var offset = 0
    while (offset < bytes.size) {
        val (key, afterKey) = readVarint(bytes, offset)
        offset = afterKey
        val number = (key ushr 3).toInt()
        val wireType = (key and 0x07).toInt()
        if (number == 0) break
        when (wireType) {
            0 -> {
                val (value, next) = readVarint(bytes, offset)
                fields.add(ProtoField(number, wireType, null, value.toString()))
                offset = next
            }
            1 -> offset += 8
            2 -> {
                val (raw, next) = readLengthDelimited(bytes, offset)
                fields.add(ProtoField(number, wireType, raw, String(raw, StandardCharsets.UTF_8)))
                offset = next
            }
            5 -> offset += 4
            else -> break
        }
    }
    return fields
}

fun parseIqiyiProtoDanmaku(bytes: ByteArray): List<RawDanmakuComment> {
    val out = mutableListOf<RawDanmakuComment>()
    for (field in parseIqiyiProtoFields(bytes)) {
        if (field.number != 6 || field.bytes == null) continue
        val block = parseIqiyiProtoFields(field.bytes)
        val blockShowTime = block.firstOrNull { it.number == 1 }?.value ?: "0"
        for (itemField in block) {
            if (itemField.number != 2 || itemField.bytes == null) continue
            val item = parseIqiyiProtoFields(itemField.bytes)
            val content = item.firstOrNull { it.number == 2 }?.value ?: continue
            val showTime = (item.firstOrNull { it.number == 6 }?.value ?: blockShowTime).toDoubleOrNull() ?: 0.0
            val colorHex = item.firstOrNull { it.number == 8 }?.value ?: "ffffff"
            val likeCount = item.firstOrNull { it.number == 14 }?.value?.toIntOrNull() ?: 0
            out.add(RawDanmakuComment(
                time = if (showTime.isFinite() && showTime >= 0) showTime else 0.0,
                mode = 1,
                color = parseColorInt(colorHex),
                text = decodeHtmlEntities(content),
                likes = likeCount,
            ))
        }
    }
    return out
}

fun parseIqiyiXmlDanmaku(xml: String): List<RawDanmakuComment> {
    fun extract(tag: String): List<String> {
        val regex = Regex("<$tag>([\\s\\S]*?)</$tag>")
        return regex.findAll(xml).map { it.groupValues[1] }.toList()
    }
    val contents = extract("content")
    val showTimes = extract("showTime")
    val colors = extract("color")
    val likes = extract("likeCount")
    val out = mutableListOf<RawDanmakuComment>()
    for (i in contents.indices) {
        val text = decodeHtmlEntities(contents[i]).trim()
        if (text.isEmpty()) continue
        val t = showTimes.getOrNull(i)?.toDoubleOrNull() ?: 0.0
        out.add(RawDanmakuComment(
            time = if (t.isFinite() && t >= 0) t else 0.0,
            mode = 1,
            color = parseColorInt(colors.getOrNull(i) ?: "ffffff"),
            text = text,
            likes = likes.getOrNull(i)?.toIntOrNull() ?: 0,
        ))
    }
    return out
}

fun parseIqiyiDecompressedPayload(payload: ByteArray): List<RawDanmakuComment> {
    if (payload.isEmpty()) return emptyList()
    return if (payload[0] == '<'.code.toByte()) parseIqiyiXmlDanmaku(String(payload, StandardCharsets.UTF_8))
    else parseIqiyiProtoDanmaku(payload)
}

fun timeToSeconds(raw: String): Double {
    if (raw.isBlank()) return 0.0
    val parts = raw.trim().split(':').mapNotNull { it.toDoubleOrNull() }
    if (parts.isEmpty() || parts.any { !it.isFinite() || it < 0 }) return 0.0
    return when (parts.size) {
        3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
        2 -> parts[0] * 60 + parts[1]
        else -> parts[0]
    }
}

fun normalizeAndThinDanmaku(
    raw: List<RawDanmakuComment>,
    maxComments: Int = MAX_COMMENTS_PER_EPISODE,
): Pair<List<DanmakuComment>, Int> {
    val totalRaw = raw.size
    if (totalRaw == 0) return emptyList<DanmakuComment>() to 0

    val bucketSeen = LinkedHashMap<String, RawDanmakuComment>()
    for (item in raw) {
        if (!item.time.isFinite() || item.time < 0) continue
        val cleanText = item.text.replace(Regex("[\\r\\n\\t]+"), " ").trim()
        if (cleanText.isEmpty()) continue
        val text = if (cleanText.length > MAX_COMMENT_TEXT_LENGTH) cleanText.substring(0, MAX_COMMENT_TEXT_LENGTH) else cleanText
        val bucket = floor(item.time / 30).toLong()
        val key = "$bucket:$text"
        val existing = bucketSeen[key]
        if (existing == null) {
            bucketSeen[key] = RawDanmakuComment(
                time = round(item.time * 100) / 100,
                mode = normalizeMode(item.mode),
                color = parseColorInt(item.color),
                text = text,
                likes = item.likes,
            )
        } else {
            var nextTime = existing.time
            var nextLikes = existing.likes
            var nextColor = existing.color
            if (item.time < existing.time) nextTime = round(item.time * 100) / 100
            if (item.likes > existing.likes) {
                nextLikes = item.likes
                nextColor = parseColorInt(item.color)
            }
            bucketSeen[key] = existing.copy(time = nextTime, likes = nextLikes, color = nextColor)
        }
    }

    val deduped = bucketSeen.values.sortedBy { it.time }
    val selected = if (maxComments > 0 && deduped.size > maxComments) {
        val interval = deduped.size.toDouble() / maxComments
        List(maxComments) { i -> deduped[floor(i * interval).toInt()] }
    } else deduped

    val comments = selected.map { DanmakuComment(it.time, normalizeMode(it.mode), it.color, it.text) }
    return comments to totalRaw
}
