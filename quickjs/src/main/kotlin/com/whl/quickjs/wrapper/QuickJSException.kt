package com.whl.quickjs.wrapper

/** QuickJS 执行异常 (isJSError=true 表示 JS 运行时错误, false 表示 Java 侧包装错误). */
class QuickJSException(message: String?, jsError: Boolean = false) :
    RuntimeException(message ?: "null") {

    val jsError: Boolean = jsError

    constructor(message: String?) : this(message, false)

    @Suppress("unused")
    fun isJSError(): Boolean = jsError
}
