package com.me.ubox.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material.icons.outlined.FileUpload
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.me.ubox.TvMode
import com.me.ubox.data.ConfigStore
import com.me.ubox.data.History
import com.me.ubox.data.ConfigCache
import com.me.ubox.data.HomePrefs
import com.me.ubox.data.SiteFilter
import com.me.ubox.data.ThemePrefs
import com.me.ubox.data.VodPrefs
import com.me.ubox.ui.dialogs.SiteBlacklistSheet
import com.me.ubox.data.WatchProgress
import com.me.ubox.data.live.LiveStore
import com.me.ubox.danmaku.DanmakuApi
import com.me.ubox.danmaku.DanmakuManager
import com.me.ubox.danmaku.DanmuSettings
import com.me.ubox.engine.EngineClient
import com.me.ubox.player.IjkCore
import com.me.ubox.player.SoftDecoder
import com.me.ubox.ui.AppShell
import com.me.ubox.ui.AppSnackbar
import com.me.ubox.ui.components.SectionHeader
import com.me.ubox.ui.components.TvDialogButton
import com.me.ubox.ui.components.TvFocusable
import com.me.ubox.ui.components.pageFocusGuard
import com.me.ubox.ui.components.rememberTvInputState
import com.me.ubox.ui.components.tvConfirmKeyboard
import com.me.ubox.ui.dialogs.DanmuApiDialog
import com.me.ubox.ui.dialogs.DanmuFullSettingDialog
import com.me.ubox.ui.dialogs.InfoDialog
import com.me.ubox.ui.dialogs.SinglePickSheet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 设置页 (对照 Flutter 版 settings_page.dart):
 * 点播/直播配置入口 (点条目弹窗内编辑), 首页数据, TV 模式, 弹幕, 引擎信息/清理.
 */
