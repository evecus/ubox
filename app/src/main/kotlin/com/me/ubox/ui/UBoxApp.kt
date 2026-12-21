package com.me.ubox.ui

import android.content.pm.ActivityInfo
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.me.ubox.TvMode
import com.me.ubox.ui.components.LocalPageFocusMemory
import com.me.ubox.ui.components.LocalPageVisible
import com.me.ubox.ui.components.PageFocusMemory
import com.me.ubox.ui.theme.UBoxTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // TV 与平板强制横屏; 手机模式不限制方向. (对照 Flutter main.dart: sensorLandscape); 手机模式不限制方向.
        applyOrientation(TvMode.isTV.value)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                TvMode.isTV.collect { applyOrientation(it) }
            }
        }
        setContent {
            UBoxTheme {
                UBoxApp()
            }
        }
    }

    private fun applyOrientation(tv: Boolean) {
        requestedOrientation = if (tv) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }
}

/** 应用外壳共享状态 (对照 Flutter 版 RootPage 的静态 notifier). */
object AppShell {

    /** 当前页签索引 (首页 / 设置). 直播页内可写它跳转设置页 (UBoxApp 会同时关闭直播页). */
    private val _tabIndex = MutableStateFlow(0)
    val tabIndex: StateFlow<Int> = _tabIndex.asStateFlow()

    /** 直播页全屏状态: true 时隐藏 AppBar 与底部导航 (真全屏直播). */
    private val _liveFullscreen = MutableStateFlow(false)
    val liveFullscreen: StateFlow<Boolean> = _liveFullscreen.asStateFlow()

    const val SETTINGS_TAB = 1
    const val HOME_TAB = 0

    fun selectTab(i: Int) {
        _tabIndex.value = i
    }

    fun setLiveFullscreen(v: Boolean) {
        _liveFullscreen.value = v
    }
}

/**
 * 全局提示: 统一用系统 Toast (白色胶囊 + 应用图标), 全 App 样式一致.
 * 任意线程可调; 新提示会顶掉上一条, 不排队.
 */
object AppSnackbar {

    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private var current: android.widget.Toast? = null

    fun show(msg: String) {
        val text = msg.trim()
        if (text.isEmpty()) return
        main.post {
            current?.cancel()
            current = android.widget.Toast.makeText(
                com.me.ubox.data.Ctx.app, text, android.widget.Toast.LENGTH_SHORT,
            ).also { it.show() }
        }
    }
}

/** 应用路由 (自绘轻量返回栈, 对照 Flutter 版 Navigator.push/pop/pushReplacement). */
sealed class Route {
    data object Main : Route()

    /**
     * 点播页 (三端同一个单页: 影视信息 + 源 + 剧集 + 播放, 可切全屏):
     *   TV = 左播放器 | 右信息面板, 遥控器操作;
     *   平板 = 左 73% 播放器 | 右 27% 信息 (对照 NovaBox sw600dp);
     *   手机 = 上 16:9 播放器 | 下 信息 (对照 NovaBox activity_detail).
     */
    data class Vod(
        val siteKey: String,
        val vodId: String,
        val vodName: String,
        /** 本地下载文件路径 (非空 = 本地播放, 跳过爬虫). */
        val localPath: String = "",
    ) : Route()

    data class Browse(
        val siteKey: String,
        val initialTid: String = "",
    ) : Route()

    /**
     * 搜索页: 只负责输入与词面 (热门/猜你想搜/历史);
     * [initialQuery] 非空 + [autoSearch] = true 时进入即搜索并推结果页
     * (首页热播条目跳转); 从结果页返回时路由已回填输入词, [autoSearch] = false.
     */
    data class Search(
        val initialQuery: String = "",
        val searchSiteKey: String? = null,
        val autoSearch: Boolean = true,
    ) : Route()

    /** 搜索结果页: 与搜索页分离, TV/平板为多列网格, 手机为单列列表. */
    data class SearchResults(
        val query: String,
        val searchSiteKey: String? = null,
        /**
         * 每次发起搜索唯一: 结果页 VM 以它为 key. 之前只按 query 为 key, VM 又存在 Activity 级 store 里不销毁,
         * 同一关键词再搜会直接复用上次的 VM -> 不重新搜索, 直接显示上次 (甚至退出后残留) 的结果.
         * 从详情页返回时仍是同一个路由实例 (同一个 id), 所以仍能保留进行中的搜索与部分结果.
         */
        val instanceId: Long = System.nanoTime(),
    ) : Route()

