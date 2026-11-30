package com.whl.quickjs.wrapper

import java.lang.reflect.Method

/** JSObject.bind() 的绑定结果缓存 (函数表 + 上下文注入点). */
class BindingContext {

    val functionMap: MutableMap<String, Method> = HashMap()

    var contextSetter: Method? = null
}
