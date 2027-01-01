package com.me.ubox.ui.live

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.me.ubox.data.live.LiveChannelGroup
import com.me.ubox.data.live.LiveChannelItem
import com.me.ubox.data.live.LiveStore
import com.me.ubox.player.PlayRequest
import com.me.ubox.player.PlayerEngine
import com.me.ubox.player.PlayerEngines
import com.me.ubox.player.PlayerListener
import com.me.ubox.player.inferMimeType
import com.me.ubox.player.LiveRetryPolicy
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 直播页 (对照原版 LiveFragment, Flutter 版 live_page.dart 的 Compose 移植):
 * 设置页配置一个直播源地址 → 进入本页拉取直播列表 (m3u/txt/json) →
 * 分组/频道/线路三列点击播放.
 *
 * 明确不做: 回看 / 多源切换 / EPG / 画面比例 / 播放解码 / 超时换源配置
 * (超时用默认值: 缓冲 10s 换源, 出错 3.5s 换源, 对照原版默认).
 */
private const val STABLE_MS = 10_000L

class LiveViewModel : ViewModel() {

    // ---- 直播列表数据 ----
    private val _groups = MutableStateFlow<List<LiveChannelGroup>>(emptyList())
    val groups: StateFlow<List<LiveChannelGroup>> = _groups.asStateFlow()

    private val _loading = MutableStateFlow(false)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()

    private val _noSource = MutableStateFlow(false)
    val noSource: StateFlow<Boolean> = _noSource.asStateFlow()

    private val _error = MutableStateFlow("")
    val error: StateFlow<String> = _error.asStateFlow()

    // ---- 选中/播放状态 (对照 LiveFragment 字段) ----
    private val _selectedGroupIndex = MutableStateFlow(-1)
    val selectedGroupIndex: StateFlow<Int> = _selectedGroupIndex.asStateFlow()

    private val _selectedChannelIndex = MutableStateFlow(-1)
    val selectedChannelIndex: StateFlow<Int> = _selectedChannelIndex.asStateFlow()

    private val _playGroupIndex = MutableStateFlow(-1)
    val playGroupIndex: StateFlow<Int> = _playGroupIndex.asStateFlow()

    private val _playChannelIndex = MutableStateFlow(-1)
    val playChannelIndex: StateFlow<Int> = _playChannelIndex.asStateFlow()

    private val _currentChannel = MutableStateFlow<LiveChannelItem?>(null)
    val currentChannel: StateFlow<LiveChannelItem?> = _currentChannel.asStateFlow()

    /**
     * 换源计数器: currentChannel 是同一个可变实例, 改 sourceIndex 不会触发
     * StateFlow 重新发射, 线路列表的高亮/滚动收不到通知 -> 用这个 tick 驱动刷新.
     */
    private val _sourceTick = MutableStateFlow(0)
    val sourceTick: StateFlow<Int> = _sourceTick.asStateFlow()

    private val passwordConfirmed = mutableSetOf<Int>()
    private val retryPolicy = LiveRetryPolicy()
    private var stableJob: Job? = null

    /** 退到后台时正在播 (或正在加载), 回前台后重新接入直播. */
    private var resumeOnForeground = false
    private var inBackground = false
    private var needManualPlay = false

    // ---- 播放器 ----
    /**
     * 播放内核由 PlayerEngines.create 按 EXO/IJK 四档设置分派, 上层只依赖 [PlayerEngine] 接口.
     * 直播协议覆盖: HLS (hls 模块), FLV/TS (FlvExtractor/TsExtractor), RTMP (rtmp 数据源).
     * 解码方式在设置页改动后, 下次 open (换台/换源/重进页面) 生效.
     */
    private var engine: PlayerEngine = PlayerEngines.create(live = true)

    /** 当前媒体项 (换内核后按它重连) 与已挂载的表面. */
    private var currentRequest: PlayRequest? = null
    private var surface: android.view.Surface? = null

