package com.me.ubox.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.me.ubox.data.ConfigStore
import com.me.ubox.data.DownloadEngine
import com.me.ubox.data.DownloadState
import com.me.ubox.data.DownloadStore
import com.me.ubox.data.DownloadTask
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 下载前台服务: 串行处理任务队列, 通知栏显示总进度.
 *
 * 动作通过 [ACTION_*] 发广播式 intent 给自己; 任务状态持久化在 [DownloadStore],
 * UI 与 service 都读写同一份状态, 暂停/取消/重试即时生效.
 */
class DownloadService : Service() {

    companion object {
        private const val CHANNEL = "ubox_download"
        private const val NOTIFY_ID = 20240601

        const val ACTION_START = "ubox.dl.start"
        const val ACTION_PAUSE = "ubox.dl.pause"
        const val ACTION_RESUME = "ubox.dl.resume"
        const val ACTION_CANCEL = "ubox.dl.cancel"
        const val ACTION_RETRY = "ubox.dl.retry"
        const val EXTRA_TASK_ID = "taskId"

        fun start(context: Context) {
            val i = Intent(context, DownloadService::class.java).setAction(ACTION_START)
            androidx.core.content.ContextCompat.startForegroundService(context, i)
        }

        fun action(context: Context, action: String, taskId: String) {
            val i = Intent(context, DownloadService::class.java).setAction(action)
                .putExtra(EXTRA_TASK_ID, taskId)
            try {
                androidx.core.content.ContextCompat.startForegroundService(context, i)
            } catch (_: Exception) {
                // 后台启动限制: 退到前台再操作; 状态已写入 sp, 下次 start 会接管.
                context.startService(i)
            }
        }
    }

    /** 正在运行的下载任务 id 与停止标志 (暂停/取消时置位, 引擎每片检查). */
    private object Ctrl {
        @Volatile var currentTaskId: String = ""
        @Volatile var stop: Boolean = false
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var loopJob: Job? = null
    private lateinit var notify: NotificationManager

