package com.github.catvod.server

import android.annotation.SuppressLint
import android.graphics.Bitmap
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
 * 用 detached WebView 加载网盘/视频网页, 通过 shouldInterceptRequest 拦截资源请求,
 * 命中视频格式即回调 [SniffCallback.onFound]. 对齐 NovaTV 的:
 *  - checkVideoFormat -> VideoParseRuler.checkIsVideoForParse
 *  - onPageFinished    -> 注入 clickSelector JS
 *  - shouldIntercept   -> 过滤广告 / filter / 识别视频 / 携带 Cookie
 *
 * 调用方在 IO 线程等待回调 (或超时); 本类所有 WebView 操作都在主线程.
 */
object WebSniffer {

    data class Found(val url: String, val headers: Map<String, String>)

    interface SniffCallback {
        fun onFound(result: Found)
        fun onTimeout()
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var webView: WebView? = null
    private val sniffing = AtomicBoolean(false)

    /**
     * 开始嗅探. 可在任意线程调用; 回调在主线程.
     * @param url 待嗅探页面地址 (网盘分享链接 / proxy://go=SuperParse 转换后的 http)
     * @param flag 线路标记 (用于 clickSelector 匹配)
     * @param headers 额外请求头 (UA / Referer 等)
     * @param timeoutMs 超时
     * @param cb 回调
     */
    fun sniff(
        url: String,
        flag: String,
        headers: Map<String, String>,
        timeoutMs: Long = 20_000,
        cb: SniffCallback,
    ) {
        mainHandler.post {
            if (!sniffing.compareAndSet(false, true)) {
                cb.onTimeout()
                return@post
            }
            try {
                val ctx = App.get()
                val wv = WebView(ctx.applicationContext)
                webView = wv
                val found = AtomicBoolean(false)

                @SuppressLint("SetJavaScriptEnabled")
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
                    try { setAllowUniversalAccessFromFileURLs(true) } catch (_: Throwable) {}
                    try { setAllowFileAccessFromFileURLs(true) } catch (_: Throwable) {}
                }
                cookies(url, headers)

                val ua = headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value
                if (!ua.isNullOrBlank()) wv.settings.userAgentString = ua

                wv.webViewClient = object : WebViewClient() {
                    @SuppressLint("WebViewClientOnReceivedSslError")
                    override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                        try { handler?.proceed() } catch (_: Throwable) {}
                    }

                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = false
                    override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean = false

                    override fun onPageFinished(view: WebView?, loadedUrl: String?) {
                        super.onPageFinished(view, loadedUrl)
                        if (loadedUrl.isNullOrEmpty() || loadedUrl == "about:blank") return
                        // 注入 clickSelector (对齐 NovaTV evaluateScript).
                        val selector = VideoParseRuler.getHostScript(loadedUrl)
                        if (selector.isNotBlank()) {
                            try { wv.evaluateJavascript(selector, null) } catch (_: Throwable) {}
                        }
                    }

                    override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                        val u = request?.url?.toString() ?: return null
                        if (found.get()) return emptyResponse()
                        if (u.endsWith("/favicon.ico")) return null
                        if (VideoParseRuler.isFilter(url, u)) return null

                        val h = HashMap<String, String>()
                        request.requestHeaders?.forEach { (k, v) ->
                            if (k.equals("user-agent", true) || k.equals("referer", true) || k.equals("origin", true)) {
                                h[k] = " $v"
                            }
                        }
                        if (VideoParseRuler.checkIsVideoForParse(url, u)) {
                            if (found.compareAndSet(false, true)) {
                                try {
                                    val cookie = CookieManager.getInstance().getCookie(u)
                                    if (!cookie.isNullOrBlank()) h["Cookie"] = " $cookie"
                                } catch (_: Throwable) {}
                                mainHandler.post {
                                    // 嗅探已命中, WebView 任务结束: 完整销毁, 否则每次成功
                                    // 嗅探都泄漏一个 WebView (stopInternal(false) 只停不毁).
                                    stopInternal(true)
                                    cb.onFound(Found(u, h))
                                }
                            }
                            return emptyResponse()
                        }
                        return null
                    }
                }

                wv.loadUrl(url, headers)
                mainHandler.postDelayed({
                    if (!found.get()) {
                        stopInternal(true)
                        cb.onTimeout()
                    }
                }, timeoutMs)
            } catch (th: Throwable) {
                SpiderDebug.log(th)
                sniffing.set(false)
                cb.onTimeout()
            }
        }
    }

    /** 取消当前嗅探并释放 WebView. */
    fun cancel() {
        mainHandler.post { stopInternal(true) }
    }

    private fun cookies(url: String, headers: Map<String, String>) {
        try {
            val cookie = headers.entries.firstOrNull { it.key.equals("Cookie", true) }?.value
            if (!cookie.isNullOrBlank()) {
                CookieManager.getInstance().setAcceptCookie(true)
                // 把爬虫带来的网盘登录 Cookie 真正写进 WebView CookieManager,
                // 否则嗅探页拿不到登录态 (对齐 NovaTV loadUrl 前的 cookie 注入).
                CookieManager.getInstance().setCookie(url, cookie)
                CookieManager.getInstance().flush()
            }
        } catch (_: Throwable) {
        }
    }

    private fun stopInternal(destroy: Boolean) {
        try {
            webView?.let { wv ->
                try { wv.stopLoading() } catch (_: Throwable) {}
                try { wv.loadUrl("about:blank") } catch (_: Throwable) {}
                if (destroy) {
                    try { wv.clearCache(true) } catch (_: Throwable) {}
                    try { wv.destroy() } catch (_: Throwable) {}
                    webView = null
                }
            }
        } catch (_: Throwable) {
        } finally {
            sniffing.set(false)
        }
    }

    private fun emptyResponse(): WebResourceResponse =
        WebResourceResponse("text/plain", "utf-8", "".byteInputStream())
}
