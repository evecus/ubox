package com.whl.quickjs.wrapper

/**
 * JS 模块加载器 (native 层按方法名反射回调:
 * isBytecodeMode()Z / getModuleBytecode(Ljava/lang/String;)[B /
 * getModuleStringCode(Ljava/lang/String;)Ljava/lang/String; /
 * moduleNormalizeName(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;).
 */
abstract class ModuleLoader {

    /**
     * 模块加载模式：
     * True 会调用 [getModuleBytecode]
     * False 会调用 [getModuleStringCode]
     *
     * @return 是否字节码模式
     */
    abstract fun isBytecodeMode(): Boolean

    /**
     * 获取字节码代码内容
     *
     * @param moduleName 模块路径名，例如 "xxx.js"
     * @return 代码内容
     */
    abstract fun getModuleBytecode(moduleName: String): ByteArray?

    /**
     * 获取字符串代码内容
     *
     * @param moduleName 模块路径名，例如 "xxx.js"
     * @return 代码内容
     */
    abstract fun getModuleStringCode(moduleName: String): String?

    /**
     * 该方法返回结果会作为 moduleName 参数给到 [getModuleBytecode]
     * 或者 [getModuleStringCode] 中使用，默认返回 moduleName。
     * 一般可以在这里对模块名称进行转换处理。
     *
     * @param baseModuleName 使用 Import 的所在模块名称
     * @param moduleName     需要加载的模块名称
     * @return 模块名称
     */
    open fun moduleNormalizeName(baseModuleName: String, moduleName: String): String {
        return moduleName
    }
}
