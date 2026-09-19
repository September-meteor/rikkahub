package me.rerere.rikkahub.ui.components.ui.icons

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp

/**
 * 信息栏「输入」位置的电池刻度图标，由调用方决定何时使用。
 *
 * - 实心：已用上下文占上限的比例 = 当前上下文 ÷ 模型上下文上限；
 * - 细线：缓存命中位置 = 实心高度 × 缓存命中率；
 * - 深色与浅色主题共用同一套参数，不按主题分档。
 *
 * 尺寸按库里图标实测对齐（12dp 画布）：矩形高 9.75dp = 上传箭头墨迹总高；
 * 矩形宽 7.75dp = 介于箭头头部 7.5dp 与底部横线 8.0dp 之间；正极 1.1dp 加在矩形之上。
 */
@Composable
fun ContextBatteryIcon(
    usedTokens: Int,
    cachedTokens: Int,
    limitTokens: Int,
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val strokeWidth = 0.8.dp.toPx()

        // 外壳描边居中在路径上，其内边缘位于路径内侧半个描边处 = 外框 + 描边，
        // 所以实心从 外框 + (描边 + 间隙) 开始，这 0.65dp 就是肉眼看到的缝隙。
        val inset = strokeWidth + 0.65.dp.toPx()

        val nubHeight = size.height * 0.092f
        val topPad = size.height * 0.048f
        val bottomPad = size.height * 0.048f
        val bodyTop = topPad + nubHeight
        val bodyHeight = size.height - bodyTop - bottomPad
        val bodyWidth = size.width * 0.646f
        val bodyLeft = (size.width - bodyWidth) / 2f
        val bodyRadius = bodyWidth * 0.16f

        // 正极（朝上）
        val nubWidth = bodyWidth * 0.45f
        drawRoundRect(
            color = color,
            topLeft = Offset((size.width - nubWidth) / 2f, topPad + strokeWidth / 2f),
            size = Size(nubWidth, nubHeight),
            cornerRadius = CornerRadius(nubHeight * 0.3f),
            style = Stroke(width = strokeWidth),
        )
        // 外壳
        drawRoundRect(
            color = color,
            topLeft = Offset(bodyLeft + strokeWidth / 2f, bodyTop + strokeWidth / 2f),
            size = Size(bodyWidth - strokeWidth, bodyHeight - strokeWidth),
            cornerRadius = CornerRadius(bodyRadius),
            style = Stroke(width = strokeWidth),
        )

        // 内腔 = 外壳内边缘再让出可见间隙
        val innerLeft = bodyLeft + inset
        val innerTop = bodyTop + inset
        val innerWidth = (bodyWidth - inset * 2f).coerceAtLeast(0f)
        val innerHeight = (bodyHeight - inset * 2f).coerceAtLeast(0f)
        if (innerWidth <= 0f || innerHeight <= 0f) return@Canvas

        // 实心：当前上下文 ÷ 上限
        val usedRatio = (usedTokens.toFloat() / limitTokens.coerceAtLeast(1)).coerceIn(0f, 1f)
        val fillHeight = innerHeight * usedRatio
        val innerBottom = innerTop + innerHeight
        if (fillHeight > 0f) {
            val fillRadius = minOf(
                bodyRadius - inset,
                innerWidth * 0.12f,
                fillHeight / 2f,
            ).coerceAtLeast(0f)
            drawRoundRect(
                color = color,
                topLeft = Offset(innerLeft, innerBottom - fillHeight),
                size = Size(innerWidth, fillHeight),
                cornerRadius = CornerRadius(fillRadius),
            )
        }

        // 细线：实心高度 × 缓存命中率（颜色略淡、左右略宽出电池）
        if (cachedTokens > 0 && usedTokens > 0) {
            val cacheRatio = (cachedTokens.toFloat() / usedTokens).coerceIn(0f, 1f)
            val lineY = innerBottom - fillHeight * cacheRatio
            val overhang = strokeWidth * 1.6f
            drawLine(
                color = color.copy(alpha = 0.6f),
                start = Offset(innerLeft - overhang, lineY),
                end = Offset(innerLeft + innerWidth + overhang, lineY),
                strokeWidth = strokeWidth * 1.1f,
            )
        }
    }
}