    override fun onCreate() {
        super.onCreate()
        notify = getSystemService(NotificationManager::class.java)
        createChannel()
        DownloadStore.load()
        startForeground(NOTIFY_ID, buildNotification("准备下载…", 0, false))
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL, "视频下载", NotificationManager.IMPORTANCE_LOW).apply {
                description = "后台下载点播视频的进度"
                setSound(null, null)
            }
            notify.createNotificationChannel(ch)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAUSE -> {
                val id = intent.getStringExtra(EXTRA_TASK_ID).orEmpty()
                if (id == Ctrl.currentTaskId) Ctrl.stop = true
                DownloadStore.find(id)?.let {
                    it.state = DownloadState.PAUSED
                    it.episodes.filter { ep -> ep.state == DownloadState.DOWNLOADING }
                        .forEach { ep -> ep.state = DownloadState.WAITING }
                    DownloadStore.update(it)
                }
                refreshNotification()
            }
            ACTION_RESUME -> {
                val id = intent.getStringExtra(EXTRA_TASK_ID).orEmpty()
                DownloadStore.find(id)?.let {
                    it.state = DownloadState.WAITING
                    DownloadStore.update(it)
                }
                enqueueLoop()
            }
            ACTION_CANCEL -> {
                val id = intent.getStringExtra(EXTRA_TASK_ID).orEmpty()
                if (id == Ctrl.currentTaskId) Ctrl.stop = true
                DownloadStore.remove(id)
                refreshNotification()
            }
            ACTION_RETRY -> {
                val id = intent.getStringExtra(EXTRA_TASK_ID).orEmpty()
                DownloadStore.find(id)?.let {
                    it.episodes.filter { ep -> ep.state == DownloadState.FAILED }
                        .forEach { ep -> ep.state = DownloadState.WAITING; ep.error = "" }
                    it.state = DownloadState.WAITING
                    DownloadStore.update(it)
                }
                enqueueLoop()
            }
            else -> enqueueLoop() // START / null
        }
        return START_STICKY
    }

    private fun enqueueLoop() {
        if (loopJob?.isActive == true) return
        loopJob = scope.launch(Dispatchers.IO) {
            try {
                while (isActive) {
                    Ctrl.stop = false
                    Ctrl.currentTaskId = ""
                    // 找一个有"等待/失败重试"集且未暂停的任务.
                    val task = DownloadStore.list().firstOrNull { t ->
                        t.state != DownloadState.PAUSED &&
                            t.episodes.any { ep -> ep.state == DownloadState.WAITING }
                    } ?: break

                    Ctrl.currentTaskId = task.id
                    runTask(task)
                    if (Ctrl.stop) { Ctrl.stop = false; break }
                }
            } finally {
                Ctrl.currentTaskId = ""
                finishOrNotify()
            }
        }
    }

    /** 串行下载一个任务里所有等待中的集. */
    private suspend fun runTask(task: DownloadTask) {
        // 任务被删除后不再回写 (否则会把已删任务重新 upsert 回来).
        fun persist() { if (DownloadStore.exists(task.id)) DownloadStore.update(task) }
        val site = ConfigStore.loaded.value?.sites?.firstOrNull { it.key == task.siteKey }
        val pending = task.episodes.filter { it.state == DownloadState.WAITING }
        for (ep in pending) {
            if (Ctrl.stop || !coroutineActive()) return
            task.state = DownloadState.DOWNLOADING
            ep.state = DownloadState.DOWNLOADING
            ep.error = ""
            persist()
            notifyProgress(task)

            try {
                if (site == null) throw IllegalStateException("站点已失效, 无法下载")
                val dir = DownloadStore.episodeDir(task.id, ep.index)
                val path = DownloadEngine.download(
                    site = site,
                    flag = task.flag,
                    url = ep.url,
                    outDir = dir,
                    onProgress = { pct, bytes ->
                        ep.progress = pct
                        ep.bytes = bytes
                        persist()
                        notifyProgress(task)
                    },
                    shouldStop = { Ctrl.stop },
                )
                ep.localPath = path
                ep.progress = 100
                ep.state = DownloadState.DONE
                ep.error = ""
            } catch (e: DownloadEngine.Canceled) {
                ep.state = DownloadState.WAITING // 暂停/取消: 保留待续
                persist()
                return
            } catch (e: Exception) {
                ep.state = DownloadState.FAILED
                ep.error = e.message ?: "下载失败"
            }
            persist()
            notifyProgress(task)
            if (!DownloadStore.exists(task.id)) return // 下载中被删除
        }
        task.state = if (task.doneCount() == task.episodes.size) DownloadState.DONE else DownloadState.WAITING
        persist()
    }

    private fun coroutineActive(): Boolean = loopJob?.isActive == true

    private fun notifyProgress(task: DownloadTask) {
        val msg = "${task.name} · ${task.doneCount()}/${task.episodes.size} 集 · ${task.progress()}%"
        notify.notify(NOTIFY_ID, buildNotification(msg, task.progress(), false))
    }

    private fun refreshNotification() {
        val active = DownloadStore.list().firstOrNull { it.state == DownloadState.DOWNLOADING }
        if (active == null) {
            notify.notify(NOTIFY_ID, buildNotification("下载已暂停 / 无进行中任务", 0, true))
        } else {
            notifyProgress(active)
        }
    }

    private fun finishOrNotify() {
        val pending = DownloadStore.list().any {
            it.state != DownloadState.PAUSED && it.episodes.any { ep -> ep.state == DownloadState.WAITING }
        }
        if (pending) {
            enqueueLoop()
        } else {
            notify.notify(NOTIFY_ID, buildNotification("全部下载任务已处理", 100, true))
            stopForeground(false) // 保留通知, 服务可在空闲时被回收
        }
    }

    private fun buildNotification(text: String, progress: Int, done: Boolean): android.app.Notification {
        val open = android.content.PendingIntent.getActivity(
            this, 0,
            Intent(this, com.me.ubox.ui.MainActivity::class.java),
            android.content.PendingIntent.FLAG_IMMUTABLE or android.content.PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val b = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("视频下载")
            .setContentText(text)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(!done)
        if (!done) {
            b.setProgress(100, progress.coerceIn(0, 100), false)
        }
        return b.build()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        loopJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }
}
