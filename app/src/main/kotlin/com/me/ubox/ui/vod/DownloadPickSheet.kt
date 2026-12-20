package com.me.ubox.ui.vod

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.me.ubox.TvMode
import com.me.ubox.data.PlayUrl
import com.me.ubox.ui.components.TvDialogButton
import com.me.ubox.ui.components.TvFocusable

/**
 * 下载选集弹窗 (仿选集弹窗, 支持多选):
 *   - 顶部线路切换 (点线路只切换下方展示的剧集, 不影响播放);
 *   - 剧集网格可多选 (勾选要下载的集);
 *   - 底部"下载 N 集"确认按钮.
 *
 * 手机 = ModalBottomSheet; TV = AlertDialog + TvFocusable.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DownloadPickSheet(
    groups: List<PlayUrl>,
    onDismiss: () -> Unit,
    onDownload: (flagIndex: Int, selectedEpIndices: List<Int>) -> Unit,
) {
    val tv by TvMode.isTV.collectAsStateWithLifecycle()
    var flagIndex by remember { mutableStateOf(0) }
    // key = "flagIndex:epIndex", 跨线路保留勾选状态.
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }
    val g = groups.getOrNull(flagIndex)
    val eps = g?.eps.orEmpty()

    fun toggle(ep: Int) {
        val key = "$flagIndex:$ep"
        selected = if (key in selected) selected - key else selected + key
    }

    val body: @Composable () -> Unit = {
        Column {
            Text("下载剧集", fontWeight = FontWeight.Bold, fontSize = 16.sp,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp))
            if (groups.size > 1) {
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(horizontal = 16.dp),
                ) {
                    itemsIndexed(groups) { i, item ->
                        FlagChip(name = item.flag, selected = i == flagIndex, onClick = { flagIndex = i })
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
            if (g != null) {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = 64.dp),
                    modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp).padding(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    itemsIndexed(eps) { i, name ->
                        val key = "$flagIndex:$i"
                        val checked = key in selected
                        if (tv) {
                            TvFocusable(onTap = { toggle(i) }, radius = 8.dp, focusScale = 1.0f) {
                                EpCell(name = name, index = i, checked = checked) { toggle(i) }
                            }
                        } else {
                            EpCell(name = name, index = i, checked = checked) { toggle(i) }
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("已选 ${selected.size} 集", fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                val enabled = selected.isNotEmpty()
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHighest)
                        .clickable(enabled = enabled) {
                            val byFlag = selected.groupBy { it.substringBefore(':').toInt() }
                                .mapValues { (_, keys) -> keys.map { it.substringAfter(':').toInt() }.sorted() }
                            val firstFlag = byFlag.keys.firstOrNull() ?: flagIndex
                            // 以勾选最多的线路为准 (整剧任务绑定单一线路).
                            val targetFlag = byFlag.maxByOrNull { it.value.size }?.key ?: firstFlag
                            onDownload(targetFlag, byFlag[targetFlag].orEmpty())
                        }
                        .padding(horizontal = 20.dp, vertical = 10.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("下载${if (enabled) " ${selected.size} 集" else ""}", color = if (enabled)
                        MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                        fontWeight = FontWeight.Bold, fontSize = 14.sp)
                }
            }
        }
    }

    if (!tv) {
        ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState()) {
            body()
        }
    } else {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = {},
            text = body,
            confirmButton = { TvDialogButton(label = "关闭", onClick = onDismiss) },
        )
    }
}

@Composable
private fun EpCell(name: String, index: Int, checked: Boolean, onClick: () -> Unit) {
    val bg = if (checked) MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)
    else MaterialTheme.colorScheme.surfaceContainerHighest
    Box(
        modifier = Modifier
            .height(46.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .clickable(onClick = onClick)
            .padding(4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(name.ifEmpty { "${index + 1}" }, fontSize = 12.sp, maxLines = 1,
                textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurface)
            Icon(
                imageVector = if (checked) Icons.Filled.CheckCircle else Icons.Filled.RadioButtonUnchecked,
                contentDescription = null,
                modifier = Modifier.height(12.dp),
                tint = if (checked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
