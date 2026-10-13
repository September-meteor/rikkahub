package me.rerere.rikkahub.data.ai.compress

import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.UsageEntry
import me.rerere.ai.ui.CompressedUsageEstimate
import me.rerere.ai.ui.UIMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 压缩时最新消息的信息估算：输入 = 固定开销 ＋ 摘要 ＋ 前文对话；缓存 = 固定开销。
 */
class ContextSizeEstimatorTest {

    @Test
    fun `输入是三项之和 缓存等于固定开销`() {
        val estimate = ContextSizeEstimator.estimate(
            fixedOverheadTokens = 2_000,
            summaryTokens = 1_200,
            historyTokens = 8_000,
        )
        assertEquals(11_200, estimate.promptTokens)
        assertEquals(2_000, estimate.cachedTokens)
    }

    @Test
    fun `三项校验 全都是正数时通过`() {
        val estimate = ContextSizeEstimator.estimate(
            fixedOverheadTokens = 2_000,
            summaryTokens = 1_200,
            historyTokens = 8_000,
        )
        val failures = ContextSizeEstimator.validate(
            fixedOverheadTokens = 2_000,
            summaryTokens = 1_200,
            historyTokens = 8_000,
            estimate = estimate,
        )
        assertTrue(failures.isEmpty())
    }

    @Test
    fun `三项里有零或负数就判错`() {
        val estimate = ContextSizeEstimator.estimate(
            fixedOverheadTokens = 0,
            summaryTokens = 1_200,
            historyTokens = 8_000,
        )
        val failures = ContextSizeEstimator.validate(
            fixedOverheadTokens = 0,
            summaryTokens = 1_200,
            historyTokens = 8_000,
            estimate = estimate,
        )
        assertTrue(failures.isNotEmpty())
    }

    @Test
    fun `显示输入不大于显示缓存时判错`() {
        val estimate = CompressedUsageEstimate(promptTokens = 1_000, cachedTokens = 1_000)
        val failures = ContextSizeEstimator.validate(
            fixedOverheadTokens = 1_000,
            summaryTokens = 1,
            historyTokens = 1,
            estimate = estimate,
        )
        assertTrue(failures.any { it.contains("显示输入") })
    }

    @Test
    fun `结转用量是各轮之和 且只取为正的那些`() {
        val removed = listOf(
            assistant(prompt = 300, cached = 200, completion = 30),
            UIMessage(role = MessageRole.USER, parts = emptyList()),
        )
        val carried = ContextSizeEstimator.carriedUsage(removed)
        assertEquals(300, carried?.promptTokens)
        assertEquals(200, carried?.cachedTokens)
        assertEquals(30, carried?.completionTokens)
    }

    private fun assistant(prompt: Int, cached: Int, completion: Int) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = emptyList(),
        usageEntries = listOf(
            UsageEntry(
                tokens = TokenUsage(
                    promptTokens = prompt,
                    cachedTokens = cached,
                    completionTokens = completion,
                ),
                durationMs = 1_000,
            )
        ),
    )
}
