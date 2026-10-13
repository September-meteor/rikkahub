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
     * 压缩时最新消息的显示值：假设它生成在压缩后的历史上。
     *
     * 输入 = 固定开销 ＋ 摘要 ＋ 前文对话；缓存 = 固定开销。压缩把前文换成了摘要之后，
     * 这条消息往后每次请求能命中的只有固定开销那一块（系统提示词、工具 schema、记忆），
     * 摘要与前文对话都是新内容，命不中。
     */
    fun estimate(
        fixedOverheadTokens: Int,
        summaryTokens: Int,
        historyTokens: Int,
    ): CompressedUsageEstimate = CompressedUsageEstimate(
        promptTokens = fixedOverheadTokens + summaryTokens + historyTokens,
        cachedTokens = fixedOverheadTokens,
    )

    /**
     * 数据与结果的校验：返回空列表即通过，否则每一项是一条未通过的原因（不改变显示值）。
     *
     * 三项计数为 0 或为负说明取不到内容；显示输入、显示缓存必须为正，且显示输入大于显示缓存。
     */
    fun validate(
        fixedOverheadTokens: Int,
        summaryTokens: Int,
        historyTokens: Int,
        estimate: CompressedUsageEstimate,
    ): List<String> = buildList {
        if (fixedOverheadTokens <= 0) add("固定开销 $fixedOverheadTokens ≤ 0")
        if (summaryTokens <= 0) add("摘要 $summaryTokens ≤ 0")
        if (historyTokens <= 0) add("前文对话 $historyTokens ≤ 0")
        if (estimate.promptTokens <= 0) add("显示输入 ${estimate.promptTokens} ≤ 0")
        if (estimate.cachedTokens <= 0) add("显示缓存 ${estimate.cachedTokens} ≤ 0")
        if (estimate.promptTokens <= estimate.cachedTokens) {
            add("显示输入 ${estimate.promptTokens} ≤ 显示缓存 ${estimate.cachedTokens}")
        }
    }
}
