package com.whl.quickjs.wrapper

import java.util.HashMap

/**
 * console 对象实现 (@Function 标注的方法通过 JSObject.bind() 注册为 JS 全局 console 方法,
 * 方法名不可改动).
 */
class JSConsole(private val console: QuickJSContext.Console) {

    private val timer: MutableMap<String, Long> = HashMap()
    private var count = 0

    @Function
    fun log(msg: String?) {
        count++
        console.log(msg ?: "null")
    }

    @Function
    fun info(msg: String?) {
        count++
        console.log(msg ?: "null")
    }

    @Function
    fun debug(msg: String?) {
        count++
        console.log(msg ?: "null")
    }

    @Function
    fun error(msg: String?) {
        count++
        console.log(msg ?: "null")
    }

    @Function
    fun warn(msg: String?) {
        count++
        console.log(msg ?: "null")
    }

    @Suppress("SameParameterValue")
    @Function
    fun count(): Int {
        return count
    }

    @Function
    fun table(obj: JSObject?) {
        if (obj is JSArray) {
            log(obj.toJsonArray().toString())
        } else if (obj != null) {
            log(obj.toJsonObject().toString())
        }
    }

    @Function
    fun time(name: String?) {
        if (timer.containsKey(name)) {
            warn(String.format("Timer '%s' already exists", name))
            return
        }
        if (name != null) {
            timer[name] = System.currentTimeMillis()
        }
    }

    @Function
    fun timeEnd(name: String?) {
        val startTime = timer[name]
        if (startTime != null) {
            val ms = (System.currentTimeMillis() - startTime).toFloat()
            log(String.format("%s: %s ms", name, ms))
        }
        timer.remove(name)
    }

    @Function
    fun trace() {
        log("This 'console.trace' function is not supported")
    }

    @Function
    fun clear() {
        log("This 'console.clear' function is not supported")
    }

    @Function
    fun group(name: String?) {
        log("This 'console.group' function is not supported")
    }

    @Function
    fun groupCollapsed(name: String?) {
        log("This 'console.groupCollapsed' function is not supported")
    }

    @Function
    fun groupEnd(name: String?) {
        log("This 'console.groupEnd' function is not supported")
    }
}
