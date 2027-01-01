package com.whl.quickjs.wrapper

/** JS 侧回调 Java 的函数接口 (native 层按对象 hashCode 缓存, 不可改名). */
fun interface JSCallFunction {
    fun call(vararg args: Any?): Any?
}
