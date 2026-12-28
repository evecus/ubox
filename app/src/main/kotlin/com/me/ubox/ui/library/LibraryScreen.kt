package com.me.ubox.ui.library

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBackIosNew
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.me.ubox.TvMode
import com.me.ubox.data.DoubanLibrary
import com.me.ubox.data.VodItem
import com.me.ubox.ui.components.EmptyBox
import com.me.ubox.ui.components.ErrorBox
import com.me.ubox.ui.components.LoadingBox
import com.me.ubox.ui.components.TvFocusable
import com.me.ubox.ui.components.TvGridFocus
import com.me.ubox.ui.components.VodPoster
import com.me.ubox.ui.components.pageFocusGuard
import com.me.ubox.ui.components.tvFocusFrame
import com.me.ubox.ui.components.tvGridItem
import com.me.ubox.ui.components.tvGridVerticalFocus

/**
 * 片库页 (PandaTv 频道页移植):
 * 顶部 5 个分类 Tab (剧集/电影/综艺/动漫/纪录片) + 最热/最新/高分排序
 * + 类型/地区/年份筛选 + 海报网格与触底加载更多.
 *
 * 布局与 PandaTv 一致: 分类/排序/筛选作为网格 header 随列表一起滚动,
 * 不常驻悬浮; 手机端每行筛选为单行横向滚动 chip, 平板/TV 提供筛选面板折叠开关.
 * 数据来自豆瓣 rexxar, 独立于首页数据源; 条目按片名跳搜索页.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(
    onBack: () -> Unit,
    onOpenSearch: (String) -> Unit,
    vm: LibraryViewModel = viewModel(),
) {
    val tv by TvMode.isTV.collectAsStateWithLifecycle()
    val channel by vm.channel.collectAsStateWithLifecycle()
    val sort by vm.sort.collectAsStateWithLifecycle()
    val genre by vm.genre.collectAsStateWithLifecycle()
    val region by vm.region.collectAsStateWithLifecycle()
    val year by vm.year.collectAsStateWithLifecycle()
    val items by vm.items.collectAsStateWithLifecycle()
    val loading by vm.loading.collectAsStateWithLifecycle()
    val loadingMore by vm.loadingMore.collectAsStateWithLifecycle()
    val error by vm.error.collectAsStateWithLifecycle()
    val hasMore by vm.hasMore.collectAsStateWithLifecycle()

    var filtersExpanded by rememberSaveable { mutableStateOf(true) }
    val gridState = rememberLazyGridState()
    val gridFocus = remember { TvGridFocus() }
    val density = LocalDensity.current
    val spacing = if (tv) 16.dp else 8.dp
    val thresholdPx = with(density) { 200.dp.toPx() }
    val headerCount = if (tv) 2 + (if (filtersExpanded) 1 else 0) else 2

    // 切换频道/排序/筛选后回到顶部, 避免停留在旧列表的滚动位置.
    LaunchedEffect(channel, sort, genre, region, year) {
        if (gridState.firstVisibleItemIndex > 0 || gridState.firstVisibleItemScrollOffset > 0) {
            gridState.scrollToItem(0)
        }
    }
    // 触底加载更多: 仅在海报或底部指示器已接近视口底部时触发.
    LaunchedEffect(gridState, items.size, hasMore, headerCount) {
        snapshotFlow {
            val info = gridState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull() ?: return@snapshotFlow false
            last.index >= headerCount &&
                last.offset.y + last.size.height >= info.viewportEndOffset - thresholdPx
        }.collect { nearBottom ->
            if (nearBottom && hasMore && !loadingMore && items.isNotEmpty()) vm.loadMore()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("片库") },
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.tvFocusFrame(radius = 20.dp),
                    ) {
                        Icon(Icons.Filled.ArrowBackIosNew, contentDescription = "返回")
                    }
                },
            )
        },
    ) { padding ->
        LazyVerticalGrid(
            state = gridState,
            columns = GridCells.Adaptive(minSize = if (tv) 190.dp else 108.dp),
            contentPadding = PaddingValues(
                horizontal = if (tv) 16.dp else 8.dp,
                vertical = if (tv) 8.dp else 4.dp,
            ),
            horizontalArrangement = Arrangement.spacedBy(spacing),
            verticalArrangement = Arrangement.spacedBy(if (tv) 12.dp else 8.dp),
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .then(
                    if (tv) {
                        Modifier.tvGridVerticalFocus(
                            state = gridState,
                            helper = gridFocus,
                            itemCount = headerCount + items.size,
                            spacing = spacing,
                            firstItemIndex = headerCount,
                        )
                    } else Modifier,
                ),
        ) {
            // ── 统一滚动容器内的 header: 与 PandaTv 一样随列表滚走 ──
            item(span = { GridItemSpan(maxLineSpan) }) {
                ChannelTabs(
                    selected = channel,
                    tv = tv,
                    onSelect = vm::selectChannel,
                )
            }
            if (tv) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    FilterToolbar(
                        sort = sort,
                        hasFilters = genre.isNotEmpty() || region.isNotEmpty() || year.isNotEmpty(),
                        expanded = filtersExpanded,
                        tv = tv,
                        onSelectSort = vm::selectSort,
                        onClear = vm::clearFilters,
                        onToggle = { filtersExpanded = !filtersExpanded },
                    )
                }
                if (filtersExpanded) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        FilterPanel(
                            channel = channel,
                            genre = genre,
                            region = region,
                            year = year,
                            tv = tv,
                            onSelectGenre = { vm.selectGenre(it); filtersExpanded = false },
                            onSelectRegion = { vm.selectRegion(it); filtersExpanded = false },
                            onSelectYear = { vm.selectYear(it); filtersExpanded = false },
                        )
                    }
                }
            } else {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Column {
                        SortBar(selected = sort, tv = false, onSelect = vm::selectSort)
                        FilterPanel(
                            channel = channel,
                            genre = genre,
                            region = region,
                            year = year,
                            tv = false,
                            onSelectGenre = vm::selectGenre,
                            onSelectRegion = vm::selectRegion,
                            onSelectYear = vm::selectYear,
                        )
                    }
                }
            }

            // ── 内容区 ──
            when {
                loading && items.isEmpty() -> item(span = { GridItemSpan(maxLineSpan) }) {
                    Box(Modifier.fillMaxWidth().height(320.dp)) { LoadingBox() }
                }
                items.isEmpty() && error.isNotEmpty() -> item(span = { GridItemSpan(maxLineSpan) }) {
                    Box(Modifier.fillMaxWidth().height(320.dp)) {
                        ErrorBox(message = error, onRetry = vm::reload)
                    }
                }
                items.isEmpty() -> item(span = { GridItemSpan(maxLineSpan) }) {
                    Box(Modifier.fillMaxWidth().height(320.dp)) { EmptyBox("暂无数据") }
                }
                else -> {
                    itemsIndexed(items) { index, item ->
                        VodPoster(
                            item = item,
                            onClick = { onOpenSearch(item.name) },
                            modifier = Modifier.tvGridItem(gridFocus, index),
                            showYearBadge = true,
                            tvSizes = tv,
                        )
                    }
                    if (hasMore || loadingMore) {
                        item(span = { GridItemSpan(maxLineSpan) }) {
                            Box(
                                modifier = Modifier.fillMaxWidth().height(56.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                CircularProgressIndicator(
                                    strokeWidth = 2.dp,
                                    modifier = Modifier.size(22.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChannelTabs(selected: String, tv: Boolean, onSelect: (String) -> Unit) {
    LazyRow(
        modifier = Modifier
            .fillMaxWidth()
            .height(if (tv) 56.dp else 44.dp),
        contentPadding = PaddingValues(
            horizontal = 2.dp,
            vertical = if (tv) 6.dp else 4.dp,
        ),
        horizontalArrangement = Arrangement.spacedBy(if (tv) 12.dp else 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items(DoubanLibrary.CHANNELS) { ch ->
            val active = ch.id == selected
            if (tv) {
                TvFocusable(radius = 8.dp, onTap = { onSelect(ch.id) }) {
                    FilterChip(
                        selected = active,
                        onClick = { onSelect(ch.id) },
                        modifier = Modifier
                            .pageFocusGuard()
                            .focusProperties { canFocus = false },
                        label = {
                            Text(
                                text = ch.label,
                                fontSize = 18.sp,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                            )
                        },
                    )
                }
            } else {
                FilterChip(
                    selected = active,
                    onClick = { onSelect(ch.id) },
                    label = { Text(ch.label) },
                )
            }
        }
    }
}

/** 平板/TV 的筛选工具栏: 排序 + 清空 + 显示/隐藏筛选面板. */
@Composable
private fun FilterToolbar(
    sort: DoubanLibrary.Sort,
    hasFilters: Boolean,
    expanded: Boolean,
    tv: Boolean,
    onSelectSort: (DoubanLibrary.Sort) -> Unit,
    onClear: () -> Unit,
    onToggle: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SortSegment(selected = sort, tv = tv, onSelect = onSelectSort)
        Spacer(Modifier.weight(1f))
        if (hasFilters) {
            TvFocusable(radius = 8.dp, onTap = onClear) {
                Text(
                    text = "清空筛选",
                    fontSize = 14.sp,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .pageFocusGuard()
                        .focusProperties { canFocus = false }
                        .clickable(onClick = onClear)
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                )
            }
        }
        TvFocusable(radius = 8.dp, onTap = onToggle) {
            Row(
                modifier = Modifier
                    .pageFocusGuard()
                    .focusProperties { canFocus = false }
                    .clickable(onClick = onToggle)
                    .background(
                        MaterialTheme.colorScheme.surfaceContainerHigh,
                        RoundedCornerShape(8.dp),
                    )
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(
                    imageVector = Icons.Filled.FilterList,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = if (expanded) "收起筛选" else "筛选",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                )
                Icon(
                    imageVector = if (expanded) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

/** 手机端排序分段控件. */
@Composable
private fun SortBar(selected: DoubanLibrary.Sort, tv: Boolean, onSelect: (DoubanLibrary.Sort) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SortSegment(selected = selected, tv = tv, onSelect = onSelect)
    }
}

/** 最热 / 最新 / 高分 分段控件. */
@Composable
private fun SortSegment(selected: DoubanLibrary.Sort, tv: Boolean, onSelect: (DoubanLibrary.Sort) -> Unit) {
    Box(
        modifier = Modifier
            .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(10.dp))
            .padding(horizontal = 4.dp, vertical = 4.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            DoubanLibrary.Sort.entries.forEach { s ->
                val active = s == selected
                val itemModifier = Modifier
                    .height(if (tv) 40.dp else 34.dp)
                    .background(
                        color = if (active) MaterialTheme.colorScheme.primary.copy(alpha = 0.22f)
                        else Color.Transparent,
                        shape = RoundedCornerShape(8.dp),
                    )
                    .padding(horizontal = if (tv) 20.dp else 16.dp)
                if (tv) {
                    TvFocusable(radius = 8.dp, onTap = { onSelect(s) }) {
                        Box(
                            modifier = itemModifier
                                .pageFocusGuard()
                                .focusProperties { canFocus = false },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                s.label,
                                fontSize = 16.sp,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                                color = if (active) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                } else {
                    Box(
                        modifier = itemModifier.clickable(onClick = { onSelect(s) }),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            s.label,
                            fontSize = 13.sp,
                            fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                            color = if (active) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }
    }
}

/** 类型/地区/年份筛选区: 平板/TV 为不透明卡片, 手机为紧凑单行横向 chip. */
@Composable
private fun FilterPanel(
    channel: String,
    genre: String,
    region: String,
    year: String,
    tv: Boolean,
    onSelectGenre: (String) -> Unit,
    onSelectRegion: (String) -> Unit,
    onSelectYear: (String) -> Unit,
) {
    Column(
        modifier = if (tv) {
            Modifier
                .fillMaxWidth()
                .background(
                    MaterialTheme.colorScheme.surfaceContainer,
                    RoundedCornerShape(12.dp),
                )
                .padding(vertical = 4.dp)
        } else {
            Modifier.fillMaxWidth()
        },
    ) {
        FilterRow(
            label = "类型",
            options = DoubanLibrary.genres(channel),
            selected = genre,
            tv = tv,
            onSelect = onSelectGenre,
        )
        FilterRow(
            label = "地区",
            options = DoubanLibrary.regions,
            selected = region,
            tv = tv,
            onSelect = onSelectRegion,
        )
        FilterRow(
            label = "年份",
            options = DoubanLibrary.years(),
            selected = year,
            tv = tv,
            onSelect = onSelectYear,
        )
    }
    // 明确工具栏与列表的层级, 滚动时不会出现"悬浮压住卡片"的观感.
    if (!tv) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
        )
    }
}

@Composable
private fun FilterRow(
    label: String,
    options: List<String>,
    selected: String,
    tv: Boolean,
    onSelect: (String) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(if (tv) 44.dp else 40.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            fontSize = (if (tv) 15 else 12).sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(if (tv) 48.dp else 36.dp),
        )
        LazyRow(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            contentPadding = PaddingValues(horizontal = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(if (tv) 6.dp else 4.dp),
        ) {
            items(listOf("") + options) { value ->
                val active = value == selected
                val text = value.ifEmpty { "全部" }
                val chipModifier = Modifier.height(if (tv) 38.dp else 34.dp)
                if (tv) {
                    TvFocusable(radius = 8.dp, onTap = { onSelect(value) }) {
                        FilterChip(
                            selected = active,
                            onClick = { onSelect(value) },
                            modifier = chipModifier
                                .pageFocusGuard()
                                .focusProperties { canFocus = false },
                            label = { Text(text, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        )
                    }
                } else {
                    FilterChip(
                        selected = active,
                        onClick = { onSelect(value) },
                        modifier = chipModifier,
                        label = { Text(text, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    )
                }
            }
        }
    }
}