    private val _playing = MutableStateFlow(false)
    val playing: StateFlow<Boolean> = _playing.asStateFlow()

    private val _buffering = MutableStateFlow(false)
    val buffering: StateFlow<Boolean> = _buffering.asStateFlow()

    /** Video 表面是否已挂载 (首播后保持挂载, 对照 Flutter 版 _videoMounted). */
    private val _videoMounted = MutableStateFlow(false)
    val videoMounted: StateFlow<Boolean> = _videoMounted.asStateFlow()

    // ---- 手机/平板控制浮层 (对照 NovaBox live_control_overlay) ----
    private val _overlayVisible = MutableStateFlow(false)
    val overlayVisible: StateFlow<Boolean> = _overlayVisible.asStateFlow()

    /** 手机/平板全屏: 视频铺满 + 隐藏信息栏与频道列表 (对照 NovaBox enterFullscreenMode). */
    private val _fullscreen = MutableStateFlow(false)
    val fullscreen: StateFlow<Boolean> = _fullscreen.asStateFlow()

    /** TV (遥控器) 频道面板是否显示 (对照 NovaTV ChannelListView). */
    private val _tvPanel = MutableStateFlow(false)
    val tvPanel: StateFlow<Boolean> = _tvPanel.asStateFlow()

    // ---- 画面比例: 不做设置菜单, TV 由 MENU 键循环 (0 默认/1 16:9/2 4:3/3 填充/4 原始/5 裁剪) ----
    private val _scaleType = MutableStateFlow(0)
    val scaleType: StateFlow<Int> = _scaleType.asStateFlow()

    fun cycleScale(): Int {
        _scaleType.value = (_scaleType.value + 1) % com.me.ubox.ui.player.PlayerOptions.SCALE_NAMES.size
        return _scaleType.value
    }

    // ---- 右上角频道名角标 ----
    private val _badgeVisible = MutableStateFlow(false)
    val badgeVisible: StateFlow<Boolean> = _badgeVisible.asStateFlow()

    private val _badgeName = MutableStateFlow("")
    val badgeName: StateFlow<String> = _badgeName.asStateFlow()

    // ---- 自动换源定时器 ----
    private var bufferTimeoutJob: Job? = null
    private var errorRetryJob: Job? = null

    /** 视频宽高比 (0 = 未知). */
    private val _videoAspectRatio = MutableStateFlow(0f)
    val videoAspectRatio: StateFlow<Float> = _videoAspectRatio.asStateFlow()

    /**
     * 分辨率提示文案 (如 1920×1080), 空串 = 不显示. 内核上报新流的分辨率时出现, 3 秒后自动消失;
     * 切台 / 换源时先清空, 避免短暂显示上一路流的旧分辨率.
     */
    private val _resolutionLabel = MutableStateFlow("")
    val resolutionLabel: StateFlow<String> = _resolutionLabel.asStateFlow()
    private var resolutionJob: Job? = null

    private fun showResolution(width: Int, height: Int) {
        val text = com.me.ubox.ui.components.resolutionText(width, height)
        if (text.isEmpty()) return
        _resolutionLabel.value = text
        resolutionJob?.cancel()
        resolutionJob = viewModelScope.launch {
            delay(3000)
            _resolutionLabel.value = ""
        }
    }

    private fun clearResolution() {
        resolutionJob?.cancel()
        _resolutionLabel.value = ""
    }

    private var initialized = false