@Composable
fun SettingsScreen() {
    val tv by TvMode.isTV.collectAsStateWithLifecycle()
    val remoteMode by TvMode.isRemote.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    val loaded = ConfigStore.loaded.value
    val lines by remember {
        mutableStateOf(ConfigStore.loadLines())
    }
    // 首页列表数据 / 弹幕设置的变化驱动本页刷新 (对照 Flutter 的两个 ValueListenableBuilder;
    // 这些值是 @Volatile 直读, 不收集 revision 的话切完开关 UI 不刷新).
    val homeRec by HomePrefs.recNotifier.collectAsStateWithLifecycle()
    val danmuRevision by DanmuSettings.revision.collectAsStateWithLifecycle()

    var urlInput by remember { mutableStateOf(ConfigStore.loadUrl()) }
    var liveUrlInput by remember { mutableStateOf(LiveStore.liveUrl.value) }
    // 配置/直播源的名称 (选填): 有名称时设置页显示名称, 否则显示链接.
    var nameInput by remember {
        mutableStateOf(com.me.ubox.data.UrlHistory.nameOf(com.me.ubox.data.UrlHistory.KIND_CONFIG, ConfigStore.loadUrl()))
    }
    var liveNameInput by remember {
        mutableStateOf(com.me.ubox.data.UrlHistory.nameOf(com.me.ubox.data.UrlHistory.KIND_LIVE, LiveStore.liveUrl.value))
    }
    // 点播/直播/采集站配置弹窗
    var showVodDialog by remember { mutableStateOf(false) }
    var showLiveDialog by remember { mutableStateOf(false) }
    var showApiDialog by remember { mutableStateOf(false) }
    var apiUrlInput by remember { mutableStateOf(com.me.ubox.data.ApiSourceStore.url.value) }
    val apiUrlNow by com.me.ubox.data.ApiSourceStore.url.collectAsStateWithLifecycle()
    val apiEnabled by com.me.ubox.data.ApiSourceStore.enabled.collectAsStateWithLifecycle()
    val apiSites by com.me.ubox.data.ApiSourceStore.sites.collectAsStateWithLifecycle()
    LaunchedEffect(apiUrlNow) { apiUrlInput = apiUrlNow }
    // 历史弹窗: null = 关闭, 否则为 UrlHistory.KIND_*
    var historyKind by remember { mutableStateOf<String?>(null) }
    // "点播源"弹窗: 当前点播配置自带的直播源列表
    var showVodLives by remember { mutableStateOf(false) }
    // 直播源被自动应用 (点播配置自带) 或在别处变化时, 同步输入框与名称.
    val liveUrlNow by LiveStore.liveUrl.collectAsStateWithLifecycle()
    LaunchedEffect(liveUrlNow) {
        if (liveUrlInput.trim() != liveUrlNow) {
            liveUrlInput = liveUrlNow
            liveNameInput = com.me.ubox.data.UrlHistory.nameOf(com.me.ubox.data.UrlHistory.KIND_LIVE, liveUrlNow)
        }
    }
    var busy by remember { mutableStateOf(false) }
    var engine by remember { mutableStateOf("") }
    var showHomeRecPicker by remember { mutableStateOf(false) }
    var showSiteFilter by remember { mutableStateOf(false) }
    val castReceiverOn by com.me.ubox.data.CastPrefs.receiverEnabled.collectAsStateWithLifecycle()
    val cacheOn by ConfigCache.enabled.collectAsStateWithLifecycle()
    val cacheRevision by ConfigCache.revision.collectAsStateWithLifecycle()
    val siteBlacklist by SiteFilter.keywords.collectAsStateWithLifecycle()
    var showTvModePicker by remember { mutableStateOf(false) }
    var showThemePicker by remember { mutableStateOf(false) }
    val themeMode by ThemePrefs.mode.collectAsStateWithLifecycle()
    // 解码方式弹层: null = 关闭, false = 点播, true = 直播
    var decoderPicker by remember { mutableStateOf<Boolean?>(null) }
    val hasWallpaper = com.me.ubox.ui.theme.LocalUboxWallpaper.current != null
    val vodDecoder by com.me.ubox.player.DecoderPrefs.vodMode.collectAsStateWithLifecycle()
    val liveDecoder by com.me.ubox.player.DecoderPrefs.liveMode.collectAsStateWithLifecycle()
    val softState by SoftDecoder.state.collectAsStateWithLifecycle()
    val softError by SoftDecoder.lastError.collectAsStateWithLifecycle()
    val ijkState by IjkCore.state.collectAsStateWithLifecycle()
    val ijkError by IjkCore.lastError.collectAsStateWithLifecycle()
    val autoSwitchLine by VodPrefs.autoSwitchLine.collectAsStateWithLifecycle()
    var showDanmuSetting by remember { mutableStateOf(false) }
    var showDanmuApi by remember { mutableStateOf(false) }
    var showEngineLog by remember { mutableStateOf(false) }
    var engineLogText by remember { mutableStateOf("") }
    val engineLogOn by com.me.ubox.data.LogPrefs.engineLogEnabled.collectAsStateWithLifecycle()
    // 背景壁纸与备份/还原的文件选择器、弹窗状态 (见 DataAndWallpaper.kt).
    val dataUi = rememberDataUiState()

    fun say(msg: String) {
        AppSnackbar.show(msg)
    }

    suspend fun applyConfigInput(input: String, keepLines: Boolean): Boolean {
        val text = input.trim()
        if (text.isEmpty()) {
            ConfigStore.saveUrl("")
            ConfigStore.saveLines(emptyList(), "")
            ConfigStore.markLoaded(null)
            withContext(Dispatchers.IO) {
                EngineClient.unload()
                com.me.ubox.data.ConfigCleaner.cleanOldConfigFiles(null)
            }
            busy = false
            say("配置已清除")
            return false
        }
        busy = true
        say("应用配置中...")
        val oldUrl = ConfigStore.loadUrl()
        val (ok, msg) = ConfigStore.applyInput(
            input,
            keepLines = if (keepLines) ConfigStore.loadLines() else emptyList(),
        )
        busy = false
        say(msg)
        if (ok) {
            com.me.ubox.data.UrlHistory.record(com.me.ubox.data.UrlHistory.KIND_CONFIG, text)
            com.me.ubox.data.UrlHistory.setName(com.me.ubox.data.UrlHistory.KIND_CONFIG, text, nameInput)
            // 应用后地址可能被规范化 (补 http:// 等), 同步记一份, 重启后仍能显示名称.
            com.me.ubox.data.UrlHistory.setName(com.me.ubox.data.UrlHistory.KIND_CONFIG, ConfigStore.loadUrl(), nameInput)
        }
        // 配置 URL 实际变化才重启 (对照原版 !oldApi.equals(url) 判断, 相同配置
        // 重复应用不重启): 只刷 StateFlow 的话, 返回栈里的详情/播放页与各 VM
        // 缓存仍持旧站源数据 (原版 ModelSettingFragment 对此整体重启应用).
        if (ok && oldUrl != ConfigStore.loadUrl()) {
            restartAppAfterConfigChanged(context, cleanOld = true)
        }
        return ok
    }

    /** 引擎信息 (ip + proxy), 清理缓存后重新拉取 (对照 Flutter _refreshInfo). */
    suspend fun refreshEngine() {
        engine = withContext(Dispatchers.IO) {
            val ip = EngineClient.getIp()
            val proxy = EngineClient.proxyUrl(true)
            if (ip.isEmpty()) "引擎未就绪" else "$ip\n$proxy"
        }
    }

    /**
     * 更新本地缓存: 配置与直播源各强制联网拉取一次并覆盖缓存.
     * 配置内容有变化时重启应用 (与换配置一致, 保证各页/引擎拿到新站源).
     */
    suspend fun updateCache() {
        busy = true
        say("更新缓存中...")
        val parts = mutableListOf<String>()
        var allOk = true
        var configChanged = false
        val cfgUrl = ConfigStore.loadUrl()
        if (cfgUrl.isNotEmpty()) {
            val old = ConfigCache.peek(ConfigCache.KIND_TVBOX, cfgUrl)?.text
            val (ok, msg) = ConfigStore.applyInput(cfgUrl)
            allOk = allOk && ok
            parts.add("配置: ${msg.lineSequence().first()}")
            if (ok && old != null) {
                val now = ConfigCache.peek(ConfigCache.KIND_TVBOX, ConfigStore.loadUrl())?.text
                configChanged = now != null && now != old
            }
        }
        val liveUrl = LiveStore.liveUrl.value
        if (liveUrl.isNotEmpty()) {
            val (ok, msg, _) = LiveStore.fetchAndParse(liveUrl, useCache = false)
            allOk = allOk && ok
            parts.add("直播: ${msg.lineSequence().first()}")
            if (ok) LiveStore.notifyReload()
        }
        busy = false
        if (parts.isEmpty()) {
            say("没有可更新的内容, 请先导入配置或保存直播源")
            return
        }
        say(parts.joinToString("\n"))
        if (configChanged) restartAppAfterConfigChanged(context, cleanOld = false)
    }

    fun saveLiveUrl() {
        // 保存前 trim (对照 Flutter _saveLiveUrl: _liveUrlCtrl.text.trim()).
        val changed = LiveStore.setLiveUrl(liveUrlInput.trim())
        val oldName = com.me.ubox.data.UrlHistory.nameOf(com.me.ubox.data.UrlHistory.KIND_LIVE, liveUrlInput)
        val nameChanged = liveUrlInput.trim().isNotEmpty() && oldName != liveNameInput.trim()
        com.me.ubox.data.UrlHistory.setName(com.me.ubox.data.UrlHistory.KIND_LIVE, liveUrlInput, liveNameInput)
        say(
            if (changed || nameChanged) {
                if (liveUrlInput.trim().isEmpty()) "直播源已清除" else "直播源已保存"
            } else {
                "直播源无变化"
            },
        )
    }

    LaunchedEffect(Unit) { refreshEngine() }

    // 真 TV 无左侧栏, 且页面里不放"返回首页"按钮 —— 一律用遥控器返回键回首页
    // (平板走左侧栏, 手机走底部导航). 每次切到设置页把焦点落到第一个设置项
    // (KeepAliveStack 的隐藏页不抢焦点).
    val shellTab by AppShell.tabIndex.collectAsStateWithLifecycle()
    val firstItemRequester = remember { FocusRequester() }
    LaunchedEffect(shellTab) {
        if (remoteMode && shellTab == AppShell.SETTINGS_TAB) {
            repeat(8) {
                androidx.compose.runtime.withFrameNanos { }
                val ok = try {
                    firstItemRequester.requestFocus()
                    true
                } catch (_: IllegalStateException) {
                    false
                }
                if (ok) return@LaunchedEffect
            }
        }
    }

    val anyDialog = showSiteFilter || showHomeRecPicker || showTvModePicker ||
        showThemePicker || decoderPicker != null || showDanmuSetting || showDanmuApi ||
        showEngineLog || showVodDialog || showLiveDialog || showVodLives || historyKind != null

    // TV 设置页的返回键: 有弹层先收弹层, 否则回首页.
    // 这里必须是"一个" BackHandler 内部按优先级分支 —— 多个 BackHandler 的生效顺序
    // 取决于注册顺序, 拆开会不可控.
    BackHandler(enabled = remoteMode && shellTab == AppShell.SETTINGS_TAB) {
        when {
            anyDialog -> {
                showSiteFilter = false
                showHomeRecPicker = false
                showTvModePicker = false
                showThemePicker = false
                decoderPicker = null
                showDanmuSetting = false
                showDanmuApi = false
                showEngineLog = false
                showVodDialog = false
                showLiveDialog = false
                showVodLives = false
                historyKind = null
            }
            else -> AppShell.selectTab(AppShell.HOME_TAB)
        }
    }

    val divider: @Composable () -> Unit = {
        HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))
    }

    // ---------------- 点播 ----------------
    val vodSection: @Composable () -> Unit = {
        SectionHeader("点播")
        Spacer(Modifier.height(6.dp))
        ListItem(
            headlineContent = { Text("点播配置") },
            supportingContent = {
                Text(
                    urlInput.trim().let { u -> if (u.isEmpty()) "未设置" else nameInput.trim().ifEmpty { u } },
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
            },
            leadingContent = { Icon(Icons.Filled.Tune, contentDescription = null) },
            trailingContent = { Icon(Icons.Filled.Tune, contentDescription = null) },
            colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
            // focusRequester 必须放在 clickable(可聚焦节点)"之前"才会绑定到它;
            // 原先写在 clickable 之后, 绑定不到任何焦点目标, requestFocus 一直失败,
            // 进入设置页后遥控器没有初始焦点, 看不到也移不动.
            modifier = Modifier.clickableSetting(firstItemRequester) { showVodDialog = true },
        )
        // 线路列表
        val currentLines = loaded?.lines ?: lines
        if (currentLines.isNotEmpty()) {
            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
            SectionHeader("线路 (${currentLines.size})")
            for (line in currentLines) {
                val switchLine: () -> Unit = {
                    scope.launch {
                        // 已在当前线路只提示 (对照 Flutter _switchLine: _say('当前已在 ...')).
                        if (line.url == loaded?.url) {
                            say("当前已在 \"${line.name}\" 线路")
                            return@launch
                        }
                        val ok = applyConfigInput(line.url, keepLines = true)
                        if (ok) urlInput = line.url
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth().clickableSetting(onClick = switchLine),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(
                        selected = line.url == loaded?.url,
                        onClick = null,
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(line.name, maxLines = 1, style = MaterialTheme.typography.bodyMedium)
                        Text(
                            text = line.url,
                            maxLines = 1,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
            }
        }
    }

    // ---------------- 直播 ----------------
    val liveSection: @Composable () -> Unit = {
        SectionHeader("直播")
        Spacer(Modifier.height(6.dp))
        ListItem(
            headlineContent = { Text("直播源设置") },
            supportingContent = {
                Text(
                    liveUrlInput.trim().let { u -> if (u.isEmpty()) "未设置" else liveNameInput.trim().ifEmpty { u } },
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
            },
            leadingContent = { Icon(Icons.Filled.Link, contentDescription = null) },
            trailingContent = { Icon(Icons.Filled.Tune, contentDescription = null) },
            colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.clickableSetting { showLiveDialog = true },
        )
    }

    // ---------------- 采集站 ----------------
    val apiSection: @Composable () -> Unit = {
        SectionHeader("采集站")
        Spacer(Modifier.height(6.dp))
        ListItem(
            headlineContent = { Text("采集站配置") },
            supportingContent = {
                Text(
                    apiUrlNow.trim().let { u ->
                        if (u.isEmpty()) "未设置 (导入 JSON 链接)"
                        else "${apiSites.size} 个采集站 · ${com.me.ubox.data.UrlHistory.displayOf(com.me.ubox.data.UrlHistory.KIND_API, u)}"
                    },
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
            },
            leadingContent = { Icon(Icons.Filled.Link, contentDescription = null) },
            trailingContent = { Icon(Icons.Filled.Tune, contentDescription = null) },
            colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.clickableSetting { showApiDialog = true },
        )
        SwitchRow(
            title = "搜索时启用采集站",
            checked = apiEnabled,
            onCheckedChange = { com.me.ubox.data.ApiSourceStore.setEnabled(it) },
        )
    }

    // ---------------- 缓存 ----------------
    val cacheSection: @Composable () -> Unit = {
        SectionHeader("缓存")
        Spacer(Modifier.height(6.dp))
        SwitchRow(
            title = "缓存配置到本地",
            checked = cacheOn,
            onCheckedChange = { v ->
                ConfigCache.setEnabled(v)
                // 开启时立即联网拉一次建立缓存; 关闭时缓存已清空.
                if (v) scope.launch { updateCache() }
            },
        )
        if (cacheOn) {
            val fmt = remember { java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault()) }
            val cfgTime = remember(cacheRevision) { ConfigCache.timeOf(ConfigCache.KIND_TVBOX) }
            val liveTime = remember(cacheRevision) { ConfigCache.timeOf(ConfigCache.KIND_LIVE) }
            Text(
                text = "配置缓存: " + (if (cfgTime > 0) fmt.format(java.util.Date(cfgTime)) else "无") +
                    "    直播缓存: " + (if (liveTime > 0) fmt.format(java.util.Date(liveTime)) else "无"),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
            Spacer(Modifier.height(6.dp))
            Row {
                SettingsActionButton(
                    label = "更新缓存",
                    filled = true,
                    enabled = !busy,
                    onClick = { scope.launch { updateCache() } },
                )
            }
        }
    }

    // ---------------- 首页 ----------------
    val homeSection: @Composable () -> Unit = {
        SectionHeader("首页")
        Spacer(Modifier.height(6.dp))
        // 原版 ModelSettingFragment.llHomeRec: 首页列表数据三选一.
        ListItem(
            headlineContent = { Text("首页列表数据") },
            supportingContent = { Text(HomePrefs.recName(homeRec)) },
            leadingContent = { Icon(Icons.Outlined.Home, contentDescription = null) },
            trailingContent = { Icon(Icons.Filled.Tune, contentDescription = null) },
            colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.clickableSetting { showHomeRecPicker = true },
        )
        // 站源黑名单: 名称命中关键词的源, 首页/搜索/换源都不使用; 换配置不会清空.
        run {
            val all = loaded?.sites?.filter { it.isRealSource } ?: emptyList()
            val blocked = all.count { SiteFilter.isBlocked(it, siteBlacklist) }
            ListItem(
                headlineContent = { Text("站源黑名单") },
                supportingContent = {
                    Text(
                        when {
                            siteBlacklist.isEmpty() -> "未设置 (使用全部源)"
                            all.isEmpty() -> "${siteBlacklist.size} 个关键词 (导入配置后生效)"
                            else -> "${siteBlacklist.size} 个关键词, 当前屏蔽 $blocked / ${all.size} 个源"
                        },
                    )
                },
                leadingContent = { Icon(Icons.Filled.Tune, contentDescription = null) },
                colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier.clickableSetting { showSiteFilter = true },
            )
        }
    }

    // ---------------- 界面 ----------------
    val uiSection: @Composable () -> Unit = {
        SectionHeader("界面")
        Spacer(Modifier.height(6.dp))
        ListItem(
            headlineContent = { Text("界面模式") },
            supportingContent = { Text(TvMode.currentLabel()) },
            leadingContent = { Icon(Icons.Filled.Tv, contentDescription = null) },
            trailingContent = { Icon(Icons.Filled.Tune, contentDescription = null) },
            colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.clickableSetting { showTvModePicker = true },
        )
        // 主题模式: 跟随系统 / 浅色 / 深色, 手机/平板/TV 三端共用, 即时生效并持久化.
        ListItem(
            headlineContent = { Text("主题模式") },
            supportingContent = { Text(ThemePrefs.label(themeMode)) },
            leadingContent = { Icon(Icons.Outlined.Palette, contentDescription = null) },
            trailingContent = { Icon(Icons.Filled.Tune, contentDescription = null) },
            colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.clickableSetting { showThemePicker = true },
        )
        ListItem(
            headlineContent = { Text("背景壁纸") },
            supportingContent = {
                Text(if (hasWallpaper) "自定义图片 (切换主题模式后恢复默认)" else "默认背景")
            },
            leadingContent = { Icon(Icons.Outlined.Image, contentDescription = null) },
            trailingContent = { Icon(Icons.Filled.Tune, contentDescription = null) },
            colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.clickableSetting { dataUi.onWallpaperClick() },
        )
        if (hasWallpaper) {
            SwitchRow(
                title = "背景蒙版",
                subtitle = "在图片上压一层半透明的深色/浅色, 避免文字看不清",
                icon = Icons.Outlined.Image,
                checked = com.me.ubox.ui.theme.LocalUboxWallpaperScrim.current,
                onCheckedChange = { com.me.ubox.data.Wallpaper.setScrim(it) },
            )
        }
        // TV 投屏接收: 仅 TV 模式显示, 默认开启; 关闭后本机不再作为 DLNA 被投屏端, 并结束当前投屏播放.
        if (remoteMode) {
            SwitchRow(
                title = "TV 投屏接收",
                subtitle = "允许其他设备投屏到本机",
                icon = Icons.Filled.Tv,
                checked = castReceiverOn,
                onCheckedChange = { v -> com.me.ubox.data.CastPrefs.setReceiverEnabled(v) },
            )
        }
    }

    // ---------------- 播放 ----------------
    val playSection: @Composable () -> Unit = {
        SectionHeader("播放")
        Spacer(Modifier.height(6.dp))
        ListItem(
            headlineContent = { Text("点播解码") },
            supportingContent = {
                Text(com.me.ubox.player.DecoderPrefs.label(vodDecoder))
            },
            leadingContent = { Icon(Icons.Filled.Memory, contentDescription = null) },
            trailingContent = { Icon(Icons.Filled.Tune, contentDescription = null) },
            colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.clickableSetting { decoderPicker = false },
        )
        ListItem(
            headlineContent = { Text("直播解码") },
            supportingContent = {
                Text(com.me.ubox.player.DecoderPrefs.label(liveDecoder))
            },
            leadingContent = { Icon(Icons.Filled.Memory, contentDescription = null) },
            trailingContent = { Icon(Icons.Filled.Tune, contentDescription = null) },
            colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.clickableSetting { decoderPicker = true },
        )
        ListItem(
            headlineContent = { Text("软解组件") },
            supportingContent = {
                Text(
                    when (softState) {
                        SoftDecoder.State.MISSING -> "未下载, 点击下载"
                        SoftDecoder.State.DOWNLOADING -> "下载中…"
                        SoftDecoder.State.READY -> "已就绪"
                        SoftDecoder.State.FAILED ->
                            if (softError.isNullOrBlank()) "下载或加载失败, 点击重试"
                            else "下载或加载失败: $softError, 点击重试"
                        SoftDecoder.State.UNSUPPORTED -> "当前设备架构不支持"
                    },
                )
            },
            leadingContent = { Icon(Icons.Filled.Memory, contentDescription = null) },
            colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.clickableSetting { SoftDecoder.ensure() },
        )
        ListItem(
            headlineContent = { Text("IJK 组件") },
            supportingContent = {
                Text(
                    when (ijkState) {
                        IjkCore.State.MISSING -> "未下载, 点击下载 (IJK 硬解/软解需要)"
                        IjkCore.State.DOWNLOADING -> "下载中…"
                        IjkCore.State.READY -> "已就绪"
                        IjkCore.State.FAILED ->
                            if (ijkError.isNullOrBlank()) "下载或加载失败, 点击重试"
                            else "下载或加载失败: $ijkError, 点击重试"
                        IjkCore.State.UNSUPPORTED -> "当前设备架构不支持"
                    },
                )
            },
            leadingContent = { Icon(Icons.Filled.Memory, contentDescription = null) },
            colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.clickableSetting { IjkCore.ensure() },
        )
        SwitchRow(
            title = "播放失败自动换线路",
            subtitle = "点播播放失败时自动尝试下一条线路",
            checked = autoSwitchLine,
            onCheckedChange = { v -> VodPrefs.setAutoSwitchLine(v) },
        )
    }

    // ---------------- 弹幕 ----------------
    // 弹幕区: revision 变化时重读设置 (对照 Flutter ValueListenableBuilder(revision)).
    val danmuSection: @Composable () -> Unit = {
        SectionHeader("弹幕")
        Spacer(Modifier.height(6.dp))
        val danmuOpen = remember(danmuRevision) { DanmuSettings.open }
        val danmuRandom = remember(danmuRevision) { DanmuSettings.randomColor }
        val danmuApiText = remember(danmuRevision) {
            DanmakuApi.getDisplayApiUrl().ifEmpty { "内置弹幕库 (腾讯 / 爱奇艺 / 优酷 / 芒果 / B站)" }
        }
        SwitchRow(
            title = "弹幕开关",
            subtitle = "播放时自动搜索并加载弹幕",
            checked = danmuOpen,
            onCheckedChange = { v ->
                DanmuSettings.setOpen(v)
                DanmakuManager.applySettings()
            },
        )
        ListItem(
            headlineContent = { Text("弹幕设置") },
            supportingContent = { Text("字号 / 行数 / 速度 / 透明度 / 行间距 / 顶部边距") },
            leadingContent = { Icon(Icons.Filled.Tune, contentDescription = null) },
            trailingContent = { Icon(Icons.Filled.Tune, contentDescription = null) },
            colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.clickableSetting { showDanmuSetting = true },
        )
        ListItem(
            headlineContent = { Text("弹幕地址") },
            supportingContent = { Text(danmuApiText) },
            leadingContent = { Icon(Icons.Filled.Link, contentDescription = null) },
            trailingContent = { Icon(Icons.Filled.Tune, contentDescription = null) },
            colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.clickableSetting { showDanmuApi = true },
        )
        SwitchRow(
            title = "随机颜色",
            subtitle = "弹幕文字随机取色 (忽略原配色)",
            checked = danmuRandom,
            onCheckedChange = { v -> DanmuSettings.setRandomColor(v) },
        )
    }

    // ---------------- 引擎 ----------------
    val engineSection: @Composable () -> Unit = {
        SectionHeader("引擎")
        Spacer(Modifier.height(6.dp))
        Text(
            text = engine.ifEmpty { "..." },
            style = MaterialTheme.typography.bodySmall,
        )
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SettingsActionButton(
                label = "清理引擎缓存",
                enabled = !busy,
                onClick = {
                    scope.launch {
                        busy = true
                        EngineClient.unload()
                        try {
                            val jar = File(context.filesDir, "main.jar")
                            if (jar.exists()) jar.delete()
                            // 本地缓存模式会复用已下载的主 jar, 清理时一并删除以便重新下载.
                            context.filesDir.listFiles { f ->
                                f.name.startsWith("main_") && f.name.endsWith(".jar")
                            }?.forEach { it.delete() }
                        } catch (_: Exception) {
                        }
                        ConfigStore.saveUrl(urlInput.trim())
                        ConfigStore.markLoaded(null)
                        busy = false
                        say("已清理 jar/js 引擎缓存")
                        // 清理后重新拉取引擎信息 (对照 Flutter: _engine = ''; await _refreshInfo()).
                        refreshEngine()
                    }
                },
            )
            SettingsActionButton(
                label = "清除观看数据",
                enabled = !busy,
                onClick = {
                    scope.launch {
                        busy = true
                        History.clearAll()
                        WatchProgress.clearAll()
                        com.me.ubox.data.Ctx.prefs.edit().remove("favorites").apply()
                        busy = false
                        say("收藏/历史/播放进度已清除")
                    }
                },
            )
        }
        Spacer(Modifier.height(6.dp))
        SwitchRow(
            title = "引擎日志",
            subtitle = "记录引擎运行日志, 排查问题时打开",
            icon = Icons.Outlined.Description,
            checked = engineLogOn,
            onCheckedChange = { v -> com.me.ubox.data.LogPrefs.setEngineLogEnabled(v) },
        )
        Spacer(Modifier.height(6.dp))
        SettingsActionButton(
            label = "查看引擎日志",
            enabled = !busy,
            onClick = {
                scope.launch {
                    engineLogText = withContext(Dispatchers.IO) {
                        try {
                            val file = File(context.filesDir, "engine.log")
                            if (file.exists()) file.readText() else ""
                        } catch (_: Exception) {
                            ""
                        }
                    }
                    showEngineLog = true
                }
            },
        )
    }

    // ---------------- 备份与还原 ----------------
    val backupSection: @Composable () -> Unit = {
        SectionHeader("备份与还原")
        Spacer(Modifier.height(6.dp))
        ListItem(
            headlineContent = { Text("备份数据") },
            supportingContent = { Text("导出设置 / 配置 / 观看历史 / 收藏到数据文件") },
            leadingContent = { Icon(Icons.Outlined.FileUpload, contentDescription = null) },
            colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.clickableSetting { dataUi.backup() },
        )
        ListItem(
            headlineContent = { Text("还原数据") },
            supportingContent = { Text("从数据文件覆盖恢复, 完成后自动重启") },
            leadingContent = { Icon(Icons.Outlined.FileDownload, contentDescription = null) },
            colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.clickableSetting { dataUi.restore() },
        )
    }

    // ---------------- 关于 ----------------
    val aboutSection: @Composable () -> Unit = {
        SectionHeader("关于")
        Spacer(Modifier.height(6.dp))
        Text(
            text = "UBox (Jetpack Compose 版)\n" +
                "播放器: ExoPlayer (media3)\n" +
                "爬虫引擎: QuickJS + OkHttp (Kotlin)\n" +
                "本地代理端口: 9978",
            style = MaterialTheme.typography.bodySmall,
        )
        Spacer(Modifier.height(24.dp))
    }

    if (tv) {
        // TV / 平板: 双列布局 (左 = 点播/直播/采集站/缓存/首页, 右 = 界面/播放/弹幕/备份与还原/引擎/关于).
        Row(modifier = Modifier.fillMaxSize().padding(all = 12.dp)) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(com.me.ubox.ui.components.TvFocusRoom), // 在滚动容器内侧留边, 焦点放大不被裁
            ) {
                vodSection()
                divider()
                liveSection()
                divider()
                apiSection()
                divider()
                cacheSection()
                divider()
                homeSection()
                Spacer(Modifier.height(24.dp))
            }
            Spacer(Modifier.width(16.dp))
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(com.me.ubox.ui.components.TvFocusRoom),
            ) {
                uiSection()
                divider()
                playSection()
                divider()
                danmuSection()
                divider()
                backupSection()
                divider()
                engineSection()
                divider()
                aboutSection()
            }
        }
    } else {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(all = 12.dp),
        ) {
            vodSection()
            divider()
            liveSection()
            divider()
            apiSection()
            divider()
            cacheSection()
            divider()
            homeSection()
            divider()
            uiSection()
            divider()
            playSection()
            divider()
            danmuSection()
            divider()
            backupSection()
            divider()
            engineSection()
            divider()
            aboutSection()
        }
    }

    DataUiDialogs(dataUi)

    if (showVodDialog) {
        VodConfigDialog(
            urlInput = urlInput,
            onUrlInput = { urlInput = it },
            nameInput = nameInput,
            onNameInput = { nameInput = it },
            busy = busy,
            onSave = { scope.launch { applyConfigInput(urlInput, false) } },
            onHistory = { historyKind = com.me.ubox.data.UrlHistory.KIND_CONFIG },
            onDismiss = { showVodDialog = false },
        )
    }
    if (showLiveDialog) {
        LiveConfigDialog(
            liveUrlInput = liveUrlInput,
            onLiveUrlInput = { liveUrlInput = it },
            nameInput = liveNameInput,
            onNameInput = { liveNameInput = it },
            onSave = { saveLiveUrl() },
            onHistory = { historyKind = com.me.ubox.data.UrlHistory.KIND_LIVE },
            onVodLives = { showVodLives = true },
            onDismiss = { showLiveDialog = false },
        )
    }
    if (showApiDialog) {
        ApiSourceDialog(
            urlInput = apiUrlInput,
            onUrlInput = { apiUrlInput = it },
            busy = busy,
            onSave = {
                scope.launch {
                    busy = true
                    val (_, msg) = com.me.ubox.data.ApiSourceStore.applyInput(apiUrlInput)
                    busy = false
                    say(msg)
                }
            },
            onClear = {
                scope.launch {
                    com.me.ubox.data.ApiSourceStore.clear()
                    apiUrlInput = ""
                    say("采集站配置已清除")
                }
            },
            onHistory = { historyKind = com.me.ubox.data.UrlHistory.KIND_API },
            onDismiss = { showApiDialog = false },
        )
    }
    if (showVodLives) {
        VodLivesDialog(
            lives = ConfigStore.loaded.value?.lives ?: emptyList(),
            onPick = { entry ->
                liveUrlInput = entry.url
                liveNameInput = entry.name
                saveLiveUrl()
                showVodLives = false
            },
            onDismiss = { showVodLives = false },
        )
    }
    historyKind?.let { kind ->
        UrlHistoryDialog(
            kind = kind,
            onPick = { v ->
                val name = com.me.ubox.data.UrlHistory.nameOf(kind, v)
                when (kind) {
                    com.me.ubox.data.UrlHistory.KIND_CONFIG -> {
                        urlInput = v
                        nameInput = name
                    }
                    com.me.ubox.data.UrlHistory.KIND_LIVE -> {
                        liveUrlInput = v
                        liveNameInput = name
                    }
                    com.me.ubox.data.UrlHistory.KIND_API -> apiUrlInput = v
                }
                historyKind = null
            },
            onDismiss = { historyKind = null },
        )
    }

    if (showSiteFilter) {
        SiteBlacklistSheet(
            sites = loaded?.sites?.filter { it.isRealSource } ?: emptyList(),
            keywords = siteBlacklist,
            onAdd = { SiteFilter.add(it) },
            onRemove = { SiteFilter.remove(it) },
            onDismiss = { showSiteFilter = false },
        )
    }
    if (showHomeRecPicker) {
        val options = listOf(0, 1, 2)
        SinglePickSheet(
            title = "请选择首页列表数据",
            items = options,
            labelOf = { HomePrefs.recName(it) },
            current = homeRec,
            isSelected = { it == homeRec },
            onPick = { picked ->
                showHomeRecPicker = false
                HomePrefs.setHomeRec(picked)
            },
            onDismiss = { showHomeRecPicker = false },
        )
    }
    if (showTvModePicker) {
        val options = listOf("auto", "on", "pad", "off")
        SinglePickSheet(
            title = "界面模式",
            items = options,
            labelOf = { TvMode.overrideLabel(it) },
            current = TvMode.override,
            isSelected = { it == TvMode.override },
            onPick = { picked ->
                showTvModePicker = false
                TvMode.setOverride(picked)
            },
            onDismiss = { showTvModePicker = false },
        )
    }
    if (showThemePicker) {
        val options = listOf(
            ThemePrefs.MODE_FOLLOW_SYSTEM,
            ThemePrefs.MODE_LIGHT,
            ThemePrefs.MODE_DARK,
        )
        SinglePickSheet(
            title = "主题模式",
            items = options,
            labelOf = { ThemePrefs.label(it) },
            current = themeMode,
            isSelected = { it == themeMode },
            onPick = { picked ->
                showThemePicker = false
                ThemePrefs.setMode(picked)
            },
            onDismiss = { showThemePicker = false },
        )
    }
    decoderPicker?.let { live ->
        // 五档 (自动/EXO硬/IJK硬/IJK软/EXO软): IJK 两档仅在 IJK 组件就绪后出现
        val options = com.me.ubox.player.DecoderPrefs.options()
        val selected = if (live) liveDecoder else vodDecoder
        SinglePickSheet(
            title = if (live) "直播解码" else "点播解码",
            items = options,
            labelOf = { com.me.ubox.player.DecoderPrefs.label(it) },
            subtitleOf = { com.me.ubox.player.DecoderPrefs.description(it) },
            current = selected,
            isSelected = { it == selected },
            onPick = { picked ->
                decoderPicker = null
                com.me.ubox.player.DecoderPrefs.setMode(live, picked)
            },
            onDismiss = { decoderPicker = null },
        )
    }
    if (showDanmuSetting) {
        DanmuFullSettingDialog(onDismiss = { showDanmuSetting = false })
    }
    if (showDanmuApi) {
        DanmuApiDialog(onDismiss = { showDanmuApi = false })
    }
    if (showEngineLog) {
        InfoDialog(
            title = "引擎日志",
            text = engineLogText.ifEmpty {
                if (engineLogOn) "暂无日志" else "引擎日志已关闭, 打开开关并复现问题后再查看"
            },
            onCopy = if (engineLogText.isEmpty()) null else ({
                val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("engine.log", engineLogText))
                AppSnackbar.show("日志已复制到剪贴板")
            }),
            onClear = if (engineLogText.isEmpty()) null else ({
                scope.launch {
                    val ok = withContext(Dispatchers.IO) { com.mobile.js.Loge.clear() }
                    if (ok) engineLogText = ""
                    say(if (ok) "日志已清空" else "清空日志失败")
                }
            }),
            onDismiss = { showEngineLog = false },
        )
    }
}

