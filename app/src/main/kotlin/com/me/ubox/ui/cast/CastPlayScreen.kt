package com.me.ubox.ui.cast

import androidx.compose.runtime.key
import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.me.ubox.cast.CastReceiver
import com.me.ubox.danmaku.DanmuSettings
import com.me.ubox.ui.components.ImmersiveSystemBarsEffect
import com.me.ubox.ui.BackgroundPauseEffect
import com.me.ubox.ui.components.KeepScreenOnEffect
import com.me.ubox.ui.components.TvButton
import com.me.ubox.ui.components.VideoSurfaceView
import com.me.ubox.ui.components.resolutionText
import com.me.ubox.ui.dialogs.DanmuFullSettingDialog
import com.me.ubox.ui.dialogs.DanmuSearchDialog
import com.me.ubox.ui.dialogs.SinglePickSheet
import com.me.ubox.ui.player.BoostIndicator
import com.me.ubox.ui.player.DanmakuLayer
import com.me.ubox.ui.player.PlayerIcons
import com.me.ubox.ui.player.PlayerOsd
import com.me.ubox.ui.player.PlayerOsdView
import com.me.ubox.ui.player.PlayerOptions
import com.me.ubox.ui.player.PlayerSeekBar
import com.me.ubox.ui.player.fmtTime
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * TV 被投屏播放页: 精简版点播全屏控制栏 (去掉下一集 / 上一集 / 选集 / 片头尾),
 * 操作逻辑与点播全屏一致: 左右累计快进、OK 播放暂停、上键长按加速、下键/MENU 呼出控制栏、
 * 返回键先收起控制栏再退出; 暂停时控制层常驻.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CastPlayScreen(vm: CastPlayViewModel = viewModel()) {
    val state by vm.state.collectAsStateWithLifecycle()
    val rootFocus = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    var overlay by remember { mutableStateOf(true) }
    var poke by remember { mutableIntStateOf(0) }
    var showSpeed by remember { mutableStateOf(false) }
    var showScale by remember { mutableStateOf(false) }
    var showDanmuSetting by remember { mutableStateOf(false) }
    var showDanmuSearch by remember { mutableStateOf(false) }
    val anyDialog = showSpeed || showScale || showDanmuSetting || showDanmuSearch

    val danmuRevision by DanmuSettings.revision.collectAsStateWithLifecycle()
    val danmuOpen = DanmuSettings.open.also { danmuRevision }
    val paused = !state.playing && !state.buffering && state.error.isEmpty()
    val showControls = overlay || state.error.isNotEmpty()

    ImmersiveSystemBarsEffect(immersive = true)
    KeepScreenOnEffect()
    BackgroundPauseEffect(vm::onBackground, vm::onForeground)
    BackHandler(enabled = !showControls && !anyDialog) { CastReceiver.endPlayback() }
    // 暂停时控制层常驻; 播放中 3 秒无操作自动收起 (弹层打开时不计时).
    LaunchedEffect(poke, paused, anyDialog) {
        if (paused) {
            if (!anyDialog) {
                delay(300) // 去抖: 排除换片 / seek 时一瞬间的非播放状态
                overlay = true
            }
        } else {
            overlay = true
            if (!anyDialog) {
                delay(3000)
                overlay = false
            }
        }
    }
    LaunchedEffect(overlay) {
        if (!overlay) {
            repeat(6) {
                withFrameNanos { }
                try {
                    rootFocus.requestFocus()
                    return@LaunchedEffect
                } catch (_: IllegalStateException) {
                }
            }
        }
    }

    // 遥控器累计快进: 首次 10s, 连按 800ms 内每次 20s, 松键提交 (与点播全屏一致).
    var seekTarget by remember { mutableStateOf<Long?>(null) }
    var lastSeekKeyAt by remember { mutableLongStateOf(0L) }
    var osd by remember { mutableStateOf<PlayerOsd?>(null) }
    var osdJob by remember { mutableStateOf<Job?>(null) }
    fun showOsd(next: PlayerOsd) {
        osdJob?.cancel()
        osd = next
    }
    fun startSeek(dir: Int) {
        if (state.live) return
        val dur = state.durationMs
        if (dur <= 0) return
        val now = System.currentTimeMillis()
        val base = seekTarget ?: state.positionMs
        val step = if (seekTarget != null && now - lastSeekKeyAt <= 800) 20_000L else 10_000L
        val t = (base + dir * step).coerceIn(0L, dur)
        seekTarget = t
        lastSeekKeyAt = now
        showOsd(
            PlayerOsd(
                icon = if (dir > 0) PlayerIcons.FastForward else PlayerIcons.FastRewind,
                text = "${fmtTime(t)} / ${fmtTime(dur)}",
            ),
        )
    }
    fun commitSeek() {
        val t = seekTarget ?: return
        vm.seekTo(t)
        if (!vm.state.value.playing) vm.play()
        seekTarget = null
        scope.launch {
            delay(700)
            if (seekTarget == null) osd = null
        }
    }

    var upJob by remember { mutableStateOf<Job?>(null) }
    var upBoosted by remember { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .focusRequester(rootFocus)
            .focusable()
            .onPreviewKeyEvent { event ->
                if (anyDialog) return@onPreviewKeyEvent false
                val k = event.nativeKeyEvent.keyCode
                val down = event.type == KeyEventType.KeyDown
                val up = event.type == KeyEventType.KeyUp
                val first = down && event.nativeKeyEvent.repeatCount == 0
                if (down) {
                    when (k) {
                        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { vm.playOrPause(); poke++; return@onPreviewKeyEvent true }
                        KeyEvent.KEYCODE_MEDIA_PLAY -> { vm.play(); poke++; return@onPreviewKeyEvent true }
                        KeyEvent.KEYCODE_MEDIA_PAUSE -> { vm.pause(); poke++; return@onPreviewKeyEvent true }
                        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { vm.seekBy(30); poke++; return@onPreviewKeyEvent true }
                        KeyEvent.KEYCODE_MEDIA_REWIND -> { vm.seekBy(-30); poke++; return@onPreviewKeyEvent true }
                    }
                }
                if (showControls) {
                    if (down) poke++
                    if (k == KeyEvent.KEYCODE_BACK) {
                        if (up) {
                            if (overlay) overlay = false else CastReceiver.endPlayback()
                        }
                        return@onPreviewKeyEvent true
                    }
                    return@onPreviewKeyEvent false
                }
                when (k) {
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        if (down) startSeek(if (k == KeyEvent.KEYCODE_DPAD_RIGHT) 1 else -1)
                        else if (up) commitSeek()
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                        if (first) vm.playOrPause()
                        poke++
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MENU -> {
                        if (down) { overlay = true; poke++ }
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        if (first) {
                            upBoosted = false
                            upJob?.cancel()
                            upJob = scope.launch {
                                delay(600)
                                vm.boostStart()
                                upBoosted = vm.state.value.boosting
                            }
                        } else if (up) {
                            upJob?.cancel()
                            if (upBoosted) {
                                vm.boostEnd()
                                upBoosted = false
                            }
                        }
                        true
                    }
                    else -> false
                }
            },
    ) {
        // 换解码方式需要新 Surface 时按代次重建.
        key(vm.surfaceGeneration.collectAsStateWithLifecycle().value) {
            VideoSurfaceView(
                modifier = Modifier.fillMaxSize(),
                aspectRatio = if (state.aspect > 0f) state.aspect else null,
                scaleType = state.scaleType,
                videoWidthPx = state.videoWidth,
                videoHeightPx = state.videoHeight,
                onSurfaceReady = { view -> vm.attachSurface(view.holder.surface) },
                onSurfaceDispose = { vm.detachSurface() },
            )
        }
        DanmakuLayer(modifier = Modifier.fillMaxSize())

        if (showControls) {
            // 顶栏: 片名 + 分辨率 (与点播全屏一致)
            Row(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .fillMaxWidth()
                    .background(Color.Black.copy(alpha = 0.55f))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = state.title.ifEmpty { "投屏播放" },
                    color = Color.White,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    fontSize = 18.sp,
                    modifier = Modifier.weight(1f, fill = false),
                )
                val resText = resolutionText(state.videoWidth, state.videoHeight)
                if (resText.isNotEmpty()) {
                    Text(
                        text = resText,
                        color = Color.White.copy(alpha = 0.85f),
                        fontSize = 14.sp,
                        modifier = Modifier.padding(start = 12.dp),
                    )
                }
            }
            // 底栏: 精简按钮行 + 进度条
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(Color.Black.copy(alpha = 0.55f))
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                FlowRow(
                    horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(10.dp),
                    verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(6.dp),
                ) {
                    val showPause = state.playing || state.buffering
                    TvButton(
                        label = if (showPause) "暂停" else "播放",
                        icon = if (showPause) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        autofocus = true,
                        height = 48.dp,
                        fontSize = 16,
                        onTap = { if (showPause) vm.pause() else vm.play(); poke++ },
                    )
                    if (!state.live) {
                        TvButton(
                            label = "倍速 ${PlayerOptions.speedLabel(state.speed)}",
                            height = 48.dp,
                            fontSize = 16,
                            onTap = { showSpeed = true; poke++ },
                        )
                    }
                    TvButton(
                        label = "画面 ${PlayerOptions.SCALE_NAMES[state.scaleType]}",
                        height = 48.dp,
                        fontSize = 16,
                        onTap = { showScale = true; poke++ },
                    )
                    TvButton(
                        label = if (danmuOpen) "弹幕关" else "弹幕开",
                        height = 48.dp,
                        fontSize = 16,
                        onTap = { vm.toggleDanmu(); poke++ },
                    )
                    TvButton(
                        label = "搜弹幕",
                        height = 48.dp,
                        fontSize = 16,
                        onTap = { showDanmuSearch = true; poke++ },
                    )
                    TvButton(
                        label = "弹幕设置",
                        height = 48.dp,
                        fontSize = 16,
                        onTap = { showDanmuSetting = true; poke++ },
                    )
                }
                if (state.live) {
                    Text(
                        "直播" + if (state.playing) "" else "  已暂停",
                        color = Color.White,
                        fontSize = 14.sp,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                } else {
                    Row(
                        modifier = Modifier.padding(top = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(fmtTime(state.positionMs), color = Color.White, fontSize = 14.sp, modifier = Modifier.width(64.dp))
                        PlayerSeekBar(
                            positionMs = state.positionMs,
                            durationMs = state.durationMs,
                            bufferedMs = state.bufferedMs,
                            onSeek = { vm.seekTo(it); poke++ },
                            onInteract = { poke++ },
                            modifier = Modifier.weight(1f),
                            height = 36.dp,
                        )
                        Text(
                            fmtTime(state.durationMs),
                            color = Color.White,
                            fontSize = 14.sp,
                            textAlign = TextAlign.End,
                            modifier = Modifier.width(64.dp),
                        )
                    }
                }
            }
        }

        if (state.boosting) {
            BoostIndicator(Modifier.align(Alignment.TopCenter).padding(top = 18.dp))
        }
        osd?.let { PlayerOsdView(it, Modifier.align(Alignment.Center)) }
        if (state.buffering && state.error.isEmpty() && osd == null) {
            CircularProgressIndicator(
                color = Color.White,
                strokeWidth = 3.dp,
                modifier = Modifier.align(Alignment.Center).size(44.dp),
            )
        }
        if (state.error.isNotEmpty()) {
            Text(
                "${state.error}\n按返回键退出",
                color = Color.White,
                fontSize = 16.sp,
                modifier = Modifier.align(Alignment.Center).padding(24.dp),
            )
        }
    }

    if (showSpeed) {
        SinglePickSheet(
            title = "倍速",
            items = PlayerOptions.SPEEDS,
            labelOf = { PlayerOptions.speedLabel(it) },
            current = state.speed,
            onPick = { vm.setSpeed(it); showSpeed = false; poke++ },
            onDismiss = { showSpeed = false; poke++ },
        )
    }
    if (showScale) {
        SinglePickSheet(
            title = "画面比例",
            items = PlayerOptions.SCALE_NAMES.indices.toList(),
            labelOf = { PlayerOptions.SCALE_NAMES[it] },
            current = state.scaleType,
            onPick = { vm.setScale(it); showScale = false; poke++ },
            onDismiss = { showScale = false; poke++ },
        )
    }
    if (showDanmuSetting) {
        DanmuFullSettingDialog(onDismiss = { showDanmuSetting = false; poke++ })
    }
    if (showDanmuSearch) {
        DanmuSearchDialog(
            initialWord = state.title,
            episode = "",
            onPick = { vm.loadDanmakuResult(it); showDanmuSearch = false; poke++ },
            onDismiss = { showDanmuSearch = false; poke++ },
        )
    }
}