    /** 内核事件 → 界面状态. */
    private val engineListener = object : PlayerListener {
        override fun onPlayingChanged(playing: Boolean) {
            _playing.value = playing
            if (playing) {
                // 对照 STATE_PLAYING: 取消换源任务; 稳定播放一段时间后才重置失败计数,
                // 否则"播一下就断"的线路会被无限重连.
                cancelTimers()
                stableJob = viewModelScope.launch {
                    delay(STABLE_MS)
                    retryPolicy.reset()
                }
            } else {
                stableJob?.cancel()
            }
        }

        override fun onBuffering(buffering: Boolean) {
            _buffering.value = buffering
            if (buffering) {
                // 对照 STATE_PREPARING/BUFFERING: 启动超时换源
                scheduleBufferTimeout()
            } else {
                // 对照 STATE_BUFFERED: 取消超时任务 (计数只在播放成功时重置,
                // 出错时 buffering 也会变 false, 不能在此重置)
                bufferTimeoutJob?.cancel()
                bufferTimeoutJob = null
            }
        }

        override fun onEnded() {
            // 对照 STATE_PLAYBACK_COMPLETED: 直播流结束与错误同样处理
            scheduleErrorRetry()
        }

        override fun onError(code: Int, message: String) {
            // 内核内部已处理"自动模式切软解重试"; 走到这里的都是真失败: 3.5s 后换源.
            scheduleErrorRetry()
        }

        override fun onVideoSize(width: Int, height: Int, pixelRatio: Float, rotationDegrees: Int) {
            if (width > 0 && height > 0) {
                // 兜底: 内核异常上报非正比例时按方形像素处理, 避免 aspect 变 0 后画面拉伸铺满.
                val ratio = if (pixelRatio > 0f) pixelRatio else 1f
                // 90/270 旋转: 解码输出帧已转正, 按互换后的显示宽高计算比例.
                val rotated = rotationDegrees == 90 || rotationDegrees == 270
                val dw = if (rotated) height else width
                val dh = if (rotated) width else height
                _videoAspectRatio.value = dw.toFloat() * ratio / dh
                showResolution(dw, dh)
            }
        }

        override fun onNotice(message: String) {
            com.me.ubox.ui.AppSnackbar.show(message)
        }
    }

    init {
        engine.listener = engineListener
    }

    // ================= 数据加载 =================

    fun bootstrap() {
        if (initialized) return
        initialized = true
        viewModelScope.launch {
            LiveStore.init()
            if (LiveStore.liveUrl.value.isEmpty()) {
                // 对照 showNoLiveSourceTip: 未配置直播源
                _noSource.value = true
                return@launch
            }
            loadLives()
        }
    }

    fun loadLives() {
        viewModelScope.launch {
            _loading.value = true
            _error.value = ""
            val (ok, msg, groups) = LiveStore.fetchAndParse(LiveStore.liveUrl.value, useCache = true)
            if (!ok) {
                _loading.value = false
                _error.value = msg
                _groups.value = emptyList()
                return@launch
            }
            _groups.value = groups
            initLiveState()
            _loading.value = false
            _error.value = ""
        }
    }

    /** 直播源地址变化 (设置页保存后直播页重载). */
    fun onLiveUrlChanged() {
        val url = LiveStore.liveUrlChanged.value
        if (url.isEmpty()) {
            _groups.value = emptyList()
            _noSource.value = true
            _error.value = ""
            resetPlayState()
            return
        }
        _noSource.value = false
        loadLives()
    }

    /** 对照 initLiveState: 定位上次频道并自动播放, 没有则落到第一个无密码分组的第一个频道. */
    private fun initLiveState() {
        val lastChannelName = LiveStore.lastChannelName.value
        var lastGroupIndex = -1
        var lastChannelIndex = -1
        if (lastChannelName.isNotEmpty()) {
            for (g in _groups.value) {
                if (g.channels.isEmpty()) continue
                for (c in g.channels) {
                    if (c.channelName == lastChannelName) {
                        lastGroupIndex = g.groupIndex
                        lastChannelIndex = c.channelIndex
                        break
                    }
                }
                if (lastGroupIndex != -1) break
            }
        }
        if (lastGroupIndex == -1) {
            lastGroupIndex = firstNoPasswordGroup()
            if (lastGroupIndex == -1) lastGroupIndex = 0
            lastChannelIndex = 0
        }
        _selectedGroupIndex.value = lastGroupIndex
        // 密码分组不确认则不亮频道 (对照 loadChannelGroupDataOnly)
        _selectedChannelIndex.value =
            if (needPassword(lastGroupIndex)) -1 else lastChannelIndex
        _playGroupIndex.value = -1
        _playChannelIndex.value = -1
        _currentChannel.value = null
        // 进入直播自动播放: 上次频道 (没有则第一个无密码分组的第一个频道); 密码分组不自动播.
        val sel = _selectedChannelIndex.value
        if (sel >= 0 && !needPassword(lastGroupIndex)) {
            playChannel(lastGroupIndex, sel)
        }
    }

