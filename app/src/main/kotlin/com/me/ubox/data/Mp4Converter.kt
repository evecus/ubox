package com.me.ubox.data

import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 把已下载的一集 (本地 index.m3u8 + seg_*.ts / 其它直链视频) 转成单个 MP4.
 *
 * 用 Media3 Transformer 做"转封装": 编码是 H.264/H.265 + AAC 时不重新编码, 速度快、画质无损.
 * 输入格式不被 MP4 支持时 Transformer 会自动转码兜底.
 *
 * 流程:
 *   1. 为 m3u8 生成带 #EXT-X-ENDLIST 的副本 (否则 ExoPlayer 当直播流, 永远等不到结尾);
 *   2. 输出到 <下载根目录>/<剧名>/.<集名>.converting.mp4 (隐藏临时文件);
 *   3. 成功 -> 重命名为 <集名>.mp4, 再删除原来的 m3u8/ts/key; 失败 -> 删掉临时文件, 原文件原样保留.
 *
 * Transformer 必须在带 Looper 的线程上使用, 这里统一切到主线程; 文件操作在 IO 线程.
 */
@OptIn(UnstableApi::class)
object Mp4Converter {

    /** 转换成功后的结果. */
    class Result(val path: String, val bytes: Long, val inPublicDir: Boolean)

    /**
     * 转换一集. 协程被取消时会同时取消 Transformer 并清理临时文件.
     * [onProgress] 在主线程回调 0..100 (拿不到进度时不回调).
     */
    suspend fun convert(
        context: Context,
        task: DownloadTask,
        ep: DownloadEpisode,
        onProgress: (Int) -> Unit,
    ): Result {
        val src = File(ep.localPath)
        if (!src.exists() || src.length() == 0L) throw IllegalStateException("源文件不存在")
        val srcDir = src.parentFile ?: throw IllegalStateException("源文件目录无效")

        // 1) 输入 + 输出路径 (IO)
        val plan = withContext(Dispatchers.IO) {
            val input = prepareInput(src)
            val root = DownloadStore.downloadRoot
            val showDir = File(root, safeName(task.name, "未命名")).also { it.mkdirs() }
            if (!showDir.isDirectory) throw IllegalStateException("无法创建目录: ${showDir.absolutePath}")
            val base = safeName(ep.name.ifEmpty { "第${ep.index + 1}集" }, "第${ep.index + 1}集")
            var target = File(showDir, "$base.mp4")
            if (target.exists()) target = File(showDir, "$base (${ep.index + 1}).mp4")
            if (target.exists()) target = File(showDir, "$base (${System.currentTimeMillis()}).mp4")
            Plan(input, target, File(showDir, ".${target.nameWithoutExtension}.converting.mp4"), root)
        }
        plan.tmp.delete()

        var ok = false
        try {
            // 2) 转封装 (主线程)
            export(context, plan.input, plan.tmp, onProgress)

            // 3) 收尾: 校验 -> 改名 -> 删原文件 (IO)
            val result = withContext(Dispatchers.IO) {
                if (!plan.tmp.exists() || plan.tmp.length() < 1024L) {
                    throw IllegalStateException("输出文件为空")
                }
                if (!plan.tmp.renameTo(plan.target)) {
                    plan.tmp.copyTo(plan.target, overwrite = false)
                    plan.tmp.delete()
                }
                // 到这里 mp4 已经就位, 才删除原文件.
                deleteOriginals(task, src, srcDir)
                try {
                    MediaScannerConnection.scanFile(
                        context.applicationContext, arrayOf(plan.target.absolutePath), arrayOf("video/mp4"), null,
                    )
                } catch (_: Exception) { /* 仅为让相册/文件管理器尽快看到, 失败无所谓 */ }
                Result(
                    path = plan.target.absolutePath,
                    bytes = plan.target.length(),
                    inPublicDir = plan.root.absolutePath == DownloadStore.publicRoot.absolutePath,
                )
            }
            ok = true
            return result
        } finally {
            if (!ok) {
                // 失败或被取消: 清临时文件, 原始下载文件一律不动. NonCancellable 保证取消时也能清理.
                withContext(NonCancellable + Dispatchers.IO) {
                    plan.tmp.delete()
                    if (plan.input != src) plan.input.delete()
                }
            }
        }
    }

