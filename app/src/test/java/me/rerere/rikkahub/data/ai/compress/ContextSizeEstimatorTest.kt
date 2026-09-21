package me.rerere.rikkahub.data.ai.compress

import me.rerere.ai.core.TokenUsage
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 压缩折算的账：输入/缓存 = 目标消息最后一次请求 − 边界消息第一次请求 ＋ 边界前被减掉的消息 ＋ 固定开销 ＋ 摘要。
 */
class ContextSizeEstimatorTest {

    /** 情况一：压缩 a、b、c，边界是 d（边界之前没有被减掉的消息） */
    @Test
    fun `情况一 减边界 d 的第一次请求`() {
        val estimate = ContextSizeEstimator.estimate(
            targetLastRequest = TokenUsage(promptTokens = 30_000, cachedTokens = 20_000),
            boundaryFirstRequest = TokenUsage(promptTokens = 22_000, cachedTokens = 15_000),
            gapContentTokens = 0,
            fixedOverheadTokens = 2_000,
            summaryTokens = 1_200,
        )
        // 30000 - 22000 + 0 + 2000 + 1200
        assertEquals(11_200, estimate.promptTokens)
        // 20000 - 15000 + 2000
        assertEquals(7_000, estimate.cachedTokens)
    }

    /** 情况二：压缩 a、b、c、d，边界是 f，边界之前还有一条被减掉的用户消息 e */
    @Test
    fun `情况二 减边界 f 的第一次请求并补回消息 e`() {
        val estimate = ContextSizeEstimator.estimate(
            targetLastRequest = TokenUsage(promptTokens = 30_000, cachedTokens = 20_000),
            boundaryFirstRequest = TokenUsage(promptTokens = 26_000, cachedTokens = 17_000),
            gapContentTokens = 500,
            fixedOverheadTokens = 2_000,
            summaryTokens = 1_200,
        )
        // 30000 - 26000 + 500 + 2000 + 1200
        assertEquals(7_700, estimate.promptTokens)
        // 20000 - 17000 + 2000
        assertEquals(5_000, estimate.cachedTokens)
    }

    /** 减多了也不能出现负数 */
    @Test
    fun `估算值不会为负`() {
        val estimate = ContextSizeEstimator.estimate(
            targetLastRequest = TokenUsage(promptTokens = 100, cachedTokens = 50),
            boundaryFirstRequest = TokenUsage(promptTokens = 5_000, cachedTokens = 4_000),
            gapContentTokens = 0,
            fixedOverheadTokens = 0,
            summaryTokens = 0,
        )
        assertEquals(0, estimate.promptTokens)
        assertEquals(0, estimate.cachedTokens)
    }
}
