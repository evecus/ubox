package com.me.ubox.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.BrokenImage
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.currentCompositeKeyHash
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalDensity
import kotlinx.coroutines.launch
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.foundation.focusable
import androidx.compose.foundation.BorderStroke
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.me.ubox.TvMode
import com.me.ubox.data.VodItem
import com.me.ubox.data.picUrlAndHeaders
import com.me.ubox.ui.theme.LiveColors
import com.me.ubox.ui.theme.LocalUboxDarkTheme
import com.me.ubox.ui.theme.UBoxColors
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.Glow
import androidx.tv.material3.Surface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

/**
 * 当前页签是否可见 (由 MainShell 的 KeepAliveStack 提供, 对照 Flutter IndexedStack
 * 外包 ExcludeFocus 的语义).
 *
 * 背景: Compose 的 `focusProperties { canFocus = false }` 按官方文档可以禁用子树,
 * 但实测 (Google 工程师确认, issue 319412360) 只对节点本身生效, 对子树/Lazy 列表
 * 内容无效 —— 无法像 Flutter ExcludeFocus 那样整树排除. 所以:
 *   - 经由 [TvFocusable]/[TvButton] 的控件: 由 enabled 逻辑统一收口;
 *   - 页面里的原生可聚焦控件 (clickable/TextField/Switch/IconButton):
 *     用 [pageFocusGuard] 精确加在控件节点上.
 */
val LocalPageVisible = compositionLocalOf { true }

/**
 * 页面焦点记录 (TV 遥控器: 用返回键回到上一页时恢复进入前聚焦的控件).
 *
 * 返回栈只组合栈顶页面, 被盖住的页面会离开组合树 (不占内存), 回来时重新组合, 焦点自然丢失.
 * 这里把"最后聚焦的控件"记在页面之外 (跟随路由条目, 见 UBoxApp.RouteEntryState),
 * 滚动位置等由 SaveableStateHolder 还原; 页面重新组合出该控件后, 它凭同一个 key 把焦点要回来.
 *
 * 控件 key = 控件在组合树中的位置哈希 ([currentCompositeKeyHash], 与 rememberSaveable 区分
 * 控件所用的是同一个值): 页面结构不变时每次重新组合都相同, 懒列表里按条目 key/序号区分,
 * 所以各控件无需手工起名.
 */
class PageFocusState {
    /** 页面所在窗口的根 View: 对话框 / 底部弹层是另一个窗口, 其中的控件不登记 (否则会覆盖页面真正的焦点). */
    var rootView: android.view.View? = null

    /** 最近一次聚焦的控件 key. */
    var lastKey: Int? = null

    /** 等待恢复焦点的控件 key; 对应控件组合出来并成功要到焦点后清空. */
    var pendingKey by mutableStateOf<Int?>(null)

    private val children = HashMap<Int, PageFocusState>()

    /** 子区域 (外壳的首页 / 设置页签): 各自记各自的, 页签切换时分别恢复. */
    fun child(index: Int): PageFocusState = children.getOrPut(index) { PageFocusState() }

    fun record(key: Int, view: android.view.View) {
        if (view === rootView) lastKey = key
    }

    /** 开始恢复: 把最后聚焦的控件设为待恢复 (含子区域). */
    fun arm() {
        pendingKey = lastKey
        children.values.forEach { it.arm() }
    }

    /** 放弃恢复 (超时仍没等到该控件, 例如条目已不存在), 避免之后它出现时意外抢焦点. */
    fun disarm() {
        pendingKey = null
        children.values.forEach { it.disarm() }
    }
}

/** 当前页面 (路由条目 / 外壳页签) 的焦点记录; 对话框等不在页面内时为 null. */
val LocalPageFocus = compositionLocalOf<PageFocusState?> { null }

/**
 * 控件侧: 页面要求恢复的 key 等于本控件的 key 时, 向系统要回焦点.
 * 懒列表条目的节点可能晚于本效果挂载, 所以逐帧重试几次; 成功后清掉待恢复标记.
 */
@Composable
internal fun PageFocusRestoreEffect(
    page: PageFocusState?,
    key: Int,
    enabled: Boolean,
    requester: FocusRequester,
) {
    val hit = page != null && enabled && page.pendingKey == key
    LaunchedEffect(hit) {
        if (!hit) return@LaunchedEffect
        repeat(8) {
            androidx.compose.runtime.withFrameNanos { }
            if (page.pendingKey != key) return@LaunchedEffect
            val ok = try {
                requester.requestFocus()
            } catch (_: IllegalStateException) {
                false
            }
            if (ok) {
                page.pendingKey = null
                return@LaunchedEffect
            }
        }
    }
}

/**
 * 页签不可见时把本节点排除出焦点遍历 (TV).
 * 注意必须加在可聚焦控件自身的节点上 (canFocus 不向子树传播).
 */
@Composable
fun Modifier.pageFocusGuard(): Modifier {
    if (LocalPageVisible.current) return this
    return this.focusProperties { canFocus = false }
}

/**
 * 沉浸式系统栏 (对照 Flutter `SystemChrome.setEnabledSystemUIMode`):
 * [immersive] = true 时隐藏状态栏/导航栏 (sticky: 划入临时显示, BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
 * [immersive] 变回 false 或离开组合时恢复显示 (对照 dispose 里的 edgeToEdge).
 * 仅在全屏播放/直播等场景使用.
 */