/** 开关行 (TV 投屏接收 / 缓存配置 / 播放换线 / 弹幕开关 / 随机颜色). */
@Composable
private fun SwitchRow(
    title: String,
    subtitle: String? = null,
    icon: ImageVector = Icons.Outlined.Palette,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = if (subtitle != null) {
            { Text(subtitle) }
        } else {
            null
        },
        leadingContent = { Icon(icon, contentDescription = null) },
        trailingContent = {
            Switch(
                checked = checked,
                onCheckedChange = null,
            )
        },
        colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.clickableSetting { onCheckedChange(!checked) },
    )
}

/** 名称输入框 (选填). TV: 聚焦不弹输入法, 确认键才弹, 与链接输入框一致. */
@Composable
private fun NameField(
    value: String,
    onValueChange: (String) -> Unit,
    onSave: () -> Unit,
) {
    val remoteMode by TvMode.isRemote.collectAsStateWithLifecycle()
    val inputState = rememberTvInputState()
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        placeholder = { Text("名称 (选填)") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = {
            if (remoteMode) inputState.close()
            onSave()
        }),
        readOnly = remoteMode && !inputState.editing,
        modifier = Modifier
            .fillMaxWidth()
            .pageFocusGuard()
            .then(if (remoteMode) Modifier.tvConfirmKeyboard(inputState) else Modifier),
    )
}