    /** 收藏页: 独立页面, 不带导航栏 (同搜索页). */
    data object Favorites : Route()

    /** 观看历史页: 独立页面, 不带导航栏 (同搜索页). */
    data object History : Route()

    /** 直播页: 独立页面, 不带导航栏 (同搜索页). */
    data object Live : Route()

    /** 下载页: 独立页面, 不带导航栏 (同收藏页). */
    data object Download : Route()

}

/**
 * 二级页面的 per-route ViewModelStore (对照 Flutter Navigator: push 的页面各自持有
 * State, pop 即销毁). 自绘返回栈没有 destination 级 owner, viewModel() 会退化成
 * Activity 级缓存 —— 播放页退出不 clear, ExoPlayer 不 release (退出后后台继续播),
 * 且再次进入播放页/详情页会复用上一个条目的旧 VM.
 */
private class RouteViewModelStoreOwner : ViewModelStoreOwner {
    override val viewModelStore = ViewModelStore()
}

/** 给二级页面提供 per-route ViewModelStore, 页面离开组合树 (pop) 时清空. */
@Composable
private fun RouteOwned(content: @Composable () -> Unit) {
    val owner = remember { RouteViewModelStoreOwner() }
    DisposableEffect(owner) {
        onDispose { owner.viewModelStore.clear() }
    }
    CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
        content()
    }
}

/**
 * 路由页面保活 (手机 / 平板 / TV 通用): 路由栈里被新页面盖住的页面不销毁, 仅隐藏, 返回时原样显示
 * (滚动位置 / 选中项 / 输入内容 / 弹层状态都在). TV (遥控器) 另外把焦点还给离开前聚焦的控件;
 * 手机 / 平板没有焦点登记 (控件不登记, 恢复时无事可做).
 *
 * 隐藏的页面:
 *   - alpha = 0 不绘制, 拦截全部指针事件;
 *   - [LocalPageVisible] = false 退出焦点遍历 (遥控器方向键不会跑进被盖住的页面), 且其
 *     BackHandler / autofocus 不生效 (同页签保活, 见 [KeepAliveStack]);
 *   - [PageFocusMemory] 记住最后聚焦的控件, 重新可见时 [PageFocusMemory.restore].
 */
@Composable
private fun KeptRoute(visible: Boolean, content: @Composable () -> Unit) {
    val memory = remember { PageFocusMemory() }
    // 页面是否被盖住过: 首次显示 (新进入) 走各页面自己的 autofocus, 只有"盖住后重新可见"才恢复焦点.
    val wasCovered = remember { booleanArrayOf(false) }
    val remote by TvMode.isRemote.collectAsStateWithLifecycle()
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    LaunchedEffect(visible) {
        if (!visible) {
            wasCovered[0] = true
            // 手机 / 平板: 被盖住的页面若还握着输入框焦点, 软键盘会留在上层页面上, 这里清掉.
            // (TV 不清: 此时焦点多半已在上层页面, 清焦点会抢掉它.)
            if (!remote) focusManager.clearFocus(force = true)
        } else if (wasCovered[0]) {
            wasCovered[0] = false
            memory.restore()
        }
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer { alpha = if (visible) 1f else 0f },
    ) {
        CompositionLocalProvider(
            LocalPageVisible provides visible,
            LocalPageFocusMemory provides memory,
        ) {
            content()
        }
        // 隐藏时在最上层盖一层吞触摸的透明层: 命中测试先命中它, 栈顶页空白处的点击 / 鼠标式遥控器
        // 不会穿透到被盖住页面的条目上 (只在根节点上消费, 子节点会先收到事件).
        if (!visible) Box(modifier = Modifier.fillMaxSize().blockPointerInput())
    }
}