    private class Plan(val input: File, val target: File, val tmp: File, val root: File)

    // ------------------------------------------------------------------ Transformer

    private suspend fun export(
        context: Context,
        input: File,
        output: File,
        onProgress: (Int) -> Unit,
    ) = withContext(Dispatchers.Main.immediate) {
        suspendCancellableCoroutine<Unit> { cont ->
            val handler = Handler(Looper.getMainLooper())
            val holder = ProgressHolder()
            var transformer: Transformer? = null

            val poll = object : Runnable {
                override fun run() {
                    if (!cont.isActive) return
                    val t = transformer ?: return
                    if (t.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) {
                        onProgress(holder.progress.coerceIn(0, 100))
                    }
                    handler.postDelayed(this, 500)
                }
            }

            val built = Transformer.Builder(context.applicationContext)
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        handler.removeCallbacks(poll)
                        if (cont.isActive) cont.resume(Unit)
                    }

                    override fun onError(
                        composition: Composition,
                        exportResult: ExportResult,
                        exportException: ExportException,
                    ) {
                        handler.removeCallbacks(poll)
                        if (cont.isActive) cont.resumeWithException(exportException)
                    }
                })
                .build()
            transformer = built

            cont.invokeOnCancellation {
                // 取消可能来自任意线程, Transformer 只能在创建它的线程 (主线程) 操作.
                handler.post {
                    handler.removeCallbacks(poll)
                    built.cancel()
                }
            }

            try {
                val item = EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(input))).build()
                built.start(item, output.absolutePath)
                handler.post(poll)
            } catch (e: Exception) {
                if (cont.isActive) cont.resumeWithException(e)
            }
        }
    }

    // ------------------------------------------------------------------ 文件处理

    /** m3u8 补 ENDLIST 写成副本; 非 m3u8 (直链 flv/mkv/ts...) 直接用原文件. */
    private fun prepareInput(src: File): File {
        if (!src.name.endsWith(".m3u8", ignoreCase = true)) return src
        val text = src.readText(Charsets.UTF_8).trimEnd()
        val sb = StringBuilder(text)
        if (!text.contains("#EXT-X-ENDLIST")) sb.append("\n#EXT-X-ENDLIST")
        sb.append('\n')
        // 同目录, 分片/密钥都是相对路径, 副本里照样能解析.
        val copy = File(src.parentFile, "convert.m3u8")
        copy.writeText(sb.toString(), Charsets.UTF_8)
        return copy
    }

    /**
     * 删除原始下载文件. 约定布局是 <根>/<任务id>/<集序号>/, 满足时整集目录删掉;
     * 布局不符 (不应出现) 就只删已知的文件, 绝不递归删陌生目录.
     */
    private fun deleteOriginals(task: DownloadTask, src: File, srcDir: File) {
        val taskDir = srcDir.parentFile
        if (taskDir != null && taskDir.name == task.id) {
            srcDir.deleteRecursively()
            // 任务目录空了就清掉 (非递归, 非空删不掉)
            taskDir.delete()
        } else {
            src.delete()
            File(srcDir, "convert.m3u8").delete()
            srcDir.listFiles()?.forEach { f ->
                if (f.isFile && (f.name.startsWith("seg_") || f.name.startsWith("key_"))) f.delete()
            }
        }
    }

    /** 文件名净化: 去掉非法字符/控制字符, 避免以 . 开头 (会被隐藏), 限长. */
    private fun safeName(raw: String, fallback: String): String {
        var s = raw.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim()
        s = s.trimStart('.').trimEnd('.', ' ')
        if (s.length > 80) s = s.substring(0, 80).trimEnd('.', ' ')
        return s.ifEmpty { fallback }
    }
}
