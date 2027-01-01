package com.me.ubox.player

import android.os.Build
import android.os.Process
import android.util.Log
import com.me.ubox.data.Ctx
import com.me.ubox.data.Http
import com.me.ubox.ui.AppSnackbar
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import tv.danmaku.ijk.media.player.IjkLibLoader
import tv.danmaku.ijk.media.player.IjkMediaPlayer
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/**
 * IJK 播放内核组件 (libijkffmpeg / libijksdl / libijkplayer): 不打进 APK,
 * 启动后在后台下载、校验并加载. 与 [SoftDecoder] 同一套模式.
 *
 * so 来源于 NovaTV 的 player 模块 jniLibs (zip 内 libijkplayer.so 与 NovaTV 的
 * libplayer.so 是同一二进制); zip 里另有 libxl_stat.so (迅雷 p2p 统计库),
 * ijk 播放链路不依赖, 不解压不加载.
 *
 * [ready] 为 false 期间不能创建 [tv.danmaku.ijk.media.player.IjkMediaPlayer]:
 * 其内部 loadLibrariesOnce 一次成功后本进程内不再重试, 必须等 so 就绪再走.
 *
 * 更新 so 时必须同时更新: 仓库 ijkplayer 分支上的 zip, [SHA256].
 */
object IjkCore {

    enum class State { MISSING, DOWNLOADING, READY, FAILED, UNSUPPORTED }

    private const val TAG = "IjkCore"

    /** so 存放于仓库 ijkplayer 分支, cdn.jsdelivr.net 会缓存分支名. */
    private const val BRANCH = "ijkplayer"

    /** 各架构 zip 的 SHA-256. 下载到的是可执行代码, 校验不过一律丢弃. */
    private val SHA256 = mapOf(
        "arm64-v8a" to "458299cca415874f4b5ee5672c8ae5a037d2dd9ec439b39f1bf0844b32aa4511",
        "armeabi-v7a" to "b8f3ee78d1bb109520c1370602c153e96d872cb4ecd45ea11da890e57a27aeb5",
    )

    /** 按依赖顺序排列: 从私有目录加载时, 系统不会替我们查找同目录的依赖. */
    private val LIBS = listOf("ijkffmpeg", "ijksdl", "ijkplayer")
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
                val root = File(Ctx.app.noBackupFilesDir, "ijkplayer")
                val dir = File(root, abi)
                val cached = LIBS.all { File(dir, it).isFile }
                if (!cached) {
                    install(download(abi), dir)
                }
                load(dir)
                _state.value = State.READY
                _lastError.value = null
                if (!cached) AppSnackbar.show("IJK 组件下载并加载成功")
            } catch (e: Throwable) {
                // UnsatisfiedLinkError 是 Error, 所以捕获 Throwable.
                Log.w(TAG, "ijk player unavailable", e)
                _lastError.value = e.message ?: e.javaClass.simpleName
                _state.value = State.FAILED
            }
        }
    }

    /** 下载失败: 携带每个源的具体原因, 设置页原样显示. */
    private class DownloadException(message: String) : Exception(message)

    private suspend fun download(abi: String): ByteArray {
        val urls = listOf(
            "https://cdn.jsdelivr.net/gh/evecus/ubox@$BRANCH/$abi.zip",
            "https://raw.githubusercontent.com/evecus/ubox/$BRANCH/$abi.zip",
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
            // so 已加载: IjkMediaPlayer.loadLibrariesOnce 里不再走 System.loadLibrary.
            IjkMediaPlayer.loadLibrariesOnce(NO_OP_LOADER)
        } catch (e: Throwable) {
            // 文件损坏: 删掉, 下次重新下载.
            dir.deleteRecursively()
            throw IllegalStateException("加载失败 (${e.message})", e)
        }
    }

    /** IjkCore 专用 loader: 三个 so 已经按绝对路径加载, 一律 no-op. */
    private val NO_OP_LOADER = object : IjkLibLoader {
        override fun loadLibrary(libName: String) = Unit
    }
}
