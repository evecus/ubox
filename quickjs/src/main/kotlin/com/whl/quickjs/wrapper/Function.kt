package com.whl.quickjs.wrapper

/**
 * 标注在方法上, JSObject.bind() 时自动注册为同名 (或 [name] 指定) 的 JS 函数.
 */
@MustBeDocumented
@Target(AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY_GETTER, AnnotationTarget.PROPERTY_SETTER)
@Retention(AnnotationRetention.RUNTIME)
annotation class Function(val name: String = "")