    private fun resetPlayState() {
        cancelTimers()
        _selectedGroupIndex.value = -1
        _selectedChannelIndex.value = -1
        _playGroupIndex.value = -1
        _playChannelIndex.value = -1
        _currentChannel.value = null
        synchronized(passwordConfirmed) { passwordConfirmed.clear() }
        retryPolicy.reset()
        resumeOnForeground = false
        engine.stop()
        _playing.value = false
        _buffering.value = false
    }

    // ================= 播放核心 (对照 playChannel) =================

    /**
     * [changeSource] 换源 (不重置当前频道); [force] 强制重载 (刷新用);
     * [auto] 由失败处理发起: 保留失败计数.
     * @return 是否发起了播放/保持播放.
     */
    fun playChannel(
        groupIndex: Int,
        channelIndex: Int,
        changeSource: Boolean = false,
        force: Boolean = false,
        auto: Boolean = false,
    ): Boolean {
        val item = channelAt(groupIndex, channelIndex) ?: return false
        if (item.sourceNum == 0) return false
        // 换源路径: item.sourceIndex 已在外部改过 (点击线路 / pre/nextSource / 超时换源),
        // 但 currentChannel 引用未变, 必须靠 tick 让线路列表重算高亮.
        if (changeSource) _sourceTick.value++
        val sameChannel = groupIndex == _playGroupIndex.value && channelIndex == _playChannelIndex.value
        if (!force &&
            !needManualPlay &&
            ((sameChannel && !changeSource) ||
                (changeSource &&
                    _currentChannel.value != null &&
                    _currentChannel.value!!.sourceNum == 1))
        ) {
            // 点击当前已选频道/唯一线路: 不重载, 暂停中则补一次播放
            if (!_playing.value) engine.play()
            return true
        }
        if (changeSource && _currentChannel.value == null) return false
        needManualPlay = false
        if (!changeSource) {
            _playGroupIndex.value = groupIndex
            _playChannelIndex.value = channelIndex
            _currentChannel.value = item
            LiveStore.setLastChannelName(item.channelName)
        }
        // UI 高亮同步 (对照 playChannel 末尾的 adapter 同步)
        _selectedGroupIndex.value = _playGroupIndex.value
        _selectedChannelIndex.value = _playChannelIndex.value
        if (!auto) retryPolicy.reset()
        _videoMounted.value = true
        showBadge(item.channelName)
        clearResolution()
        cancelTimers()
        openMedia(item)
        return true
    }

    private fun openMedia(item: LiveChannelItem) {
        // 直播 .m3u8 直链若 path 不带扩展名 (http://ip:port/live/xxx 形式),
        // ExoPlayer 会推断成 progressive 流导致解析失败, 显式声明 HLS (inferMimeType).
        val request = PlayRequest(
            url = item.url,
            headers = item.getHeaders(),
            mimeType = inferMimeType(item.url),
            live = true,
        )
        currentRequest = request
        engine.open(request)
        engine.play()
        // 换台时若内核本来就在缓冲中, 不会再回调 onBuffering, 这里直接起超时.
        scheduleBufferTimeout()
        if (inBackground) resumeOnForeground = true
    }

    // ================= 投屏 (仅 http(s) 的 m3u8 / TS 直链) =================

    /** 当前频道的投屏内容; 非 http(s) m3u8/TS 直链返回 null. */
    fun castMedia(): com.me.ubox.cast.CastMedia? {
        val item = _currentChannel.value ?: return null
        val direct = item.url.trim()
        if (!isCastableLiveUrl(direct)) return null
        val headers = item.getHeaders()
        return com.me.ubox.cast.CastMedia(
            url = direct,
            title = item.channelName,
            headers = headers,
            mimeType = inferMimeType(direct),
            startMs = 0L,
            live = true,
        )
    }

