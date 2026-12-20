package com.github.catvod.server

import android.annotation.SuppressLint
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.github.catvod.crawler.SpiderDebug
import com.github.catvod.parser.VideoParseRuler
import com.mobile.js.App
import java.util.concurrent.atomic.AtomicBoolean

/**
 * WebView 嗅探器 (对齐 NovaTV PlayFragment 的 WebView 嗅探链).
 *
 * 用不挂窗口的 WebView 加载网盘/视频网页, 通过 shouldInterceptRequest 拦截资源请求,
 * 命中视频格式即回调 [SniffCallback.onFound].
 *  - 视频判定 -> VideoParseRuler.checkIsVideoForParse
 *  - onPageFinished -> 注入 host 对应的 clickSelector 脚本
 *  - shouldIntercept -> 按 filter 规则放行 / 识别视频 / 带上 Cookie
 *
 * 同一时刻只有一个嗅探任务: 新任务开始时旧任务按超时结束 (回调 onTimeout), 不会悬挂;
 * 每个任务有独立的代数 (generation), 过期任务遗留的超时定时器不会误伤新任务.
 * 所有 WebView 操作与回调都在主线程.
 */
object WebSniffer {

    data class Found(val url: String, val headers: Map<String, String>)

    interface SniffCallback {
        fun onFound(result: Found)
        fun onTimeout()
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    // 以下状态只在主线程读写.
    private var webView: WebView? = null
    private var generation = 0
    private var currentCb: SniffCallback? = null
    private var timeoutTask: Runnable? = null

    /** 开始嗅探. 可在任意线程调用; 回调在主线程. */
    fun sniff(
        url: String,
        flag: String,
        headers: Map<String, String>,
        timeoutMs: Long = 20_000,
        cb: SniffCallback,
    ) {
        mainHandler.post { start(url, headers, timeoutMs, cb) }
    }

    /** 取消当前嗅探并释放 WebView (不触发回调, 调用方自己已放弃等待). */
    fun cancel() {
        mainHandler.post {
            generation++
            currentCb = null
            release()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun start(url: String, headers: Map<String, String>, timeoutMs: Long, cb: SniffCallback) {
        // 先结束旧任务 (回调超时, 让等待方退出), 再开新任务.
        val old = currentCb
        generation++
        currentCb = null
        release()
        try { old?.onTimeout() } catch (_: Throwable) {}

        val gen = generation
        currentCb = cb
        try {
            val wv = WebView(App.get().applicationContext)
            webView = wv
            val found = AtomicBoolean(false)

            wv.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                javaScriptCanOpenWindowsAutomatically = true
                loadWithOverviewMode = true
                useWideViewPort = true
                setSupportMultipleWindows(false)
                blockNetworkImage = true
                mediaPlaybackRequiresUserGesture = false
                allowContentAccess = true
                allowFileAccess = true
            }
            try {
                CookieManager.getInstance().setAcceptCookie(true)
            } catch (_: Throwable) {
            }

            val ua = headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value?.trim()
            if (!ua.isNullOrBlank()) wv.settings.userAgentString = ua
            // 额外请求头: UA 已通过 settings 设置, Range 对页面请求无意义.
            val extraHeaders = headers.filterKeys {
                !it.equals("User-Agent", true) && !it.equals("Range", true)
            }.mapValues { it.value.trim() }

            wv.webViewClient = object : WebViewClient() {
                @SuppressLint("WebViewClientOnReceivedSslError")
                override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                    try { handler?.proceed() } catch (_: Throwable) {}
                }

                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = false

                override fun onPageFinished(view: WebView?, loadedUrl: String?) {
                    super.onPageFinished(view, loadedUrl)
                    if (gen != generation) return
                    if (loadedUrl.isNullOrEmpty() || loadedUrl == "about:blank") return
                    // 注入 clickSelector (对齐 NovaTV evaluateScript).
                    val selector = VideoParseRuler.getHostScript(loadedUrl)
                    if (selector.isNotBlank()) {
                        try { wv.evaluateJavascript(selector, null) } catch (_: Throwable) {}
                    }
                }

                // 运行在 WebView 的后台线程.
                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                    val u = request?.url?.toString() ?: return null
                    if (found.get()) return emptyResponse()
                    if (u.endsWith("/favicon.ico")) return null
                    if (VideoParseRuler.isFilter(url, u)) return null

                    if (VideoParseRuler.checkIsVideoForParse(url, u)) {
                        if (found.compareAndSet(false, true)) {
                            val h = HashMap<String, String>()
                            request.requestHeaders?.forEach { (k, v) ->
                                if (k.equals("user-agent", true) || k.equals("referer", true) || k.equals("origin", true)) {
                                    h[k] = v.trim()
                                }
                            }
                            try {
                                val cookie = CookieManager.getInstance().getCookie(u)
                                if (!cookie.isNullOrBlank()) h["Cookie"] = cookie.trim()
                            } catch (_: Throwable) {}
                            mainHandler.post {
                                // 过期任务 (已被取消/替换) 的结果丢弃.
                                if (gen != generation) return@post
                                val target = currentCb
                                currentCb = null
                                release()
                                try { target?.onFound(Found(u, h)) } catch (_: Throwable) {}
                            }
                        }
                        return emptyResponse()
                    }
                    return null
                }
            }

            val task = Runnable {
                if (gen != generation || found.get()) return@Runnable
                val target = currentCb
                currentCb = null
                release()
                try { target?.onTimeout() } catch (_: Throwable) {}
            }
            timeoutTask = task
            mainHandler.postDelayed(task, timeoutMs)

            wv.loadUrl(url, extraHeaders)
        } catch (th: Throwable) {
            SpiderDebug.log(th)
            val target = currentCb
            currentCb = null
            release()
            try { target?.onTimeout() } catch (_: Throwable) {}
        }
    }

    /** 移除超时定时器并销毁 WebView (主线程). */
    private fun release() {
        timeoutTask?.let { mainHandler.removeCallbacks(it) }
        timeoutTask = null
        val wv = webView ?: return
        webView = null
        try { wv.stopLoading() } catch (_: Throwable) {}
        try { wv.loadUrl("about:blank") } catch (_: Throwable) {}
        try { wv.clearCache(true) } catch (_: Throwable) {}
        try { wv.destroy() } catch (_: Throwable) {}
    }

    private fun emptyResponse(): WebResourceResponse =
        WebResourceResponse("text/plain", "utf-8", "".byteInputStream())
}