/**
 * 点播配置弹窗: 输入框 + 保存配置 / 历史 (原来直接铺在设置页里的内容收进弹窗).
 * TV: 输入框聚焦不弹输入法, 确认键才弹; 按钮走 TvFocusable 焦点描边.
 */
@Composable
private fun VodConfigDialog(
    urlInput: String,
    onUrlInput: (String) -> Unit,
    nameInput: String,
    onNameInput: (String) -> Unit,
    busy: Boolean,
    onSave: () -> Unit,
    onHistory: () -> Unit,
    onDismiss: () -> Unit,
) {
    val remoteMode by TvMode.isRemote.collectAsStateWithLifecycle()
    val inputState = rememberTvInputState()
    val focusRequester = remember { FocusRequester() }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("点播配置") },
        text = {
            Column {
                OutlinedTextField(
                    value = urlInput,
                    onValueChange = onUrlInput,
                    placeholder = { Text("远程配置地址 / 配置 JSON") },
                    singleLine = true,
                    trailingIcon = {
                        if (busy) {
                            CircularProgressIndicator(
                                strokeWidth = 2.dp,
                                modifier = Modifier.width(18.dp).height(18.dp),
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Filled.Tune,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = {
                        // TV: Done = 应用并收起输入法 (回到"聚焦但不弹键盘"态).
                        if (remoteMode) inputState.close()
                        onSave()
                    }),
                    // TV: 聚焦不弹输入法, 确认键才弹.
                    readOnly = remoteMode && !inputState.editing,
                    modifier = Modifier
                        .fillMaxWidth()
                        .pageFocusGuard()
                        .focusRequester(focusRequester)
                        .then(if (remoteMode) Modifier.tvConfirmKeyboard(inputState) else Modifier),
                )
                Spacer(Modifier.height(8.dp))
                NameField(value = nameInput, onValueChange = onNameInput, onSave = onSave)
                Spacer(Modifier.height(10.dp))
                Row {
                    SettingsActionButton(
                        label = "保存",
                        filled = true,
                        enabled = !busy,
                        onClick = onSave,
                    )
                    Spacer(Modifier.width(8.dp))
                    SettingsActionButton(
                        label = "历史",
                        enabled = !busy,
                        onClick = onHistory,
                    )
                }
            }
        },
        confirmButton = { TvDialogButton("关闭", onDismiss) },
    )

    // TV: 弹窗打开自动把焦点落到输入框 (只读态, 不会弹输入法); 触摸端不自动聚焦.
    if (remoteMode) {
        LaunchedEffect(Unit) {
            repeat(8) {
                androidx.compose.runtime.withFrameNanos { }
                val ok = try {
                    focusRequester.requestFocus()
                    true
                } catch (_: IllegalStateException) {
                    false
                }
                if (ok) return@LaunchedEffect
            }
        }
    }
}

