package me.rerere.rikkahub.data.ai.compress

import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.sum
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
}
