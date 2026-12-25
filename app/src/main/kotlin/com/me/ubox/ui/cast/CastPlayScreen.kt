package com.me.ubox.ui.cast

import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.me.ubox.cast.CastReceiver
import com.me.ubox.ui.components.ImmersiveSystemBarsEffect
import com.me.ubox.ui.components.KeepScreenOnEffect
import com.me.ubox.ui.components.VideoSurfaceView
import com.me.ubox.ui.player.fmtTime
import kotlinx.coroutines.delay

/** TV 被投屏播放页: 全屏视频; OK 播放/暂停, 左右快退快进 10 秒, 返回结束投屏. */
@Composable
fun CastPlayScreen(vm: CastPlayViewModel = viewModel()) {
    val state by vm.state.collectAsStateWithLifecycle()
    val rootFocus = remember { FocusRequester() }
    var overlay by remember { mutableStateOf(true) }
    var poke by remember { mutableIntStateOf(0) }

    ImmersiveSystemBarsEffect(immersive = true)
    KeepScreenOnEffect()
    BackHandler { CastReceiver.endPlayback() }
    LaunchedEffect(Unit) { rootFocus.requestFocus() }
    // 播放中 3 秒后收起信息条; 暂停时常驻.
    LaunchedEffect(poke, state.playing) {
        overlay = true
        if (state.playing) {
            delay(3000)
            overlay = false
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .focusRequester(rootFocus)
            .focusable()
            .onPreviewKeyEvent { event ->
                val handled = when (event.nativeKeyEvent.keyCode) {
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
                    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { vm::playOrPause }
                    KeyEvent.KEYCODE_MEDIA_PLAY -> { vm::play }
                    KeyEvent.KEYCODE_MEDIA_PAUSE -> { vm::pause }
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND ->
                        if (state.live) ({}) else { { vm.seekBy(-10) } }
                    KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD ->
                        if (state.live) ({}) else { { vm.seekBy(10) } }
                    else -> return@onPreviewKeyEvent false
                }
                if (event.nativeKeyEvent.action == KeyEvent.ACTION_DOWN) {
                    handled()
                    poke++
                }
                true
            },
    ) {
        VideoSurfaceView(
            modifier = Modifier.fillMaxSize(),
            aspectRatio = if (state.aspect > 0f) state.aspect else null,
            onSurfaceReady = { view -> vm.attachSurface(view.holder.surface) },
            onSurfaceDispose = { vm.detachSurface() },
        )
        if (state.buffering && state.error.isEmpty()) {
            CircularProgressIndicator(color = Color.White, modifier = Modifier.align(Alignment.Center).size(44.dp))
        }
        if (state.error.isNotEmpty()) {
            Text(
                "${state.error}\n按返回键退出",
                color = Color.White,
                fontSize = 16.sp,
                modifier = Modifier.align(Alignment.Center).padding(24.dp),
            )
        }
        if (overlay) {
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(Color.Black.copy(alpha = 0.6f))
                    .padding(horizontal = 32.dp, vertical = 16.dp),
            ) {
                Text(state.title.ifEmpty { "投屏播放" }, color = Color.White, fontSize = 20.sp, maxLines = 1)
                if (state.live) {
                    Text(
                        "直播" + if (state.playing) "" else "  已暂停",
                        color = Color.White,
                        fontSize = 14.sp,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                } else {
                    LinearProgressIndicator(
                        progress = {
                            if (state.durationMs > 0) (state.positionMs.toFloat() / state.durationMs).coerceIn(0f, 1f) else 0f
                        },
                        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    )
                    Text(
                        "${fmtTime(state.positionMs)} / ${fmtTime(state.durationMs)}" + if (state.playing) "" else "  已暂停",
                        color = Color.White,
                        fontSize = 14.sp,
                    )
                }
            }
        }
    }
}