@Composable
fun UBoxApp() {
    val backStack = remember { mutableStateListOf<Route>(Route.Main) }
    val tv by TvMode.isTV.collectAsStateWithLifecycle()
    BackHandler(enabled = backStack.size > 1) {
        backStack.removeAt(backStack.size - 1)
    }
    // 主界面 (栈底) 返回键: 非首页页签先回首页; 首页 2 秒内连按两次返回才退出 (对照 NovaBox MainActivity.doExit).
    // 注册在最前 => 优先级最低: 子页面/设置页/直播全屏等自己的 BackHandler 启用时先由它们消费.
    val exitContext = androidx.compose.ui.platform.LocalContext.current
    var lastBackAt by remember { mutableStateOf(0L) }
    val mainShellTab by AppShell.tabIndex.collectAsStateWithLifecycle()
    BackHandler(enabled = backStack.size == 1) {
        if (mainShellTab != AppShell.HOME_TAB) {
            AppShell.selectTab(AppShell.HOME_TAB)
            return@BackHandler
        }
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastBackAt < 2000L) {
            var ctx: android.content.Context? = exitContext
            while (ctx is android.content.ContextWrapper && ctx !is android.app.Activity) ctx = ctx.baseContext
            (ctx as? android.app.Activity)?.finishAndRemoveTask()
        } else {
            lastBackAt = now
            AppSnackbar.show("再按一次返回键退出APP")
        }
    }
    // 直播页内点"去设置": 页签切到设置 -> 关闭直播页, 回到外壳显示设置页.
    val shellTab by AppShell.tabIndex.collectAsStateWithLifecycle()
    LaunchedEffect(shellTab) {
        if (backStack.last() is Route.Live) backStack.removeAt(backStack.size - 1)
    }
    Box(modifier = Modifier.fillMaxSize()) {
        // 点播三端都是单页 (信息 + 源 + 剧集 + 播放, 可切全屏).
        // 带搜索词跳转: 不经过搜索页, 一次性压入 [搜索页(回填输入词), 结果页]:
        // 只有栈顶的结果页会被组合, 搜索页不会闪现; 从结果页返回时仍回到已回填输入词的搜索页.
        // (原先 TV 上先组合搜索页、再由其 LaunchedEffect 推结果页, 会闪一下搜索页.)
        val openSearchWithQuery: (String) -> Unit = { q ->
            val query = q.trim()
            if (query.isEmpty()) {
                backStack.add(Route.Search())
            } else {
                com.me.ubox.data.SearchHistory.record(query)
                backStack.add(Route.Search(initialQuery = query, autoSearch = false))
                backStack.add(Route.SearchResults(query = query))
            }
        }
        val openDetail: (String, String, String) -> Unit = { siteKey, vodId, name ->
            if (com.me.ubox.data.isSearchOnlyId(vodId)) {
                // 豆瓣片单等无详情条目 (id 为空 / msearch:): 按片名搜索, 而不是进空播放页.
                openSearchWithQuery(name)
            } else {
                backStack.add(Route.Vod(siteKey, vodId, name))
            }
        }
        val renderRoute: @Composable (Route) -> Unit = { route ->
        when (route) {
        Route.Main -> MainShell(
            tv = tv,
            onOpenDetail = openDetail,
            onOpenSearch = openSearchWithQuery,
            onOpenBrowse = { siteKey, tid ->
                backStack.add(Route.Browse(siteKey, tid))
            },
            onOpenFavorites = { backStack.add(Route.Favorites) },
            onOpenHistory = { backStack.add(Route.History) },
            onOpenLive = { backStack.add(Route.Live) },
            onOpenDownloads = { backStack.add(Route.Download) },
            onOpenSettings = { AppShell.selectTab(AppShell.SETTINGS_TAB) },
        )

        is Route.Browse -> RouteOwned {
            com.me.ubox.ui.browse.BrowseScreen(
                siteKey = route.siteKey,
                initialTid = route.initialTid,
                onBack = { backStack.removeAt(backStack.size - 1) },
                onOpenDetail = openDetail,
            )
        }

        is Route.Search -> RouteOwned {
            com.me.ubox.ui.search.SearchScreen(
                initialQuery = route.initialQuery,
                searchSiteKey = route.searchSiteKey,
                autoSearch = route.autoSearch,
                onBack = { backStack.removeAt(backStack.size - 1) },
                onSubmit = { q, siteKey ->
                    // 回填搜索页路由条目 (从结果页返回时恢复输入词与指定搜索源,
                    // 对照原版 etSearch 保留已搜文本), 再推结果页.
                    val idx = backStack.indexOfFirst { it is Route.Search }
                    if (idx >= 0) {
                        backStack[idx] = Route.Search(
                            initialQuery = q,
                            searchSiteKey = siteKey,
                            autoSearch = false,
                        )
                    }
                    backStack.add(Route.SearchResults(query = q, searchSiteKey = siteKey))
                },
            )
        }

        is Route.SearchResults -> {
            // 不包 RouteOwned: VM 走 Activity 级 store (key=query), 跳详情/播放页
            // 再返回时搜索协程与部分结果保留 (RouteOwned 的 pop clear 会切断搜索).
            com.me.ubox.ui.search.SearchResultsScreen(
                searchSiteKey = route.searchSiteKey,
                query = route.query,
                instanceId = route.instanceId,
                onBack = { backStack.removeAt(backStack.size - 1) },
                onOpenDetail = openDetail,
            )
        }

        Route.Favorites -> RouteOwned {
            com.me.ubox.ui.favorites.FavoritesScreen(
                onBack = { backStack.removeAt(backStack.size - 1) },
                onOpenDetail = openDetail,
            )
        }

        Route.History -> RouteOwned {
            com.me.ubox.ui.history.HistoryScreen(
                onBack = { backStack.removeAt(backStack.size - 1) },
                onOpenDetail = openDetail,
            )
        }

        Route.Live -> RouteOwned {
            // 独立页面: 无底部栏/左侧栏; 非全屏时自己让出系统栏, 全屏时铺满 (原先由外壳处理).
            val liveFullscreen by AppShell.liveFullscreen.collectAsStateWithLifecycle()
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(if (liveFullscreen) Color.Black else Color.Transparent)
                    .then(if (liveFullscreen) Modifier else Modifier.systemBarsPadding()),
            ) {
                com.me.ubox.ui.live.LiveScreen(
                    onGoSettings = { AppShell.selectTab(AppShell.SETTINGS_TAB) },
                )
            }
        }

        is Route.Vod -> RouteOwned {
            com.me.ubox.ui.vod.VodScreen(
                siteKey = route.siteKey,
                vodId = route.vodId,
                vodName = route.vodName,
                localPath = route.localPath,
                onBack = { backStack.removeAt(backStack.size - 1) },
                onSwitchSite = { siteKey, vodId, name ->
                    // 换源: pushReplacement (新站点重新拉详情)
                    backStack.removeAt(backStack.size - 1)
                    backStack.add(Route.Vod(siteKey, vodId, name))
                },
            )
        }

        Route.Download -> RouteOwned {
            com.me.ubox.ui.download.DownloadScreen(
                onBack = { backStack.removeAt(backStack.size - 1) },
                onPlayLocal = { task, ep ->
                    backStack.add(Route.Vod(
                        siteKey = task.siteKey,
                        vodId = task.vodId,
                        vodName = ep.name.ifEmpty { task.name },
                        localPath = ep.localPath,
                    ))
                },
            )
        }

        }
        }
        // 三端统一: 栈内所有页面保持组合, 只有栈顶可见 (返回时页面状态原样恢复; TV 另外恢复焦点, 见 KeptRoute).
        // key = 栈位置 + 路由: 栈顶换成别的路由 (换源 pushReplacement) 时新建页面;
        // 搜索页例外 —— 提交搜索会回填该条目的输入词 (路由对象变了, 页面不能重建丢掉状态).
        backStack.forEachIndexed { index, r ->
            key(index, if (r is Route.Search) "search" else r) {
                KeptRoute(visible = index == backStack.lastIndex) { renderRoute(r) }
            }
        }
    }
}

