package com.me.ubox.ui.theme

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.core.view.WindowCompat
import com.me.ubox.data.ThemePrefs
import com.me.ubox.data.Wallpaper
import kotlin.math.roundToInt

/**
 * UBox 主题 (三端统一: 手机 / 平板 / TV).
 *
 * 主题模式由 [ThemePrefs] 持久化: 跟随系统 / 浅色 / 深色.
 * - 深色沿用 1.1 的影院感: 深蓝黑 (#0C1117) + 双层径向氛围光 + 电光蓝 #5B9BFF.
 * - 浅色是同语义的亮色色板: 近白底 (#F6F8FB) + 更深的强调蓝 (#2B62D9, 保证白底上文字可读).
 *
 * 注意: 播放器控制层 / 直播全屏页 / 海报上的角标与渐变遮罩是"叠在画面上"的内容,
 * 它们始终保持黑底白字, 不随本主题切换 (见 PlayerWidgets / LiveScreen / VodPoster).
 */
private val UBoxDarkColors = darkColorScheme(
    primary = Color(0xFF5B9BFF),
    onPrimary = Color(0xFF0A1B33),
    primaryContainer = Color(0xFF1E3A5F),
    onPrimaryContainer = Color(0xFFD4E4FF),
    secondary = Color(0xFF9FB8CE),
    onSecondary = Color(0xFF0E1D26),
    secondaryContainer = Color(0xFF24333D),
    onSecondaryContainer = Color(0xFFD3E3E9),
    tertiary = Color(0xFFFFB86C),
    onTertiary = Color(0xFF33230A),
    background = Color(0xFF0C1117),
    onBackground = Color(0xFFE3E7EA),
    surface = Color(0xFF0F151D),
    onSurface = Color(0xFFE3E7EA),
    surfaceVariant = Color(0xFF3A4249),
    onSurfaceVariant = Color(0xFFC1C9CE),
    surfaceContainerLowest = Color(0xFF090D12),
    surfaceContainerLow = Color(0xFF131921),
    surfaceContainer = Color(0xFF171E27),
    surfaceContainerHigh = Color(0xFF212934),
    surfaceContainerHighest = Color(0xFF2C3540),
    error = Color(0xFFCF6679),
    onError = Color(0xFF1A1214),
    outline = Color(0xFF8B9198),
    outlineVariant = Color(0xFF3A4249),
    inverseSurface = Color(0xFFE3E7EA),
    inverseOnSurface = Color(0xFF2A3136),
)

private val UBoxLightColors = lightColorScheme(
    // 强调色比深色的 #5B9BFF 压深一档: 作为文字/图标时白底上对比度达标.
    primary = Color(0xFF2B62D9),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFDCE8FF),
    onPrimaryContainer = Color(0xFF12305F),
    secondary = Color(0xFF4A6478),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFDDE7ED),
    onSecondaryContainer = Color(0xFF12232E),
    tertiary = Color(0xFFA85600),
    onTertiary = Color(0xFFFFFFFF),
    background = Color(0xFFF6F8FB),
    onBackground = Color(0xFF1A2029),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF1A2029),
    surfaceVariant = Color(0xFFE1E7ED),
    onSurfaceVariant = Color(0xFF57626C),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF6F8FB),
    surfaceContainer = Color(0xFFEEF2F7),
    surfaceContainerHigh = Color(0xFFE7ECF3),
    surfaceContainerHighest = Color(0xFFDDE4ED),
    error = Color(0xFFB3261E),
    onError = Color(0xFFFFFFFF),
    outline = Color(0xFF707880),
    outlineVariant = Color(0xFFC4CCD4),
    inverseSurface = Color(0xFF2A3136),
    inverseOnSurface = Color(0xFFF2F5F8),
)

/** 当前是否深色主题. 页面里需要"黑底白字/亮底深字"二选一时读它. */
val LocalUboxDarkTheme = compositionLocalOf { true }

/** 当前背景壁纸; null = 使用主题原本的背景. */
val LocalUboxWallpaper = compositionLocalOf<ImageBitmap?> { null }

/** 壁纸上是否压半透明蒙版 (设置页开关). */
val LocalUboxWallpaperScrim = compositionLocalOf { true }

