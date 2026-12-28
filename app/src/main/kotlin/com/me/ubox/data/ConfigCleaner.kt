package com.me.ubox.data

import java.io.File

/**
 * 换点播配置后清理旧配置遗留的文件 (files 目录下的 jar / so / 爬虫释放的目录, dex 优化目录, js 缓存) 与
 * 绑定旧站源的偏好 (首页源). 观看历史 / 收藏 / 下载 / 直播源属于用户数据, 不动.
 */
object ConfigCleaner {

    /** files 目录里属于 App 自身的内容: 配置/直播缓存、引擎日志、背景壁纸、下载 (外部目录不可用时的退路). */
    private val KEEP_IN_FILES_DIR = setOf(
        "config_cache", "engine.log", "videos", "datastore", "profileInstalled", "wallpaper",
    )

    /**
     * @param keepMainJar 新配置正在使用的主 jar 文件名 (null = 全删).
     * 调用时机: 新配置已成功应用、旧进程退出之前 (已加载的 jar 文件被删除后,
     * 已打开的句柄仍可读到进程结束, 不影响当前运行).
     */
    fun cleanOldConfigFiles(keepMainJar: String?) {
        val app = Ctx.app
        // 旧站源 key 在新配置里不存在, 首页源回到默认.
        HomePrefs.setHomeApi("")
        // files 目录: 旧配置的主 jar、站点 jar (csp/)、以及 jar 爬虫自己释放的目录和文件
        // (如 AiWex/ 下的 .so、日志、siteconfig) 一律删除; 只保留 App 自己的数据.
        runCatching {
            app.filesDir.listFiles()?.forEach { f ->
                if (f.name in KEEP_IN_FILES_DIR) return@forEach
                if (f.name == keepMainJar) return@forEach
                if (f.isDirectory) f.deleteRecursively() else f.delete()
            }
        }
        // 站点自带 jar (按 key 缓存) 与 dex 优化输出目录.
        runCatching { File(app.cacheDir, "catvod_csp").deleteRecursively() }
        runCatching { File(app.cacheDir, "catvod_jsapi").deleteRecursively() }
        // QuickJS 脚本缓存 (qjscache_*.js), 位于外部缓存目录或内部缓存目录.
        listOfNotNull(app.externalCacheDir, app.cacheDir).forEach { dir ->
            runCatching {
                dir.listFiles { f -> f.name.startsWith("qjscache_") }?.forEach { it.delete() }
            }
        }
    }

    /** 新配置主 jar 的文件名 (与 Config.loadSpiderJar 的命名保持一致). */
    fun mainJarName(config: Config?): String? {
        config ?: return null
        val url = Config.spiderJarUrl(config.spiderRaw, config.base)
        if (url.isEmpty()) return null
        return "main_${JsonUtil.shortHash(url)}.jar"
    }
}