/** 直播源弹窗: 输入框 + 保存直播源 / 历史. */
@Composable
private fun LiveConfigDialog(
    liveUrlInput: String,
    onLiveUrlInput: (String) -> Unit,
    nameInput: String,
    onNameInput: (String) -> Unit,
    onSave: () -> Unit,
    onHistory: () -> Unit,
    onVodLives: () -> Unit,
    onDismiss: () -> Unit,
) {
    val remoteMode by TvMode.isRemote.collectAsStateWithLifecycle()
    val inputState = rememberTvInputState()
    val focusRequester = remember { FocusRequester() }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("直播源") },
        text = {
            Column {
                OutlinedTextField(
                    value = liveUrlInput,
                    onValueChange = onLiveUrlInput,
                    placeholder = { Text("直播源地址 (m3u / txt / json)") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = {
                        if (remoteMode) inputState.close()
                        onSave()
                    }),
                    // TV: 聚焦不弹输入法, 确认键才弹.
                    readOnly = remoteMode && !inputState.editing,
                    modifier = Modifier
                        .fillMaxWidth()
                        .pageFocusGuard()
                        .focusRequester(focusRequester)
                        .then(if (remoteMode) Modifier.tvConfirmKeyboard(inputState) else Modifier),
                )
                Spacer(Modifier.height(8.dp))
                NameField(value = nameInput, onValueChange = onNameInput, onSave = onSave)
                Spacer(Modifier.height(10.dp))
                Row {
                    SettingsActionButton(
                        label = "保存",
                        filled = true,
                        onClick = onSave,
                    )
                    Spacer(Modifier.width(8.dp))
                    SettingsActionButton(
                        label = "历史",
                        onClick = onHistory,
                    )
                    Spacer(Modifier.width(8.dp))
                    SettingsActionButton(
                        label = "点播源",
                        onClick = onVodLives,
                    )
                }
            }
        },
        confirmButton = { TvDialogButton("关闭", onDismiss) },
    )

    if (remoteMode) {
        LaunchedEffect(Unit) {
            repeat(8) {
                androidx.compose.runtime.withFrameNanos { }
                val ok = try {
                    focusRequester.requestFocus()
                    true
                } catch (_: IllegalStateException) {
                    false
                }
                if (ok) return@LaunchedEffect
            }
        }
    }
}

