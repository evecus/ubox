package com.me.ubox.ui.vod

import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.me.ubox.cast.CastMedia
import com.me.ubox.data.FavoriteItem
import com.me.ubox.data.Favorites
import com.me.ubox.data.History
import com.me.ubox.data.JsonUtil
import com.me.ubox.data.PlayResolver
import com.me.ubox.data.PlayUrl
import com.me.ubox.data.Site
import com.me.ubox.data.SiteFilter
import com.me.ubox.data.SpiderData
import com.me.ubox.data.VodPrefs
import com.me.ubox.data.WatchProgress
import com.me.ubox.data.asList
import com.me.ubox.data.parsePlayGroups
import com.me.ubox.danmaku.DanmakuLoadResult
import com.me.ubox.danmaku.DanmakuManager
import com.me.ubox.danmaku.DanmuSettings
import com.me.ubox.engine.EngineClient
import com.me.ubox.player.PlayRequest
import com.me.ubox.player.PlayerEngine
import com.me.ubox.player.PlayerEngines
import com.me.ubox.player.PlayerListener
import com.me.ubox.player.inferMimeType
import com.me.ubox.ui.AppSnackbar
import com.me.ubox.ui.player.PlayerOptions
import com.me.ubox.ui.player.VodPlayConfig
import com.me.ubox.ui.player.VodPlayConfigStore
import com.me.ubox.player.VodRetryPolicy
import com.me.ubox.player.isRetryableError
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject

private const val RESOLVE_TIMEOUT_MS = 20_000L
private const val STALL_TIMEOUT_MS = 20_000L
private const val RETRY_DELAY_MS = 1_500L
private const val STABLE_MS = 10_000L

/**
 * TV 端点播页 ViewModel (单页: 影视信息 + 源 + 剧集 + 播放).
 *
 * 与老的"详情页 + 播放页"两级结构 (已删除) 的区别:
 *   - 自己拉详情 (影视信息 + 全部播放源分组), 页面内即可换源 / 换剧集;
 *   - 小屏态 (页面默认) 显示播放器 + 影视信息 + 源 + 剧集, 全屏只是布局切换 (播放器实例不变);
 *   - 进入时按观看进度续播 (首次进入自动播上次那集, 无进度则播第一集).
 */
