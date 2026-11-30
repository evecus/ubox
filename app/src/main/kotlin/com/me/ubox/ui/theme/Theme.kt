package com.me.ubox.ui.theme

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color

/**
 * UBox 暗色主题 (三端统一: 手机 / 平板 / TV).
 *
 * 1.1 视觉升级:
 *   - 背景从纯灰面板改为 深蓝黑 (#0C1117) + 双层径向氛围光渐变 (顶部蓝紫 / 右下深青),
 *     海报类应用在暗底上更有影院感;
 *   - 强调色从灰蓝 (blueGrey) 换成更鲜亮的 "电光蓝" #5B9BFF, 与 TV 焦点光晕同色,
 *     全 App (按钮选中 / 导航选中 / 直播选中) 一个 accent 语义;
 *   - surface 层级整体加深一档, 拉开卡片与底色的对比.
 * 应用整体只有暗色 (播放器/海报场景), 不跟随系统亮色.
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

/** 直播页原版视觉规范 (对照 shape_live_focus / LiveChannelItemAdapter). */
object LiveColors {
    val Blue = Color(0xFF1890FF)
    val SelectedBg = Color(0x331890FF)
    val BadgeBg = Color(0x6C3D3D3D)
}

/**
 * 全局设计令牌 (对照原版 colors.xml 的集中式色值).
 * TV 焦点光晕 / 按钮选中 / 角标等共用同一 accent, 保证三端视觉一致.
 */
object UBoxColors {
    /** 电光蓝强调色 (焦点光晕 / TV 按钮渐变 / 选中态). */
    val Accent = Color(0xFF5B9BFF)

    /** 强调色深端 (渐变第二色 / 外圈描边). */
    val AccentDeep = Color(0xFF2B62D9)

    /** 焦点光晕色 (TV: Compose for TV Glow 的 elevationColor). */
    val FocusGlow = Color(0x995B9BFF)

    /** 焦点底色 (聚焦条目的淡 accent 填充, 海报等不透明内容会盖住它). */
    val FocusFill = Color(0x145B9BFF)

    /** 角标蓝 (原版 0CADE2). */
    val BadgeBlue = Color(0xBD0CADE2)
}

/**
 * 全 App 统一页面背景: 深蓝黑底 + 双层径向氛围光 (顶部偏左蓝紫 / 右下深青),
 * 按实际绘制尺寸按比例布光, 手机 / 平板 / TV 三端一致.
 * 全屏视频/直播页自绘黑色铺底, 不受影响.
 */
fun Modifier.uboxBackground(): Modifier = drawBehind {
    drawRect(Color(0xFF0C1117))
    drawRect(
        Brush.radialGradient(
            colors = listOf(Color(0x332C4A8C), Color.Transparent),
            center = Offset(size.width * 0.18f, 0f),
            radius = size.width * 0.9f,
        ),
    )
    drawRect(
        Brush.radialGradient(
            colors = listOf(Color(0x221C5C6C), Color.Transparent),
            center = Offset(size.width * 0.95f, size.height * 1.05f),
            radius = size.width * 0.6f,
        ),
    )
}

@Composable
fun UBoxTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = UBoxDarkColors,
        content = {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .uboxBackground(),
            ) { content() }
        },
    )
}
