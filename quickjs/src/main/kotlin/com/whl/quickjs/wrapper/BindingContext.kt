package com.whl.quickjs.wrapper

import java.lang.reflect.Method

/** JSObject.bind() 的绑定结果缓存 (函数表 + 上下文注入点). */
class BindingContext {

    /** 保留原字段用于兼容; 记录每个函数名的首个方法. */
    val functionMap: MutableMap<String, Method> = HashMap()

    /**
     * 同名 @Function 方法可能重载 (如 rsaEncrypt(data, key) 与 rsaEncrypt(data, key, options)),
     * 或由 Kotlin vararg 编译成单个 Object[] 形参; 绑定时保留全部候选由分派器按实参选择.
     */
    val functionMethods: MutableMap<String, MutableList<Method>> = HashMap()

    var contextSetter: Method? = null
}
