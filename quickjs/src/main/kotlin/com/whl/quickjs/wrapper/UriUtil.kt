package com.whl.quickjs.wrapper

import android.net.Uri
import android.text.TextUtils

/**
 * URI 解析工具 (原 UriUtil.java 迁移, 源自 ExoPlayer 的 RFC-3986 相对路径解析).
 */
object UriUtil {

    /** The length of arrays returned by [getUriIndices]. */
    private const val INDEX_COUNT = 4

    /** ':' 在 scheme 后的下标, 无 scheme 时为 -1. */
    private const val SCHEME_COLON = 0

    /** path 部分的下标. */
    private const val PATH = 1

    /** query 部分 (含 '?') 的下标. */
    private const val QUERY = 2

    /** fragment 部分 (含 '#') 的下标. */
    private const val FRAGMENT = 3

    /**
     * Like [resolve], but returns a [Uri] instead of a [String].
     */
    @JvmStatic
    fun resolveToUri(baseUri: String?, referenceUri: String?): Uri {
        return Uri.parse(resolve(baseUri, referenceUri))
    }

    /**
     * Performs relative resolution of a `referenceUri` with respect to a `baseUri`.
     *
     * The resolution is performed as specified by RFC-3986.
     */
    @JvmStatic
    fun resolve(baseUri: String?, referenceUri: String?): String {
        val uri = StringBuilder()

        // Map null onto empty string, to make the following logic simpler.
        val base = baseUri ?: ""
        val reference = referenceUri ?: ""

        val refIndices = getUriIndices(reference)
        if (refIndices[SCHEME_COLON] != -1) {
            // The reference is absolute. The target Uri is the reference.
            uri.append(reference)
            return removeDotSegments(uri, refIndices[PATH], refIndices[QUERY])
        }

        val baseIndices = getUriIndices(base)
        if (refIndices[FRAGMENT] == 0) {
            // The reference is empty or contains just the fragment part, then the target Uri is the
            // concatenation of the base Uri without its fragment, and the reference.
            return uri.append(base, 0, baseIndices[FRAGMENT]).append(reference).toString()
        }

        if (refIndices[QUERY] == 0) {
            // The reference starts with the query part. The target is the base up to (but excluding)
            // the query, plus the reference.
            return uri.append(base, 0, baseIndices[QUERY]).append(reference).toString()
        }

        if (refIndices[PATH] != 0) {
            // The reference has authority. The target is the base scheme plus the reference.
            val baseLimit = baseIndices[SCHEME_COLON] + 1
            uri.append(base, 0, baseLimit).append(reference)
            return removeDotSegments(uri, baseLimit + refIndices[PATH], baseLimit + refIndices[QUERY])
        }

        if (reference[refIndices[PATH]] == '/') {
            // The reference path is rooted. The target is the base scheme and authority (if any),
            // plus the reference.
            uri.append(base, 0, baseIndices[PATH]).append(reference)
            return removeDotSegments(uri, baseIndices[PATH], baseIndices[PATH] + refIndices[QUERY])
        }

        // The target Uri is the concatenation of the base Uri up to (but excluding) the last segment,
        // and the reference. This can be split into 2 cases:
        return if (baseIndices[SCHEME_COLON] + 2 < baseIndices[PATH]
            && baseIndices[PATH] == baseIndices[QUERY]
        ) {
            // Case 1: The base hier-part is just the authority, with an empty path. An additional '/'
            // is needed after the authority, before appending the reference.
            uri.append(base, 0, baseIndices[PATH]).append('/').append(reference)
            removeDotSegments(uri, baseIndices[PATH], baseIndices[PATH] + refIndices[QUERY] + 1)
        } else {
            // Case 2: Otherwise, find the last '/' in the base hier-part and append the reference
            // after it. If base hier-part has no '/', it could only mean that it is completely empty
            // or contains only one segment, in which case the whole hier-part is excluded and the
            // reference is appended right after the base scheme colon without an added '/'.
            val lastSlashIndex = base.lastIndexOf('/', baseIndices[QUERY] - 1)
            val baseLimit = if (lastSlashIndex == -1) baseIndices[PATH] else lastSlashIndex + 1
            uri.append(base, 0, baseLimit).append(reference)
            removeDotSegments(uri, baseIndices[PATH], baseLimit + refIndices[QUERY])
        }
    }

    /**
     * Returns true if the URI is starting with a scheme component, false otherwise.
     */
    @JvmStatic
    fun isAbsolute(uri: String?): Boolean {
        return uri != null && getUriIndices(uri)[SCHEME_COLON] != -1
    }