private data class TabSpec(
    val outlinedIcon: ImageVector,
    val filledIcon: ImageVector,
    val label: String,
)

private val tabSpecs = listOf(
    TabSpec(Icons.Outlined.Home, Icons.Filled.Home, "首页"),
    TabSpec(Icons.Outlined.Settings, Icons.Filled.Settings, "设置"),
)

/**
 * 应用外壳 (对照 Flutter 版 RootPage):
 *   手机 = 底部导航; 平板 = 左侧导航栏; TV (遥控器) = 无左侧栏,
 *   设置入口在首页右上角 (与 搜索/收藏/历史/直播 同排), 设置页顶部有返回首页.
 * 直播全屏时收起导航栏 (对照原版全屏直播).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainShell(
    tv: Boolean,
    onOpenDetail: (String, String, String) -> Unit,
    onOpenSearch: (String) -> Unit,
    onOpenBrowse: (String, String) -> Unit,
    onOpenFavorites: () -> Unit,
    onOpenHistory: () -> Unit,
    onOpenLive: () -> Unit,
    onOpenDownloads: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val tab by AppShell.tabIndex.collectAsStateWithLifecycle()
    // 导航栏 autofocus 只在首次成功聚焦前生效: 刚退出直播全屏时导航栏重建,
    // 不能抢走直播页刚还回的焦点 (对照 Flutter 版 _wasFullscreen 的可观测行为;
    // 不用布尔翻转是因为 Compose 的 LaunchedEffect(autofocus) 会在值变化时重新请求).
    var railFocusedOnce by remember { mutableStateOf(false) }

    val pages: List<@Composable () -> Unit> = listOf(
        {
            com.me.ubox.ui.home.HomeScreen(
                onOpenDetail = onOpenDetail,
                onOpenSearch = onOpenSearch,
                onOpenBrowse = onOpenBrowse,
                onOpenFavorites = onOpenFavorites,
                onOpenHistory = onOpenHistory,
                onOpenLive = onOpenLive,
                onOpenDownloads = onOpenDownloads,
                onOpenSettings = onOpenSettings,
            )
        },
        {
            com.me.ubox.ui.settings.SettingsScreen()
        },
    )

    if (!tv) {
        // ---------------- 手机: 底部导航 ----------------
        Scaffold(
            // 透出 UBoxTheme 的统一渐变背景, 亮/暗主题切换时导航栏与内容区底色一致.
            containerColor = Color.Transparent,
            bottomBar = {
                NavigationBar {
                    tabSpecs.forEachIndexed { i, spec ->
                        NavigationBarItem(
                            selected = tab == i,
                            onClick = { AppShell.selectTab(i) },
                            icon = {
                                Icon(
                                    imageVector = if (tab == i) spec.filledIcon else spec.outlinedIcon,
                                    contentDescription = spec.label,
                                )
                            },
                            label = { Text(spec.label) },
                        )
                    }
                }
            },
        ) { padding ->
            // Scaffold 的 padding 已包含状态栏 + 底部栏高度, 不能再叠加 statusBarsPadding
            // (否则顶部会多出一截空白).
            Box(modifier = Modifier.padding(padding)) {
                KeepAliveStack(index = tab, pages = pages)
            }
        }
        return
    }

    // ---------------- TV 布局: 左侧栏仅平板保留; 真 TV (遥控器) 无左侧栏 ----------------
    // KeepAliveStack 只在这一处调用: 全屏切换只增减 rail/标题行 (条件块不影响其后
    // 组合槽位), 页面组合不销毁 (对照 Flutter 版 _stackKey GlobalKey 的作用).
    // 全屏 (直播): 收起导航栏与标题栏, 页面铺满整屏.
    // 平板 (TV 布局 + 触摸) 的系统状态栏/导航栏是可见的, 这里没有 Scaffold 帮忙避让,
    // 必须自己让出系统栏 + 刘海区域; 真 TV 无系统栏 (且需要铺满), 不加.
    val remote by TvMode.isRemote.collectAsStateWithLifecycle()
    Row(
        modifier = Modifier
            .fillMaxSize()
            .then(
                if (remote) {
                    Modifier
                } else {
                    Modifier.windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout))
                }
            ),
    ) {
        // 左侧栏是平板专属; 真 TV 的设置入口在首页右上角 (见 HomeTopBar).
        if (!remote) {
            TvRail(
                tab = tab,
                autofocus = !railFocusedOnce,
                onFocused = { railFocusedOnce = true },
                onSelect = { AppShell.selectTab(it) },
            )
            VerticalDivider(thickness = 1.dp)
        }
        Column(modifier = Modifier.fillMaxSize()) {
            Box(modifier = Modifier.fillMaxSize()) {
                KeepAliveStack(index = tab, pages = pages)
            }
        }
    }
}

/** 消费所有指针事件: 不可见页挡在可见页下方, 空白区域的触摸不能穿透 (对照 IndexedStack 的 Offstage). */
private fun Modifier.blockPointerInput(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) {
            awaitPointerEvent().changes.forEach { it.consume() }
        }
    }
}

