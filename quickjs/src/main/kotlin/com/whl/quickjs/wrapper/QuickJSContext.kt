package com.whl.quickjs.wrapper

import android.text.TextUtils
import java.io.File

/**
 * QuickJS 上下文 (原 QuickJSContext.java 迁移).
 *
 * JNI 兼容约束:
 * - 所有 native 方法 (external fun) 的方法名与参数描述符不可改动;
 * - 字段名 runtime / context / callFunctionMap / destroyed / moduleLoader / currentThreadId
 *   保持原样 (native 层可能通过 GetFieldID 访问);
 * - callFunctionBack / removeCallFunction 由 native 层回调, 方法名与 vararg 签名不可改动.
 */
class QuickJSContext private constructor() {

    private val runtime: Long
    private val context: Long

    private val nativeCleaner = object : NativeCleaner<JSObject>() {
        override fun onRemove(pointer: Long) {
            freeDupValue(context, pointer)
        }
    }

    val currentThreadId: Long = Thread.currentThread().id
    private val callFunctionMap = HashMap<Int, JSCallFunction>()

    private var destroyed = false
    private var moduleLoader: ModuleLoader? = null

    init {
        try {
            runtime = createRuntime()
            context = createContext(runtime)
        } catch (e: UnsatisfiedLinkError) {
            throw QuickJSException(
                "The so library must be initialized before createContext! " +
                    "QuickJSLoader.init should be called on the Android platform. " +
                    "In the JVM, you need to manually call System.loadLibrary",
            )
        }
    }

    fun destroyContext() {
        checkSameThread()
        if (destroyed) {
            return
        }

        nativeCleaner.forceClean()
        callFunctionMap.clear()
        destroyContext(context)
        destroyed = true
    }

    fun setProperty(jsObj: JSObject, name: String, value: Any?) {
        checkSameThread()

        setProperty(context, jsObj.pointer, name, value)
    }

    fun createNewJSArray(): JSArray? {
        return parseJSON("[]") as JSArray?
    }

    fun parseJSON(s: String?): Any? {
        return null
    }

    fun getProperty(jsObj: JSObject, name: String): Any? {
        checkSameThread()
        return getProperty(context, jsObj.pointer, name)
    }

    fun createNewJSObject(): JSObject? {
        return parseJSON("{}") as JSObject?
    }

    fun isLiveObject(jsObj: JSObject): Boolean {
        return isLiveObject(runtime, jsObj.pointer)
    }

    fun setConsole(console: QuickJSContext.Console?) {
        if (console == null) {
            return
        }
        val consoleObject = createJSObject()
        getGlobalObject().set("console", consoleObject)
        consoleObject.set(
            "log",
            JSCallFunction { args ->
                val value = StringBuilder()
                for (i in args.indices) {
                    value.append(args[i])
                    if (i < args.size - 1) {
                        value.append(" ")
                    }
                }
                console.log(value.toString())
                null
            },
        )
    }

    fun setMaxStackSize(maxStackSize: Int) {
        setMaxStackSize(runtime, maxStackSize)
    }

    fun runGC() {
        runGC(runtime)
    }

    fun setMemoryLimit(memoryLimitSize: Int) {
        setMemoryLimit(runtime, memoryLimitSize)
    }

    fun dumpMemoryUsage(target: File?) {
        if (target == null || !target.exists()) {
            return
        }

        dumpMemoryUsage(runtime, target.absolutePath)
    }

    // will use stdout to print.
    fun dumpMemoryUsage() {
        dumpMemoryUsage(runtime, null)
    }

    fun dumpObjects(target: File?) {
        if (target == null || !target.exists()) {
            return
        }

        dumpObjects(runtime, target.absolutePath)
    }

    // will use stdout to print.
    fun dumpObjects() {
        dumpObjects(runtime, null)
    }

    private fun checkSameThread() {
        val isSameThread = currentThreadId == Thread.currentThread().id
        if (!isSameThread) {
            throw QuickJSException("Must be call same thread in QuickJSContext.create!")
        }
    }

