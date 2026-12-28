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
        val functionMethods = bindingContext.functionMethods

        val contextSetter = bindingContext.contextSetter
        if (contextSetter != null) {
            try {
                contextSetter.invoke(callbackReceiver, context)
            } catch (e: Exception) {
                throw QuickJSException(e.message)
            }
        }

        if (functionMethods.isNotEmpty()) {
            for ((functionName, methods) in functionMethods) {
                try {
                    set(
                        functionName,
                        JSCallFunction { args ->
                            try {
                                invokeMethod(callbackReceiver, methods, args)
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

    /**
     * 按 JS 实参选择 @Function 方法并做类型适配:
     * - 固定形参: 精确匹配参数个数, 允许尾部可选参数以 null 补齐;
     * - vararg 形参 (Kotlin vararg 编译为 T[]): 把 JS 实参按固定形参拆分后,
     *   剩余实参打包成数组作为最后一个 Object[] 实参传入 (反射不会自动展开 vararg).
     * JS number 通常映射为 Double, 这里按目标形参转换为 Int/Long/Boolean 等.
     */
    private fun invokeMethod(receiver: Any, methods: List<Method>, args: Array<out Any?>): Any? {
        val fixed = methods.filter { !it.isVarArgs }
        val vararg = methods.filter { it.isVarArgs }

        // 固定形参优先: 精确匹配个数时按实参兼容度挑最优
        val exact = fixed.filter { it.parameterTypes.size == args.size }
        if (exact.isNotEmpty()) {
            return invokeFixed(receiver, exact, args)
        }
        // JS 省略尾部可选参数: 用 null 补齐最少形参数量的候选
        val padded = fixed.filter { it.parameterTypes.size > args.size }
        if (padded.isNotEmpty()) {
            val method = padded.minByOrNull { it.parameterTypes.size }!!
            val full = args.toMutableList()
            while (full.size < method.parameterTypes.size) full.add(null)
            return method.invoke(receiver, *coerceArgs(method.parameterTypes, full.toTypedArray()))
        }
        if (vararg.isNotEmpty()) {
            val method = vararg.minByOrNull { it.parameterTypes.size }!!
            val types = method.parameterTypes
            val count = types.size - 1
            if (args.size < count) throw IllegalArgumentException("Too few arguments: ${args.size} < $count")
            val component = types[count].componentType
                ?: throw IllegalArgumentException("Vararg parameter is not an array")
            val callArgs = arrayOfNulls<Any>(types.size)
            for (i in 0 until count) callArgs[i] = coerceValue(types[i], args[i])
            val rest = arrayOfNulls<Any>(args.size - count)
            for (i in count until args.size) rest[i - count] = coerceValue(component, args[i])
            callArgs[count] = rest
            return method.invoke(receiver, *callArgs)
        }
        // 兜底: 实参过多且只有固定形参, 选形参数量最接近的
        val fallback = fixed.minByOrNull { kotlin.math.abs(it.parameterTypes.size - args.size) }
            ?: throw NoSuchMethodException("No @Function candidate")
        return fallback.invoke(receiver, *coerceArgs(fallback.parameterTypes, args))
    }

    private fun invokeFixed(receiver: Any, methods: List<Method>, args: Array<out Any?>): Any? {
        val best = if (methods.size == 1) methods[0] else methods.maxByOrNull { method ->
            method.parameterTypes.indices.count { i ->
                val v = args[i]
                v == null || method.parameterTypes[i].isPrimitive || method.parameterTypes[i].isInstance(v)
            }
        }!!
        return best.invoke(receiver, *coerceArgs(best.parameterTypes, args))
    }

    private fun coerceArgs(types: Array<Class<*>>, args: Array<out Any?>): Array<Any?> {
        val out = arrayOfNulls<Any>(types.size)
        for (i in types.indices) {
            if (i < args.size) out[i] = coerceValue(types[i], args[i])
        }
        return out
    }

    private fun coerceValue(target: Class<*>, value: Any?): Any? {
        if (value == null) {
            return when (target) {
                java.lang.Boolean.TYPE -> false
                java.lang.Byte.TYPE -> 0.toByte()
                java.lang.Short.TYPE -> 0.toShort()
                java.lang.Integer.TYPE -> 0
                java.lang.Long.TYPE -> 0L
                java.lang.Float.TYPE -> 0f
                java.lang.Double.TYPE -> 0.0
                java.lang.Character.TYPE -> '\u0000'
                else -> null
            }
        }
        if (target.isInstance(value)) return value
        return when (target) {
            java.lang.Boolean.TYPE, java.lang.Boolean::class.java -> when (value) {
                is Number -> value.toDouble() != 0.0
                is String -> value.equals("true", ignoreCase = true)
                else -> value
            }
            java.lang.Byte.TYPE, java.lang.Byte::class.java -> (value as? Number)?.toByte() ?: value
            java.lang.Short.TYPE, java.lang.Short::class.java -> (value as? Number)?.toShort() ?: value
            java.lang.Integer.TYPE, java.lang.Integer::class.java -> (value as? Number)?.toInt() ?: value
            java.lang.Long.TYPE, java.lang.Long::class.java -> (value as? Number)?.toLong() ?: value
            java.lang.Float.TYPE, java.lang.Float::class.java -> (value as? Number)?.toFloat() ?: value
            java.lang.Double.TYPE, java.lang.Double::class.java -> (value as? Number)?.toDouble() ?: value
            java.lang.Character.TYPE, java.lang.Character::class.java -> (value as? String)?.firstOrNull() ?: value
            java.lang.String::class.java -> value.toString()
            else -> value
        }
    }

    @Throws(QuickJSException::class)
    internal fun getBindingContext(callbackReceiverClass: Class<*>): BindingContext {
        Objects.requireNonNull(callbackReceiverClass)
        var bindingContext = bindingContextMap[callbackReceiverClass]
        if (bindingContext == null) {
            bindingContext = BindingContext()
            val functionMap = bindingContext.functionMap
            val functionMethods = bindingContext.functionMethods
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
                    }
                    functionMethods.getOrPut(functionName) { ArrayList() }.add(method)
                    methodHandled = true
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
