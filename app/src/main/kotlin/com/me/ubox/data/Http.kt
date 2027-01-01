package com.me.ubox.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.InflaterInputStream

/**
 * Compose 侧 HTTP 小助手 (对照 Flutter 版 dart:http 的用法).
 *
 * - 默认 UA `okhttp/4.12.0` (豆瓣等对默认 UA 返回 418, 需桌面 UA, 见 [DoubanHot]);
 * - 手动兜底 gzip/zlib 魔数解压: OkHttp 已自动解 gzip, 但中间代理可能原样透传,
 *   与 Dart 版 `_decodeBody` 行为保持一致;
 * - 网络失败统一返回 null (调用方决定是否走引擎 OkHttp 兜底).
 */
object Http {

    const val DEFAULT_UA = "okhttp/4.12.0"

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    /**
     * 大体积下载专用 (弹幕 comment JSON 常有几 MB): 线路差 / 服务端要现抓数据时, 默认 20s 读超时太短.
     * 读超时放宽到 90s (服务端迟迟不出首字节也能等), 整个请求总时限 4 分钟兜底.
     */
    private val longClient: OkHttpClient = client.newBuilder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .callTimeout(240, TimeUnit.SECONDS)
        .build()

    /** 非 2xx / 空内容: 带原因抛出, 上层据此给出具体中文提示 (而不是统一"失败"). */
    class HttpFailure(val code: Int, message: String) : java.io.IOException(message)

    /** 大体积 GET (文本). 非 2xx / 空内容: 带原因抛出, 上层据此给出具体中文提示 (而不是统一"失败"). */
    suspend fun getTextLongOrThrow(
        url: String,
        ua: String = DEFAULT_UA,
    ): String = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(url).header("User-Agent", ua).get().build()
        longClient.newCall(request).execute().use { resp ->
            if (resp.code !in 200..299) throw HttpFailure(resp.code, "HTTP ${resp.code}")
            val bytes = resp.body?.bytes() ?: throw HttpFailure(0, "empty")
            if (bytes.isEmpty()) throw HttpFailure(0, "empty")
            decodeBody(bytes)
        }
    }

    /** 大体积 GET (字节, 组件 so 下载用). 失败抛 [HttpFailure] / IOException (不吞异常). */
    suspend fun getBytesLongOrThrow(
        url: String,
        ua: String = DEFAULT_UA,
    ): ByteArray = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(url).header("User-Agent", ua).get().build()
        longClient.newCall(request).execute().use { resp ->
            if (resp.code !in 200..299) throw HttpFailure(resp.code, "HTTP ${resp.code}")
            val bytes = resp.body?.bytes() ?: throw HttpFailure(0, "empty")
            if (bytes.isEmpty()) throw HttpFailure(0, "empty")
            bytes
        }
    }

    /** 把网络层异常翻译成一句中文 (设置页直接显示用). */
    fun describe(e: Throwable): String = when (e) {
        is HttpFailure -> if (e.code == 0) "响应为空" else "HTTP ${e.code}"
        is java.net.UnknownHostException -> "域名无法解析 (被墙或断网)"
        is java.net.ConnectException -> "连接失败"
        is java.net.SocketTimeoutException -> "连接或读取超时"
        is javax.net.ssl.SSLException -> "TLS 握手失败"
        is java.io.IOException -> "网络错误"
        else -> e.javaClass.simpleName
    }

    /** GET 文本. 失败/非 2xx/空 body 返回 null. */
    suspend fun getText(
        url: String,
        ua: String = DEFAULT_UA,
        headers: Map<String, String> = emptyMap(),
    ): String? = withContext(Dispatchers.IO) {
        get(url, ua, headers)?.let { decodeBody(it) }
    }

    /** GET 原始字节. 失败/非 2xx/空 body 返回 null. */
    suspend fun getBytes(
        url: String,
        ua: String = DEFAULT_UA,
        headers: Map<String, String> = emptyMap(),
        long: Boolean = false,
    ): ByteArray? = withContext(Dispatchers.IO) {
        get(url, ua, headers, if (long) longClient else client)
    }

    /** POST 表单. 失败/非 2xx/空 body 返回 null. */
    suspend fun postForm(
        url: String,
        fields: Map<String, String>,
        ua: String = DEFAULT_UA,
    ): String? = withContext(Dispatchers.IO) {
        try {
            val builder = okhttp3.FormBody.Builder()
            for ((k, v) in fields) builder.add(k, v)
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", ua)
                .post(builder.build())
                .build()
            client.newCall(request).execute().use { resp ->
                if (resp.code !in 200..299) return@withContext null
                val bytes = resp.body?.bytes() ?: return@withContext null
                if (bytes.isEmpty()) return@withContext null
                decodeBody(bytes)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun get(
        url: String,
        ua: String,
        headers: Map<String, String>,
        http: OkHttpClient = client,
    ): ByteArray? {
        return try {
            val builder = Request.Builder()
                .url(url)
                .header("User-Agent", ua)
            for ((k, v) in headers) {
                if (!k.equals("User-Agent", ignoreCase = true)) builder.header(k, v)
            }
            val request = builder.get().build()
            http.newCall(request).execute().use { resp ->
                if (resp.code !in 200..299) return@use null
                val bytes = resp.body?.bytes() ?: return@use null
                if (bytes.isEmpty()) null else bytes
            }
        } catch (_: Exception) {
            null
        }
    }

    /** gzip/zlib 魔数检测兜底解压, 再按 UTF-8 (允许畸形) 解码. */
    fun decodeBody(bytes: ByteArray): String {
        if (bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) {
            return try {
                String(gunzip(bytes), Charsets.UTF_8)
            } catch (_: Exception) {
                String(bytes, Charsets.UTF_8)
            }
        }
        if (bytes.size >= 2 && bytes[0] == 0x78.toByte()) {
            return try {
                String(inflate(bytes), Charsets.UTF_8)
            } catch (_: Exception) {
                String(bytes, Charsets.UTF_8)
            }
        }
        return String(bytes, Charsets.UTF_8)
    }

    private fun gunzip(bytes: ByteArray): ByteArray =
        GZIPInputStream(bytes.inputStream()).use { it.readBytes() }

    private fun inflate(bytes: ByteArray): ByteArray =
        InflaterInputStream(bytes.inputStream()).use { it.readBytes() }
}
