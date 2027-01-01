package com.whl.quickjs.wrapper

import org.json.JSONArray

/** JS 数组对象. */
class JSArray(context: QuickJSContext, pointer: Long) : JSObject(context, pointer) {

    fun length(): Int {
        checkReleased()
        return context.length(this)
    }

    fun get(index: Int): Any? {
        checkReleased()
        return context.get(this, index)
    }

    fun set(value: Any?, index: Int): JSArray {
        checkReleased()
        context.set(this, value, index)
        return this
    }

    fun push(value: Any?): JSArray {
        checkReleased()
        context.arrayAdd(this, value)
        return this
    }

    fun toJSONArray(): JSONArray {
        val jsonArray = JSONArray()
        for (i in 0 until length()) {
            val obj = get(i)
            if (obj == null || obj is JSFunction) {
                continue
            }
            when (obj) {
                is Number, is String, is Boolean -> jsonArray.put(obj)
                is JSArray -> jsonArray.put(obj.toJSONArray())
                is JSObject -> jsonArray.put(obj.toJSONObject())
            }
        }
        return jsonArray
    }

    override fun toJsonString(): String {
        return context.stringify(this)
    }

    fun toJsonArray(): JSONArray {
        val jsonArray = JSONArray()
        for (i in 0 until length()) {
            val obj = get(i)
            if (obj == null || obj is JSFunction) {
                continue
            }
            when (obj) {
                is Number, is String, is Boolean -> jsonArray.put(obj)
                is JSArray -> jsonArray.put(obj.toJsonArray())
                is JSObject -> jsonArray.put(obj.toJsonObject())
            }
        }
        return jsonArray
    }
}
