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
import me.rerere.ai.registry.ModelRegistry
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.displayToolDurationMs
import me.rerere.ai.ui.hasToolRounds
import me.rerere.ai.ui.lastRequestUsage
import me.rerere.ai.ui.totalCompletionTokens
import me.rerere.ai.ui.totalGenerationDurationMs
import me.rerere.ai.ui.totalUsage
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Clock02
import me.rerere.hugeicons.stroke.Download04
import me.rerere.hugeicons.stroke.Upload02
import me.rerere.hugeicons.stroke.Zap
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.ui.components.ui.icons.ContextBatteryIcon
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.utils.formatNumber
import me.rerere.rikkahub.utils.toFixed
import java.time.Duration

/** 内置 registry 查不到模型上下文上限、模型设置里也没填时的兜底值 */
private const val DEFAULT_CONTEXT_LIMIT = 1_000_000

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
    /** 是否切到「对话累计」视图；默认显示本条消息（单次） */
    showCumulativeUsage: Boolean = false,
) {
    val settings = LocalSettings.current.displaySetting
    val appSettings = LocalSettings.current

    ProvideTextStyle(MaterialTheme.typography.labelSmall.copy(color = color)) {
        CompositionLocalProvider(LocalContentColor provides color) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
                modifier = modifier.padding(horizontal = 4.dp),
            ) {
                val usage = message.usage
                if (!message.isContextSummary && settings.showTokenUsage && usage != null) {
                    // 默认显示本条消息请求的用量（输入口径由「显示当前上下文」决定）；
                    // 开关开启后，可用消息操作栏的按钮切到"对话累计"（截至本条，匹配官方控制台口径）；
                    // 生成中固定显示本条消息的实时消耗（按钮不生效）。
                    // 模型上下文上限：模型设置里填的值 → 内置 registry（按消息记录的模型 id）→ 兜底值
                    val contextLimit = message.modelId
                        ?.let { appSettings.providers.findModelById(it)?.contextLength }
                        ?: message.modelId
                            ?.let { appSettings.providers.findModelById(it)?.modelId }
                            ?.let { ModelRegistry.MODEL_CONTEXT_LENGTH.getData(it) }
                        ?: DEFAULT_CONTEXT_LIMIT
                    // 「单次」口径：本条消息请求的用量。
                    // 输入：默认取最后一次请求的 prompt；「显示当前上下文」开启时再加上本条消息的输出
                    //（即截止当前消息的上下文规模）。缓存取最后一次请求的 cached（分母就是屏幕上这个输入），
                    // 输出取各轮 completion 之和；无轮次明细（旧数据）时与原值一致。
                    val singleUsage = usage.let { live ->
                        val lastRequest = message.lastRequestUsage() ?: live
                        // 压缩折算过的那条消息用估算值（输入/缓存），其余一律用真实记录
                        val estimate = message.compressedEstimate
                        val input = (estimate?.promptTokens ?: lastRequest.promptTokens) +
                            if (settings.showCurrentContext) lastRequest.completionTokens else 0
                        val output = message.totalCompletionTokens()
                        live.copy(
                            promptTokens = input,
                            cachedTokens = estimate?.cachedTokens ?: lastRequest.cachedTokens,
                            completionTokens = output,
                            totalTokens = input + output,
                        )
                    }
                    val displayUsage = when {
                        // 生成中显示本条消息的实时消耗；压缩折算过的那条消息同样按折算值显示输入/缓存
                        isGenerating -> (message.totalUsage() ?: usage).let { live ->
                            val estimate = message.compressedEstimate
                            if (estimate == null) {
                                live
                            } else {
                                live.copy(
                                    promptTokens = estimate.promptTokens,
                                    cachedTokens = estimate.cachedTokens,
                                )
                            }
                        }
                        // 按钮选中：截至本条消息的对话累计
                        showCumulativeUsage -> cumulativeUsage ?: singleUsage
                        // 默认：本条消息请求的用量（输入口径由「显示当前上下文」决定）
                        else -> singleUsage
                    }
                    // 累计视图与生成中显示的是各轮输入之和，对模型窗口上限没有意义，仍用原图标
                    val showContextBattery = settings.showCurrentContext &&
                        !showCumulativeUsage &&
                        !isGenerating
                    // Input tokens
                    StatsItem(
                        icon = {
                            if (showContextBattery) {
                                // 输入位置画成电池刻度：实心=已用上下文，细线=缓存命中位置
                                ContextBatteryIcon(
                                    usedTokens = displayUsage.promptTokens,
                                    cachedTokens = displayUsage.cachedTokens,
                                    limitTokens = contextLimit,
                                    color = color,
                                    modifier = Modifier.size(12.dp),
                                )
                            } else {
                                Icon(
                                    imageVector = HugeIcons.Upload02,
                                    contentDescription = "Input",
                                    tint = color,
                                    modifier = Modifier.size(12.dp),
                                )
                            }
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
                        val useCumulativeTime = showCumulativeUsage &&
                            !isGenerating && cumulativeGenerationMs != null
                        val shownGenerationMs = if (useCumulativeTime) {
                            // useCumulativeTime 已保证 cumulativeGenerationMs 非空
                            cumulativeGenerationMs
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
