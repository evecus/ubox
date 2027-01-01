package com.me.ubox.player

import android.os.Build
import android.os.Process
import android.util.Log
import androidx.media3.common.util.UnstableApi
import com.me.ubox.data.Ctx
import com.me.ubox.data.Http
import com.me.ubox.ui.AppSnackbar
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegLibrary
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/**
 * 软解组件 (NextLib 的 FFmpeg so): 不打进 APK, 启动后在后台下载、校验并加载.
 *
 * APK 里只保留 NextLib 的 Java 代码. [ready] 为 false 期间 **不能** 触碰 NextLib 的渲染器:
 * [FfmpegLibrary] 只尝试加载一次并缓存结果, 提前查询会导致本进程内一直不可用.
 *
 * 升级 NextLib 时必须同时更新: app/build.gradle 的依赖版本, [VERSION], [COMMIT], [SHA256].
 */
@androidx.annotation.OptIn(UnstableApi::class)
object SoftDecoder {

    enum class State { MISSING, DOWNLOADING, READY, FAILED, UNSUPPORTED }

    private const val TAG = "SoftDecoder"

    /** 与 app/build.gradle 里的 nextlib-media3ext 版本一致. */
    private const val VERSION = "1.11.1-0.17.0"

    /** 固定到提交号: 分支名会被 CDN 缓存, 更新后哈希对不上. */
    private const val COMMIT = "7e22fbc2fcbc69bef2f18c9b6eaa19a946d6b149"

    /** 各架构 zip 的 SHA-256. 下载到的是可执行代码, 校验不过一律丢弃. */
    private val SHA256 = mapOf(
        "arm64-v8a" to "e077b74d7c9a46a31e55e9ad45c2d420af1164d8dd5c2ff7012d4c3ae3ab5f4a",
        "armeabi-v7a" to "b6f2aea3d40db4e9915a7525e175902f44c015c6bddaff02274c6838831e2da5",
    )

    /** 按依赖顺序排列: 从私有目录加载时, 系统不会替我们查找同目录的依赖. */
    private val LIBS = listOf("avutil", "swresample", "swscale", "avcodec", "media3ext")
        .map { "lib$it.so" }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow(State.MISSING)
    val state: StateFlow<State> get() = _state.asStateFlow()

    /** 最近一次失败的具体原因 (设置页显示用); 新一轮尝试开始时清空. */
    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> get() = _lastError.asStateFlow()

    val ready: Boolean get() = _state.value == State.READY

    /** 当前 **进程** 的架构 (64 位芯片 + 32 位系统的盒子要用 v7a). */
    private fun abi(): String? {
        val abis = if (Process.is64Bit()) Build.SUPPORTED_64_BIT_ABIS else Build.SUPPORTED_32_BIT_ABIS
        return abis.firstOrNull()?.takeIf { it in SHA256 }
    }

    /** 本地有就加载, 没有就下载后加载. 主线程调用; 进行中或已就绪时忽略. */
    fun ensure() {
        if (_state.value == State.READY || _state.value == State.DOWNLOADING) return
        val abi = abi()
        if (abi == null) {
            _state.value = State.UNSUPPORTED
            return
        }
        _state.value = State.DOWNLOADING
        _lastError.value = null
        scope.launch {
            try {
                // noBackupFilesDir: so 不进系统备份; 必须是内部存储, SD 卡上的 so 无法加载.
                val root = File(Ctx.app.noBackupFilesDir, "softdec")
                val dir = File(root, "$VERSION/$abi")
                val cached = LIBS.all { File(dir, it).isFile }
                if (!cached) {
                    install(download(abi), dir)
                    // 清掉旧版本
                    root.listFiles()?.filter { it.name != VERSION }?.forEach { it.deleteRecursively() }
                }
                load(dir)
                _state.value = State.READY
                _lastError.value = null
                if (!cached) AppSnackbar.show("软解组件下载并加载成功")
            } catch (e: Throwable) {
                // UnsatisfiedLinkError 是 Error, 所以捕获 Throwable.
                Log.w(TAG, "soft decoder unavailable", e)
                _lastError.value = e.message ?: e.javaClass.simpleName
                _state.value = State.FAILED
            }
        }
    }

    /** 下载失败: 携带每个源的具体原因, 设置页原样显示. */
    private class DownloadException(message: String) : Exception(message)

    private suspend fun download(abi: String): ByteArray {
        val urls = listOf(
            "https://cdn.jsdelivr.net/gh/evecus/ubox@$COMMIT/$abi.zip",
            "https://raw.githubusercontent.com/evecus/ubox/$COMMIT/$abi.zip",
        )
        val reasons = mutableListOf<String>()
        for (url in urls) {
            val host = runCatching { java.net.URI(url).host }.getOrNull() ?: url
            val bytes = try {
                Http.getBytesLongOrThrow(url)
            } catch (e: Throwable) {
                Log.w(TAG, "$host: ${Http.describe(e)}")
                reasons.add("$host: ${Http.describe(e)}")
                continue
            }
            if (sha256(bytes) == SHA256[abi]) return bytes
            Log.w(TAG, "checksum mismatch: $url")
            reasons.add("$host: 内容校验不匹配")
        }
        throw DownloadException("所有下载源均失败 (${reasons.joinToString("; ")})")
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** 先解压到临时目录再改名, 中途被杀不会留下半个安装. */
    private fun install(zip: ByteArray, dir: File) {
        val tmp = File(dir.parentFile, "${dir.name}.tmp")
        tmp.deleteRecursively()
        check(tmp.mkdirs()) { "cannot create $tmp" }
        ZipInputStream(zip.inputStream()).use { input ->
            while (true) {
                val entry = input.nextEntry ?: break
                if (entry.name !in LIBS) continue
                val file = File(tmp, entry.name)
                file.outputStream().use { input.copyTo(it) }
                // Android 17 起 (targetSdk 37) 动态加载的 so 要求只读.
                file.setReadOnly()
            }
        }
        check(LIBS.all { File(tmp, it).isFile }) { "incomplete archive" }
        dir.deleteRecursively()
        check(tmp.renameTo(dir)) { "cannot rename $tmp" }
    }

    private fun load(dir: File) {
        try {
            LIBS.forEach { System.load(File(dir, it).absolutePath) }
            // 清空 NextLib 的待加载列表: so 已经加载, 不能再走 System.loadLibrary.
            FfmpegLibrary.setLibraries()
            checkNotNull(FfmpegLibrary.getVersion()) { "ffmpeg unavailable" }
        } catch (e: Throwable) {
            // 文件损坏: 删掉, 下次重新下载.
            dir.deleteRecursively()
            throw IllegalStateException("加载失败 (${e.message})", e)
        }
    }
}