// API 35 弃用了 Window.statusBarColor/navigationBarColor, 但 minSdk 24 的沉浸式全屏
// 仍需把系统栏设为透明以去掉半透明遮罩 (API 35+ 设置依然有效).
@Suppress("DEPRECATION")
@Composable
fun ImmersiveSystemBarsEffect(immersive: Boolean) {
    val view = LocalView.current
    DisposableEffect(immersive) {
        val window = (view.context.findActivity())?.window
        if (immersive && window != null) {
            // 真全屏: 内容延伸到系统栏/刘海(挖孔)区域下方, 否则刘海侧会留黑边.
            WindowCompat.setDecorFitsSystemWindows(window, false)
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                val lp = window.attributes
                lp.layoutInDisplayCutoutMode =
                    if (android.os.Build.VERSION.SDK_INT >= 30)
                        android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    else
                        android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                window.attributes = lp
            }
            // 去掉系统栏半透明遮罩 (状态栏/导航栏"阴影").
            window.statusBarColor = android.graphics.Color.TRANSPARENT
            window.navigationBarColor = android.graphics.Color.TRANSPARENT
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                window.isNavigationBarContrastEnforced = false
            }
            val controller = WindowCompat.getInsetsController(window, view)
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        }
        onDispose {
            if (window != null) {
                WindowCompat.getInsetsController(window, view)
                    .show(WindowInsetsCompat.Type.systemBars())
                if (immersive && android.os.Build.VERSION.SDK_INT >= 28) {
                    val lp = window.attributes
                    lp.layoutInDisplayCutoutMode =
                        android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
                    window.attributes = lp
                }
            }
        }
    }
}

/**
 * 播放页屏幕常亮: 进入页面给窗口加 FLAG_KEEP_SCREEN_ON, 离开时清除,
 * 防止点播/直播播放时系统超时自动息屏 (手机/平板/TV 通用).
 */