class VodViewModel(
    private val siteKey: String,
    private val vodId: String,
    private val vodName: String,
    /** 本地下载文件路径 (非空 = 本地播放模式, 跳过爬虫解析直接用本地文件播放). */
    private val localPath: String = "",
) : ViewModel() {

    /** 本地播放模式: 播放已下载到本地的视频. */
    val isLocalMode: Boolean get() = localPath.isNotEmpty()

    private val site: Site? = com.me.ubox.data.ConfigStore.siteOf(siteKey)

    // ---------------------------------------------------------------- 详情

    private val _siteName = MutableStateFlow("")

    /** 站点显示名 (详情页加载完成后才有值, 随 vod / groups 的更新一起被 UI 读到). */
    val siteName: String get() = _siteName.value

    private val _vod = MutableStateFlow<JSONObject?>(null)
    val vod: StateFlow<JSONObject?> = _vod.asStateFlow()

    private val _groups = MutableStateFlow<List<PlayUrl>>(emptyList())
    val groups: StateFlow<List<PlayUrl>> = _groups.asStateFlow()

    private val _detailLoading = MutableStateFlow(true)
    val detailLoading: StateFlow<Boolean> = _detailLoading.asStateFlow()

    private val _detailError = MutableStateFlow("")
    val detailError: StateFlow<String> = _detailError.asStateFlow()

    private val _fav = MutableStateFlow(false)
    val fav: StateFlow<Boolean> = _fav.asStateFlow()

    private val _switching = MutableStateFlow(false)
    val switching: StateFlow<Boolean> = _switching.asStateFlow()

    private val _switchMessage = MutableStateFlow<String?>(null)
    val switchMessage: StateFlow<String?> = _switchMessage.asStateFlow()

    fun consumeSwitchMessage() { _switchMessage.value = null }

    // ---------------------------------------------------------------- 选中

    private val _flagIndex = MutableStateFlow(0)
    val flagIndex: StateFlow<Int> = _flagIndex.asStateFlow()

    /**
     * 剧集列表"当前展示"的线路 (可与正在播放的 [flagIndex] 不同).
     * 点线路标签只改这个 -> 列表切到该线路的剧集, 但不换播放; 点剧集才把它提升为播放线路.
     */
    private val _previewFlagIndex = MutableStateFlow(0)
    val previewFlagIndex: StateFlow<Int> = _previewFlagIndex.asStateFlow()

    private val _epIndex = MutableStateFlow(0)
    val epIndex: StateFlow<Int> = _epIndex.asStateFlow()

    // ---------------------------------------------------------------- 播放器

    /**
     * 播放内核: ExoPlayer (PlayerEngines.create), 上层只依赖 [PlayerEngine] 接口.
     * 解码方式在设置页改动后, 下次 open (换集/换源/重进页面) 生效.
     */
    private var engine: PlayerEngine = PlayerEngines.create()

    /** 当前媒体项 (换内核后按它续播) 与已挂载的表面. */
    private var currentRequest: PlayRequest? = null
    private var surface: android.view.Surface? = null

    /** 当前解析结果 (供投屏还原原始直链与源站请求头). */
    private var lastPlayInfo: com.me.ubox.data.PlayInfo? = null

    private val _loading = MutableStateFlow(false)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()

    private val _error = MutableStateFlow("")
    val error: StateFlow<String> = _error.asStateFlow()

    private val _playing = MutableStateFlow(false)
    val playing: StateFlow<Boolean> = _playing.asStateFlow()

    private val _buffering = MutableStateFlow(false)
    val buffering: StateFlow<Boolean> = _buffering.asStateFlow()

    private val _positionMs = MutableStateFlow(0L)
    val positionMs: StateFlow<Long> = _positionMs.asStateFlow()

    private val _durationMs = MutableStateFlow(0L)
    val durationMs: StateFlow<Long> = _durationMs.asStateFlow()

    private val _bufferedMs = MutableStateFlow(0L)
    val bufferedMs: StateFlow<Long> = _bufferedMs.asStateFlow()

    // ---- 按影片持久化的播放配置 (倍速 / 画面 / 片头片尾) ----
    private val cfg0 = VodPlayConfigStore.load(siteKey, vodId)

    private val _speed = MutableStateFlow(cfg0.speed)
    val speed: StateFlow<Float> = _speed.asStateFlow()

    private val _scaleType = MutableStateFlow(cfg0.scale)
    val scaleType: StateFlow<Int> = _scaleType.asStateFlow()

    private val _skipStartSec = MutableStateFlow(cfg0.skipStartSec)
    val skipStartSec: StateFlow<Int> = _skipStartSec.asStateFlow()

    private val _skipEndSec = MutableStateFlow(cfg0.skipEndSec)
    val skipEndSec: StateFlow<Int> = _skipEndSec.asStateFlow()

    /** 长按 3x 加速中. */
    private val _boosting = MutableStateFlow(false)
    val boosting: StateFlow<Boolean> = _boosting.asStateFlow()

    private val _videoWidth = MutableStateFlow(0)
    val videoWidth: StateFlow<Int> = _videoWidth.asStateFlow()

    private val _videoHeight = MutableStateFlow(0)
    val videoHeight: StateFlow<Int> = _videoHeight.asStateFlow()

    private val _videoAspectRatio = MutableStateFlow(0f)
    val videoAspectRatio: StateFlow<Float> = _videoAspectRatio.asStateFlow()

    private var startSkipApplied = false
    private var endSkipFired = false
    private var pendingSeekMs = -1L
    private var restorePos = 0
    private var restoreDone = false
    private var lastSavedMs = 0
    private var lastSaveAt = 0L
    private var danmakuJob: Job? = null
    private var episodeDanmakuSource = ""
    private var pollJob: Job? = null

    // ---- 起播 / 超时 / 重试 ----
    /** 当前的解析起播任务: 换集/换线路时先取消, 晚到的旧结果不会覆盖新的一集. */
    private var openJob: Job? = null
    private val retryPolicy = VodRetryPolicy()

    /** 内核里的当前媒体项是否已就绪; 未就绪时进度以 [targetPos] 为准, 且不保存进度. */
    private var mediaReady = false
    private var targetPos = 0L
    private var stallBuffered = -1L
    private var stallSince = 0L
    private var playingSince = 0L

    val title: String get() = JsonUtil.optStringOrNull(_vod.value, "vod_name") ?: vodName

    val cover: String get() = JsonUtil.optStringOrNull(_vod.value, "vod_pic") ?: ""

    /** 当前集名 (剧集名为空时回落到"第N集"). */
    fun epName(index: Int = _epIndex.value): String {
        val g = _groups.value.getOrNull(_flagIndex.value) ?: return "第${index + 1}集"
        val n = g.eps.getOrNull(index)
        return if (n.isNullOrEmpty()) "第${index + 1}集" else n
    }

    /** 缓冲 / 加载 / 出错时隐藏弹幕, 只有正常播放 (含用户主动暂停) 才显示. */
    private fun syncDanmakuSuppress() {
        DanmakuManager.setSuppressed(_buffering.value || _loading.value || _error.value.isNotEmpty())
    }

    /** 内核事件 → 界面状态 (换内核时挂到新实例上, 所以单独提出来). */
    private val engineListener = object : PlayerListener {
        override fun onPlayingChanged(playing: Boolean) {
            _playing.value = playing
            DanmakuManager.setPlaying(playing)
            syncDanmakuSuppress()
        }

        override fun onBuffering(buffering: Boolean) {
            _buffering.value = buffering
            DanmakuManager.setBuffering(buffering)
            syncDanmakuSuppress()
        }

        override fun onReady() {
            mediaReady = true
            // 起始位置 (续播/片头) 由内核在就绪后自行 seek, 这里只同步标志与时长.
            _durationMs.value = engine.duration
            if (pendingSeekMs >= 0) {
                pendingSeekMs = -1
                restoreDone = true
            }
            startSkipApplied = true
        }

        override fun onEnded() {
            playNext()
        }

        override fun onError(code: Int, message: String) {
            _loading.value = false
            onPlayFailed(isRetryableError(code), message)
        }

        override fun onVideoSize(width: Int, height: Int, pixelRatio: Float, rotationDegrees: Int) {
            if (width > 0 && height > 0) {
                // 兜底: 内核异常上报非正比例时按方形像素处理, 避免 aspect 变 0 后画面拉伸铺满.
                val ratio = if (pixelRatio > 0f) pixelRatio else 1f
                // 90/270 旋转: 解码输出帧已转正, 显示宽高互换 (videoWidth/Height 供"原始"档用).
                val rotated = rotationDegrees == 90 || rotationDegrees == 270
                val dw = if (rotated) height else width
                val dh = if (rotated) width else height
                _videoWidth.value = dw
                _videoHeight.value = dh
                _videoAspectRatio.value = dw.toFloat() * ratio / dh
            }
        }

        override fun onNotice(message: String) {
            AppSnackbar.show(message)
        }
    }

    init {
        engine.setSpeed(cfg0.speed)
        engine.listener = engineListener
        startPolling()
        loadDetail()
    }

    // ================= 详情加载 =================

    fun loadDetail() {
        viewModelScope.launch {
            _detailLoading.value = true
            _detailError.value = ""
            // 本地播放模式: 无需联网拉详情, 构造一个单集分组直接开播.
            if (isLocalMode) {
                val epName = vodName.ifEmpty { "本地视频" }
                _vod.value = JSONObject().put("vod_name", vodName).put("vod_remarks", "本地下载")
                _groups.value = listOf(PlayUrl("本地", listOf(epName), listOf(localPath), "本地"))
                _siteName.value = "本地下载"
                _detailLoading.value = false
                _flagIndex.value = 0
                _previewFlagIndex.value = 0
                _epIndex.value = 0
                launchOpen(resumePos = 0)
                return@launch
            }
            try {
                val json = SpiderData.detail(siteKey, vodId)
                val list = asList(json.opt("list"))
                if (list.isEmpty()) {
                    _detailLoading.value = false
                    _detailError.value = "详情加载失败"
                    return@launch
                }
                val vod = list.first()
                val groups = parsePlayGroups(
                    JsonUtil.optStringOrNull(vod, "vod_play_url") ?: "",
                    JsonUtil.optStringOrNull(vod, "vod_play_from") ?: "",
                )
                _vod.value = vod
                _groups.value = groups
                _siteName.value = site?.displayName ?: siteKey
                _detailLoading.value = false
                syncFav()
                autoStart(groups)
            } catch (e: Exception) {
                _detailLoading.value = false
                _detailError.value = "详情加载失败: ${com.me.ubox.ui.ErrorText.of(e, "请检查网络后重试")}"
            }
        }
    }

    /** 进入页面: 定位到上次观看的那一集并续播, 没有记录则播第一集. */
    private suspend fun autoStart(groups: List<PlayUrl>) {
        if (groups.isEmpty()) {
            _error.value = "没有可播放的源"
            return
        }
        triedFlags.clear()
        _flagIndex.value = 0
        _previewFlagIndex.value = 0
        var ep = 0
        var pos = 0
        val saved = WatchProgress.load(siteKey, vodId)
        if (saved != null) {
            val savedEp = saved.optString("ep") ?: ""
            val i = groups[0].eps.indexOfFirst { it == savedEp }
            if (i >= 0) {
                ep = i
                pos = saved.optInt("pos", 0)
            }
        }
        _epIndex.value = ep
        launchOpen(resumePos = pos)
    }

    /** 当前这一集已经自动尝试过的线路 (换集 / 手动选线路 / 重试时清空), 避免在失败线路间来回打转. */
    private val triedFlags = mutableSetOf<Int>()

    /**
     * 播放失败 (解析不到地址 / 播放器报错) 时自动换到下一条线路:
     * 在其余线路里按集名找同一集 (找不到再按同序号), 找到就切过去并按当前进度续播, 返回 true.
     * 所有线路都试过 / 只有一条线路 -> 返回 false, 由调用方显示错误.
     */
    private fun tryAutoSwitchFlag(resumePos: Long = resumePosition()): Boolean {
        // 设置页"播放失败自动换线路"开关: 关闭后失败只报错, 不自动切线路.
        if (!VodPrefs.autoSwitchLineNow) return false
        val groups = _groups.value
        if (groups.size < 2) return false
        val cur = _flagIndex.value
        triedFlags.add(cur)
        val curName = groups.getOrNull(cur)?.eps?.getOrNull(_epIndex.value)?.takeIf { it.isNotBlank() }
        for (step in 1 until groups.size) {
            val idx = (cur + step) % groups.size
            if (idx in triedFlags) continue
            val g = groups[idx]
            val ep = curName?.let { n -> g.eps.indexOf(n).takeIf { it >= 0 } }
                ?: _epIndex.value.takeIf { it in g.urls.indices }
                ?: continue
            if (ep !in g.urls.indices) continue
            _flagIndex.value = idx
            _previewFlagIndex.value = idx
            _epIndex.value = ep
            AppSnackbar.show("线路「${groups[cur].flag}」播放失败, 已切换到「${g.flag}」")
            retryPolicy.reset()
            launchOpen(resumePos = resumePos.toInt())
            return true
        }
        return false
    }

    private fun launchOpen(resumePos: Int) {
        openJob?.cancel()
        openJob = viewModelScope.launch { openCurrent(resumePos) }
    }

    /** 用户主动发起的播放: 重试与换线路记录清零. */
    private fun userOpen(resumePos: Int) {
        triedFlags.clear()
        retryPolicy.reset()
        launchOpen(resumePos)
    }

    /** 现在应该从哪里续播. */
    private fun resumePosition(): Long = if (mediaReady) engine.currentPosition else targetPos

    /** 停掉内核里的旧媒体项: 解析新地址期间不再出声, 也不会把旧进度记到新的一集上. */
    private fun resetPlayback(resumePos: Long) {
        mediaReady = false
        targetPos = resumePos
        stallSince = 0L
        playingSince = 0L
        engine.stop()
        _playing.value = false
        _buffering.value = false
    }

    /**
     * 爬虫调用是阻塞的, 取消打不断它: 放到独立的 async 里, 超时或换集时只放弃等待.
     */
    private suspend fun resolveWithTimeout(site: Site, flag: String, id: String): com.me.ubox.data.PlayInfo? {
        val task = viewModelScope.async { PlayResolver.resolve(site, flag, id) }
        return try {
            withTimeoutOrNull(RESOLVE_TIMEOUT_MS) { task.await() }
        } finally {
            task.cancel()
        }
    }

    /**
     * 播放中出错或长时间没有数据: 先在原线路重试 (见 [VodRetryPolicy]), 还不行才换线路.
     */
    private fun onPlayFailed(retryable: Boolean, message: String) {
        if (isLocalMode) {
            _error.value = message
            return
        }
        val pos = resumePosition()
        val request = currentRequest
        openJob?.cancel()
        var action = retryPolicy.onFailure(retryable)
        if (action == VodRetryPolicy.Action.RECONNECT && request == null) {
            action = VodRetryPolicy.Action.RESOLVE_AGAIN
        }
        resetPlayback(pos)
        if (action == VodRetryPolicy.Action.GIVE_UP_LINE) {
            if (!tryAutoSwitchFlag(pos)) {
                _loading.value = false
                _error.value = message
            }
            return
        }
        AppSnackbar.show("播放中断, 正在重试…")
        _loading.value = true
        openJob = viewModelScope.launch {
            delay(RETRY_DELAY_MS)
            if (action == VodRetryPolicy.Action.RECONNECT && request != null) {
                // 内核保留着播放/暂停状态, 这里不强行起播.
                currentRequest = request.copy(startMs = pos)
                engine.open(request.copy(startMs = pos))
                _loading.value = false
            } else {
                openCurrent(resumePos = pos.toInt(), startPlay = engine.wantsPlay)
            }
        }
    }

    private suspend fun openCurrent(resumePos: Int, startPlay: Boolean = true) {
        // 本地播放模式: 直接用下载到本地的 m3u8 / 视频文件, 不经过爬虫解析.
        if (isLocalMode) {
            openLocalFile(startPlay)
            return
        }
        val site = site
        val g = _groups.value.getOrNull(_flagIndex.value)
        val i = _epIndex.value
        if (site == null) {
            _loading.value = false
            _error.value = "站点已失效 (配置可能已切换)"
            return
        }
        if (g == null || i !in g.urls.indices) {
            _loading.value = false
            _error.value = "没有可播放的地址"
            return
        }
        resetPlayback(resumePos.toLong())
        // 换集期间清掉旧地址, 避免投屏投出上一集.
        currentRequest = null
        lastPlayInfo = null
        _loading.value = true
        _error.value = ""
        startSkipApplied = false
        endSkipFired = false
        restoreDone = false
        restorePos = if (resumePos > 3000) resumePos - 3000 else 0
        if (restorePos > 0) lastSavedMs = resumePos
        danmakuJob?.cancel()
        DanmakuManager.reset()

        // 解析超时或失败时再试一次.
        val info = resolveWithTimeout(site, g.flag, g.urls[i])
            ?: resolveWithTimeout(site, g.flag, g.urls[i])
        if (info == null) {
            _loading.value = false
            if (tryAutoSwitchFlag()) return
            _error.value = "没有可播放的地址\n(可能需要浏览器嗅探)"
            return
        }
        startDanmaku(info.danmaku)
        lastPlayInfo = info
        try {
            // 起始位置: 优先续播, 其次片头跳过. 内核就绪后自行 seek.
            val startMs = when {
                restorePos > 0 -> restorePos.toLong()
                _skipStartSec.value > 0 -> _skipStartSec.value * 1000L
                else -> 0L
            }
            pendingSeekMs = if (restorePos > 0) restorePos.toLong() else -1L
            val request = PlayRequest(
                url = info.url,
                headers = info.headers,
                mimeType = inferMimeType(info.url),
                startMs = startMs,
                live = false,
            )
            currentRequest = request
            engine.open(request)
            if (startPlay) engine.play()
            _loading.value = false
        } catch (e: Exception) {
            _loading.value = false
            if (tryAutoSwitchFlag()) return
            _error.value = "播放失败: ${com.me.ubox.ui.ErrorText.of(e, "请重试或换源")}"
        }
    }

    /** 本地播放: 用下载到本地的 m3u8 / 视频文件直接喂内核. */
    private fun openLocalFile(startPlay: Boolean) {
        resetPlayback(0L)
        _loading.value = true
        _error.value = ""
        danmakuJob?.cancel()
        DanmakuManager.reset()
        val file = java.io.File(localPath)
        if (!file.exists()) {
            _loading.value = false
            _error.value = "本地文件不存在或已被删除"
            return
        }
        val uri = android.net.Uri.fromFile(file).toString()
        try {
            val request = PlayRequest(
                url = uri,
                headers = emptyMap(),
                mimeType = inferMimeType(localPath),
                startMs = 0L,
                live = false,
            )
            currentRequest = request
            engine.open(request)
            if (startPlay) engine.play()
            _loading.value = false
        } catch (e: Exception) {
            _loading.value = false
            _error.value = "本地播放失败: ${com.me.ubox.ui.ErrorText.of(e, "文件可能已损坏")}"
        }
    }

    // ================= 选源 / 选集 =================

    /**
     * 只切换"剧集列表展示"的线路, 不播放、不换当前播放线路.
     * 点线路标签走这里 -> 下方剧集列表换成该线路的剧集, 播放器继续播原来的.
     */
    fun previewFlag(index: Int) {
        val groups = _groups.value
        if (index !in groups.indices || index == _previewFlagIndex.value) return
        _previewFlagIndex.value = index
    }

    /**
     * 点剧集: 先把剧集列表展示的线路提升为播放线路, 再播放该线路的第 [index] 集.
     * 即"点其他线路的某一集 -> 切到该线路并播放这一集".
     */
    fun selectFlagAndEpisode(index: Int) {
        val groups = _groups.value
        val flag = _previewFlagIndex.value
        val g = groups.getOrNull(flag) ?: return
        if (index !in g.urls.indices) return
        _flagIndex.value = flag
        _epIndex.value = index
        userOpen(resumePos = 0)
    }

    /** 切换播放源 (线路) 并立即播放: 保持集序号 (越界则回到第一集). */
    fun selectFlag(index: Int) {
        val groups = _groups.value
        if (index !in groups.indices || index == _flagIndex.value) return
        _flagIndex.value = index
        _previewFlagIndex.value = index
        if (_epIndex.value >= groups[index].urls.size) _epIndex.value = 0
        userOpen(resumePos = 0)
    }

    fun selectEpisode(index: Int) {
        val g = _groups.value.getOrNull(_flagIndex.value) ?: return
        val start = index in g.urls.indices
        if (!start) return
        _previewFlagIndex.value = _flagIndex.value
        _epIndex.value = index
        userOpen(resumePos = 0)
    }

    fun playPrev() {
        if (_epIndex.value <= 0) return
        _previewFlagIndex.value = _flagIndex.value
        _epIndex.value = _epIndex.value - 1
        userOpen(resumePos = 0)
    }

    fun playNext() {
        val g = _groups.value.getOrNull(_flagIndex.value) ?: return
        if (_epIndex.value + 1 >= g.urls.size) {
            AppSnackbar.show("已经是最后一集了")
            return
        }
        _previewFlagIndex.value = _flagIndex.value
        _epIndex.value = _epIndex.value + 1
        userOpen(resumePos = 0)
    }

    /** 重播当前集; 出错后的重试从中断处继续. */
    fun retry() {
        userOpen(resumePos = if (_error.value.isNotEmpty()) resumePosition().toInt() else 0)
    }

    // ================= 播放控制 =================

    fun play() { engine.play() }

    fun pause() { engine.pause() }

    fun playOrPause() {
        if (engine.isPlaying) engine.pause() else engine.play()
    }

    val positionNow: Long get() = engine.currentPosition
    val durationNow: Long get() = engine.duration

    /** 是否正在播放 (遥控器 seek 提交后补一次播放用). */
    val isPlayingNow: Boolean get() = engine.isPlaying

    fun seekBy(seconds: Int) {
        val dur = engine.duration
        var target = engine.currentPosition + seconds * 1000L
        if (target < 0) target = 0
        if (dur > 0 && target > dur) target = dur
        engine.seekTo(target)
        targetPos = target
        _positionMs.value = target
    }

    fun seekTo(ms: Long) {
        engine.seekTo(ms)
        targetPos = ms
        _positionMs.value = ms
    }

    private fun persistConfig() {
        VodPlayConfigStore.save(
            siteKey,
            vodId,
            VodPlayConfig(_speed.value, _scaleType.value, _skipStartSec.value, _skipEndSec.value),
        )
    }

    fun setSpeed(v: Float) {
        _speed.value = v
        if (!_boosting.value) engine.setSpeed(v)
        persistConfig()
    }

    fun setScale(type: Int) {
        _scaleType.value = type.coerceIn(0, PlayerOptions.SCALE_NAMES.size - 1)
        persistConfig()
    }

    fun markSkipStart() {
        _skipStartSec.value = (engine.currentPosition / 1000L).toInt().coerceAtLeast(0)
        persistConfig()
    }

    fun markSkipEnd() {
        val dur = engine.duration
        if (dur <= 0) return
        _skipEndSec.value = ((dur - engine.currentPosition) / 1000L).toInt().coerceAtLeast(0)
        persistConfig()
    }

    fun clearSkip() {
        _skipStartSec.value = 0
        _skipEndSec.value = 0
        persistConfig()
    }

    fun boostStart() {
        if (_boosting.value || !engine.isPlaying) return
        _boosting.value = true
        engine.setSpeed(PlayerOptions.BOOST_SPEED)
    }

    fun boostEnd() {
        if (!_boosting.value) return
        _boosting.value = false
        engine.setSpeed(_speed.value)
    }

    // ================= 弹幕 =================

    private fun startDanmaku(source: String) {
        episodeDanmakuSource = source.trim()
        launchDanmakuLoad()
    }

    private fun launchDanmakuLoad() {
        danmakuJob?.cancel()
        val src = episodeDanmakuSource
        danmakuJob = viewModelScope.launch {
            if (!DanmuSettings.open) return@launch
            val result = if (src.isNotEmpty()) {
                val r = DanmakuManager.loadSource(src, silent = true)
                if (r == DanmakuLoadResult.FAILED || r == DanmakuLoadResult.EMPTY) {
                    DanmakuManager.loadBySearch(title, epName())
                } else r
            } else {
                DanmakuManager.loadBySearch(title, epName())
            }
            // 加载成功提示 (被新的加载顶掉 = SUPERSEDED 时不提示).
            if (result == DanmakuLoadResult.OK) {
                AppSnackbar.show("弹幕加载成功 (${DanmakuManager.danmakuCount}条)")
            }
        }
    }

    fun toggleDanmu() {
        viewModelScope.launch {
            val next = !DanmuSettings.open
            DanmuSettings.setOpen(next)
            DanmakuManager.applySettings()
            if (next && !DanmakuManager.hasDanmaku) launchDanmakuLoad()
            AppSnackbar.show(if (next) "弹幕已开启" else "弹幕已关闭")
        }
    }

    /** 云搜选中的条目: 后台取弹幕并加载 (弹窗已关闭), 失败弹提示. */
    fun loadDanmakuResult(result: com.me.ubox.danmaku.DanmuSearchResult) {
        danmakuJob?.cancel()
        AppSnackbar.show("弹幕加载中…")
        danmakuJob = viewModelScope.launch {
            val outcome = com.me.ubox.danmaku.DanmakuApi.loadSearchResult(result)
            if (outcome.source.isEmpty()) {
                AppSnackbar.show(outcome.error.ifEmpty { "弹幕加载失败" })
            } else {
                when (DanmakuManager.loadSource(outcome.source)) {
                    DanmakuLoadResult.OK ->
                        AppSnackbar.show("弹幕加载成功 (${DanmakuManager.danmakuCount}条)")
                    DanmakuLoadResult.EMPTY -> AppSnackbar.show("该弹幕内容为空")
                    DanmakuLoadResult.FAILED -> AppSnackbar.show("弹幕加载失败")
                    else -> Unit
                }
            }
        }
    }

    fun loadDanmakuSource(source: String) {
        danmakuJob?.cancel()
        danmakuJob = viewModelScope.launch {
            when (DanmakuManager.loadSource(source)) {
                DanmakuLoadResult.OK ->
                    AppSnackbar.show("弹幕加载成功 (${DanmakuManager.danmakuCount}条)")
                DanmakuLoadResult.EMPTY -> AppSnackbar.show("该弹幕内容为空")
                DanmakuLoadResult.FAILED -> AppSnackbar.show("弹幕加载失败")
                else -> Unit
            }
        }
    }

    // ================= 投屏 =================

    /**
     * 当前这一集的投屏内容; 还没解析出地址时返回 null.
     * [url] 为还原出的源站直链, [proxyUrl] 为本机 ubox 代理地址:
     * 由 DlnaSender 判断直链是否无需自定义请求头即可播放, 否则改用 ubox 代理.
     */
    fun castMedia(): CastMedia? {
        val request = currentRequest ?: return null
        if (isLocalMode || _error.value.isNotEmpty()) return null
        val info = lastPlayInfo
        val url = info?.castUrl?.takeIf { it.isNotEmpty() } ?: request.url
        return CastMedia(
            url = url,
            title = "$title · ${epName()}",
            headers = info?.castHeaders?.takeIf { it.isNotEmpty() } ?: request.headers,
            mimeType = inferMimeType(url),
            // 还没起播时沿用续播位置.
            startMs = engine.currentPosition.takeIf { it > 0 } ?: request.startMs,
            proxyUrl = request.url,
        )
    }

    // ================= 收藏 / 换源 =================

    private fun syncFav() {
        viewModelScope.launch { _fav.value = Favorites.isFav(siteKey, vodId) }
    }

    fun toggleFav() {
        val s = site ?: return
        viewModelScope.launch {
            Favorites.toggle(
                FavoriteItem(
                    siteKey = s.key,
                    siteName = s.displayName,
                    vodId = vodId,
                    name = title,
                    cover = cover,
                )
            )
            syncFav()
        }
    }

    /** 换源候选: 除当前站点外的可用源 (点播配置源 + 采集站虚拟源). */
    fun switchCandidates(): List<Site> =
        com.me.ubox.data.ConfigStore.searchableSites().filter { it.key != siteKey }

    /** 换源: 在目标源搜索同名影片, 精确命中才回调. */
    fun switchSource(target: Site, onMatched: (String, String, String) -> Unit) {
        val name = title
        viewModelScope.launch {
            _switching.value = true
            try {
                val result = SpiderData.search(target.key, name, "1")
                val list = com.me.ubox.data.vodList(result.opt("list"))
                val match = list.firstOrNull { it.name == name }
                if (match != null) {
                    onMatched(target.key, match.id, match.name)
                } else {
                    _switchMessage.value = "${target.displayName}未找到 \"$name\""
                }
            } finally {
                _switching.value = false
            }
        }
    }

    // ================= 轮询 (进度 / 片尾 / 弹幕) =================

    private fun startPolling() {
        pollJob?.cancel()
        pollJob = viewModelScope.launch {
            while (true) {
                delay(200)
                val pos = resumePosition()
                _positionMs.value = pos
                val dur = if (mediaReady) engine.duration else 0L
                _durationMs.value = dur
                _bufferedMs.value = if (mediaReady) engine.bufferedPosition else 0L
                if (mediaReady) checkSkipEnd(pos, dur)
                syncDanmakuSuppress()
                DanmakuManager.syncPosition(pos, engine.isPlaying)
                if (mediaReady) maybeSaveProgress(pos)
                checkHealth(SystemClock.elapsedRealtime())
            }
        }
    }

    /** 超时判定看缓冲有没有推进 (慢但有进展不算); 稳定播放一段时间后重试次数清零. */
    private fun checkHealth(now: Long) {
        if (_playing.value && mediaReady) {
            if (playingSince == 0L) playingSince = now
            if (now - playingSince >= STABLE_MS) {
                retryPolicy.reset()
                triedFlags.clear()
            }
        } else {
            playingSince = 0L
        }
        val waiting = !isLocalMode && currentRequest != null && _error.value.isEmpty() &&
            !_loading.value && engine.wantsPlay && (!mediaReady || _buffering.value)
        if (!waiting) {
            stallSince = 0L
            return
        }
        val buffered = engine.bufferedPosition
        if (stallSince == 0L || buffered != stallBuffered) {
            stallBuffered = buffered
            stallSince = now
        } else if (now - stallSince >= STALL_TIMEOUT_MS) {
            stallSince = 0L
            onPlayFailed(retryable = true, message = "播放超时, 请重试或换线路")
        }
    }

    private fun checkSkipEnd(pos: Long, dur: Long) {
        val et = _skipEndSec.value
        if (et <= 0 || endSkipFired || dur <= et * 1000L || pos <= 0) return
        val g = _groups.value.getOrNull(_flagIndex.value) ?: return
        if (_epIndex.value + 1 >= g.urls.size) return
        if (pos + et * 1000L >= dur) {
            endSkipFired = true
            AppSnackbar.show("已跳过片尾")
            playNext()
        }
    }

    private fun maybeSaveProgress(ms: Long) {
        if (!restoreDone && restorePos > 0 && ms < restorePos - 2000) return
        if (ms - lastSavedMs < 5000) return
        val now = System.currentTimeMillis()
        if (lastSavedMs > 0 && now - lastSaveAt < 10_000) return
        lastSaveAt = now
        lastSavedMs = ms.toInt()
        saveProgress(ms.toInt(), engine.duration.toInt())
    }

    private fun saveProgress(posMs: Int, durMs: Int) {
        // duration 未知 (直播流 / mpv 判定的滑动窗口伪直播): 位置是窗口相对值, 无续播意义,
        // 且把累计值写进历史会导致下次打开带着错误的起播位置.
        if (durMs <= 0) return
        val s = site ?: return
        val ep = epName()
        WatchProgress.save(s.key, vodId, title, ep, posMs, durMs)
        History.record(
            s.key,
            s.displayName,
            vodId,
            title,
            cover,
            ep,
            _groups.value.getOrNull(_flagIndex.value)?.urls?.getOrNull(_epIndex.value) ?: "",
            posMs,
            durMs,
        )
    }

    // ================= 生命周期 =================

    /** 不支持后台播放. 回到前台保持暂停, 由用户继续. */
    fun onBackground() {
        boostEnd()
        engine.setForeground(false)
        if (mediaReady) {
            val pos = engine.currentPosition.toInt()
            if (pos > 0) saveProgress(pos, engine.duration.toInt())
        }
    }

    fun onForeground() {
        engine.setForeground(true)
    }

    fun attachSurface(surface: android.view.Surface) {
        this.surface = surface
        engine.setSurface(surface)
    }

    fun detachSurface() {
        this.surface = null
        engine.setSurface(null)
    }

    /** 当前内核 + 解码方式 (错误提示/调试用). */
    fun engineInfo(): String = engine.describe()

    override fun onCleared() {
        pollJob?.cancel()
        EngineClient.setPlaySource("")
        val pos = engine.currentPosition.toInt()
        if (mediaReady && pos > 0) saveProgress(pos, engine.duration.toInt())
        danmakuJob?.cancel()
        DanmakuManager.reset()
        DanmakuManager.detachAll()
        engine.release()
        super.onCleared()
    }
}
