package com.whl.quickjs.wrapper

import java.lang.reflect.Array as JavaArray

/**
 * Map <-> JSObject 工具接口 (原 MapCreator.java 迁移).
 * Java 的 interface static/default 方法在 Kotlin 中拆为实例默认实现 + companion object.
 */
interface MapCreator {

    fun createMap(): Map<Any?, Any?> {
        return HashMap()
    }

    fun create(): Map<Any?, Any?> {
        return createMap()
    }

    fun toMap(): Map<Any?, Any?> {
        return createMap()
    }

    companion object {

        @JvmStatic
        fun create(ctx: QuickJSContext?, map: Map<*, *>?): JSObject {
            return toObj(ctx, map)
        }

        @JvmStatic
        fun createJSObject(ctx: QuickJSContext?, map: Map<*, *>?): JSObject {
            return toObj(ctx, map)
        }

        @JvmStatic
        fun toObj(ctx: QuickJSContext?, map: Map<*, *>?): JSObject {
            val obj = ctx!!.createJSObject()
            if (map.isNullOrEmpty()) return obj
            for ((key, value) in map) {
                if (key == null) continue
                obj.set(key.toString(), toJSValue(ctx!!, value))
            }
            return obj
        }

        @JvmStatic
        fun toObject(ctx: QuickJSContext?, map: Map<*, *>?): JSObject {
            return toObj(ctx, map)
        }

        @JvmStatic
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

        @JvmStatic
        fun toArray(ctx: QuickJSContext?, list: List<*>?): JSArray {
            val array = ctx!!.createJSArray()
            if (list.isNullOrEmpty()) return array
            for (item in list) {
                array.push(toJSValue(ctx!!, item))
            }
            return array
        }

        @JvmStatic
        fun toArray(ctx: QuickJSContext?, bytes: ByteArray?): JSArray {
            val array = ctx!!.createJSArray()
            if (bytes == null || bytes.isEmpty()) return array
            for (b in bytes) {
                array.push(b.toInt())
            }
            return array
        }
    }
}