@Composable
fun KeepScreenOnEffect() {
    val view = LocalView.current
    DisposableEffect(Unit) {
        val window = (view.context.findActivity())?.window
        window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
}

private tailrec fun android.content.Context.findActivity(): android.app.Activity? =
    when (this) {
        is android.app.Activity -> this
        is android.content.ContextWrapper -> baseContext.findActivity()
        else -> null
    }

/**
 * 遥控器可聚焦控件 —— 1.1 焦点视觉 (引入 Compose for TV / androidx.tv:tv-material):
 *
 *   焦点态 =
 *     - **Glow 光晕**: Compose for TV `Modifier.tvSurfaceGlow` (accent 电光蓝 elevation 阴影,
 *       TV 遥控器操作的标准"点亮"效果, 对照官方 tv-material Surface 焦点光晕);
 *     - 1.06 放大 (160ms) + 双描边: 外圈 accent 深蓝半透明描边 + 内圈 2dp 白描边
 *       (保证焦点框在亮/暗背景、海报上均清晰可见);
 *     - 淡 accent 焦点底 (透明条目可见, 海报等不透明内容会盖住它).
 *   OK/确定键 (enter/select/space/dpadCenter/gameButtonA) 与触摸点击等价.
 *   手机 / 平板模式退化为普通 clickable (无焦点装饰).
 */
@Composable
fun TvFocusable(
    onTap: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    autofocus: Boolean = false,
    // 值变化时重新请求一次焦点 (autofocus 为 true 时): 用于焦点意外丢失后的找回.
    autofocusToken: Any? = null,
    // 虚拟焦点: 不经过 Compose 焦点系统, 由外部 (TV 直播面板的光标) 指定画成焦点样式.
    forceFocused: Boolean = false,
    radius: Dp = 8.dp,
    focusScale: Float = 1.06f,
    @Suppress("unused") borderColor: Color = Color.White,
    @Suppress("unused") showBorder: Boolean = true,
    onLongPress: (() -> Unit)? = null,
    onFocusChanged: (Boolean) -> Unit = {},
    content: @Composable () -> Unit,
) {
    // 遥控器焦点交互只在真 TV 生效; 平板 (TV 布局 + 触摸) 与手机一样退化为普通点击.
    val tv by TvMode.isRemote.collectAsStateWithLifecycle()
    // 所在页签不可见 (KeepAliveStack 的隐藏页) 时整体退出焦点遍历 (对照 Flutter ExcludeFocus).
    val focusEnabled = enabled && LocalPageVisible.current
    if (!tv) {
        Box(
            modifier = modifier.then(
                if (onLongPress != null) {
                    Modifier.pointerInput(onTap, onLongPress) {
                        detectTapGestures(
                            onTap = { onTap() },
                            onLongPress = { onLongPress() },
                        )
                    }
                } else {
                    Modifier.clickable(enabled = enabled, onClick = onTap)
                }
            ),
        ) { content() }
        return
    }
    val interactionSource = remember { MutableInteractionSource() }
    val realFocused by interactionSource.collectIsFocusedAsState()
    val focused = realFocused || forceFocused
    val focusRequester = remember { FocusRequester() }
    val pageFocus = LocalPageFocus.current
    val pageView = LocalView.current
    @Suppress("DEPRECATION")
    val pageFocusKey = currentCompositeKeyHash
    PageFocusRestoreEffect(pageFocus, pageFocusKey, focusEnabled, focusRequester)
    LaunchedEffect(autofocus, autofocusToken) {
        // 只在可见时请求: 隐藏页的 autofocus 不能抢走可见页焦点 (enabled=false 时
        // requestFocus 本身无效, 这里显式跳过, 且 visibility 变化不重触发).
        if (autofocus && focusEnabled) {
            // 懒列表 (LazyColumn) 里的条目: 效果可能先于节点挂载执行, 此时 requestFocus 会抛
            // IllegalStateException("FocusRequester is not initialized") 直接闪退.
            // 等几帧重试, 失败也只放弃, 不能崩.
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
    LaunchedEffect(focused) { onFocusChanged(focused) }
    val scale by animateFloatAsState(
        targetValue = if (focused) focusScale else 1f,
        animationSpec = tween(durationMillis = 160),
        label = "tv-focus-scale",
    )
    val dark = LocalUboxDarkTheme.current
    val focusFill = if (dark) UBoxColors.FocusFill else UBoxColors.FocusFillLight
    val focusOuter = if (dark) UBoxColors.AccentDeep.copy(alpha = 0.62f) else UBoxColors.AccentDeepLight.copy(alpha = 0.72f)
    val focusInner = UBoxColors.focusStroke(dark)
    Box(
        modifier = modifier
            .focusRequester(focusRequester)
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && isTvSelectKey(event.key)) {
                    onTap()
                    true
                } else {
                    false
                }
            }
            // 登记页面最后聚焦的控件: 返回本页时恢复 (见 PageFocusState).
            .onFocusChanged { if (it.isFocused) pageFocus?.record(pageFocusKey, pageView) }
            .focusable(interactionSource = interactionSource, enabled = focusEnabled)
            .pointerInput(enabled, onTap, onLongPress) {
                if (!enabled) return@pointerInput
                detectTapGestures(
                    onTap = { onTap() },
                    onLongPress = { onLongPress?.invoke() },
                )
            }
            .then(
                if (focused) {
                    Modifier
                        .tvFocusGrow(scale)
                        // 焦点绘制: 淡 accent 底画在内容下, 双描边画在内容上.
                        .drawWithContent { drawTvFocusContent(radius, focusFill, focusOuter, focusInner) }
                } else {
                    Modifier
                }
            )
    ) { content() }
}

/** 焦点放大时每边最多向外长出的距离: 容器只要留出 [TvFocusRoom] 的边距就不会裁掉放大后的焦点框. */
val TvFocusRoom = 8.dp
private val TvFocusMaxGrow = 6.dp

/**
 * 焦点放大效果: 倍率按"每边外扩不超过 [TvFocusMaxGrow]"封顶.
 * 小控件 (海报 / 标签) 仍是完整的 [scale] 倍; 宽条目 (整行列表项) 不再按比例外扩十几 dp 而被父容器裁掉.
 */
private fun Modifier.tvFocusGrow(scale: Float): Modifier = graphicsLayer {
    val extra = scale - 1f
    if (extra <= 0f || size.width <= 0f || size.height <= 0f) {
        scaleX = 1f
        scaleY = 1f
    } else {
        val cap = TvFocusMaxGrow.toPx() * 2f
        val s = 1f + minOf(extra, cap / size.width, cap / size.height)
        scaleX = s
        scaleY = s
    }
}

/**
 * 焦点绘制: 淡 accent 底画在内容下, 外圈 accent 描边 + 内圈描边画在内容上.
 * [TvFocusable] 与 [tvFocusFrame] 共用, 保证全 App 焦点样式一致.
 *
 * 浅色主题下不能沿用"白描边 + 淡蓝底": 白描边在近白背景上几乎不可见, 因此内圈改用
 * 深色描边, accent 也换成更深的蓝, 外圈光晕降透明度, 保证焦点在亮底上依然清晰.
 */
private fun ContentDrawScope.drawTvFocusContent(
    radius: Dp,
    fill: Color,
    outerStroke: Color,
    innerStroke: Color,
) {
    val inset = 1.dp.toPx()
    // 焦点底 (淡 accent): 透明背景条目呈现淡蓝底;
    // 海报等自带不透明背景的条目被其内容覆盖, 只见描边.
    drawRoundRect(
        color = fill,
        topLeft = Offset(inset, inset),
        size = Size(size.width - inset * 2, size.height - inset * 2),
        cornerRadius = CornerRadius((radius - 1.dp).toPx()),
    )
    drawContent()
    // 外圈 accent 半透明描边: 在亮背景上压暗一圈提对比, 且带主题色.
    drawRoundRect(
        color = outerStroke,
        cornerRadius = CornerRadius(radius.toPx()),
        style = Stroke(3.dp.toPx()),
    )
    // 内圈描边: 深色主题白, 浅色主题深灰 (contrast 优先).
    drawRoundRect(
        color = innerStroke,
        topLeft = Offset(inset, inset),
        size = Size(size.width - inset * 2, size.height - inset * 2),
        cornerRadius = CornerRadius((radius - 1.dp).toPx()),
        style = Stroke(2.dp.toPx()),
    )
}

/**
 * 给"本身已可聚焦"的 Material 控件 (Button / FilterChip / IconButton / clickable 行 ...)
 * 加上与 [TvFocusable] 相同的焦点框 + tv-material 焦点光晕; 不额外增加焦点目标.
 * 仅真 TV (遥控器) 生效.
 *
 * 必须直接加在控件的 modifier 上 (即在控件自身焦点节点之外).
 * 修饰链结构必须恒定: 若按焦点状态增删修饰符, 控件自身的 focusable 节点会被重建导致焦点丢失,
 * 所以这里恒挂 graphicsLayer + tvSurfaceGlow + drawWithContent, 仅按 focused 切换值.
 */
@Composable
fun Modifier.tvFocusFrame(radius: Dp = 8.dp, focusScale: Float = 1.06f): Modifier {
    val remote by TvMode.isRemote.collectAsStateWithLifecycle()
    var focused by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(
        targetValue = if (focused) focusScale else 1f,
        animationSpec = tween(durationMillis = 160),
        label = "tv-focus-frame-scale",
    )
    // 页面焦点记录 (见 PageFocusState): 原生控件 (Button / FilterChip / clickable 行) 也参与恢复.
    val pageFocus = LocalPageFocus.current
    val pageView = LocalView.current
    val requester = remember { FocusRequester() }
    @Suppress("DEPRECATION")
    val pageFocusKey = currentCompositeKeyHash
    PageFocusRestoreEffect(pageFocus, pageFocusKey, remote && LocalPageVisible.current, requester)
    if (!remote) return this
    val shape = remember(radius) { RoundedCornerShape(radius) }
    val dark = LocalUboxDarkTheme.current
    val focusFill = if (dark) UBoxColors.FocusFill else UBoxColors.FocusFillLight
    val focusOuter = if (dark) UBoxColors.AccentDeep.copy(alpha = 0.62f) else UBoxColors.AccentDeepLight.copy(alpha = 0.72f)
    val focusInner = UBoxColors.focusStroke(dark)
    return this
        // 请求器与回调都在控件自身焦点节点之外, 指向同一节点.
        .focusRequester(requester)
        .onFocusChanged {
            focused = it.hasFocus
            if (it.isFocused) pageFocus?.record(pageFocusKey, pageView)
        }
        .tvFocusGrow(scale)
        .drawWithContent {
            if (focused) drawTvFocusContent(radius, focusFill, focusOuter, focusInner) else drawContent()
        }
}

/**
 * 可点击行 / 块的 TV 友好版 clickable: TV 下去掉 Material 默认的灰色焦点"阴影"状态层,
 * 改画白色焦点框并响应 OK 键; 手机 / 平板保持原 clickable.
 */
@Composable
fun Modifier.tvClickable(
    radius: Dp = 8.dp,
    focusScale: Float = 1.04f,
    onClick: () -> Unit,
): Modifier {
    val remote by TvMode.isRemote.collectAsStateWithLifecycle()
    val source = remember { MutableInteractionSource() }
    val guarded = this.pageFocusGuard()
    if (!remote) return guarded.clickable(onClick = onClick)
    return guarded
        .tvFocusFrame(radius, focusScale)
        .clickable(interactionSource = source, indication = null, onClick = onClick)
}

/** 遥控器 OK/确定键集合 (对照 Flutter: enter/select/space/gameButtonA). */
fun isTvSelectKey(key: Key): Boolean {
    return key == Key.Enter ||
        key == Key.NumPadEnter ||
        key == Key.DirectionCenter ||
        key == Key.Spacebar ||
        key == Key.ButtonA
}

/**
 * TV 输入框的"输入法激活"状态 (见 [Modifier.tvConfirmKeyboard]).
 *
 * 遥控器上"焦点落到输入框"和"打开输入法"是两件事: 直接聚焦就弹输入法会把整屏
 * 挡掉, 方向键也没法再浏览其它设置项. 这里把它拆开 —— 聚焦只是选中, 按确认键
 * 才 [open] 输入法; 焦点移出即 [close], 下次聚焦仍需再按确认键.
 */
class TvInputState internal constructor() {
    /** true = 已激活 (字段可编辑, 输入法已弹出). */
    var editing by mutableStateOf(false)
        private set

    fun open() {
        editing = true
    }

    fun close() {
        editing = false
    }
}

@Composable
fun rememberTvInputState(): TvInputState = remember { TvInputState() }

/**
 * 遥控器输入框修饰: 焦点移到输入框不弹输入法, 按确认键才弹 (见 [TvInputState]).
 *
 * 配合 `readOnly = !state.editing` 使用 —— 未激活时字段只读, 输入法不会因聚焦弹出;
 * 确认键按下后转为可编辑并主动拉起输入法. 焦点移出自动回到未激活.
 */
@Composable
fun Modifier.tvConfirmKeyboard(state: TvInputState): Modifier {
    val keyboard = LocalSoftwareKeyboardController.current
    return this
        .onFocusChanged { if (!it.isFocused) state.close() }
        .onPreviewKeyEvent { event ->
            if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
            if (!isTvSelectKey(event.key)) return@onPreviewKeyEvent false
            // 已激活时放行: 确认键交给输入法 / ImeAction 处理.
            if (state.editing) return@onPreviewKeyEvent false
            state.open()
            keyboard?.show()
            true
        }
}

/**
 * 遥控器按钮: 图标 + 文字.
 *
 * TV 端引入 Compose for TV (androidx.tv:tv-material) 的 [Surface]: 官方焦点动画 ——
 * 焦点放大 (ClickableSurfaceScale) + tv-material 焦点光晕 (Glow, accent 色 elevation 阴影)
 * + 2dp 白描边 (Border), OK 键由 Surface 原生处理 (空格键补 onPreviewKeyEvent);
 * 内容层焦点态再叠加 accent 渐变底 + 白字加粗, 选中态 (未聚焦) 白底黑字.
 * 手机 / 平板退化为普通 clickable + 静态视觉.
 */
@Composable
fun TvButton(
    label: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    onTap: (() -> Unit)? = null,
    autofocus: Boolean = false,
    selected: Boolean = false,
    height: Dp = 52.dp,
    fontSize: Int = 16,
    fillWidth: Boolean = false,
) {
    val tv by TvMode.isTV.collectAsStateWithLifecycle()
    val remote by TvMode.isRemote.collectAsStateWithLifecycle()
    val dark = LocalUboxDarkTheme.current
    val layout: @Composable (Boolean, Boolean) -> Unit = { focusedState, selectedOnly ->
        val bgBrush = when {
            focusedState -> Brush.horizontalGradient(
                listOf(UBoxColors.accent(dark), UBoxColors.accentDeep(dark)),
            )
            // 选中态 = 反色高亮: 深底白底黑字 / 亮底深底白字.
            selectedOnly -> SolidColor(if (dark) Color.White else MaterialTheme.colorScheme.onSurface)
            else -> SolidColor(MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.85f))
        }
        val solidInk = if (dark) Color.Black else Color.White
        val normalInk = if (dark) Color.White.copy(alpha = 0.7f) else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f)
        // 聚焦态底色是 accent 渐变 (两套主题都是深蓝), 文字恒定白色.
        val primaryInk = Color.White
        Box(
            modifier = Modifier
                .then(if (fillWidth) Modifier.fillMaxWidth() else Modifier)
                .fillMaxHeight()
                .background(bgBrush, shape = RoundedCornerShape(10.dp))
                .padding(horizontal = 14.dp),
            contentAlignment = Alignment.Center,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                if (icon != null) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        modifier = Modifier.size((fontSize + 6).dp),
                        tint = if (selectedOnly) solidInk else if (focusedState) primaryInk else normalInk,
                    )
                    Spacer(Modifier.width(6.dp))
                }
                Text(
                    text = label,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    fontWeight = if (focusedState || selected) FontWeight.Bold else FontWeight.W500,
                    // 三态文字色与图标 tint 保持一致: 选中反色底用 solidInk, 聚焦态
                    // accent 深蓝底用恒定白字, 普通态(未聚焦/未选中)跟随主题内容色,
                    // 否则浅色主题下 surfaceContainerHigh 浅底会配白字看不清.
                    color = if (selectedOnly) solidInk else if (focusedState) primaryInk else normalInk,
                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = fontSize.sp),
                )
            }
        }
    }
    if (!tv || !remote) {
        // 非遥控器交互 (手机/平板) 一律走普通 clickable.
        // 注意: 平板是 TV 布局 + 触摸, 不能走 tv-material Surface —— 其内部
        // tvClickable 只处理 OK 键/焦点/无障碍语义, 没有触摸点击处理, 触摸无效
        // (首页顶部 搜索/收藏/历史/直播 在平板上点不了即此原因).
        val enabled = onTap != null
        Box(
            modifier = modifier
                .height(height)
                .clickable(enabled = enabled, onClick = { onTap?.invoke() }),
        ) { layout(false, selected && enabled) }
        return
    }
    // ---------------- TV: androidx.tv.material3.Surface ----------------
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()
    val focusRequester = remember { FocusRequester() }
    val enabled = onTap != null && LocalPageVisible.current
    val pageFocus = LocalPageFocus.current
    val pageView = LocalView.current
    @Suppress("DEPRECATION")
    val pageFocusKey = currentCompositeKeyHash
    PageFocusRestoreEffect(pageFocus, pageFocusKey, enabled, focusRequester)
    LaunchedEffect(autofocus) {
        if (autofocus && enabled) {
            // 懒列表里的条目: 效果可能先于节点挂载执行, 重试几帧, 失败只放弃 (同 TvFocusable).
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
    Surface(
        onClick = { onTap?.invoke() },
        enabled = enabled,
        interactionSource = interactionSource,
        modifier = modifier
            .height(height)
            .focusRequester(focusRequester)
            // 登记页面最后聚焦的控件 (Surface 内部的焦点节点在此修饰符之下).
            .onFocusChanged { if (it.hasFocus) pageFocus?.record(pageFocusKey, pageView) }
            .onPreviewKeyEvent { event ->
                // Surface 原生只处理 OK/DPad enter; 空格键与 TvFocusable 保持等价.
                if (event.type == KeyEventType.KeyDown && event.key == Key.Spacebar && enabled) {
                    onTap?.invoke()
                    true
                } else {
                    false
                }
            },
        shape = ClickableSurfaceDefaults.shape(shape = RoundedCornerShape(10.dp)),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = Color.Transparent,
            contentColor = MaterialTheme.colorScheme.onSurface,
            focusedContainerColor = Color.Transparent,
            focusedContentColor = MaterialTheme.colorScheme.onSurface,
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.06f),
        border = ClickableSurfaceDefaults.border(
            focusedBorder = Border(BorderStroke(2.dp, UBoxColors.focusStroke(dark))),
        ),
        glow = ClickableSurfaceDefaults.glow(focusedGlow = Glow.None),
    ) {
        layout(focused, selected && !focused && enabled)
    }
}

