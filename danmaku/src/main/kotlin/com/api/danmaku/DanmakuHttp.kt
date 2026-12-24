package com.api.danmaku

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.net.URI
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

const val DEFAULT_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

data class DanmakuHttpOptions(
    val method: String = "GET",
    val headers: Map<String, String> = emptyMap(),
    val body: String? = null,
    val timeoutMs: Long = 7000,
    val maxBytes: Int = 4 * 1024 * 1024,
    val followRedirects: Boolean = true,
    val rawBinary: Boolean = false,
    val decompressBrotli: Boolean = false,
)

data class DanmakuHttpResponse(
    val status: Int,
    val headers: Map<String, String>,
    val body: ByteArray,
    val text: String,
)

data class DanmakuJsonResponse(
    val status: Int,
    val headers: Map<String, String>,
    val data: JSONObject?,
)

class DanmakuHttpException(message: String) : IOException(message)

/** Rejects non-public URLs (SSRF guard), matching the desktop/mobile network policy. */
fun validatePublicUrl(rawUrl: String): URI {
    val uri = URI.create(rawUrl)
    val scheme = uri.scheme?.lowercase(Locale.ROOT)
    if (scheme != "http" && scheme != "https") throw DanmakuHttpException("Unsupported URL scheme")
    if (!uri.userInfo.isNullOrEmpty()) throw DanmakuHttpException("URL credentials are not allowed")
    val host = uri.host?.lowercase(Locale.ROOT)?.trimEnd('.')?.trim('[', ']')
    if (host.isNullOrEmpty()) throw DanmakuHttpException("Missing host")
    if (Regex("(?:^|\\.)(?:localhost|local|internal|test|invalid)$").containsMatchIn(host)) {
        throw DanmakuHttpException("Non-public host")
    }
    if (isIpLiteral(host) && !isPublicIp(host)) throw DanmakuHttpException("Non-public IP address")
    return uri
}

private fun isIpLiteral(host: String): Boolean =
    host.toInetAddressOrNull() != null

private fun String.toInetAddressOrNull(): InetAddress? = try {
    InetAddress.getByName(this)
} catch (_: Exception) {
    null
}

private fun isPublicIp(host: String): Boolean {
    val addr = host.toInetAddressOrNull() ?: return false
    val bytes = addr.address
    if (bytes.size == 4) {
        val a = bytes[0].toInt() and 0xFF
        val b = bytes[1].toInt() and 0xFF
        if (a == 10 || a == 127 || a == 0) return false
        if (a == 172 && b in 16..31) return false
        if (a == 192 && b == 168) return false
        if (a == 169 && b == 254) return false
        if (a == 100 && b in 64..127) return false
        if (a >= 224) return false
        return true
    }
    if (bytes.size == 16) {
        val first = bytes[0].toInt() and 0xFF
        if (first == 0 || first == 0xFC || first == 0xFD || first == 0xFE) return false
        if (first == 0xFF && bytes.all { it == 0xFF.toByte() }) return false
        return true
    }
    return false
}