    /**
     * Removes query parameter from a URI, if present.
     */
    @JvmStatic
    fun removeQueryParameter(uri: Uri, queryParameterName: String?): Uri {
        val builder = uri.buildUpon()
        builder.clearQuery()
        for (key in uri.queryParameterNames) {
            if (key != queryParameterName) {
                for (value in uri.getQueryParameters(key)) {
                    builder.appendQueryParameter(key, value)
                }
            }
        }
        return builder.build()
    }

    /**
     * Removes dot segments from the path of a URI.
     */
    private fun removeDotSegments(uri: StringBuilder, offset: Int, limit: Int): String {
        var offset = offset
        var limit = limit
        if (offset >= limit) {
            // Nothing to do.
            return uri.toString()
        }
        if (uri[offset] == '/') {
            // If the path starts with a /, always retain it.
            offset++
        }
        // The first character of the current path segment.
        var segmentStart = offset
        var i = offset
        while (i <= limit) {
            val nextSegmentStart: Int
            if (i == limit) {
                nextSegmentStart = i
            } else if (uri[i] == '/') {
                nextSegmentStart = i + 1
            } else {
                i++
                continue
            }
            // We've encountered the end of a segment or the end of the path. If the final segment was
            // "." or "..", remove the appropriate segments of the path.
            if (i == segmentStart + 1 && uri[segmentStart] == '.') {
                // Given "abc/def/./ghi", remove "./" to get "abc/def/ghi".
                uri.delete(segmentStart, nextSegmentStart)
                limit -= nextSegmentStart - segmentStart
                i = segmentStart
            } else if (i == segmentStart + 2
                && uri[segmentStart] == '.'
                && uri[segmentStart + 1] == '.'
            ) {
                // Given "abc/def/../ghi", remove "def/../" to get "abc/ghi".
                val prevSegmentStart = uri.lastIndexOf("/", segmentStart - 2) + 1
                val removeFrom = if (prevSegmentStart > offset) prevSegmentStart else offset
                uri.delete(removeFrom, nextSegmentStart)
                limit -= nextSegmentStart - removeFrom
                segmentStart = prevSegmentStart
                i = prevSegmentStart
            } else {
                i++
                segmentStart = i
            }
        }
        return uri.toString()
    }

    /**
     * Calculates indices of the constituent components of a URI.
     */
    private fun getUriIndices(uriString: String?): IntArray {
        val indices = IntArray(INDEX_COUNT)
        if (TextUtils.isEmpty(uriString)) {
            indices[SCHEME_COLON] = -1
            return indices
        }
        val uri = uriString!!

        // Determine outer structure from right to left.
        // Uri = scheme ":" hier-part [ "?" query ] [ "#" fragment ]
        val length = uri.length
        var fragmentIndex = uri.indexOf('#')
        if (fragmentIndex == -1) {
            fragmentIndex = length
        }
        var queryIndex = uri.indexOf('?')
        if (queryIndex == -1 || queryIndex > fragmentIndex) {
            // '#' before '?': '?' is within the fragment.
            queryIndex = fragmentIndex
        }
        // Slashes are allowed only in hier-part so any colon after the first slash is part of the
        // hier-part, not the scheme colon separator.
        var schemeIndexLimit = uri.indexOf('/')
        if (schemeIndexLimit == -1 || schemeIndexLimit > queryIndex) {
            schemeIndexLimit = queryIndex
        }
        var schemeIndex = uri.indexOf(':')
        if (schemeIndex > schemeIndexLimit) {
            // '/' before ':'
            schemeIndex = -1
        }

        // Determine hier-part structure: hier-part = "//" authority path / path
        // This block can also cope with schemeIndex == -1.
        val hasAuthority = (schemeIndex + 2 < queryIndex
                && uri[schemeIndex + 1] == '/'
                && uri[schemeIndex + 2] == '/')
        var pathIndex: Int
        if (hasAuthority) {
            pathIndex = uri.indexOf('/', schemeIndex + 3) // find first '/' after "://"
            if (pathIndex == -1 || pathIndex > queryIndex) {
                pathIndex = queryIndex
            }
        } else {
            pathIndex = schemeIndex + 1
        }

        indices[SCHEME_COLON] = schemeIndex
        indices[PATH] = pathIndex
        indices[QUERY] = queryIndex
        indices[FRAGMENT] = fragmentIndex
        return indices
    }
}