/** 采集站配置弹窗: 导入 {key,name,api} JSON 链接 (或直接粘贴 JSON), 历史 / 清除. */
@Composable
private fun ApiSourceDialog(
    urlInput: String,
    onUrlInput: (String) -> Unit,
    busy: Boolean,
    onSave: () -> Unit,
    onClear: () -> Unit,
    onHistory: () -> Unit,
    onDismiss: () -> Unit,
) {
    val remoteMode by TvMode.isRemote.collectAsStateWithLifecycle()
    val inputState = rememberTvInputState()
    val focusRequester = remember { FocusRequester() }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("采集站配置") },
        text = {
            Column {
                Text(
                    "导入采集站 JSON 链接（如 https://f.166001.xyz/api_source.json），开启下方开关后搜索时会并行搜索这些采集站。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = urlInput,
                    onValueChange = onUrlInput,
                    placeholder = { Text("采集站 JSON 地址 / JSON 文本") },
                    singleLine = true,
                    trailingIcon = {
                        if (busy) {
                            CircularProgressIndicator(
                                strokeWidth = 2.dp,
                                modifier = Modifier.width(18.dp).height(18.dp),
                            )
                        }
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = {
                        if (remoteMode) inputState.close()
                        onSave()
                    }),
                    readOnly = remoteMode && !inputState.editing,
                    modifier = Modifier
                        .fillMaxWidth()
                        .pageFocusGuard()
                        .focusRequester(focusRequester)
                        .then(if (remoteMode) Modifier.tvConfirmKeyboard(inputState) else Modifier),
                )
                Spacer(Modifier.height(10.dp))
                Row {
                    SettingsActionButton(label = "保存", filled = true, enabled = !busy, onClick = onSave)
                    Spacer(Modifier.width(8.dp))
                    SettingsActionButton(label = "历史", enabled = !busy, onClick = onHistory)
                    Spacer(Modifier.width(8.dp))
                    SettingsActionButton(label = "清除", enabled = !busy, onClick = onClear)
                }
            }
        },
        confirmButton = { TvDialogButton("关闭", onDismiss) },
    )

    if (remoteMode) {
        LaunchedEffect(Unit) {
            repeat(8) {
                androidx.compose.runtime.withFrameNanos { }
                val ok = try {
                    focusRequester.requestFocus()
                    true
                } catch (_: IllegalStateException) {
                    false
                }
                if (ok) return@LaunchedEffect
            }
        }
    }
}

