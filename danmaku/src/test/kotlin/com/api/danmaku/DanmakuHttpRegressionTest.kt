package com.api.danmaku

import com.api.danmaku.sources.YoukuSource
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DanmakuHttpRegressionTest {

    @Test
    fun `preserves explicit POST content type`() = runBlocking {
        var contentType: String? = null
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            contentType = chain.request().body?.contentType().toString()
            jsonResponse(chain.request(), """{"ok":true}""")
        }.build()

        val res = DanmakuHttpClient(client).postJson(
            "https://acs.youku.com/h5/mopen.youku.danmu.list/1.0/",
            "data=%7B%7D",
            DanmakuHttpOptions(
                headers = mapOf("Content-Type" to "application/x-www-form-urlencoded"),
            ),
        )
        assertEquals("application/x-www-form-urlencoded", contentType)
        assertEquals(true, res.data?.optBoolean("ok"))
    }

    @Test
    fun `parses Youku top-level duration and form encoded danmu response`() = runBlocking {
        val contentTypes = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url.toString()
            val requestContentType = chain.request().body?.contentType()?.toString()
            if (requestContentType != null) contentTypes.add(requestContentType)
            val body = when {
                url.contains("videos/show.json") -> """{"duration":"1559.97"}"""
                url.contains("weakget") -> """{"data":{}}"""
                url.contains("mopen.youku.danmu.list") -> {
                    val inner = JSONObject()
                        .put("code", "0")
                        .put("data", JSONObject().put("result", JSONArray().put(
                            JSONObject().put("content", "真实弹幕").put("playat", 1500),
                        )))
                    JSONObject().put("data", JSONObject().put("result", inner.toString())).toString()
                }
                else -> "{}"
            }
            val headers = if (url.contains("weakget")) {
                mapOf("Set-Cookie" to "_m_h5_tk=abcdef123456_1798082684799; _m_h5_tk_enc=token;")
            } else emptyMap()
            jsonResponse(chain.request(), body, headers)
        }.build()

        val comments = YoukuSource(DanmakuHttpClient(client))
            .comments("https://v.youku.com/v_show/id_XNjQ4MDE0ODQ3Mg==.html")
        assertTrue("expected Youku comments", comments.isNotEmpty())
        assertEquals("真实弹幕", comments.first().text)
        assertEquals(1.5, comments.first().time, 0.0)
        assertTrue(contentTypes.all { it == "application/x-www-form-urlencoded" })
    }

    private fun jsonResponse(
        request: okhttp3.Request,
        body: String,
        headers: Map<String, String> = emptyMap(),
    ): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("OK")
        .body(body.toResponseBody("application/json".toMediaType()))
        .apply { headers.forEach { (k, v) -> header(k, v) } }
        .build()
}