class DanmakuHttpClient(
    private val baseClient: OkHttpClient = OkHttpClient(),
) {
    suspend fun request(rawUrl: String, options: DanmakuHttpOptions = DanmakuHttpOptions(), depth: Int = 0): DanmakuHttpResponse {
        val uri = validatePublicUrl(rawUrl)
        if (depth > 4) throw DanmakuHttpException("Too many redirects")

        val encoding = when {
            options.decompressBrotli -> "br"
            options.rawBinary -> "identity"
            else -> "gzip, deflate, br"
        }
        val headers = linkedMapOf<String, String>(
            "User-Agent" to DEFAULT_UA,
            "Accept" to "application/json, text/plain, */*",
            "Accept-Encoding" to encoding,
        )
        headers.putAll(options.headers)

        val builder = Request.Builder()
            .url(uri.toString())
            .headers(okhttp3.Headers.Builder().apply {
                for ((k, v) in headers) add(k, v)
            }.build())
        val bodyBytes = options.body?.toByteArray(Charsets.UTF_8)
        if (bodyBytes != null) {
            val requestContentType = headers.entries
                .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
                ?.value?.toMediaTypeOrNull()
                ?: "application/json; charset=utf-8".toMediaType()
            builder.method(
                options.method.uppercase(Locale.ROOT),
                bodyBytes.toRequestBody(requestContentType),
            )
        } else {
            builder.method(options.method.uppercase(Locale.ROOT), null)
        }

        val client = baseClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .callTimeout(options.timeoutMs, TimeUnit.MILLISECONDS)
            .build()
        val call = client.newCall(builder.build())
        val response = call.executeCancellable()
        response.use { res ->
            val status = res.code
            val location = res.header("Location")
            if (options.followRedirects && status in setOf(301, 302, 303, 307, 308) && !location.isNullOrEmpty()) {
                val next = URI.create(uri.toString()).resolve(location)?.toString() ?: location
                return request(next, options, depth + 1)
            }
            val normalizedHeaders = res.headers.names().associateWith { name ->
                res.headers.values(name).joinToString("; ")
            }.mapKeys { it.key.lowercase(Locale.ROOT) }
            val rawBody = readBoundedBody(res, options.maxBytes)
            val body = when {
                options.decompressBrotli -> decompressBrotli(rawBody)
                options.rawBinary -> rawBody
                else -> decompressByEncoding(rawBody, normalizedHeaders["content-encoding"])
            }
            val text = if (options.rawBinary || options.decompressBrotli) "" else {
                String(body, Charsets.UTF_8).removePrefix("\uFEFF")
            }
            return DanmakuHttpResponse(status, normalizedHeaders, body, text)
        }
    }

    suspend fun getJson(url: String, options: DanmakuHttpOptions = DanmakuHttpOptions()): DanmakuJsonResponse =
        parseJson(request(url, options.copy(method = "GET")))

    suspend fun postJson(url: String, body: String, options: DanmakuHttpOptions = DanmakuHttpOptions()): DanmakuJsonResponse =
        parseJson(request(url, options.copy(method = "POST", body = body)))

    private fun parseJson(response: DanmakuHttpResponse): DanmakuJsonResponse {
        if (response.status !in 200..299 || response.text.isEmpty()) {
            return DanmakuJsonResponse(response.status, response.headers, null)
        }
        return DanmakuJsonResponse(
            response.status,
            response.headers,
            try { JSONObject(response.text) } catch (_: Exception) { null },
        )
    }
}

private suspend fun Call.executeCancellable(): Response =
    suspendCancellableCoroutine { cont ->
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                if (cont.isActive) cont.resume(response)
                else response.close()
            }
        })
        cont.invokeOnCancellation { cancel() }
    }

private fun readBoundedBody(response: Response, maxBytes: Int): ByteArray {
    val source = response.body?.source() ?: return ByteArray(0)
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(8192)
    var total = 0
    while (true) {
        val read = source.read(buf)
        if (read == -1) break
        total += read
        if (total > maxBytes) throw DanmakuHttpException("Response too large")
        out.write(buf, 0, read)
    }
    return out.toByteArray()
}

/** Runs suspend tasks with bounded concurrency, stopping dispatch when [isActive] becomes false. */
suspend fun <T, R> runPool(
    items: List<T>,
    concurrency: Int,
    isActive: () -> Boolean = { true },
    worker: suspend (T, Int) -> R,
): List<R?> {
    if (items.isEmpty()) return emptyList()
    val limit = maxOf(1, minOf(concurrency, items.size))
    val results = arrayOfNulls<Any>(items.size)
    val nextIndex = AtomicInteger(0)
    coroutineScope {
        repeat(limit) {
            launch {
                while (isActive()) {
                    val current = nextIndex.getAndIncrement()
                    if (current >= items.size) break
                    @Suppress("UNCHECKED_CAST")
                    results[current] = worker(items[current], current) as R?
                }
            }
        }
    }
    @Suppress("UNCHECKED_CAST")
    return results.toList() as List<R?>
}

fun buildQueryString(params: Map<String, Any?>): String =
    params.entries
        .filter { it.value != null }
        .joinToString("&") { (k, v) ->
            "${encodeQueryComponent(k)}=${encodeQueryComponent(v.toString())}"
        }

fun encodeQueryComponent(value: String): String =
    java.net.URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")

// Keep CancellationException import used by callers of runPool on coroutine cancellation.
internal fun isCancellation(e: Throwable): Boolean = e is CancellationException