/**
 * 动作按钮 (对照 Flutter 版 _actionButton):
 * TV 模式下外层包 TvFocusable (焦点白描边), 内层 onPressed 置空防止触摸/OK 双触发;
 * 手机模式就是普通按钮.
 */
@Composable
private fun SettingsActionButton(
    label: String,
    filled: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val tv by TvMode.isTV.collectAsStateWithLifecycle()
    val remote by TvMode.isRemote.collectAsStateWithLifecycle()
    val textStyle = if (tv) {
        MaterialTheme.typography.bodyLarge.copy(fontSize = 17.sp)
    } else {
        null
    }
    val button: @Composable () -> Unit = {
        if (filled) {
            androidx.compose.material3.Button(
                onClick = if (remote) ({}) else onClick,
                enabled = enabled && !remote,
                modifier = Modifier.height(if (tv) 48.dp else 40.dp),
            ) {
                Text(label, style = textStyle ?: MaterialTheme.typography.bodyMedium)
            }
        } else {
            OutlinedButton(
                onClick = if (remote) ({}) else onClick,
                enabled = enabled && !remote,
                modifier = Modifier.height(if (tv) 48.dp else 40.dp),
            ) {
                Text(label, style = textStyle ?: MaterialTheme.typography.bodyMedium)
            }
        }
    }
    if (!remote) {
        button()
        return
    }
    TvFocusable(onTap = if (enabled) onClick else ({}), radius = 8.dp) {
        button()
    }
}

