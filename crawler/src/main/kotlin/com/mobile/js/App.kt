package com.mobile.js

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface

object App {

    lateinit var shared: Application

    /** 当前配置专有的 spider 工作目录; null = 未设置, 走全局目录. */
    @Volatile
    private var workDirRef: File? = null

    /** 重定向后的 Context; 所有 spider 代码用它取 filesDir/cacheDir/external*. */
    @Volatile
    private var wrapped: SpiderContext? = null

    fun get(): Application = shared

    /**
     * spider 插件/loader 统一用这个 Context 取存储目录.
     * 设置过工作目录时返回重定向 wrapper, 否则返回全局 Application (兼容未初始化场景).
     */
    fun context(): Context = wrapped ?: shared

    /** 当前 spider 工作目录 (未设置返回 null). */
    fun workDir(): File? = workDirRef

    /** 设置工作目录 (目录不存在时创建), 重建 wrapper. */
    fun setWorkDir(dir: File) {
        if (!dir.exists()) dir.mkdirs()
        workDirRef = dir
        wrapped = SpiderContext(shared, dir)
    }

    /** 解除工作目录引用 (文件是否删除由调用方决定). */
    fun clearWorkDir() {
        wrapped = null
        workDirRef = null
    }

    fun prefs(name: String): SharedPreferences = shared.getSharedPreferences(name, Context.MODE_PRIVATE)

    fun getIp(): String {
        try {
            val en = NetworkInterface.getNetworkInterfaces()
            while (en.hasMoreElements()) {
                val net = en.nextElement()
                val addresses = net.inetAddresses
                while (addresses.hasMoreElements()) {
                    val addr = addresses.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                        return addr.hostAddress ?: ""
                    }
                }
            }
        } catch (ignored: Throwable) {
        }
        return "127.0.0.1"
    }
}

/**
 * 配置专有目录的 Context 代理.
 *
 * 第三方 spider jar 在 init(context) 里用 context.filesDir/cacheDir/external* 建自己的
 * 目录、释放 so 与 siteconfig (如截图里的 moyu_go/、AiWex/). 把这些目录方法重定向到
 * [root] 后, 一份配置的所有产物都落在同一个专有目录, 换配置时整体删除即可彻底清理.
 *
 * 注意 [getApplicationContext] 也返回本 wrapper, 避免插件绕开重定向拿到全局 Application.
 * 只覆盖存储相关方法, 其余 (资源/ClassLoader/服务/包信息) 一律透传给 base.
 */
class SpiderContext(base: Context, private val root: File) : ContextWrapper(base) {

    // 每次取用都确保目录存在: 换配置清理后 (进程未重启的"清除配置"场景) 目录会被整体删除.
    private fun dir(name: String): File = File(root, name).also { it.mkdirs() }

    override fun getFilesDir(): File = dir("files")
    override fun getCacheDir(): File = dir("cache")
    override fun getNoBackupFilesDir(): File = dir("no_backup")
    override fun getDir(name: String, mode: Int): File = File(dir("files"), name).also { it.mkdirs() }
    override fun getExternalFilesDir(type: String?): File? {
        val base = if (type.isNullOrEmpty()) dir("external_files") else File(dir("external_files"), type)
        return base.also { it.mkdirs() }
    }
    override fun getExternalCacheDir(): File? = dir("external_cache")
    override fun getApplicationContext(): Context = this
}
