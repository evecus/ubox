package com.whl.quickjs.wrapper

import java.lang.annotation.Documented

/**
 * 标注在方法上, JSObject.bind() 时由 native 注入 QuickJSContext.
 */
@Documented
@Target(AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY_GETTER, AnnotationTarget.PROPERTY_SETTER)
@Retention(AnnotationRetention.RUNTIME)
annotation class ContextSetter
