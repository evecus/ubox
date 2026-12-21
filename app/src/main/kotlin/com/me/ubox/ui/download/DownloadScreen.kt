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
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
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
import com.me.ubox.ui.components.pageFocusGuard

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

    // 是否已能写 /sdcard/Download/UBox. 从系统设置页授权回来 (ON_RESUME) 时重新检测.
    var publicOk by remember { mutableStateOf(DownloadStore.publicWritable()) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { publicOk = DownloadStore.publicWritable() }
    val requestStorage = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { publicOk = DownloadStore.publicWritable() }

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
        Column(modifier = Modifier.padding(padding).fillMaxSize()) {
            if (!publicOk) {
                StorageBanner(onGrant = { grantStorage(context) { requestStorage.launch(it) } })
            }
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                if (selected != null) {
                    TaskDetail(
                        task = selected,
                        onPlay = { ep -> onPlayLocal(selected, ep) },
                        onRetry = { DownloadService.action(context, DownloadService.ACTION_RETRY, selected.id) },
                        onConvert = { ep -> DownloadService.convert(context, selected.id, ep.index) },
                    )
                } else {
                    TaskList(tasks = tasks, onOpen = { selectedId = it.id })
                }
            }
        }
    }

    // TV 返回键: 任务详情先退回列表, 列表再退出页面.
    // 被上层页面盖住 (正在本地播放) 时不能抢返回键.
    androidx.activity.compose.BackHandler(
        enabled = selected != null && remote && com.me.ubox.ui.components.LocalPageVisible.current,
    ) {
        selectedId = null
    }
}

/** 未授权时的提示条: 说明文件会先放在私有目录, 并给出授权入口. */
@Composable
private fun StorageBanner(onGrant: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.secondaryContainer)
            .padding(horizontal = 16.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "未授予文件访问权限, 视频暂存在 App 私有目录. 授权后新下载和转换出的 MP4 会保存到 Download/UBox.",
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onGrant, modifier = Modifier.pageFocusGuard()) { Text("去授权") }
    }
}

/** Android 11+ 跳"所有文件访问权限"设置页; 10 及以下走运行时存储权限. */
private fun grantStorage(context: android.content.Context, requestRuntime: (String) -> Unit) {
    if (android.os.Build.VERSION.SDK_INT >= 30) {
        val uri = android.net.Uri.parse("package:${context.packageName}")
        val tries = listOf(
            android.content.Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, uri),
            android.content.Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION),
        )
        for (i in tries) {
            try {
                context.startActivity(i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                return
            } catch (_: Exception) { /* 试下一个 */ }
        }
        AppSnackbar.show("无法打开授权页面, 请在系统设置里手动给 UBox 授予\"所有文件访问权限\"")
    } else {
        requestRuntime(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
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
    val context = androidx.compose.ui.platform.LocalContext.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .pageFocusGuard()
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
            DownloadService.action(context, DownloadService.ACTION_CANCEL, task.id)
            AppSnackbar.show("已删除下载任务")
        }, modifier = Modifier.pageFocusGuard()) {
            Icon(Icons.Filled.Delete, contentDescription = "删除", tint = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun TaskDetail(
    task: DownloadTask,
    onPlay: (DownloadEpisode) -> Unit,
    onRetry: () -> Unit,
    onConvert: (DownloadEpisode) -> Unit,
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
                    modifier = Modifier.pageFocusGuard().clickable(onClick = onRetry).padding(4.dp))
            }
        }
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            itemsIndexed(task.episodes) { _, ep ->
                TvFocusable(onTap = { if (ep.state == DownloadState.DONE) onPlay(ep) }, radius = 8.dp) {
                    EpisodeRow(ep = ep, onPlay = { onPlay(ep) }, onConvert = { onConvert(ep) })
                }
            }
        }
    }
}

@Composable
private fun EpisodeRow(ep: DownloadEpisode, onPlay: () -> Unit, onConvert: () -> Unit) {
    val canPlay = ep.state == DownloadState.DONE && ep.localPath.isNotEmpty() && !ep.converting
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .pageFocusGuard()
            .clickable(enabled = canPlay, onClick = onPlay)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(ep.name.ifEmpty { "第${ep.index + 1}集" }, fontSize = 14.sp,
                color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(4.dp))
            val info = when {
                ep.converting ->
                    if (ep.convertProgress > 0) "转换 MP4 中 ${ep.convertProgress}%" else "转换 MP4 中…"
                ep.convertError.isNotEmpty() -> ep.convertError + " (原文件已保留)"
                ep.state == DownloadState.DONE && ep.converted ->
                    "MP4 · ${formatBytes(ep.bytes)} · 点击播放"
                ep.state == DownloadState.DONE -> "已下载 · ${formatBytes(ep.bytes)} · 点击播放"
                ep.state == DownloadState.DOWNLOADING -> "下载中 ${ep.progress}%"
                ep.state == DownloadState.FAILED -> "失败: ${ep.error}"
                ep.state == DownloadState.PAUSED -> "已暂停"
                else -> "等待中"
            }
            val isError = ep.state == DownloadState.FAILED || (ep.convertError.isNotEmpty() && !ep.converting)
            Text(info, fontSize = 12.sp, color = if (isError)
                MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
            if (ep.state == DownloadState.DOWNLOADING) {
                Spacer(Modifier.height(4.dp))
                LinearProgressIndicator(progress = { ep.progress / 100f }, modifier = Modifier.fillMaxWidth().height(3.dp))
            }
            if (ep.converting) {
                Spacer(Modifier.height(4.dp))
                if (ep.convertProgress > 0) {
                    LinearProgressIndicator(progress = { ep.convertProgress / 100f },
                        modifier = Modifier.fillMaxWidth().height(3.dp))
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth().height(3.dp)) // 不确定进度
                }
            }
        }
        if (ep.canConvert()) {
            Spacer(Modifier.width(8.dp))
            FilledTonalButton(
                onClick = onConvert,
                modifier = Modifier.pageFocusGuard(),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 4.dp),
            ) { Text(if (ep.convertError.isNotEmpty()) "重试转换" else "转 MP4", fontSize = 12.sp) }
        }
        if (canPlay) {
            Spacer(Modifier.width(8.dp))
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
