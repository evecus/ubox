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
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/**
 * mpv 内核组件 (mpv-android 官方构建的 libmpv + FFmpeg): 不打进 APK,
 * 设置页 → 播放 → "mpv 组件" **手动**点击下载、校验并加载.
 *
 * 与 [SoftDecoder] (NextLib FFmpeg 软解) 的差别:
 *   - 软解组件体积小, 应用启动时自动下载; mpv 组件 30MB 级, 只手动触发;
 *   - so 来源是 mpv-android release APK 里解出的 lib/<abi> 目录 (平铺, 无目录层级);
 *   - 加载后由 [MpvEngine] 通过 is.xyz.mpv.MPVLib 使用.
 *
 * 升级 mpv-android 时必须同时更新: [VERSION], [SHA256].
 */
object MpvDecoder {

    enum class State { MISSING, DOWNLOADING, READY, FAILED, UNSUPPORTED }

    private const val TAG = "MpvDecoder"

    /** mpv-android release tag (日期命名). 本地目录版本带上补丁号: ELF 改名逻辑变化时 bump 强制重装. */
    private const val VERSION = "2026-09-17.2"

    /** 各架构 zip 的 SHA-256 (内容 = mpv-android release APK 的 lib/<abi> 下全部 so). 下载到的是可执行代码, 校验不过一律丢弃. */
    private val SHA256 = mapOf(
        "arm64-v8a" to "92c368115ef23ca9d4eb8930a5ac1a5d426e90adaabf9f7391bf7e83fae3f6de",
        "armeabi-v7a" to "743bd77fef5392e1efb2b2fdb75cc651d7924c3c17ffe0ffdf5a35654a5017d8",
    )

    /**
     * 按依赖顺序排列 (从私有目录加载时, 系统不会替我们查找同目录的依赖):
     * libplayer.so (JNI 胶水) 链接 libmpv.so, libmpv.so 链接 FFmpeg 全家桶 + libc++_shared.
     */
    private val LIBS = listOf(
        "c++_shared",
        "avutil",
        "swresample",
        "swscale",
        "avcodec",
        "avformat",
        "avfilter",
        "avdevice",
        "mpv",
        "player",
    ).map { "lib$it.so" }

    /**
     * ELF 内部改名表: so 文件里的 DT_SONAME / DT_NEEDED / verneed 文件名中的
     * "libX.so" → "mpvX.so" (lib→mpv 等长, 可原位字节替换).
     *
     * 必要性: [SoftDecoder] (NextLib 软解) 会把 libavutil/libswresample/libswscale/libavcodec
     * 先加载进进程, 而 Android 链接器按 **soname** 去重 —— 同名库直接复用已加载的旧版,
     * 于是 mpv 的 FFmpeg (LIBAVUTIL_61) 被顶成 NextLib 的旧版 (LIBAVUTIL_59),
     * 加载 libswscale.so 时报 "cannot locate symbol avpriv_slicethread_create2".
     * 改名后两套 FFmpeg 各自独立, 互不干扰 (先后安装顺序均安全).
     */
    private val RENAMES: List<Pair<String, String>> = listOf(
        "c++_shared", "avutil", "swresample", "swscale", "avcodec",
        "avformat", "avfilter", "avdevice", "mpv", "player",
    ).map { "lib$it.so" to "mpv$it.so" }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow(State.MISSING)
    val state: StateFlow<State> get() = _state.asStateFlow()

    /** 最近一次失败的原因 (设置页展示; 重试时清空). */
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> get() = _error.asStateFlow()

    val ready: Boolean get() = _state.value == State.READY

    /** 当前 **进程** 的架构 (64 位芯片 + 32 位系统的盒子要用 v7a). */
    private fun abi(): String? {
        val abis = if (Process.is64Bit()) Build.SUPPORTED_64_BIT_ABIS else Build.SUPPORTED_32_BIT_ABIS
        return abis.firstOrNull()?.takeIf { it in SHA256 }
    }

    /**
     * 启动时自动加载本地已下载的组件 (不下载): 目录里有完整 so 就直接 System.load,
     * 否则保持 MISSING 等用户在设置页手动下载. 下载永远只走 [ensure] (手动).
     */
    fun loadCached() {
        if (_state.value != State.MISSING) return
        val abi = abi() ?: return
        scope.launch {
            try {
                val dir = File(File(Ctx.app.noBackupFilesDir, "mpv"), "$VERSION/$abi")
                if (!LIBS.all { File(dir, it).isFile }) return@launch
                load(dir)
                _state.value = State.READY
            } catch (e: Throwable) {
                // 加载失败 = 本地副本损坏: 删掉, 回到 MISSING 等手动重下.
                Log.w(TAG, "mpv cached load failed", e)
            }
        }
    }