    private fun isCastableLiveUrl(url: String): Boolean {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return false
        val path = url.substringBefore('?').substringBefore('#').lowercase(java.util.Locale.ROOT)
        return path.endsWith(".m3u8") || path.endsWith(".m3u") || path.endsWith(".ts")
    }

    /** 投屏成功后暂停本机直播, 避免手机与电视两路声音. */
    fun pauseForCast() {
        engine.pause()
        _playing.value = false
    }

    fun playPreSource() {
        val item = _currentChannel.value ?: return
        item.preSource()
        playChannel(_playGroupIndex.value, _playChannelIndex.value, changeSource = true)
    }

    fun playNextSource() {
        val item = _currentChannel.value ?: return
        item.nextSource()
        playChannel(_playGroupIndex.value, _playChannelIndex.value, changeSource = true)
    }

    /** 线路点击 (对照 playChannelBySource). */
    fun playChannelBySource(sourceIndex: Int) {
        val item = _currentChannel.value ?: return
        if (sourceIndex < 0 || sourceIndex >= item.sourceNum) return
        item.sourceIndex = sourceIndex
        playChannel(_playGroupIndex.value, _playChannelIndex.value, changeSource = true)
    }

    /**
     * 刷新当前频道 (对照 refreshChannel).
     * 原版走 playChannel(..., true), 但唯一线路会被短路分支挡住而不重载,
     * 这里直接 force 重载, 保证刷新按钮真的重新拉流.
     */
    fun refreshChannel() {
        if (_currentChannel.value != null) {
            playChannel(_playGroupIndex.value, _playChannelIndex.value, changeSource = true, force = true)
        }
    }

    fun clickLiveChannel(position: Int) {
        // 对照 clickLiveChannel: 取当前选中分组的第 position 个频道
        playChannel(_selectedGroupIndex.value, position)
        hideTvPanel() // 选台后收起频道面板, 回到纯画面
    }

    // ================= 自动换源 (对照 mConnectTimeoutChangeSourceRun) =================

    private fun onPlayFailed(timedOut: Boolean) {
        val item = _currentChannel.value ?: return
        val group = _playGroupIndex.value
        val channel = _playChannelIndex.value
        when (retryPolicy.onFailure(item.sourceNum, timedOut)) {
            LiveRetryPolicy.Action.RETRY_LINE ->
                playChannel(group, channel, changeSource = true, force = true, auto = true)
            LiveRetryPolicy.Action.NEXT_LINE -> {
                item.nextSource()
                playChannel(group, channel, changeSource = true, force = true, auto = true)
            }
            LiveRetryPolicy.Action.NEXT_CHANNEL -> {
                val (gi, ci) = getNextChannel(1)
                if (gi >= 0 && ci >= 0) playChannel(gi, ci, force = true, auto = true)
            }
            LiveRetryPolicy.Action.STOP -> {
                cancelTimers()
                needManualPlay = true
                engine.stop()
                _playing.value = false
                _buffering.value = false
                com.me.ubox.ui.AppSnackbar.show("多个频道连续播放失败, 请检查网络后重试")
            }
        }
    }

    /** 对照 getNextChannel (LIVE_CROSS_GROUP 默认 false: 组内循环). */
    private fun getNextChannel(direction: Int): Pair<Int, Int> {
        val channels = channelsOf(_playGroupIndex.value)
        if (channels.isEmpty()) return Pair(-1, -1)
        var channelIndex = _playChannelIndex.value
        if (direction > 0) {
            channelIndex++
            if (channelIndex >= channels.size) channelIndex = 0
        } else {
            channelIndex--
            if (channelIndex < 0) channelIndex = channels.size - 1
        }
        return Pair(_playGroupIndex.value, channelIndex)
    }