    fun getModuleLoader(): ModuleLoader? {
        return moduleLoader
    }

    fun setModuleLoader(moduleLoader: ModuleLoader?) {
        checkSameThread()
        checkDestroyed()

        if (moduleLoader == null) {
            throw NullPointerException("The moduleLoader can not be null!")
        }

        this.moduleLoader = moduleLoader
    }

    private fun checkDestroyed() {
        if (destroyed) {
            throw QuickJSException("Can not called this after QuickJSContext was destroyed!")
        }
    }

    fun getGlobalObject(): JSObject {
        checkSameThread()
        checkDestroyed()
        return getGlobalObject(context)!!
    }

    fun destroy() {
        checkSameThread()
        checkDestroyed()

        nativeCleaner.forceClean()
        callFunctionMap.clear()
        destroyContext(context)
        destroyed = true
    }

    fun stringify(jsObj: JSObject): String {
        checkSameThread()
        checkDestroyed()
        return stringify(context, jsObj.pointer) ?: "null"
    }

    fun contains(jsObj: JSObject, key: String): Boolean {
        checkSameThread()
        checkDestroyed()
        return contains(context, jsObj.pointer, key)
    }

    fun getKeys(jsObj: JSObject): Array<String> {
        checkSameThread()
        checkDestroyed()
        return getKeys(context, jsObj.pointer)
    }

    fun arrayAdd(jsObj: JSObject, value: Any?) {
        checkSameThread()
        checkDestroyed()
        arrayAdd(context, jsObj.pointer, value)
    }

    operator fun get(jsObj: JSObject, name: String): Any? {
        checkSameThread()
        checkDestroyed()
        return getProperty(context, jsObj.pointer, name)
    }

    fun set(jsObj: JSObject, name: String, value: Any?) {
        checkSameThread()
        checkDestroyed()

        if (value is JSCallFunction) {
            // Todo 优化：可以只传 callFunctionId 给到 JNI.
            putCallFunction(value)
        }

        setProperty(context, jsObj.pointer, name, value)
    }

    private fun putCallFunction(callFunction: JSCallFunction) {
        val callFunctionId = callFunction.hashCode()
        callFunctionMap[callFunctionId] = callFunction
    }

    /**
     * 该方法只提供给 Native 层回调.
     *
     * @param callFunctionId JSCallFunction 对象标识
     */
    fun removeCallFunction(callFunctionId: Int) {
        callFunctionMap.remove(callFunctionId)
    }

    /**
     * 该方法只提供给 Native 层回调.
     *
     * @param callFunctionId JSCallFunction 对象标识
     * @param args           JS 到 Java 的参数映射
     */
    fun callFunctionBack(callFunctionId: Int, vararg args: Any?): Any? {
        checkSameThread()
        checkDestroyed()

        val callFunction = callFunctionMap[callFunctionId]
        val ret = callFunction!!.call(*args)
        if (ret is JSCallFunction) {
            putCallFunction(ret)
        }

        return ret
    }

    fun freeValue(jsObj: JSObject) {
        checkSameThread()
        checkDestroyed()

        freeValue(context, jsObj.pointer)
    }

    /** @VisibleForTesting 该方法仅供单元测试使用 */
    internal fun getCallFunctionMapSize(): Int {
        return callFunctionMap.size
    }

    /**
     * Native 层注册的 JS 方法里的对象需要在其他地方使用，
     * 调用该方法进行计数加一增加引用，不然 JS 方法执行完会被回收掉。
     * 注意：不再使用的时候，调用对应的 [freeDupValue] 方法进行计数减一。
     */
    private fun dupValue(jsObj: JSObject) {
        checkSameThread()
        checkDestroyed()

        dupValue(context, jsObj.pointer)
    }

    /** 引用计数减一，对应 [dupValue] */
    private fun freeDupValue(jsObj: JSObject) {
        checkSameThread()
        checkDestroyed()

        freeDupValue(context, jsObj.pointer)
    }