    /** 本地有就加载, 没有就下载后加载. 手动触发 (设置页), 进行中或已就绪时忽略. */
    fun ensure() {
        if (_state.value == State.READY || _state.value == State.DOWNLOADING) return
        val abi = abi()
        if (abi == null) {
            _state.value = State.UNSUPPORTED
            return
        }
        _state.value = State.DOWNLOADING
        _error.value = null
        scope.launch {
            try {
                // noBackupFilesDir: so 不进系统备份; 必须是内部存储, SD 卡上的 so 无法加载.
                val root = File(Ctx.app.noBackupFilesDir, "mpv")
                val dir = File(root, "$VERSION/$abi")
                val cached = LIBS.all { File(dir, it).isFile }
                if (!cached) {
                    install(download(abi), dir)
                    // 清掉旧版本
                    root.listFiles()?.filter { it.name != VERSION }?.forEach { it.deleteRecursively() }
                }
                load(dir)
                _state.value = State.READY
                if (!cached) AppSnackbar.show("mpv 组件下载并加载成功")
            } catch (e: Throwable) {
                // UnsatisfiedLinkError 是 Error, 所以捕获 Throwable.
                Log.w(TAG, "mpv unavailable", e)
                _error.value = e.message ?: e::class.java.simpleName
                _state.value = State.FAILED
            }
        }
    }

    private suspend fun download(abi: String): ByteArray {
        // 多 CDN 镜像: jsdelivr 国内时常不通, fastly/testingcf 是它的独立入口;
        // 无论哪个镜像, 内容都过 SHA-256, 镜像被污染也只会校验失败而不会装错.
        val urls = listOf(
            "https://cdn.jsdelivr.net/gh/evecus/ubox@libmpv/$abi.zip",
            "https://fastly.jsdelivr.net/gh/evecus/ubox@libmpv/$abi.zip",
            "https://testingcf.jsdelivr.net/gh/evecus/ubox@libmpv/$abi.zip",
            "https://raw.githubusercontent.com/evecus/ubox/libmpv/$abi.zip",
        )
        val failures = mutableListOf<String>()
        for (url in urls) {
            val bytes = try {
                Http.getBytes(url, long = true)
            } catch (e: Throwable) {
                null
            }
            if (bytes == null) {
                failures.add("${hostOf(url)} 请求失败")
                continue
            }
            if (sha256(bytes) == SHA256[abi]) return bytes
            Log.w(TAG, "checksum mismatch: $url")
            failures.add("${hostOf(url)} 校验不符")
        }
        error("下载失败 (${failures.joinToString("; ")})")
    }

    private fun hostOf(url: String): String = try {
        java.net.URI(url).host
    } catch (_: Exception) {
        url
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
                // 磁盘文件名不变, 只改 so 内部的 soname/依赖字符串 (见 [RENAMES]).
                patchElf(file)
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
        } catch (e: Throwable) {
            // 文件损坏: 删掉, 下次重新下载.
            dir.deleteRecursively()
            throw e
        }
    }

    /** 原位改写 so 里的 "libX.so" → "mpvX.so" (见 [RENAMES]); 等长替换, 偏移量不变. */
    private fun patchElf(file: File) {
        var bytes = file.readBytes()
        for ((old, new) in RENAMES) {
            bytes = replaceAll(bytes, old.encodeToByteArray(), new.encodeToByteArray())
        }
        file.writeBytes(bytes)
    }

    private fun replaceAll(src: ByteArray, from: ByteArray, to: ByteArray): ByteArray {
        require(from.size == to.size) { "equal length required" }
        val out = src.copyOf()
        var idx = indexOf(out, from, 0)
        if (idx < 0) return src
        while (idx >= 0) {
            System.arraycopy(to, 0, out, idx, to.size)
            idx = indexOf(out, from, idx + to.size)
        }
        return out
    }

    private fun indexOf(src: ByteArray, pattern: ByteArray, start: Int): Int {
        if (pattern.isEmpty() || start > src.size - pattern.size) return -1
        outer@ for (i in start..src.size - pattern.size) {
            for (j in pattern.indices) if (src[i + j] != pattern[j]) continue@outer
            return i
        }
        return -1
    }
}
