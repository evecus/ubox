package com.whl.quickjs.wrapper

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.lang.reflect.Method
import java.util.Arrays
import java.util.Objects
import java.util.concurrent.ConcurrentHashMap

/**
 * JS 对象包装 (native 层按构造签名 (QuickJSContext, J) 反射创建实例,
 * getPointer/getContext 等方法名不可改动).
 */
open class JSObject(val context: QuickJSContext, val pointer: Long) {

    private val bindingContextMap = ConcurrentHashMap<Class<*>, BindingContext>()
    private var isReleased = false

    fun setProperty(name: String, value: String?) {
        context.setProperty(this, name, value)
    }

    fun getProperty(name: String): Any? {
        checkReleased()
        return context.getProperty(this, name)
    }

    fun toJSONObject(): JSONObject {
        val jsonObject = JSONObject()
        for (key in keys) {
            val obj = getProperty(key)
            if (obj == null || obj is JSFunction) {
                continue
            }
            when (obj) {
                is Number, is String, is Boolean -> {
                    try {
                        jsonObject.put(key, obj)
                    } catch (e: JSONException) {
                        e.printStackTrace()
                    }
                }
                is JSArray -> {
                    try {
                        jsonObject.put(key, obj.toJSONArray())
                    } catch (e: JSONException) {
                        e.printStackTrace()
                    }
                }
                is JSObject -> {
                    try {
                        jsonObject.put(key, obj.toJSONObject())
                    } catch (e: JSONException) {
                        e.printStackTrace()
                    }
                }
            }
        }
        return jsonObject
    }

    operator fun get(name: String): Any? {
        checkReleased()
        return context.get(this, name)
    }

    operator fun set(name: String, value: Any?) {
        checkReleased()
        context.set(this, name, value)
    }

    fun getString(name: String): String? {
        return get(name) as? String
    }

    fun getInteger(name: String): Int? {
        return get(name) as? Int
    }

    fun getBoolean(name: String): Boolean? {
        return get(name) as? Boolean
    }

    fun getDouble(name: String): Double? {
        return get(name) as? Double
    }

    fun getLong(name: String): Long? {
        return get(name) as? Long
    }

    fun getJSObject(name: String): JSObject? {
        return get(name) as? JSObject
    }

    fun getJSFunction(name: String): JSFunction? {
        return get(name) as? JSFunction
    }

    fun getJSArray(name: String): JSArray? {
        return get(name) as? JSArray
    }

    fun getNames(): JSArray {
        val getOwnPropertyNames = context.evaluate("Object.getOwnPropertyNames") as JSFunction
        return getOwnPropertyNames.call(this) as JSArray
    }

    fun getHas(key: String?): Boolean? {
        val hasOwnProperty = context.evaluate("Object.hasOwnProperty") as JSFunction
        return hasOwnProperty.call(key) as? Boolean
    }

    /**
     * JSObject 确定不再使用后，调用该方法可主动释放对 JS 对象的引用。
     * 注意：该方法不能调用多次以及释放后不能再被使用对应的 JS 对象。
     */
    fun release() {
        checkReleased()
        context.freeValue(this)
        isReleased = true
    }

    fun hold() {
        context.hold(this)
    }

    fun contains(key: String): Boolean {
        checkReleased()
        return context.contains(this, key)
    }

    val keys: Array<String>
        get() {
            checkReleased()
            return context.getKeys(this)
        }

    /**
     * 这里与 JavaScript 的 toString 方法保持一致
     * 返回结果参考：https://262.ecma-international.org/14.0/#sec-tostring
     */
    override fun toString(): String {
        checkReleased()
        val toString = getJSFunction("toString")
        return toString!!.call() as String
    }

    open fun toJsonString(): String {
        return context.stringify(this) ?: "null"
    }

    fun toJsonObject(): JSONObject {
        return toJsonObject(true)
    }

    fun toJsonObject(isNative: Boolean): JSONObject {
        checkReleased()
        val jsonObject = JSONObject()
        if (isNative) {
            for (key in keys) {
                putIfSerializable(jsonObject, key, get(key))
            }
        } else {
            val json = getNames().toJsonArray()
            for (i in 0 until json.length()) {
                val key = json.optString(i)
                putIfSerializable(jsonObject, key, get(key))
            }
        }
        return jsonObject
    }

    /** 提取 Number/String/Boolean/嵌套结构 (原三段重复逻辑合并). */
    private fun putIfSerializable(jsonObject: JSONObject, key: String, value: Any?) {
        if (value == null || value is JSFunction) {
            return
        }
        try {
            when (value) {
                is Number, is String, is Boolean -> jsonObject.put(key, value)
                is JSArray -> jsonObject.put(key, value.toJsonArray())
                is JSObject -> jsonObject.put(key, value.toJsonObject())
            }
        } catch (e: JSONException) {
            e.printStackTrace()
        }
    }

    internal fun checkReleased() {
        if (isReleased) {
            throw NullPointerException("This JSObject was Released, Can not call this!")
        }
    }

    fun isAlive(): Boolean {
        return context.isLiveObject(this)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other == null || javaClass != other.javaClass) return false
        return pointer == (other as JSObject).pointer
    }

    override fun hashCode(): Int {
        return Arrays.hashCode(longArrayOf(pointer))
    }

    @Throws(QuickJSException::class)
    fun bind(callbackReceiver: Any) {
        Objects.requireNonNull(callbackReceiver)
        checkReleased()

        val bindingContext = getBindingContext(callbackReceiver.javaClass)
        val functionMap = bindingContext.functionMap

        val contextSetter = bindingContext.contextSetter
        if (contextSetter != null) {
            try {
                contextSetter.invoke(callbackReceiver, context)
            } catch (e: Exception) {
                throw QuickJSException(e.message)
            }
        }

        if (functionMap.isNotEmpty()) {
            for ((functionName, functionMethod) in functionMap) {
                try {
                    set(
                        functionName,
                        JSCallFunction { args ->
                            try {
                                functionMethod.invoke(callbackReceiver, *args)
                            } catch (e: Exception) {
                                throw QuickJSException(e.message)
                            }
                        },
                    )
                } catch (e: Exception) {
                    throw QuickJSException(e.message)
                }
            }
        }
    }

    @Throws(QuickJSException::class)
    internal fun getBindingContext(callbackReceiverClass: Class<*>): BindingContext {
        Objects.requireNonNull(callbackReceiverClass)
        var bindingContext = bindingContextMap[callbackReceiverClass]
        if (bindingContext == null) {
            bindingContext = BindingContext()
            val functionMap = bindingContext.functionMap
            for (method in callbackReceiverClass.methods) {
                var methodHandled = false
                val fan = method.getAnnotation(Function::class.java)
                if (fan != null) {
                    var functionName = fan.name
                    if (functionName.isEmpty()) {
                        functionName = method.name
                    }
                    if (!functionMap.containsKey(functionName)) {
                        functionMap[functionName] = method
                        methodHandled = true
                    }
                }
                if (!methodHandled) {
                    val can = method.getAnnotation(ContextSetter::class.java)
                    if (can != null) {
                        bindingContext.contextSetter = method
                    }
                }
            }
            bindingContextMap[callbackReceiverClass] = bindingContext
        }
        return bindingContext
    }

    fun stringify(): String {
        return context.stringify(this)
    }

    fun setProperty(name: String, value: JSCallFunction) {
        context.setProperty(this, name, value)
    }
}