/**
 * 弹窗动作按钮 (AlertDialog 的 confirmButton/dismissButton/标题栏"关闭"等):
 *   TV = TvButton (blbl 焦点样式: 双描边 + 放大, 遥控器焦点清晰可见);
 *   手机 = Material TextButton (原样式).
 * 遥控器上 AlertDialog 里的 TextButton 只有一圈几乎不可见的 ripple, 故统一走本组件.
 */
@Composable
fun TvDialogButton(label: String, onClick: () -> Unit) {
    val tv by TvMode.isTV.collectAsStateWithLifecycle()
    if (tv) {
        TvButton(label = label, height = 40.dp, fontSize = 15, onTap = onClick)
    } else {
        androidx.compose.material3.TextButton(onClick = onClick) { Text(label) }
    }
}

/**
 * 网络图片 (海报/封面): 支持 FongMi 风格 `url@User-Agent=..@Referer=..` 后缀拆解.
 * 加载中/失败有占位.
 */
@Composable
fun NetworkImage(
    url: String,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
    placeholder: @Composable () -> Unit = { DefaultImagePlaceholder() },
) {
    val (cleanUrl, headers) = remember(url) { picUrlAndHeaders(url) }
    val bitmap by produceState<ImageBitmap?>(initialValue = null, cleanUrl) {
        value = withContext(Dispatchers.IO) {
            ImageLoader.load(cleanUrl, headers)?.asImageBitmap()
        }
    }
    val bmp = bitmap
    if (bmp != null) {
        androidx.compose.foundation.Image(
            bitmap = bmp,
            contentDescription = null,
            modifier = modifier,
            contentScale = contentScale,
            filterQuality = FilterQuality.Medium,
        )
    } else {
        Box(modifier = modifier) { placeholder() }
    }
}

