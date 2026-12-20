package com.me.ubox

import android.app.Application
import com.github.catvod.server.LocalServer
import com.mobile.js.App
import com.me.ubox.data.Ctx
import com.me.ubox.data.ConfigCache
import com.me.ubox.data.HomePrefs
import com.me.ubox.data.SiteFilter
import com.me.ubox.data.ThemePrefs
import com.me.ubox.data.live.LiveStore
import com.me.ubox.danmaku.DanmuSettings
import com.whl.quickjs.android.QuickJSLoader
import java.io.File

/**
 * UBox 纯 Android (Jetpack Compose) 版 Application.
 *
 * 与 Flutter 混合版的差异:
 *   - 不再有 Flutter embedding / MethodChannel, 引擎调用走 [com.me.ubox.engine.EngineClient]
 *     直连 SpiderLoader / LocalServer / OkHttp / ConfigCrypto (协程封装).
 *   - QuickJS 运行时与本地代理服务 (端口 9978) 的启动顺序保持不变.
 *   - TV 检测 / 弹幕设置 / 首页偏好 / 直播源 均在首帧前完成加载
 *     (对照 Flutter 版 main.dart 的 await 初始化序列).
 */
class UBoxApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        // :restart 跳板进程也会创建 Application: 不能在里面起引擎/本地服务 (端口会和主进程冲突).
        if (!AppRestart.isMainProcess(this)) return
        Ctx.app = this
        App.shared = this
        // 爬虫专有工作目录: jar 爬虫释放的 so / siteconfig / 日志 / csp jar 都落在这里 (见 SpiderContext);
        // 换配置时由 ConfigCleaner 整体清理. 启动时不清空, 保留网盘 jar 保存的登录信息.
        App.setWorkDir(File(filesDir, "spider_work"))
        QuickJSLoader.init(true)
        LocalServer.start()
        // 以下为轻量 SharedPreferences 读取, 同步完成即可.
        TvMode.init()
        ThemePrefs.load()
        DanmuSettings.load()
        HomePrefs.load()
        SiteFilter.load()
        ConfigCache.load()
        LiveStore.init()
    }
}