    private fun scheduleBufferTimeout() {
        errorRetryJob?.cancel()
        bufferTimeoutJob?.cancel()
        bufferTimeoutJob = viewModelScope.launch {
            delay(LiveStore.DEFAULT_TIMEOUT_MS.toLong())
            // 用户暂停着就不算超时.
            if (engine.wantsPlay) onPlayFailed(timedOut = true)
        }
    }

    private fun scheduleErrorRetry() {
        cancelTimers()
        errorRetryJob = viewModelScope.launch {
            delay(LiveStore.ERROR_RETRY_DELAY_MS.toLong())
            onPlayFailed(timedOut = false)
        }
    }

    private fun cancelTimers() {
        bufferTimeoutJob?.cancel()
        errorRetryJob?.cancel()
        stableJob?.cancel()
        bufferTimeoutJob = null
        errorRetryJob = null
    }

    // ================= 前后台 =================

    fun onBackground() {
        inBackground = true
        // 正在播 / 缓冲 / 等待重试都算"要接着看"; 用户自己暂停的不算.
        resumeOnForeground = !needManualPlay && _currentChannel.value != null &&
            (engine.wantsPlay || errorRetryJob?.isActive == true)
        engine.setForeground(false)
        if (resumeOnForeground) {
            cancelTimers()
            engine.stop()
            _playing.value = false
            _buffering.value = false
        }
    }

    fun onForeground() {
        inBackground = false
        engine.setForeground(true)
        if (resumeOnForeground) {
            resumeOnForeground = false
            playChannel(_playGroupIndex.value, _playChannelIndex.value, changeSource = true, force = true)
        }
    }

    // ================= 分组/密码 (对照 selectChannelGroup / showPasswordDialog) =================

    fun selectChannelGroup(groupIndex: Int) {
        if (groupIndex < 0 || groupIndex >= _groups.value.size) return
        // 已选中且无需密码 → 无操作
        if (groupIndex == _selectedGroupIndex.value && !needPassword(groupIndex)) return
        val previous = _selectedGroupIndex.value
        _selectedGroupIndex.value = groupIndex
        if (needPassword(groupIndex)) return
        // 对照 loadChannelGroupData: 换组重置频道高亮, 同组保留
        if (groupIndex != previous) _selectedChannelIndex.value = -1
    }

    /** 校验分组密码; 正确返回 true. */
    fun confirmPassword(groupIndex: Int, password: String): Boolean {
        if (groupIndex < 0 || groupIndex >= _groups.value.size) return false
        if (password == _groups.value[groupIndex].groupPassword) {
            passwordConfirmed.add(groupIndex)
            // 对照 loadChannelGroupDataAndPlay(groupIndex, -1): 只加载不播放
            _selectedGroupIndex.value = groupIndex
            _selectedChannelIndex.value = -1
            return true
        }
        return false
    }

    fun needPassword(groupIndex: Int): Boolean {
        if (groupIndex < 0 || groupIndex >= _groups.value.size) return false
        return _groups.value[groupIndex].groupPassword.isNotEmpty() &&
            !passwordConfirmed.contains(groupIndex)
    }

    /** 对照 getLiveChannels: 密码分组未确认时返回空列表. */
    fun channelsOf(groupIndex: Int): List<LiveChannelItem> {
        if (groupIndex < 0 || groupIndex >= _groups.value.size) return emptyList()
        if (needPassword(groupIndex)) return emptyList()
        return _groups.value[groupIndex].channels
    }

    private fun channelAt(groupIndex: Int, channelIndex: Int): LiveChannelItem? {
        val channels = channelsOf(groupIndex)
        if (channelIndex < 0 || channelIndex >= channels.size) return null
        return channels[channelIndex]
    }

    private fun firstNoPasswordGroup(): Int {
        for (g in _groups.value) {
            if (g.groupPassword.isEmpty()) return g.groupIndex
        }
        return -1
    }

    // ================= 浮层 / 角标 / 全屏 =================