@Composable
fun DefaultImagePlaceholder(
    icon: ImageVector = Icons.Filled.Movie,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surfaceContainerHighest),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(28.dp),
        )
    }
}

/**
 * 海报卡片 (对照 Flutter 版 home_page._poster, 1.1 视觉升级):
 * 大圆角封面 (10dp) + 底部渐变遮罩片名栏 + 左上角标 (年份/来源) + 备注胶囊.
 */
@Composable
fun VodPoster(
    item: VodItem,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    showYearBadge: Boolean = false,
    badgeText: String? = null,
    badgeBg: Color = UBoxColors.BadgeBlue,
    tvSizes: Boolean = false,
    autofocus: Boolean = false,
) {
    var note = item.remark?.trim() ?: ""
    if (note.isEmpty() && !item.score.isNullOrEmpty()) {
        note = "评分 ${item.score}"
    }
    val year = item.year?.trim() ?: ""
    TvFocusable(onTap = onClick, modifier = modifier, radius = 10.dp, autofocus = autofocus) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(if (tvSizes) 0.68f else 0.62f)
                .clip(RoundedCornerShape(10.dp)),
        ) {
            NetworkImage(
                url = item.cover,
                modifier = Modifier.fillMaxSize(),
                placeholder = { DefaultImagePlaceholder() },
            )
            // 底部渐变遮罩: 片名/备注从画面里"浮现"出来, 比整条黑底更轻盈.
            Box(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .height((if (tvSizes) 84 else 64).dp)
                    .background(
                        Brush.verticalGradient(
                            0f to Color.Transparent,
                            0.45f to Color.Black.copy(alpha = 0.28f),
                            1f to Color.Black.copy(alpha = 0.78f),
                        ),
                    ),
            )
            if (showYearBadge && year.isNotEmpty()) {
                Badge(
                    text = year,
                    bg = Color.Black.copy(alpha = 0.54f),
                    modifier = Modifier.align(Alignment.TopStart).padding(4.dp),
                    tv = tvSizes,
                )
            }
            if (!badgeText.isNullOrEmpty()) {
                Badge(
                    text = badgeText,
                    bg = badgeBg,
                    modifier = Modifier.align(Alignment.TopStart).padding(4.dp),
                    tv = tvSizes,
                )
            }
            Column(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(horizontal = 5.dp, vertical = 4.dp),
            ) {
                if (note.isNotEmpty()) {
                    Badge(
                        text = note,
                        bg = Color.Black.copy(alpha = 0.54f),
                        modifier = Modifier.padding(bottom = 3.dp),
                        tv = tvSizes,
                    )
                }
                Text(
                    text = item.name,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = Color.White,
                    fontWeight = FontWeight.W500,
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontSize = (if (tvSizes) 14 else 12).sp,
                    ),
                )
            }
        }
    }
}

