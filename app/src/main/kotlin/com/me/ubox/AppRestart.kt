package com.me.ubox

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import com.me.ubox.data.Ctx
import java.io.File

/**
 * 可靠的应用重启 (ProcessPhoenix 方案).
 *
 * 旧实现 "startActivity(启动页) + 立刻 killProcess(自己)" 会直接退出 App:
 * 启动页 Activity 属于当前进程 (singleTop + CLEAR_TOP 只是把 Intent 投给已有 Activity),
 * 进程一杀就什么都不剩, 系统没有任何东西再把应用拉起来.
 *
 * 正确做法: 先启动一个运行在独立进程 (:restart) 的 [RestartActivity], 再结束主进程;
 * [RestartActivity] 在独立进程里重新拉起主界面, 然后自己退出.
 */
object AppRestart {

    private const val KEY_INTENT = "restart_intent"
    private const val KEY_PID = "restart_main_pid"

    @Volatile
    private var scheduled = false

    /**
     * [delayMs] 后重启 (留出提示条显示时间). 重复调用只生效一次.
     * [beforeExit] 在退出旧进程前于主线程执行 (清理旧配置文件等).
     */
    fun restart(context: Context, delayMs: Long = 2500, beforeExit: () -> Unit = {}) {
        if (scheduled) return
        scheduled = true
        val app = context.applicationContext
        // 不依赖 Compose 协程作用域: 用户在等待期间离开设置页, 作用域被取消也照常重启.
        Handler(Looper.getMainLooper()).postDelayed({
            try {
                beforeExit()
            } catch (_: Throwable) {
            }
            val launch = app.packageManager.getLaunchIntentForPackage(app.packageName)
            if (launch == null) {
                scheduled = false
                return@postDelayed
            }
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            val helper = Intent(app, RestartActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                putExtra(KEY_INTENT, launch)
                putExtra(KEY_PID, Process.myPid())
            }
            try {
                app.startActivity(helper)
            } catch (_: Throwable) {
                // 拉不起重启页就不要杀进程, 否则等于直接闪退.
                scheduled = false
                return@postDelayed
            }
            Runtime.getRuntime().exit(0)
        }, delayMs)
    }

    /** 当前是否运行在主进程 (:restart 进程不应初始化引擎 / 本地服务). */
    fun isMainProcess(app: android.app.Application): Boolean {
        val name = try {
            File("/proc/self/cmdline").readText().trim('\u0000', ' ')
        } catch (_: Throwable) {
            return true
        }
        return name.isEmpty() || name == app.packageName
    }

    /** 运行在 :restart 进程的透明跳板页. */
    class RestartActivity : Activity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            val pid = intent.getIntExtra(KEY_PID, -1)
            @Suppress("DEPRECATION")
            val launch = intent.getParcelableExtra<Intent>(KEY_INTENT)
            if (pid > 0 && pid != Process.myPid()) Process.killProcess(pid)
            if (launch != null) startActivity(launch)
            finish()
            Runtime.getRuntime().exit(0)
        }
    }
}