/** 直播页原版视觉规范 (对照 shape_live_focus / LiveChannelItemAdapter).
 *  直播页画面与频道面板始终是深色, 不随主题切换. */
object LiveColors {
    val Blue = Color(0xFF1890FF)
    val SelectedBg = Color(0x331890FF)
    val BadgeBg = Color(0x6C3D3D3D)
}

/**
 * 全局设计令牌 (对照原版 colors.xml 的集中式色值).
 * 深色令牌保持原值; 浅色令牌单独定义, 避免"白描边/淡光晕"在亮底上消失.
 */
object UBoxColors {
    /** 电光蓝强调色 (焦点光晕 / TV 按钮渐变 / 选中态) —— 深色主题. */
    val Accent = Color(0xFF5B9BFF)

    /** 强调色深端 (渐变第二色 / 外圈描边) —— 深色主题. */
    val AccentDeep = Color(0xFF2B62D9)

    /** 焦点光晕色 (TV: elevationColor) —— 深色主题. */
    val FocusGlow = Color(0x995B9BFF)

    /** 焦点底色 (淡 accent 填充) —— 深色主题. */
    val FocusFill = Color(0x145B9BFF)

    /** 角标蓝 (原版 0CADE2; 角标叠在海报上, 两套主题不变). */
    val BadgeBlue = Color(0xBD0CADE2)

    // ---------------- 浅色主题对应令牌 ----------------
    val AccentLight = Color(0xFF2B62D9)
    val AccentDeepLight = Color(0xFF17439B)
    val FocusGlowLight = Color(0x662B62D9)
    val FocusFillLight = Color(0x122B62D9)

    /** 焦点内圈描边: 深底用白, 亮底用深灰, 保证两种主题都看得见. */
    val FocusStrokeLight = Color(0xFF26313D)

    @Composable
    fun accent(dark: Boolean = LocalUboxDarkTheme.current): Color =
        if (dark) Accent else AccentLight

    @Composable
    fun accentDeep(dark: Boolean = LocalUboxDarkTheme.current): Color =
        if (dark) AccentDeep else AccentDeepLight

    @Composable
    fun focusGlow(dark: Boolean = LocalUboxDarkTheme.current): Color =
        if (dark) FocusGlow else FocusGlowLight

    @Composable
    fun focusFill(dark: Boolean = LocalUboxDarkTheme.current): Color =
        if (dark) FocusFill else FocusFillLight

    @Composable
    fun focusStroke(dark: Boolean = LocalUboxDarkTheme.current): Color =
        if (dark) Color.White else FocusStrokeLight
}

/**
 * 全 App 统一页面背景: 底色 + 双层径向氛围光 (顶部偏左蓝 / 右下青),
 * 按实际绘制尺寸按比例布光, 手机 / 平板 / TV 三端一致.
 * 全屏视频/直播页自绘黑色铺底, 不受影响.
 */
@Composable
fun Modifier.uboxBackground(): Modifier {
    val dark = LocalUboxDarkTheme.current
    val wallpaper = LocalUboxWallpaper.current
    if (wallpaper != null) {
        // 图片上压一层主题色蒙版, 保证浅色主题的深字 / 深色主题的浅字都看得清; 可在设置里关闭.
        val scrim = when {
            !LocalUboxWallpaperScrim.current -> null
            dark -> Color(0x8C0C1117)
            else -> Color(0x99F6F8FB)
        }
        return drawBehind {
            drawCenterCrop(wallpaper)
            if (scrim != null) drawRect(scrim)
        }
    }
    val base = if (dark) Color(0xFF0C1117) else Color(0xFFF6F8FB)
    val topGlow = if (dark) Color(0x332C4A8C) else Color(0x142B62D9)
    val bottomGlow = if (dark) Color(0x221C5C6C) else Color(0x0E1C5C6C)
    return drawBehind {
        drawRect(base)
        drawRect(
            Brush.radialGradient(
                colors = listOf(topGlow, Color.Transparent),
                center = Offset(size.width * 0.18f, 0f),
                radius = size.width * 0.9f,
            ),
        )
        drawRect(
            Brush.radialGradient(
                colors = listOf(bottomGlow, Color.Transparent),
                center = Offset(size.width * 0.95f, size.height * 1.05f),
                radius = size.width * 0.6f,
            ),
        )
    }
}