    fun length(jsArray: JSArray): Int {
        checkSameThread()
        checkDestroyed()

        return length(context, jsArray.pointer)
    }

    operator fun get(jsArray: JSArray, index: Int): Any? {
        checkSameThread()
        checkDestroyed()

        return get(context, jsArray.pointer, index)
    }

    fun set(jsArray: JSArray, value: Any?, index: Int) {
        checkSameThread()
        checkDestroyed()

        set(context, jsArray.pointer, value, index)
    }

    internal fun call(func: JSObject, objPointer: Long, vararg args: Any?): Any? {
        checkSameThread()
        checkDestroyed()

        for (arg in args) {
            if (arg is JSCallFunction) {
                putCallFunction(arg)
            }
        }

        return call(context, func.pointer, objPointer, args)
    }

    /**
     * Automatically manage the release of objects，
     * the hold method is equivalent to call the
     * dupValue and freeDupValue methods with NativeCleaner.
     */
    fun hold(jsObj: JSObject) {
        checkSameThread()
        checkDestroyed()

        dupValue(jsObj)
        nativeCleaner.register(jsObj, jsObj.pointer)
    }

    fun createJSObject(): JSObject {
        return parse("{}") as JSObject
    }

    fun createJSArray(): JSArray {
        return parse("[]") as JSArray
    }

    fun parse(json: String?): Any? {
        checkSameThread()
        checkDestroyed()

        return parseJSON(context, json)
    }

    fun compile(source: String?): ByteArray {
        return compile(source, UNKNOWN_FILE)
    }

    fun compile(source: String?, fileName: String): ByteArray {
        checkSameThread()
        checkDestroyed()

        return compile(context, source, fileName, false)!!
    }

    fun compileModule(source: String?): ByteArray {
        return compileModule(source, UNKNOWN_FILE)
    }

    fun compileModule(source: String?, fileName: String): ByteArray {
        checkSameThread()
        checkDestroyed()

        return compile(context, source, fileName, true)!!
    }

    fun execute(code: ByteArray?): Any? {
        return execute(code, UNKNOWN_FILE)
    }

    fun execute(code: ByteArray?, fileName: String): Any? {
        checkSameThread()
        checkDestroyed()
        if (shouldSkipUnsafeWvSpiderCall()) {
            return null
        }
        if (code == null || code.isEmpty()) {
            return null
        }
        return execute(context, code, fileName, "default")
    }

    fun gexecute(code: ByteArray?, moduleExtName: String?): Any? {
        return execute(context, code, UNKNOWN_FILE, moduleExtName)
    }

    fun execute(code: ByteArray?, fileName: String?, moduleExtName: String?): Any? {
        checkSameThread()
        checkDestroyed()
        if (shouldSkipUnsafeWvSpiderCall()) {
            return null
        }
        if (code == null || code.isEmpty()) {
            return null
        }

        val extName = if (TextUtils.isEmpty(moduleExtName)) "default" else moduleExtName
        return execute(context, code, fileName, extName)
    }

    fun evaluate(script: String?): Any? {
        return evaluate(script, UNKNOWN_FILE)
    }

    fun evaluate(script: String?, fileName: String): Any? {
        checkSameThread()
        checkDestroyed()
        if (shouldSkipUnsafeWvSpiderCall()) {
            return null
        }
        if (TextUtils.isEmpty(script)) {
            return null
        }
        val code = compile(context, script, fileName, false)
        if (code == null || code.isEmpty()) {
            return null
        }
        return execute(context, code, fileName, "default")
    }

    private fun shouldSkipUnsafeWvSpiderCall(): Boolean {
        val stackTrace = Thread.currentThread().stackTrace
        for (element in stackTrace) {
            if ("com.github.catvod.spider.WvSpider" == element.className) {
                return true
            }
        }
        return false
    }

