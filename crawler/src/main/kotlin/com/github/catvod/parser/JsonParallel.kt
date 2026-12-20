package com.github.catvod.parser

import android.util.Base64
import com.github.catvod.crawler.SpiderDebug
import com.github.catvod.net.OkHttp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.Callable
import java.util.concurrent.CompletionService
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * json 解析接口并发调用, 取第一个成功结果 (对齐 NovaTV JsonParallel).
 * 用协程封装: 在 IO 线程池里跑并发任务, 拿到第一个结果后取消其余.
 */
object JsonParallel {

    @Volatile
    private var cancelFlag = false

    suspend fun parse(jx: LinkedHashMap<String, String>, url: String): JSONObject = withContext(Dispatchers.IO) {
        if (jx.isEmpty()) return@withContext JSONObject()
        cancelFlag = false
        val executor = Executors.newFixedThreadPool(5)
        val completion: CompletionService<JSONObject> = ExecutorCompletionService(executor)
        val futures = ArrayList<Future<JSONObject>>()

        try {
            for ((name, parseUrl) in jx) {
                futures.add(completion.submit(Callable {
                    try {
                        if (cancelFlag) return@Callable JSONObject()
                        val req = getReqHeader(parseUrl)
                        val realUrl = req.remove("url") ?: parseUrl
                        val headers = Headers.Builder().apply { req.forEach { k, v -> add(k, v) } }.build()
                        val request = Request.Builder().url(realUrl + url).headers(headers).build()
                        val response = OkHttp.client().newCall(request).execute()
                        val json = response.use { it.body?.string() ?: "" }
                        val result = ParseUtils.jsonParse(url, json) ?: JSONObject()
                        if (result.length() > 0) result.put("jxFrom", name)
                        result
                    } catch (_: Throwable) {
                        JSONObject()
                    }
                }))
            }

            for (i in futures.indices) {
                if (cancelFlag) break
                val done = try {
                    completion.take().get()
                } catch (_: Throwable) {
                    JSONObject()
                }
                if (done.has("url") && done.optString("url").isNotEmpty()) {
                    cancelFlag = true
                    futures.forEach { it.cancel(true) }
                    executor.shutdownNow()
                    return@withContext done
                }
            }
        } catch (th: Throwable) {
            SpiderDebug.log(th)
        } finally {
            executor.shutdownNow()
        }
        JSONObject()
    }

    fun cancel() {
        cancelFlag = true
    }

    /** 对齐 NovaTV getReqHeader: 解出 cat_ext 里的 header. */
    private fun getReqHeader(url: String): HashMap<String, String> {
        val map = HashMap<String, String>()
        map["url"] = url
        try {
            val start = url.indexOf("cat_ext=")
            if (start >= 0) {
                val end = url.indexOf('&', start).let { if (it < 0) url.length else it }
                val ext = String(Base64.decode(url.substring(start + 8, end), Base64.DEFAULT or Base64.URL_SAFE or Base64.NO_WRAP))
                val newUrl = url.substring(0, start) + url.substring(end)
                val obj = JSONObject(ext)
                obj.optJSONObject("header")?.let { h ->
                    h.keys().forEach { key -> map[key] = h.optString(key, "") }
                }
                map["url"] = newUrl
            }
        } catch (_: Throwable) {
        }
        return map
    }
}
