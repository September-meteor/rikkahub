package me.rerere.rikkahub.data.ai.compress

import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.sum
import me.rerere.ai.ui.CompressedUsageEstimate
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.totalUsage

/**
 * 压缩对话历史时的用量计算。纯函数，便于单测（整条压缩链路依赖 provider，很难测）。
 */
internal object ContextSizeEstimator {

    /** 被压缩掉的这些消息**真实**耗费之和（多轮求和），用于累计口径的结转。 */
    fun carriedUsage(removed: List<UIMessage>): TokenUsage? {
        var acc: TokenUsage? = null
        for (message in removed) {
            val usage = message.totalUsage() ?: continue
            acc = acc?.sum(usage) ?: usage
        }
        // 注意：不能用 totalTokens 判空——某些 provider 只回 prompt/completion，
        // totalTokens 会是 0，用它会把这笔结转整个丢掉（累计凭空少一截）。
        return acc?.takeIf { it.promptTokens + it.completionTokens > 0 }
    }

    /**
     * 压缩折算：把目标消息的真实记录值，换成"假设它生成在压缩后的历史上"的估算值。
     *
     * - 基准取目标消息**最后一次请求**的输入/缓存；
     * - 减项取边界消息（保留段里第一条助手消息）**第一次请求**的输入/缓存，它正好把被压缩段整段括住；
     * - [gapContentTokens] 是边界之前那条被一起减掉的保留消息，按内容量补回（只补输入，用户消息没有缓存值）；
     * - [fixedOverheadTokens] 是系统提示词、工具 schema、记忆那一堆；[summaryTokens] 是本次压缩产生的摘要合计。
     *
     * 减多了也不能出负数。
     */
    fun estimate(
        targetLastRequest: TokenUsage,
        boundaryFirstRequest: TokenUsage,
        gapContentTokens: Int,
        fixedOverheadTokens: Int,
        summaryTokens: Int,
    ): CompressedUsageEstimate = CompressedUsageEstimate(
        promptTokens = (targetLastRequest.promptTokens - boundaryFirstRequest.promptTokens +
            gapContentTokens + fixedOverheadTokens + summaryTokens).coerceAtLeast(0),
        cachedTokens = (targetLastRequest.cachedTokens - boundaryFirstRequest.cachedTokens +
            fixedOverheadTokens).coerceAtLeast(0),
    )
}