/** 等比铺满并居中裁剪. */
private fun DrawScope.drawCenterCrop(image: ImageBitmap) {
    val scale = maxOf(size.width / image.width, size.height / image.height)
    if (scale <= 0f) return
    val srcW = (size.width / scale).roundToInt().coerceIn(1, image.width)
    val srcH = (size.height / scale).roundToInt().coerceIn(1, image.height)
    drawImage(
        image = image,
        srcOffset = IntOffset((image.width - srcW) / 2, (image.height - srcH) / 2),
        srcSize = IntSize(srcW, srcH),
        dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()),
    )
}

/**
 * 状态栏 / 导航栏图标明暗跟随主题: 浅色主题用深色图标, 深色主题用浅色图标.
 * 系统栏被沉浸式效果隐藏时 (播放器 / 直播全屏) 不影响隐藏逻辑.
 */
// API 35 弃用了 Window.statusBarColor/navigationBarColor, 但 minSdk 24 的主题配色
// 仍需按版本设置系统栏底色 (API 35+ 设置依然有效).
@Suppress("DEPRECATION")
@Composable
private fun ThemeSystemBarsEffect(darkTheme: Boolean) {
    val view = LocalView.current
    DisposableEffect(darkTheme) {
        val window = view.context.findThemeActivity()?.window

        if (window != null) {
            val controller = WindowCompat.getInsetsController(window, view)
            controller.isAppearanceLightStatusBars = !darkTheme
            controller.isAppearanceLightNavigationBars = !darkTheme
            val barColor = if (darkTheme) 0xFF0C1117.toInt() else 0xFFF6F8FB.toInt()
            window.statusBarColor = barColor
            window.navigationBarColor = barColor
            window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(barColor))
        }
        onDispose {
            // 主题切换由下一次 effect 立即覆盖, 这里不恢复, 避免闪烁回旧配色.
        }
    }
}

private tailrec fun android.content.Context.findThemeActivity(): android.app.Activity? =
    when (this) {
        is android.app.Activity -> this
        is android.content.ContextWrapper -> baseContext.findThemeActivity()
        else -> null
    }

@Composable
fun UBoxTheme(content: @Composable () -> Unit) {
    val mode by ThemePrefs.mode.collectAsState()
    val systemDark = androidx.compose.foundation.isSystemInDarkTheme()
    val darkTheme = when (mode) {
        ThemePrefs.MODE_LIGHT -> false
        ThemePrefs.MODE_DARK -> true
        else -> systemDark
    }
    ThemeSystemBarsEffect(darkTheme)
    val wallpaper by Wallpaper.image.collectAsState()
    val wallpaperScrim by Wallpaper.scrim.collectAsState()
    val baseColors = if (darkTheme) UBoxDarkColors else UBoxLightColors
    // 有壁纸时页面级底色 (Scaffold / TopAppBar / ListItem 默认用它们) 改为透明, 露出根部的图片;
    // 弹窗、卡片用的 surfaceContainer* 保持不透明.
    val colors = if (wallpaper == null) {
        baseColors
    } else {
        baseColors.copy(background = Color.Transparent, surface = Color.Transparent)
    }
    CompositionLocalProvider(
        LocalUboxDarkTheme provides darkTheme,
        LocalUboxWallpaper provides wallpaper,
        LocalUboxWallpaperScrim provides wallpaperScrim,
    ) {
        MaterialTheme(
            colorScheme = colors,
            content = {
                // 手机端有 Scaffold 兜底设置 LocalContentColor, 平板/TV 没有 Scaffold,
                // 未显式指定颜色的 Text 会取默认值 (黑色), 深色主题下变成黑字看不清.
                // 这里统一把内容色设为 onBackground, 三端一致.
                CompositionLocalProvider(
                    LocalContentColor provides MaterialTheme.colorScheme.onBackground,
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .uboxBackground(),
                    ) { content() }
                }
            },
        )
    }
}