/** 角标小胶囊 (对照 Flutter 版 _badge, 1.1 升级: 胶囊形 + Medium 字重). */
@Composable
fun Badge(
    text: String,
    bg: Color,
    modifier: Modifier = Modifier,
    tv: Boolean = false,
) {
    Box(
        modifier = modifier
            .background(color = bg, shape = RoundedCornerShape(6.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    ) {
        Text(
            text = text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            color = Color.White,
            fontWeight = FontWeight.Medium,
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = (if (tv) 14 else 10).sp,
            ),
        )
    }
}

/** 通用加载/错误/空态. */
@Composable
fun LoadingBox(modifier: Modifier = Modifier) {
    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(32.dp))
    }
}

@Composable
fun ErrorBox(
    message: String,
    onRetry: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = message,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            if (onRetry != null) {
                Spacer(Modifier.height(8.dp))
                OutlinedButton(onClick = onRetry, modifier = Modifier.tvFocusFrame()) { Text("重试") }
            }
        }
    }
}

@Composable
fun EmptyBox(text: String, modifier: Modifier = Modifier) {
    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(
            text = text,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

/** 分组小标题 (设置页分区). */
@Composable
fun SectionHeader(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        modifier = modifier,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.onSurface,
        style = MaterialTheme.typography.titleSmall,
    )
}

/**
 * 直播页中"容器恒为深色"的区域 (播放器黑底画面 / TV 频道面板) 内置 true:
 * 这些区域叠在视频/深色面板上, 文字保持白字不随主题切换.
 * 默认 false = 手机/平板的频道列表面板, 跟随 App 浅/深主题.
 */
val LocalLiveDarkSurface = compositionLocalOf { false }

/** 视频分辨率文案: 1920×1080; 宽高未知 (<=0) 时返回空串. */
fun resolutionText(width: Int, height: Int): String =
    if (width > 0 && height > 0) "$width×$height" else ""

/** 直播列表项 (对照原版 item_live_channel + shape_live_focus + LiveChannelItemAdapter 配色). */
@Composable
fun LiveListItem(
    text: String,
    num: String? = null,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    large: Boolean = false,
    autofocus: Boolean = false,
    autofocusToken: Any? = null,
    virtualFocused: Boolean = false,
) {
    var realFocused by remember { mutableStateOf(false) }
    val focused = realFocused || virtualFocused
    val darkSurface = LocalLiveDarkSurface.current
    // darkSurface (视频/TV 深色面板): 保留原版亮蓝 + 白字.
    // 普通面板: 用主题强调色与内容色, 浅色下才看得清 (选中蓝字 #1890FF 在白底对比不足).
    val accent = if (darkSurface) LiveColors.Blue else MaterialTheme.colorScheme.primary
    val bg = when {
        focused -> if (darkSurface) {
            UBoxColors.Accent.copy(alpha = 0.22f)
        } else {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
        }
        selected -> if (darkSurface) {
            LiveColors.SelectedBg
        } else {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.10f)
        }
        else -> Color.Transparent
    }
    val borderColor = if (selected && !focused) accent else Color.Transparent
    val textColor = when {
        focused -> if (darkSurface) Color.White else MaterialTheme.colorScheme.primary
        selected -> accent
        else -> if (darkSurface) Color.White else MaterialTheme.colorScheme.onSurface
    }
    TvFocusable(
        onTap = onClick,
        modifier = modifier,
        autofocus = autofocus,
        autofocusToken = autofocusToken,
        forceFocused = virtualFocused,
        radius = 6.dp,
        onFocusChanged = { realFocused = it },
    ) {
        Box(
            modifier = Modifier
                .padding(horizontal = 2.dp, vertical = 2.dp)
                .background(bg, RoundedCornerShape(6.dp))
                .then(
                    if (selected) {
                        Modifier.border(1.dp, borderColor, RoundedCornerShape(6.dp))
                    } else {
                        Modifier
                    }
                )
                .padding(horizontal = 6.dp, vertical = if (large) 10.dp else 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (num != null) {
                    Text(
                        text = num,
                        color = textColor,
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontSize = (if (large) 14 else 11).sp,
                        ),
                    )
                    Spacer(Modifier.width(4.dp))
                }
                Text(
                    text = text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = textColor,
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontSize = (if (large) 17 else 13).sp,
                    ),
                )
            }
        }
    }
}