/**
 * 页签保活容器 (对照 Flutter IndexedStack + ExcludeFocus):
 * 2 个页面同时保持组合, 仅当前页可见 —— 切换页签不丢状态
 * (首页数据/滚动位置, 直播页播放进度与已拉取的源列表).
 *
 *   - 可见页在最上层 (zIndex), 不可见页 alpha=0 不绘制;
 *   - 不可见页拦截全部指针事件 (手机触摸);
 *   - 不可见页经 LocalPageVisible=false 退出焦点遍历 (TV 遥控器, 对照 ExcludeFocus;
 *     focusProperties 的 canFocus 对子树无效, 收口见 Components.kt 注释).
 */
@Composable
private fun KeepAliveStack(
    index: Int,
    pages: List<@Composable () -> Unit>,
) {
    // 整个外壳被路由栈里的上层页面盖住时 (TV 页面保活, 见 KeptRoute), 两个页签都不可见.
    val shellVisible = LocalPageVisible.current
    Box(modifier = Modifier.fillMaxSize()) {
        pages.forEachIndexed { i, page ->
            key(i) {
                val visible = shellVisible && i == index
                // 每个页签各自的焦点记忆: 设置页按返回键回首页 / 从上层页面返回外壳时,
                // 首页焦点回到离开前的控件 (例如首页右上角的"设置"按钮); 首次显示不恢复.
                val memory = remember { PageFocusMemory() }
                val wasHidden = remember { booleanArrayOf(i != index) }
                LaunchedEffect(visible) {
                    if (!visible) {
                        wasHidden[0] = true
                    } else if (wasHidden[0]) {
                        wasHidden[0] = false
                        memory.restore()
                    }
                }
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .zIndex(if (visible) 1f else 0f)
                        .graphicsLayer { alpha = if (visible) 1f else 0f }
                        .then(if (visible) Modifier else Modifier.blockPointerInput()),
                ) {
                    CompositionLocalProvider(
                        LocalPageVisible provides visible,
                        LocalPageFocusMemory provides memory,
                    ) {
                        page()
                    }
                }
            }
        }
    }
}