/** ListItem 的可点击修饰 (手机模式); TV 下所在页签不可见时退出焦点遍历. */
@Composable
private fun Modifier.clickableSetting(
    requester: FocusRequester? = null,
    onClick: () -> Unit,
): Modifier {
    val tv by TvMode.isRemote.collectAsStateWithLifecycle()
    // requester 必须在 pageFocusGuard / clickable 之前, 才能绑定到下面的 clickable 焦点节点.
    val guarded = (if (requester != null) this.focusRequester(requester) else this).pageFocusGuard()
    if (!tv) return guarded.clickable(onClick = onClick)
    // TV: 遥控器焦点与全 App 统一 (tv-material 光晕 + 外 accent 描边 + 内 2dp 白描边, 圆角 8dp) + 淡 accent 底.
    val source = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    // 修饰链结构必须恒定: 原先焦点时在 clickable 之前插入 border, 修饰链结构变化会让
    // clickable (focusable) 节点被重建 -> 焦点丢失 -> 描边消失, 表现为"没有焦点".
    // 现在 clickable 在前、background/border 恒在后, 仅切换颜色.
    val accent = com.me.ubox.ui.theme.UBoxColors.accent()
    val accentDeep = com.me.ubox.ui.theme.UBoxColors.accentDeep()
    val focusStroke = com.me.ubox.ui.theme.UBoxColors.focusStroke()
    return guarded
        .clickable(interactionSource = source, indication = null, onClick = onClick)
        .background(
            if (focused) accent.copy(alpha = 0.08f) else androidx.compose.ui.graphics.Color.Transparent,
            androidx.compose.foundation.shape.RoundedCornerShape(8.dp),
        )
        .border(
            3.dp,
            if (focused) accentDeep.copy(alpha = 0.62f) else androidx.compose.ui.graphics.Color.Transparent,
            androidx.compose.foundation.shape.RoundedCornerShape(9.dp),
        )
        .border(
            2.dp,
            if (focused) focusStroke else androidx.compose.ui.graphics.Color.Transparent,
            androidx.compose.foundation.shape.RoundedCornerShape(8.dp),
        )
}

/**
 * 配置/线路切换后重启应用 (对照原版 ModelSettingFragment.restartAppAfterConfigChanged):
 * 提示 + 2.5s 延迟后由独立进程的跳板页重新拉起应用 (见 [com.me.ubox.AppRestart]).
 *
 * 为什么必须重启而不是只刷 StateFlow: ConfigStore.loaded 变化只驱动了监听它的 UI,
 * 但自绘返回栈里的二级页 (详情/播放/浏览) 与各 VM 缓存 (首页 tabStates、
 * 保活的 SearchResultsViewModel) 仍持旧站源数据, 引擎 spider 实例同理;
 * 整个进程重建才能保证切换彻底.
 *
 * [cleanOld] = true (换了配置地址): 退出前清理旧配置遗留的 jar / js 缓存文件.
 */
private fun restartAppAfterConfigChanged(
    context: android.content.Context,
    cleanOld: Boolean,
) {
    com.me.ubox.ui.AppSnackbar.show("配置已切换, 即将自动重启应用")
    com.me.ubox.AppRestart.restart(context) {
        if (cleanOld) {
            com.me.ubox.data.ConfigCleaner.cleanOldConfigFiles(
                com.me.ubox.data.ConfigCleaner.mainJarName(ConfigStore.loaded.value),
            )
        }
    }
}


/** 点播源弹窗: 列出当前点播配置自带的直播源 (无配置 / 配置不带直播源 = 空), 点击应用为直播源. */
@Composable
private fun VodLivesDialog(
    lives: List<com.me.ubox.data.LiveEntry>,
    onPick: (com.me.ubox.data.LiveEntry) -> Unit,
    onDismiss: () -> Unit,
) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("点播源自带直播源") },
        text = {
            if (lives.isEmpty()) {
                Text("暂无直播源", color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                androidx.compose.foundation.lazy.LazyColumn(
                    modifier = Modifier.heightIn(max = 420.dp),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(com.me.ubox.ui.components.TvFocusRoom),
                ) {
                    items(lives.size) { i ->
                        val entry = lives[i]
                        TvFocusable(
                            autofocus = i == 0,
                            radius = 8.dp,
                            onTap = { onPick(entry) },
                            modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                        ) {
                            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp)) {
                                Text(
                                    text = entry.name,
                                    maxLines = 1,
                                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                Text(
                                    text = entry.url,
                                    maxLines = 1,
                                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TvDialogButton("关闭", onDismiss) },
    )
}

/** 配置 / 直播地址历史弹窗: 点条目回填输入框, 右侧"删除"移除该条. */
@Composable
private fun UrlHistoryDialog(
    kind: String,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var items by remember { mutableStateOf(com.me.ubox.data.UrlHistory.list(kind)) }
    val title = if (kind == com.me.ubox.data.UrlHistory.KIND_CONFIG) "配置历史" else "直播源历史"
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            if (items.isEmpty()) {
                Text("暂无历史记录", color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                androidx.compose.foundation.lazy.LazyColumn(
                    modifier = Modifier.heightIn(max = 420.dp),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(com.me.ubox.ui.components.TvFocusRoom),
                ) {
                    items(items.size) { i ->
                        val value = items[i]
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                        ) {
                            TvFocusable(
                                autofocus = i == 0,
                                radius = 8.dp,
                                onTap = { onPick(value) },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(
                                    text = com.me.ubox.data.UrlHistory.displayOf(kind, value),
                                    maxLines = 2,
                                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp),
                                )
                            }
                            Spacer(Modifier.width(4.dp))
                            TvDialogButton("删除") {
                                com.me.ubox.data.UrlHistory.remove(kind, value)
                                items = com.me.ubox.data.UrlHistory.list(kind)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TvDialogButton("关闭", onDismiss) },
    )
}
