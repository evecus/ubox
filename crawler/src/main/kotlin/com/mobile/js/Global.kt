package com.mobile.js

import com.whl.quickjs.wrapper.ContextSetter
import com.whl.quickjs.wrapper.Function
import com.whl.quickjs.wrapper.JSArray
import com.whl.quickjs.wrapper.JSFunction
import com.whl.quickjs.wrapper.JSObject
import com.whl.quickjs.wrapper.JSUtils
import com.whl.quickjs.wrapper.QuickJSContext
import com.github.catvod.server.LocalServer
import java.io.IOException
import java.net.URLEncoder
import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.ExecutorService
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response

class Global(private val executor: ExecutorService) {

    private var runtime: QuickJSContext? = null
    private val timer: Timer = Timer()

    @Function
    fun getProxy(local: Boolean): String {
        return LocalServer.getAddress(local) + "proxy?do=js"
    }

    /**
     * 对照 NovaTV Global.js2Proxy: 必须使用固定形参签名, 不能用 vararg.
     * QuickJS 的 JSObject.bind() 通过反射调用 @Function 方法, Kotlin vararg 擦除为单个
     * Object[] 形参, JS 传入多个实参时反射必然抛 "wrong number of arguments".
     */
    @Function
    fun js2Proxy(dynamic: Boolean?, siteType: Int?, siteKey: String?, url: String?, headers: JSObject?): String {
        val local = dynamic == null || !dynamic
        val headerJson = try {
            headers?.toJsonString() ?: "{}"
        } catch (e: Exception) {
            "{}"
        }
        return getProxy(local) + "&from=catvod" + "&siteType=" + (siteType ?: 0) + "&siteKey=" + (siteKey ?: "") +
                "&header=" + encode(headerJson) + "&url=" + encode(url ?: "")
    }

    private fun encode(value: String): String {
        return try {
            URLEncoder.encode(value, "UTF-8")
        } catch (e: Exception) {
            value
        }
    }

    @Function
    fun joinUrl(parent: String?, child: String?): String? {
        return HtmlParser.joinUrl(parent, child)
    }

    @Function
    fun pd(html: String?, rule: String?, add_url: String?): String {
        return HtmlParser.parseDomForUrl(html, rule, add_url ?: "")
    }

    @Function
    fun pdfh(html: String?, rule: String?): String {
        return HtmlParser.parseDomForUrl(html, rule, "")
    }

    @Function
    fun pdfa(html: String?, rule: String?): JSArray? {
        val rt = runtime ?: return null
        return JSUtils<String>().toArray(rt, HtmlParser.parseDomForArray(html, rule))
    }

    @Function
    fun pdfla(html: String?, p1: String?, list_text: String?, list_url: String?, add_url: String?): JSArray? {
        val rt = runtime ?: return null
        return JSUtils<String>().toArray(rt, HtmlParser.parseDomForList(html, p1, list_text, list_url, add_url ?: ""))
    }

    @Function
    fun s2t(text: String?): String {
        return try {
            Trans.s2t(false, text)
        } catch (e: Exception) {
            ""
        }
    }

    @Function
    fun t2s(text: String?): String {
        return try {
            Trans.t2s(false, text)
        } catch (e: Exception) {
            ""
        }
    }

    @Function
    fun aesX(mode: String?, encrypt: Boolean?, input: String?, inBase64: Boolean?, key: String?, iv: String?, outBase64: Boolean?): String {
        return Crypto.aes(mode ?: "AES/CBC", encrypt ?: true, input ?: "", inBase64 ?: false, key ?: "0123456789abcdef", iv, outBase64 ?: true)
    }

    @Function
    fun rsaX(mode: String?, pub: Boolean?, encrypt: Boolean?, input: String?, inBase64: Boolean?, key: String?, outBase64: Boolean?): String {
        return Crypto.rsa(pub ?: false, encrypt ?: false, input ?: "", inBase64 ?: false, key ?: "", outBase64 ?: true)
    }

    /** 对照 NovaTV Global.rsaEncrypt(data, key): 显式形参, 避免 vararg 反射失败. */
    @Function
    fun rsaEncrypt(data: String?, key: String?): String {
        return rsaEncrypt(data, key, null)
    }

    /**
     * RSA 加密 (options: { config, type, long, block }), 对齐 NovaTV Global.rsaEncrypt.
     * type=1 公钥加密, type=2 私钥加密; long=1 普通, long=2 分段.
     */
    @Function
    fun rsaEncrypt(data: String?, key: String?, options: JSObject?): String {
        if (data.isNullOrEmpty() || key.isNullOrEmpty()) return ""
        val opts = parseRsaOptions(options)
        val config = opts.config
        return try {
            when (opts.type) {
                1 -> if (config != null) Rsa.encryptByPublicKey(data, key, config, opts.long, opts.block)
                else Rsa.encryptByPublicKey(data, key, opts.long, opts.block)
                2 -> if (config != null) Rsa.encryptByPrivateKey(data, key, config, opts.long, opts.block)
                else Rsa.encryptByPrivateKey(data, key, opts.long, opts.block)
                else -> ""
            }
        } catch (e: Exception) {
            ""
        }
    }