/** TV 左侧导航: 每项可聚焦; OK 键切换页签, 向右键进入内容区. */
@Composable
fun TvRail(
    tab: Int,
    autofocus: Boolean,
    onFocused: () -> Unit,
    onSelect: (Int) -> Unit,
) {
    val primary = MaterialTheme.colorScheme.primary
    val dark = com.me.ubox.ui.theme.LocalUboxDarkTheme.current
    val railTop = if (dark) Color(0xFF101823) else Color(0xFFEDF2F8)
    val railBottom = if (dark) Color(0xFF0B0F15) else Color(0xFFE3EAF3)
    val railInk = if (dark) Color.White.copy(alpha = 0.7f) else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f)
    Box(
        modifier = Modifier
            .width(112.dp)
            .fillMaxSize()
            .background(
                Brush.verticalGradient(0f to railTop, 1f to railBottom),
            ),
    ) {
        // 只保留两个导航按钮, 整体垂直居中.
        Column(
            modifier = Modifier.align(Alignment.Center),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            tabSpecs.forEachIndexed { i, spec ->
                val selected = tab == i
                Box {
                    // 选中项左侧 accent 指示条 (对照 TV 桌面导航惯例).
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .padding(start = 2.dp)
                            .size(width = 3.dp, height = 34.dp)
                            .background(
                                color = if (selected) primary else Color.Transparent,
                                shape = RoundedCornerShape(2.dp),
                            ),
                    )
                    com.me.ubox.ui.components.TvFocusable(
                        onTap = { onSelect(i) },
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        // 初始焦点落在当前选中的导航项上 (仅首次成功聚焦前, 见 MainShell 注释).
                        autofocus = autofocus && i == tab,
                        onFocusChanged = { focused -> if (focused) onFocused() },
                        radius = 14.dp,
                    ) {
                        Box(
                            modifier = Modifier
                                .height(72.dp)
                                .fillMaxSize()
                                .background(
                                    color = if (selected) {
                                        primary.copy(alpha = 0.18f)
                                    } else {
                                        Color.Transparent
                                    },
                                    shape = RoundedCornerShape(14.dp),
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Icon(
                                    imageVector = if (selected) spec.filledIcon else spec.outlinedIcon,
                                    contentDescription = null,
                                    modifier = Modifier.size(28.dp),
                                    tint = if (selected) primary else railInk,
                                )
                                Text(
                                    text = spec.label,
                                    style = MaterialTheme.typography.bodyMedium.copy(
                                        fontSize = 15.sp,
                                    ),
                                    fontWeight = if (selected) FontWeight.Bold else null,
                                    color = if (selected) MaterialTheme.colorScheme.onSurface else railInk,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
