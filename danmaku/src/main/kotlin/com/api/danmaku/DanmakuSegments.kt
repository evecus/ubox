package com.api.danmaku

fun segmentIndices(
    count: Int,
    spanMs: Long,
    range: DanmakuRange? = null,
    limit: Int = MAX_SEGMENTS_PER_EPISODE,
): List<Int> {
    if (count <= 0 || spanMs <= 0) return emptyList()
    val start = if (range != null) maxOf(0, (range.startMs / spanMs).toInt()) else 0
    val end = minOf(
        count,
        start + limit,
        if (range != null) ((range.endMs + spanMs - 1) / spanMs).toInt() else Int.MAX_VALUE,
    )
    if (end <= start) return emptyList()
    return (start until end).toList()
}
