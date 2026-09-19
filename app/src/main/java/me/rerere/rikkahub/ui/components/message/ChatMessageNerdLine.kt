package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import kotlinx.datetime.toJavaLocalDateTime
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.cachedPercent
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.displayToolDurationMs
import me.rerere.ai.ui.hasToolRounds
import me.rerere.ai.ui.totalCompletionTokens
import me.rerere.ai.ui.totalGenerationDurationMs
import me.rerere.ai.ui.totalUsage
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Clock02
import me.rerere.hugeicons.stroke.Download04
import me.rerere.hugeicons.stroke.Upload02
import me.rerere.hugeicons.stroke.Zap
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.utils.formatNumber
import me.rerere.rikkahub.utils.toFixed
import java.time.Duration

/**
 * 显示消息的技术统计信息（如 token 使用量）
 */
@Composable
fun ChatMessageNerdLine(
    message: UIMessage,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.secondary.copy(alpha = 0.5f),
    cumulativeUsage: TokenUsage? = null,
    /** 累计口径的耗时（截至本条）：生成耗时合计 / 工具执行耗时合计，毫秒；null 表示调用方未提供 */
    cumulativeGenerationMs: Long? = null,
    cumulativeToolMs: Long? = null,
    /** 累计口径下、截至本条是否跑过工具（与单次视图共用 hasToolRounds 判据） */
    cumulativeToolRounds: Boolean = false,
    isGenerating: Boolean = false,
    showSingleTokenUsage: Boolean = false,
) {
    val settings = LocalSettings.current.displaySetting

    ProvideTextStyle(MaterialTheme.typography.labelSmall.copy(color = color)) {
        CompositionLocalProvider(LocalContentColor provides color) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
                modifier = modifier.padding(horizontal = 4.dp),
            ) {
                val usage = message.usage
                if (!message.isContextSummary && settings.showTokenUsage && usage != null) {
                    // 累计口径：生成中显示"本次消息消耗"（随工具轮次实时增长），
                    // 生成结束后切换为"对话累计"（截至本条消息，匹配官方控制台口径）。
                    // 未传入累计值（其他调用方）或历史消息无轮次明细时，回退为本条消息自己的累计/单次 usage。
                    // 「单次」口径：本条消息自己的用量。
                    // 输入/缓存即最后一次请求的值，输出取各轮之和；无轮次明细时与原值一致。
                    val singleUsage = usage.let { live ->
                        val output = message.totalCompletionTokens()
                        live.copy(
                            completionTokens = output,
                            totalTokens = live.promptTokens + output,
                        )
                    }
                    val displayUsage = when {
                        // 未开启累计开关：本条消息自己的口径（输入/缓存取最后一次请求，输出取各轮之和）
                        !settings.showCumulativeTokenUsage -> singleUsage
                        showSingleTokenUsage -> singleUsage
                        isGenerating -> message.totalUsage() ?: usage
                        else -> cumulativeUsage ?: message.totalUsage() ?: usage
                    }
                    // Input tokens
                    StatsItem(
                        icon = {
                            Icon(
                                imageVector = HugeIcons.Upload02,
                                contentDescription = "Input",
                                tint = color,
                                modifier = Modifier.size(12.dp)
                            )
                        },
                        content = {
                            Text(text = "${displayUsage.promptTokens.formatNumber()} tokens")
                            // Cached tokens（附缓存命中占总输入的比例；输入为 0 时无法计算则省略百分比）
                            val percent = displayUsage.cachedPercent()
                            if (percent != null) {
                                Text(
                                    text = "(${displayUsage.cachedTokens.formatNumber()} cached $percent%)"
                                )
                            } else if (displayUsage.cachedTokens > 0) {
                                Text(
                                    text = "(${displayUsage.cachedTokens.formatNumber()} cached)"
                                )
                            }
                        }
                    )
                    // Output tokens
                    StatsItem(
                        icon = {
                            Icon(
                                imageVector = HugeIcons.Download04,
                                contentDescription = "Output",
                                modifier = Modifier.size(12.dp)
                            )
                        },
                        content = {
                            Text(text = "${displayUsage.completionTokens.formatNumber()} tokens")
                        }
                    )
                    // TPS 与耗时
                    if (message.finishedAt != null) {
                        val duration = Duration.between(
                            message.createdAt.toJavaLocalDateTime(),
                            message.finishedAt!!.toJavaLocalDateTime()
                        )
                        val wallMs = duration.toMillis()
                        // 本条消息：模型输出时间 = 各轮纯生成耗时之和（无明细时退回总时长）；
                        // 工具执行时间优先用各轮记录值（不含审批/追问等待），旧数据回退「总时长 − 生成」
                        val generationDurationMs = message.totalGenerationDurationMs()
                        val generationMs = if (generationDurationMs > 0) generationDurationMs else wallMs
                        // 工具执行时间：统一走 displayToolDurationMs（有记录用记录；旧数据回退「总时长 − 各轮生成」）
                        val toolMs = message.displayToolDurationMs()

                        // 累计口径：时间与速度也取截至本条的合计（生成/工具耗时之和；速度 = 总输出 ÷ 总生成耗时），
                        // 与同屏的输入/缓存/输出同口径，避免"累计数值配本条耗时"
                        val useCumulativeTime = settings.showCumulativeTokenUsage &&
                            !showSingleTokenUsage && !isGenerating && cumulativeGenerationMs != null
                        val shownGenerationMs = if (useCumulativeTime) {
                            cumulativeGenerationMs ?: generationMs
                        } else {
                            generationMs
                        }
                        val shownToolMs = if (useCumulativeTime) (cumulativeToolMs ?: 0L) else toolMs

                        // 速度的分子用同屏显示的输出量，保证"输出 ÷ 时间 ≈ 速度"在任何口径下都成立
                        val tps = if (shownGenerationMs > 0) {
                            displayUsage.completionTokens.toFloat() / shownGenerationMs * 1000
                        } else {
                            0f
                        }
                        val seconds = (shownGenerationMs / 1000f).toFixed(1)
                        val toolSeconds = (shownToolMs / 1000f).toFixed(1)
                        // 有工具才算工具时间：单次判本条、累计判截至本条，共用 hasToolRounds 判据
                        val showToolTime = if (useCumulativeTime) {
                            cumulativeToolRounds
                        } else {
                            message.hasToolRounds()
                        }
                        StatsItem(
                            icon = {
                                Icon(
                                    imageVector = HugeIcons.Zap,
                                    contentDescription = "Speed",
                                    modifier = Modifier.size(12.dp)
                                )
                            },
                            content = {
                                Text(text = "${tps.toFixed(1)} tok/s")
                            }
                        )

                        StatsItem(
                            icon = {
                                Icon(
                                    imageVector = HugeIcons.Clock02,
                                    contentDescription = "Duration",
                                    modifier = Modifier.size(12.dp)
                                )
                            },
                            content = {
                                Text(
                                    text = if (showToolTime) {
                                        "${seconds}s(+${toolSeconds}s)"
                                    } else {
                                        "${seconds}s"
                                    }
                                )
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun StatsItem(
    icon: @Composable () -> Unit,
    content: @Composable () -> Unit
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(1.dp),
    ) {
        icon()
        content()
    }
}
