package com.me.ubox.ui.download

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.me.ubox.TvMode
import com.me.ubox.data.DownloadEpisode
import com.me.ubox.data.DownloadState
import com.me.ubox.data.DownloadStore
import com.me.ubox.data.DownloadTask
import com.me.ubox.service.DownloadService
import com.me.ubox.ui.AppSnackbar
import com.me.ubox.ui.components.NetworkImage
import com.me.ubox.ui.components.SimpleTopBar
import com.me.ubox.ui.components.TvFocusable

/**
 * 下载页 (两级):
 *   第一级 = 任务列表 (一个剧 = 一个任务卡片, 显示聚合进度);
 *   第二级 = 任务详情 (各集下载状态, 已下载集可点击直接播放, 失败可重试).
 *
 * 独立页面, 自带顶栏 (同收藏/历史). 状态来自 [DownloadStore.tasks], 与前台服务实时同步.
 */
@Composable
fun DownloadScreen(
    onBack: () -> Unit,
    onPlayLocal: (task: DownloadTask, ep: DownloadEpisode) -> Unit,
) {
    val remote by TvMode.isRemote.collectAsStateWithLifecycle()
    val context = androidx.compose.ui.platform.LocalContext.current
    val requestNotif = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { /* 拒绝也不影响下载, 只是通知不显示 */ }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        DownloadStore.load()
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            androidx.core.content.ContextCompat.checkSelfPermission(
                context, android.Manifest.permission.POST_NOTIFICATIONS
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestNotif.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    val tasks by DownloadStore.tasks.collectAsStateWithLifecycle()
    var selectedId by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<String?>(null) }

    val selected = selectedId?.let { id -> tasks.firstOrNull { it.id == id } }

    Scaffold(
        topBar = {
            SimpleTopBar(
                title = if (selected != null) selected.name else "下载",
                onBack = if (remote) null else {
                    { if (selected != null) selectedId = null else onBack() }
                },
            )
        },
    ) { padding ->
        Box(modifier = Modifier.padding(padding).fillMaxSize()) {
            if (selected != null) {
                TaskDetail(
                    task = selected,
                    onPlay = { ep -> onPlayLocal(selected, ep) },
                    onRetry = { DownloadService.action(androidx.compose.ui.platform.LocalContext.current, DownloadService.ACTION_RETRY, selected.id) },
                )
            } else {
                TaskList(tasks = tasks, onOpen = { selectedId = it.id })
            }
        }
    }

    // TV 返回键: 任务详情先退回列表, 列表再退出页面.
    androidx.activity.compose.BackHandler(enabled = selected != null && remote) {
        selectedId = null
    }
}

@Composable
private fun TaskList(tasks: List<DownloadTask>, onOpen: (DownloadTask) -> Unit) {
    if (tasks.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("暂无下载任务", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        itemsIndexed(tasks) { _, task ->
            TvFocusable(onTap = { onOpen(task) }, radius = 10.dp) {
                TaskCard(task = task, onClick = { onOpen(task) })
            }
        }
    }
}

@Composable
private fun TaskCard(task: DownloadTask, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .clickable(onClick = onClick)
            .padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (task.cover.isNotEmpty()) {
            NetworkImage(
                url = task.cover,
                modifier = Modifier.size(width = 62.dp, height = 84.dp).clip(RoundedCornerShape(6.dp)),
            )
            Spacer(Modifier.width(12.dp))
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(task.name, fontSize = 15.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurface)
            Spacer(Modifier.height(4.dp))
            val stateText = when (task.state) {
                DownloadState.DONE -> "已完成"
                DownloadState.DOWNLOADING -> "下载中"
                DownloadState.PAUSED -> "已暂停"
                DownloadState.FAILED -> "有失败"
                else -> "等待中"
            }
            Text("$stateText · ${task.doneCount()}/${task.episodes.size} 集 · ${task.progress()}%",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(6.dp))
            LinearProgressIndicator(
                progress = { task.progress() / 100f },
                modifier = Modifier.fillMaxWidth().height(4.dp),
            )
        }
        Spacer(Modifier.width(8.dp))
        IconButton(onClick = {
            DownloadService.action(androidx.compose.ui.platform.LocalContext.current, DownloadService.ACTION_CANCEL, task.id)
            AppSnackbar.show("已删除下载任务")
        }) {
            Icon(Icons.Filled.Delete, contentDescription = "删除", tint = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun TaskDetail(
    task: DownloadTask,
    onPlay: (DownloadEpisode) -> Unit,
    onRetry: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("线路: ${task.flag}", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f))
            val hasFailed = task.episodes.any { it.state == DownloadState.FAILED }
            if (hasFailed) {
                Text("重试失败", fontSize = 13.sp, color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clickable(onClick = onRetry).padding(4.dp))
            }
        }
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            itemsIndexed(task.episodes) { _, ep ->
                TvFocusable(onTap = { if (ep.state == DownloadState.DONE) onPlay(ep) }, radius = 8.dp) {
                    EpisodeRow(ep = ep, onPlay = { onPlay(ep) })
                }
            }
        }
    }
}

@Composable
private fun EpisodeRow(ep: DownloadEpisode, onPlay: () -> Unit) {
    val canPlay = ep.state == DownloadState.DONE && ep.localPath.isNotEmpty()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .clickable(enabled = canPlay, onClick = onPlay)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(ep.name.ifEmpty { "第${ep.index + 1}集" }, fontSize = 14.sp,
                color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(4.dp))
            val info = when (ep.state) {
                DownloadState.DONE -> "已下载 · ${formatBytes(ep.bytes)} · 点击播放"
                DownloadState.DOWNLOADING -> "下载中 ${ep.progress}%"
                DownloadState.FAILED -> "失败: ${ep.error}"
                DownloadState.PAUSED -> "已暂停"
                else -> "等待中"
            }
            Text(info, fontSize = 12.sp, color = if (ep.state == DownloadState.FAILED)
                MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
            if (ep.state == DownloadState.DOWNLOADING) {
                Spacer(Modifier.height(4.dp))
                LinearProgressIndicator(progress = { ep.progress / 100f }, modifier = Modifier.fillMaxWidth().height(3.dp))
            }
        }
        if (canPlay) {
            Icon(Icons.Filled.PlayArrow, contentDescription = "播放", tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(28.dp))
        }
    }
}

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024 * 1024 -> "%.2f GB".format(bytes / (1024.0 * 1024 * 1024))
    bytes >= 1024L * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024))
    bytes >= 1024L -> "%.0f KB".format(bytes / 1024.0)
    else -> "$bytes B"
}