    fun evaluateModule(script: String?, fileName: String, moduleExtName: String?): Any? {
        checkSameThread()
        checkDestroyed()
        if (shouldSkipUnsafeWvSpiderCall()) {
            return null
        }
        if (TextUtils.isEmpty(script)) {
            return null
        }

        val extName = if (TextUtils.isEmpty(moduleExtName)) "default" else moduleExtName
        return evaluate(context, script, fileName, extName, true)
    }

    fun evaluateModule(script: String?, fileName: String): Any? {
        return evaluateModule(script, fileName, "default")
    }

    fun evaluateModule(script: String?): Any? {
        return evaluateModule(script, UNKNOWN_FILE)
    }

    fun throwJSException(error: String) {
        // throw $error;
        val errorScript = "throw " + "\"" + error + "\"" + ";"
        evaluate(errorScript)
    }

    // runtime
    private external fun createRuntime(): Long

    private external fun setMaxStackSize(runtime: Long, size: Int) // The default is 1024 * 256, and 0 means unlimited.

    private external fun isLiveObject(runtime: Long, objValue: Long): Boolean

    private external fun runGC(runtime: Long)

    private external fun setMemoryLimit(runtime: Long, size: Int)

    private external fun dumpMemoryUsage(runtime: Long, fileName: String?)

    private external fun dumpObjects(runtime: Long, fileName: String?)

    // context
    private external fun createContext(runtime: Long): Long

    private external fun evaluate(
        context: Long,
        script: String?,
        fileName: String?,
        moduleext_name: String?,
        isModule: Boolean,
    ): Any?

    private external fun getGlobalObject(context: Long): JSObject?

    private external fun call(context: Long, func: Long, thisObj: Long, args: Array<out Any?>?): Any?

    private external fun getProperty(context: Long, objValue: Long, name: String?): Any?

    private external fun setProperty(context: Long, objValue: Long, name: String?, value: Any?)

    private external fun stringify(context: Long, objValue: Long): String?

    private external fun length(context: Long, objValue: Long): Int

    private external fun get(context: Long, objValue: Long, index: Int): Any?

    private external fun set(context: Long, objValue: Long, value: Any?, index: Int)

    private external fun freeValue(context: Long, objValue: Long)

    private external fun dupValue(context: Long, objValue: Long)

    private external fun freeDupValue(context: Long, objValue: Long)

    private external fun parseJSON(context: Long, json: String?): Any?

    private external fun compile(context: Long, sourceCode: String?, fileName: String?, isModule: Boolean): ByteArray? // Bytecode compile

    private external fun execute(context: Long, bytecode: ByteArray?, fileName: String?, moduleext_name: String?): Any? // Bytecode execute

    private external fun contains(context: Long, objValue: Long, key: String?): Boolean

    private external fun getKeys(context: Long, objValue: Long): Array<String>

    private external fun arrayAdd(context: Long, objValue: Long, value: Any?)

    // destroy context and runtime
    private external fun destroyContext(context: Long)

    interface Console {
        fun log(info: String)
    }

    abstract class DefaultModuleLoader : ModuleLoader() {
        override fun isBytecodeMode(): Boolean {
            return false
        }

        override fun getModuleBytecode(moduleName: String): ByteArray? {
            return null
        }

        override fun moduleNormalizeName(baseModuleName: String, moduleName: String): String {
            return UriUtil.resolve(baseModuleName, moduleName)
        }
    }

    abstract class BytecodeModuleLoader : ModuleLoader() {
        override fun isBytecodeMode(): Boolean {
            return true
        }

        override fun getModuleStringCode(moduleName: String): String? {
            return null
        }

        override fun moduleNormalizeName(baseModuleName: String, moduleName: String): String {
            return UriUtil.resolve(baseModuleName, moduleName)
        }
    }

    companion object {

        const val UNKNOWN_FILE = "unknown.js"

        /** 原 Java 私有静态字段, 保留字段名 (native 层可能通过 GetStaticFieldID 访问). */
        @JvmField
        var root_module_name: String? = null

        @JvmStatic
        fun create(): QuickJSContext {
            return QuickJSContext()
        }
    }
}