    /** 对照 NovaTV Global.rsaDecrypt(encryptBase64Data, key). */
    @Function
    fun rsaDecrypt(encryptBase64Data: String?, key: String?): String {
        return rsaDecrypt(encryptBase64Data, key, null)
    }

    /**
     * RSA 解密 (options: { config, type, long, block }), 对齐 NovaTV Global.rsaDecrypt.
     * type=1 私钥解密, type=2 公钥解密.
     */
    @Function
    fun rsaDecrypt(encryptBase64Data: String?, key: String?, options: JSObject?): String {
        if (encryptBase64Data.isNullOrEmpty() || key.isNullOrEmpty()) return ""
        val opts = parseRsaOptions(options)
        val config = opts.config
        return try {
            when (opts.type) {
                1 -> if (config != null) Rsa.decryptByPrivateKey(encryptBase64Data, key, config, opts.long, opts.block)
                else Rsa.decryptByPrivateKey(encryptBase64Data, key, opts.long, opts.block)
                2 -> if (config != null) Rsa.decryptByPublicKey(encryptBase64Data, key, config, opts.long, opts.block)
                else Rsa.decryptByPublicKey(encryptBase64Data, key, opts.long, opts.block)
                else -> ""
            }
        } catch (e: Exception) {
            ""
        }
    }

    private data class RsaOptions(var long: Int = 1, var type: Int = 1, var block: Boolean = true, var config: String? = null)

    private fun parseRsaOptions(options: JSObject?): RsaOptions {
        val opts = RsaOptions()
        if (options == null) return opts
        try {
            val op = options.toJsonObject()
            if (op.has("config")) opts.config = op.optString("config", "").ifEmpty { null }
            if (op.has("type")) opts.type = op.optDouble("type", 1.0).toInt()
            if (op.has("long")) opts.long = op.optDouble("long", 1.0).toInt()
            if (op.has("block")) opts.block = op.optBoolean("block", true)
        } catch (ignored: Exception) {
        }
        return opts
    }

    private fun req(url: String, options: JSObject): JSObject? {
        val rt = runtime ?: return null
        try {
            val request = Req.objectFrom(options.toJsonObject().toString())
            return Connect.to(url, request).execute().use { res -> Connect.success(rt, request, res) }
        } catch (e: Exception) {
            return Connect.error(rt)
        }
    }

    @Function
    fun _http(url: String?, options: JSObject): JSObject? {
        if (url.isNullOrEmpty()) return null
        val complete = options.getJSFunction("complete")
        if (complete == null) return req(url, options)
        val rt = runtime ?: return null
        try {
            val request = Req.objectFrom(options.toJsonObject().toString())
            Connect.to(url, request).enqueue(getCallback(complete, request, rt))
        } catch (e: Exception) {
            // 非法 url/header 等同步异常也必须触发 complete, 否则 JS 的 Promise 永不 settle
            try {
                executor.submit { complete.call(Connect.error(rt)) }
            } catch (ignored: Throwable) {
            }
        }
        return null
    }

    @Function
    fun setTimeout(func: JSFunction?, delay: Int?) {
        if (func == null) return
        try {
            func.hold()
            timer.schedule(object : TimerTask() {
                override fun run() {
                    try {
                        if (!executor.isShutdown) executor.submit(Runnable { func.call() })
                    } catch (ignored: Throwable) {
                    }
                }
            }, (delay ?: 0).toLong())
        } catch (ignored: Throwable) {
        }
    }

    private fun getCallback(complete: JSFunction, req: Req, context: QuickJSContext): Callback {
        // 异步期间 JS 栈已退出, hold 防止 complete 对应的 JSFunction 被 GC 回收
        try {
            complete.hold()
        } catch (ignored: Throwable) {
        }
        return object : Callback {
            override fun onResponse(call: Call, response: Response) {
                // 关键: Response 必须在 executor (QuickJS) 线程读完 body 之后再关闭.
                // 在 OkHttp 回调线程立即 response.close() 会使 Connect.success 读到已关闭的 body,
                // 从而异步 req 回调只能拿到空 content.
                try {
                    executor.submit {
                        try {
                            response.use { complete.call(Connect.success(context, req, it)) }
                        } catch (ignored: Throwable) {
                        }
                    }
                } catch (ignored: Throwable) {
                    response.close()
                }
            }

            override fun onFailure(call: Call, e: IOException) {
                try {
                    executor.submit {
                        try {
                            complete.call(Connect.error(context))
                        } catch (ignored: Throwable) {
                        }
                    }
                } catch (ignored: Throwable) {
                }
            }
        }
    }

    @ContextSetter
    fun setJSContext(runtime: QuickJSContext) {
        this.runtime = runtime
    }
}
