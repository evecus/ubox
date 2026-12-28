package com.whl.quickjs.wrapper

import java.lang.reflect.Array as JavaArray

/** Java 值 <-> JS 值转换工具 (原 JSUtils.java 迁移, 静态方法保持 @JvmStatic). */
class JSUtils<T> {

    fun toArray(ctx: QuickJSContext?, items: List<*>?): JSArray {
        val array = ctx!!.createJSArray()
        if (items.isNullOrEmpty()) return array
        for (item in items) array.push(toJSValue(ctx!!, item))
        return array
    }

    fun toArray(ctx: QuickJSContext?, bytes: ByteArray?): JSArray {
        val array = ctx!!.createJSArray()
        if (bytes == null || bytes.isEmpty()) return array
        for (aByte in bytes) array.push(aByte.toInt())
        return array
    }

    fun toArray(ctx: QuickJSContext?, arrays: Array<T>?): JSArray {
        val array = ctx!!.createJSArray()
        if (arrays == null || arrays.isEmpty()) return array
        for (t in arrays) {
            array.push(toJSValue(ctx!!, t))
        }
        return array
    }

    fun toObj(ctx: QuickJSContext?, map: Map<*, *>?): JSObject {
        val obj = ctx!!.createJSObject()
        if (map.isNullOrEmpty()) return obj
        for ((key, value) in map) {
            if (key == null) continue
            obj.set(key.toString(), toJSValue(ctx!!, value))
        }
        return obj
    }

    fun toJSValue(ctx: QuickJSContext?, value: Any?): Any? {
        if (value == null) return null
        if (value is JSObject || value is JSCallFunction) return value
        if (value is Map<*, *>) return toObj(ctx, value)
        if (value is List<*>) return toArray(ctx, value)
        if (value is ByteArray) return toArray(ctx, value)
        val valueClass: Class<*> = value.javaClass
        if (valueClass.isArray) {
            val array = ctx!!.createJSArray()
            val length = JavaArray.getLength(value)
            for (i in 0 until length) {
                array.push(toJSValue(ctx!!, JavaArray.get(value, i)))
            }
            return array
        }
        return value
    }

    companion object {

        @JvmStatic
        fun isEmpty(obj: Any?): Boolean {
            if (obj == null) return true
            if (obj is CharSequence) return obj.length == 0
            if (obj is Collection<*>) return obj.isEmpty()
            if (obj is Map<*, *>) return obj.isEmpty()
            if (obj.javaClass.isArray) return JavaArray.getLength(obj) == 0
            return false
        }

        @JvmStatic
        fun isNotEmpty(str: CharSequence): Boolean {
            return !isEmpty(str)
        }

        @JvmStatic
        fun isNotEmpty(obj: Any?): Boolean {
            return !isEmpty(obj)
        }
    }
}
