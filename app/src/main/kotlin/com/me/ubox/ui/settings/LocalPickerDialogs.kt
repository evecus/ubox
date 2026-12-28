package com.me.ubox.ui.settings

import android.graphics.Bitmap
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.me.ubox.data.LocalFile
import com.me.ubox.data.Wallpaper
import com.me.ubox.ui.components.TvDialogButton
import com.me.ubox.ui.components.TvFocusRoom
import com.me.ubox.ui.components.TvFocusable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.withContext

/** 缩略图解码限两路并发: 低内存盒子上同时解多张大图容易内存不足. */
@OptIn(ExperimentalCoroutinesApi::class)
private val thumbnailDispatcher = Dispatchers.IO.limitedParallelism(2)

/** 带缩略图的图片网格 (遥控器方向键移动, 确认键选中). */
@Composable
internal fun ImagePickerDialog(
    images: List<LocalFile>,
    onPick: (LocalFile) -> Unit,
    onDismiss: () -> Unit,
) {
    val cache = remember {
        object : LruCache<String, Bitmap>(12 * 1024 * 1024) {
            override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
        }
    }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        // 必须用不透明的 surfaceContainer*: 有壁纸时 surface 是透明的.
        Column(
            modifier = Modifier
                .fillMaxSize(0.92f)
                .clip(RoundedCornerShape(20.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .padding(16.dp),
        ) {
            Text(
                text = "请选择背景图片 (${images.size})",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            LazyVerticalGrid(
                columns = GridCells.Adaptive(160.dp),
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(TvFocusRoom),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(images, key = { it.file.path }) { item ->
                    TvFocusable(
                        onTap = { onPick(item) },
                        autofocus = item === images.first(),
                        radius = 10.dp,
                    ) {
                        Thumbnail(item, cache)
                    }
                }
            }
            Box(modifier = Modifier.align(Alignment.End)) { TvDialogButton("取消", onDismiss) }
        }
    }
}

@Composable
private fun Thumbnail(item: LocalFile, cache: LruCache<String, Bitmap>) {
    val path = item.file.path
    // null = 加载中; Result 里为 null = 解码失败.
    val loaded by produceState<Result<Bitmap?>?>(cache.get(path)?.let { Result.success(it) }, path) {
        if (value != null) return@produceState
        val bitmap = withContext(thumbnailDispatcher) { Wallpaper.thumbnail(item.file) }
        if (bitmap != null) cache.put(path, bitmap)
        value = Result.success(bitmap)
    }
    Column(modifier = Modifier.fillMaxWidth().padding(4.dp)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHighest),
            contentAlignment = Alignment.Center,
        ) {
            val bitmap = loaded?.getOrNull()
            if (bitmap != null) {
                Image(
                    bitmap = bitmap.asImageBitmap(),
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
            } else {
                Text(
                    text = if (loaded == null) "加载中" else "无法预览",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Text(
            text = item.label,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

/**
 * 没有文件访问权限时的指引. 部分盒子打不开系统授权页, 所以手动步骤直接写在弹窗里.
 *
 * [skipLabel] 非空时提供"不授权继续"的退路.
 */
@Composable
internal fun FileAccessDialog(
    openFailed: Boolean,
    skipLabel: String?,
    onGrant: () -> Unit,
    onSkip: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val steps = if (android.os.Build.VERSION.SDK_INT >= 30) {
        "手动授权: 系统设置 → 应用 → 特殊应用权限 → 所有文件访问权限 → UBox → 允许.\n" +
            "菜单里找不到时, 可在电脑上执行:\n" +
            "adb shell appops set --uid ${context.packageName} MANAGE_EXTERNAL_STORAGE allow"
    } else {
        "手动授权: 系统设置 → 应用 → UBox → 权限 → 存储 → 允许."
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("需要文件访问权限") },
        text = {
            Text(
                (if (openFailed) "无法打开或未通过系统授权, 请手动设置.\n\n" else "读取本机和 U 盘里的文件需要授权, 授权后返回即可继续.\n\n") +
                    steps,
            )
        },
        confirmButton = { TvDialogButton("去授权", onGrant) },
        dismissButton = {
            androidx.compose.foundation.layout.Row {
                if (skipLabel != null) TvDialogButton(skipLabel, onSkip)
                TvDialogButton("取消", onDismiss)
            }
        },
    )
}