/**
 * 视频表面视图: ExoPlayer setVideoSurfaceView 挂载.
 * [aspectRatio] 非空时按视频比例 letterbox (contain); null (比例未知) 时收成 1dp 黑点
 * 等待比例到达 —— 不能铺满: 比例未知就铺满等于强行拉伸变形;
 * 比例未知时宁可黑一下也不要显示变形画面.
 */
@Composable
fun VideoSurfaceView(
    modifier: Modifier = Modifier,
    aspectRatio: Float? = null,
    scaleType: Int = 0,
    videoWidthPx: Int = 0,
    videoHeightPx: Int = 0,
    onSurfaceReady: (android.view.SurfaceView) -> Unit,
    onSurfaceDispose: () -> Unit,
) {
    val context = LocalContext.current
    val surfaceView = remember { android.view.SurfaceView(context) }
    DisposableEffect(surfaceView) {
        val callback = object : android.view.SurfaceHolder.Callback {
            override fun surfaceCreated(holder: android.view.SurfaceHolder) {
                onSurfaceReady(surfaceView)
            }
            override fun surfaceChanged(h: android.view.SurfaceHolder, f: Int, w: Int, ht: Int) {}
            override fun surfaceDestroyed(holder: android.view.SurfaceHolder) {
                onSurfaceDispose()
            }
        }
        surfaceView.holder.addCallback(callback)
        onDispose {
            surfaceView.holder.removeCallback(callback)
            onSurfaceDispose()
        }
    }
    // 画面比例 (对照 NovaBox/NovaTV 的 SCREEN_SCALE_*): SurfaceView 里视频会被拉伸铺满 Surface,
    // 所以比例必须由 View 本身的尺寸决定.
    //   0 默认 = 按视频真实比例适应 (letterbox);  1 = 16:9 适应;  2 = 4:3 适应;
    //   3 填充 = 拉伸铺满容器;  4 原始 = 视频像素尺寸 (不放大, 超出容器时适应);
    //   5 裁剪 = 按视频比例铺满容器并裁掉溢出部分.
    // 比例未知时 (内核还没上报宽高) 用 1dp 占位: 不能用 fillMaxSize (那就是拉伸变形),
    // 也不能用 0dp (ANativeWindow 不接受 0 尺寸的 buffer geometry).
    BoxWithConstraints(
        modifier = modifier.clipToBounds(),
        contentAlignment = Alignment.Center,
    ) {
        val cw = maxWidth
        val ch = maxHeight
        val natural = if (aspectRatio != null && aspectRatio > 0f) aspectRatio else 0f
        val density = androidx.compose.ui.platform.LocalDensity.current

        // 适应 (contain): 容器比目标宽 -> 以高为准, 否则以宽为准.
        fun contain(ratio: Float): Modifier =
            if (cw / ch > ratio) Modifier.size(ch * ratio, ch) else Modifier.size(cw, cw / ratio)

        // 铺满 (cover): 与 contain 相反, 超出部分由 clipToBounds 裁掉.
        fun cover(ratio: Float): Modifier =
            if (cw / ch > ratio) Modifier.requiredSize(cw, cw / ratio) else Modifier.requiredSize(ch * ratio, ch)

        // 比例未知时的占位 (黑屏等待).
        fun pending(): Modifier = Modifier.size(1.dp)

        val surfaceModifier: Modifier = when (scaleType) {
            1 -> contain(16f / 9f)
            2 -> contain(4f / 3f)
            3 -> Modifier.fillMaxSize()
            4 -> if (videoWidthPx > 0 && videoHeightPx > 0 && natural > 0f) {
                val w = with(density) { (natural * videoHeightPx).toDp() }
                val h = with(density) { videoHeightPx.toDp() }
                if (w <= cw && h <= ch) Modifier.size(w, h) else contain(natural)
            } else {
                pending()
            }
            5 -> if (natural > 0f) cover(natural) else pending()
            else -> if (natural > 0f) contain(natural) else pending()
        }
        AndroidView(
            factory = { surfaceView },
            modifier = surfaceModifier,
        )
    }
}

/** 进度条 + 时间文本 (播放页控制条). */
@Composable
fun PlayerProgressRow(
    positionMs: Long,
    durationMs: Long,
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val maxMs = if (durationMs > 0) durationMs else 1L
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = formatDuration(positionMs),
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.width(60.dp),
        )
        Slider(
            value = positionMs.coerceIn(0L, maxMs).toFloat(),
            onValueChange = { onSeek(it.toLong()) },
            valueRange = 0f..maxMs.toFloat(),
            modifier = Modifier.weight(1f),
        )
        Text(
            text = formatDuration(durationMs),
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.width(60.dp),
        )
    }
}

