package com.whl.quickjs.android

/**
 * QuickJS so 库加载器 (原 QuickJSLoader.java 迁移).
 * 注意: [startRedirectingStdoutStderr] 为 JNI 静态 native 方法,
 * 通过 @JvmStatic 保证编译产物为 QuickJSLoader 类上的静态方法 (JNI 按类名查找).
 */
object QuickJSLoader {

    @JvmStatic
    fun init() {
        init(false)
    }

    @JvmStatic
    fun init(bool: Boolean?) {
        try {
            System.loadLibrary("quickjs-android-wrapper")
            if (bool == true) {
                startRedirectingStdoutStderr("QuJs ==> ")
            }
        } catch (_: Throwable) {
        }
    }

    @JvmStatic
    external fun startRedirectingStdoutStderr(str: String?)
}