    private val kOverlaySeconds = 4L
    private val kBadgeSeconds = 6L

    fun toggleOverlay() {
        if (_overlayVisible.value) {
            hideOverlay()
        } else {
            _overlayVisible.value = true
            scheduleHideOverlay()
        }
    }

    private fun scheduleHideOverlay() {
        viewModelScope.launch {
            delay(kOverlaySeconds * 1000)
            if (_overlayVisible.value) _overlayVisible.value = false
        }
    }

    fun hideOverlay() {
        _overlayVisible.value = false
    }

    /** 对照 updateRightTopChannelInfo: 切台后短暂显示频道名 + 加载圈. */
    private fun showBadge(name: String) {
        _badgeName.value = name
        _badgeVisible.value = true
        viewModelScope.launch {
            delay(kBadgeSeconds * 1000)
            if (_badgeVisible.value) _badgeVisible.value = false
        }
    }

    fun togglePlayPause() {
        if (needManualPlay) {
            // 切走过 Tab 播放器已 stop: 必须重新 setUrl+play (对照 ivPlayPauseCenter)
            if (_currentChannel.value != null) {
                playChannel(_playGroupIndex.value, _playChannelIndex.value)
            }
        } else if (_playing.value) {
            engine.pause()
        } else if (_currentChannel.value != null) {
            engine.play()
            if (_buffering.value) scheduleBufferTimeout()
        }
    }

    fun enterFullscreen() {
        if (_fullscreen.value) return
        _fullscreen.value = true
        _overlayVisible.value = false
        com.me.ubox.ui.AppShell.setLiveFullscreen(true)
    }

    fun exitFullscreen() {
        if (!_fullscreen.value) return
        _fullscreen.value = false
        _overlayVisible.value = false
        com.me.ubox.ui.AppShell.setLiveFullscreen(false)
    }

    fun toggleFullscreen() {
        if (_fullscreen.value) exitFullscreen() else enterFullscreen()
    }

    // ================= 切 Tab (对照 onFragmentPause) =================

    fun onTabChanged() {
        // 用 stop 而非 pause: "准备中/缓冲中"时 pause 不生效, 加载完成会自动续播
        cancelTimers()
        needManualPlay = true
        engine.stop()
        if (_fullscreen.value) {
            _fullscreen.value = false
            _tvPanel.value = false
            com.me.ubox.ui.AppShell.setLiveFullscreen(false)
        }
        _playing.value = false
        _buffering.value = false
        _overlayVisible.value = false
    }

    // ================= TV (遥控器) 频道面板 =================

    fun showTvPanel() {
        if (_tvPanel.value) return
        _tvPanel.value = true
    }

    fun hideTvPanel() {
        _tvPanel.value = false
    }

    fun playAdjacentChannel(direction: Int) {
        if (_currentChannel.value == null) return
        val (gi, ci) = getNextChannel(direction)
        if (gi < 0 || ci < 0) return
        playChannel(gi, ci)
    }

    fun playPreSourceManual() {
        if (_currentChannel.value == null) return
        playPreSource()
    }

    fun playNextSourceManual() {
        if (_currentChannel.value == null) return
        playNextSource()
    }

    fun isCurrentLiveChannelValid(): Boolean = _currentChannel.value != null

    /** 视频表面就绪: 把播放器绑到 SurfaceView. */
    fun attachSurface(surface: android.view.Surface) {
        this.surface = surface
        engine.setSurface(surface)
        // 已停止 (切 Tab 后) 且当前有频道: 重新准备
        if (needManualPlay && _currentChannel.value != null) {
            playChannel(_playGroupIndex.value, _playChannelIndex.value)
        }
    }

    fun detachSurface() {
        this.surface = null
        engine.setSurface(null)
    }

    /** 当前内核 + 解码方式 (调试/提示用). */
    fun engineInfo(): String = engine.describe()

    override fun onCleared() {
        cancelTimers()
        engine.release()
        super.onCleared()
    }
}
