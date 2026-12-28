package com.me.ubox.ui.cast

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.me.ubox.cast.CastMedia
import com.me.ubox.cast.Dlna
import com.me.ubox.cast.DlnaDevice
import com.me.ubox.cast.DlnaSender
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 投屏弹窗 (手机 / 平板): 打开即搜索局域网设备, 点一台投屏.
 *
 * @param media 点选设备时取当前播放内容 (搜索期间换集 / 进度前进都能跟上)
 * @param onCasted 投屏成功, 参数为设备名
 */
@Composable
fun CastDialog(
    media: () -> CastMedia?,
    onCasted: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val devices = remember { mutableStateListOf<DlnaDevice>() }
    var round by remember { mutableIntStateOf(0) }
    var searching by remember { mutableStateOf(true) }
    var connecting by remember { mutableStateOf<DlnaDevice?>(null) }
    var message by remember { mutableStateOf("") }
    var relayed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(round) {
        searching = true
        devices.clear()
        message = ""
        relayed = false
        val found = Channel<DlnaDevice>(Channel.UNLIMITED)
        val collector = launch {
            for (d in found) if (devices.none { it.id == d.id }) devices.add(d)
        }
        try {
            withContext(Dispatchers.IO) {
                DlnaSender.discover(isActive = { isActive }) { found.trySend(it) }
            }
        } catch (e: java.io.IOException) {
            message = e.message ?: "搜索失败"
        }
        found.close()
        collector.join()
        searching = false
    }

    AlertDialog(
        // 正在投屏时不允许关闭, 否则电视已开播而手机不知道 (不会暂停).
        onDismissRequest = { if (connecting == null) onDismiss() },
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("投屏到电视", modifier = Modifier.weight(1f))
                if (searching) CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(20.dp))
            }
        },
        text = {
            Column {
                LazyColumn(modifier = Modifier.heightIn(max = 320.dp)) {
                    items(devices, key = { it.id }) { device ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = connecting == null) {
                                    val item = media() ?: run {
                                        message = "当前视频还没解析好, 请稍后再试"
                                        return@clickable
                                    }
                                    connecting = device
                                    message = ""
                                    scope.launch {
                                        try {
                                            val prepared = withContext(Dispatchers.IO) {
                                                DlnaSender.prepare(device, item).also { DlnaSender.cast(device, it) }
                                            }
                                            relayed = Dlna.isLoopback(prepared.url)
                                            onCasted(device.name)
                                        } catch (e: java.io.IOException) {
                                            message = "投屏失败: ${e.message ?: "无法连接设备"}"
                                        } finally {
                                            connecting = null
                                        }
                                    }
                                }
                                .padding(vertical = 12.dp),
                        ) {
                            Icon(Icons.Filled.Tv, contentDescription = null, modifier = Modifier.size(22.dp))
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(device.name, color = MaterialTheme.colorScheme.onSurface)
                                Text(device.address, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (connecting?.id == device.id) {
                                CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
                if (devices.isEmpty()) {
                    Text(
                        if (searching) "正在搜索设备…"
                        else "没有找到设备\n请确认电视与本机在同一 Wi-Fi, 且电视端已打开 UBox (TV 模式)",
                        fontSize = 13.sp,
                    )
                }
                if (message.isNotEmpty()) {
                    Text(message, color = MaterialTheme.colorScheme.error, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
                }
                if (relayed) {
                    Text(
                        "此片源有防盗链或需要自定义请求头, 将经手机 ubox 代理播放, 投屏期间请保持 App 在前台",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { round++ }, enabled = !searching && connecting == null) { Text("重新搜索") }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = connecting == null) { Text("取消") } },
    )
}