fun formatDuration(ms: Long): String {
    val totalSeconds = ms / 1000
    val h = totalSeconds / 3600
    val m = (totalSeconds % 3600) / 60
    val s = totalSeconds % 60
    val mm = m.toString().padStart(2, '0')
    val ss = s.toString().padStart(2, '0')
    return if (h > 0) "$h:$mm:$ss" else "$m:$ss"
}

/**
 * 二级页面顶部 AppBar (返回 + 标题 + actions).
 * [onBack] = null 时不显示返回按钮 —— TV 遥控器用返回键, 页面里不放返回按钮.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SimpleTopBar(
    title: String,
    onBack: (() -> Unit)?,
    actions: @Composable () -> Unit = {},
) {
    // 透出全局渐变背景, AppBar 不再是一块独立色板.
    TopAppBar(
        colors = androidx.compose.material3.TopAppBarDefaults.topAppBarColors(
            containerColor = Color.Transparent,
            navigationIconContentColor = MaterialTheme.colorScheme.onSurface,
            titleContentColor = MaterialTheme.colorScheme.onSurface,
            actionIconContentColor = MaterialTheme.colorScheme.onSurface,
        ),
        title = {
            Text(
                text = title,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                fontWeight = FontWeight.Bold,
            )
        },
        navigationIcon = {
            if (onBack != null) {
                IconButton(onClick = onBack) {
                    Icon(imageVector = Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                }
            }
        },
        actions = { actions() },
    )
}

/** StateFlow 收集的兼容别名. */
@Composable
fun <T> StateFlow<T>.collectAsState(): androidx.compose.runtime.State<T> =
    collectAsStateWithLifecycle()


// ---------------------------------------------------------------- TV 网格纵向焦点修正

/**
 * TV 海报网格的焦点记录: 每个条目一个 [FocusRequester] + 当前焦点条目序号.
 * 配合 [tvGridItem] (挂在每个条目上) 与 [tvGridVerticalFocus] (挂在网格上) 使用.
 */
class TvGridFocus {
    internal val requesters = HashMap<Int, FocusRequester>()
    internal var focusedIndex = -1
    internal var moving = false
}

/** 网格条目: 登记焦点请求器并记录焦点所在序号. 修饰链结构恒定. */
@Composable
fun Modifier.tvGridItem(helper: TvGridFocus, index: Int): Modifier {
    val requester = remember(helper, index) { helper.requesters.getOrPut(index) { FocusRequester() } }
    return this
        .focusRequester(requester)
        .onFocusChanged { if (it.hasFocus) helper.focusedIndex = index }
}

/**
 * 纵向换行时保持列不变.
 *
 * 问题: LazyVerticalGrid 里下一行 / 上一行还没组合 (滚出可视区) 时, Compose 自带的方向键
 * 焦点搜索找不到同列条目, 焦点会落到下一行第一列. 这里在按键预处理阶段接管上/下键:
 * 目标 = 当前序号 ± 列数 (同列), 目标不在可视区先滚一行, 等它组合后再请求焦点.
 * 第一行按上 / 最后一行按下 放行默认行为 (去顶栏 / 无处可去). 仅真 TV (遥控器) 生效.
 */
@Composable
fun Modifier.tvGridVerticalFocus(
    state: LazyGridState,
    helper: TvGridFocus,
    itemCount: Int,
    spacing: Dp,
    firstItemIndex: Int = 0,
): Modifier {
    val remote by TvMode.isRemote.collectAsStateWithLifecycle()
    if (!remote) return this
    val scope = rememberCoroutineScope()
    val spacingPx = with(LocalDensity.current) { spacing.toPx() }
    val count by rememberUpdatedState(itemCount)
    return this.onPreviewKeyEvent { event ->
        val code = event.nativeKeyEvent.keyCode
        val down = code == android.view.KeyEvent.KEYCODE_DPAD_DOWN
        val up = code == android.view.KeyEvent.KEYCODE_DPAD_UP
        if (!down && !up) return@onPreviewKeyEvent false
        val from = helper.focusedIndex
        val total = count - firstItemIndex
        if (total <= 0 || from < 0 || from >= total) return@onPreviewKeyEvent false
        val visible = state.layoutInfo.visibleItemsInfo
        val cols = (visible.maxOfOrNull { it.column } ?: return@onPreviewKeyEvent false) + 1
        if (cols <= 1) return@onPreviewKeyEvent false
        val row = from / cols
        val lastRow = (total - 1) / cols
        val target = if (down) {
            if (row >= lastRow) return@onPreviewKeyEvent false
            minOf(from + cols, total - 1)
        } else {
            if (row == 0) return@onPreviewKeyEvent false
            from - cols
        }
        val targetGridIndex = firstItemIndex + target
        // 抬键事件一并吞掉, 不再交给默认焦点搜索.
        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent true
        if (helper.moving) return@onPreviewKeyEvent true
        helper.moving = true
        scope.launch {
            try {
                val infos = state.layoutInfo.visibleItemsInfo
                if (infos.none { it.index == targetGridIndex }) {
                    val fromInfo = infos.firstOrNull { it.index == firstItemIndex + from }
                    if (fromInfo != null) {
                        val rowH = fromInfo.size.height + spacingPx
                        state.animateScrollBy(if (down) rowH else -rowH)
                    }
                    if (state.layoutInfo.visibleItemsInfo.none { it.index == targetGridIndex }) {
                        state.scrollToItem(targetGridIndex)
                    }
                }
                repeat(8) {
                    androidx.compose.runtime.withFrameNanos { }
                    val ok = try {
                        helper.requesters[target]?.requestFocus() == true
                    } catch (_: IllegalStateException) {
                        false
                    }
                    if (ok) return@launch
                }
            } finally {
                helper.moving = false
            }
        }
        true
    }
}
