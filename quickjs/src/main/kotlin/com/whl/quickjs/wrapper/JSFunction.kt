package com.whl.quickjs.wrapper

/**
 * JS 函数对象 (native 层可能通过构造签名 (QuickJSContext, J, J) 反射创建,
 * 字段名 objPointer 与方法名 call 不可改动).
 */
class JSFunction(
    context: QuickJSContext,
    /** 原始函数指针 (call 时传给 native). */
    val objPointer: Long,
    pointer: Long,
) : JSObject(context, pointer) {

    fun call(vararg args: Any?): Any? = context.call(this, objPointer, *args)
}
