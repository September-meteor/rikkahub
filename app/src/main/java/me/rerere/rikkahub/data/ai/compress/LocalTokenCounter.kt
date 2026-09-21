package me.rerere.rikkahub.data.ai.compress

import com.knuddels.jtokkit.Encodings
import com.knuddels.jtokkit.api.EncodingType

/**
 * 内容 → token 的本地兜底计数：provider 没有计数接口时用本地词表近似。
 *
 * 词表是 OpenAI 系的，对别的厂商模型只能算近似，得到的是估算值而非真实请求值。
 */
internal object LocalTokenCounter {
    private val encoding by lazy {
        Encodings.newLazyEncodingRegistry().getEncoding(EncodingType.CL100K_BASE)
    }

    fun count(text: String): Int = if (text.isEmpty()) 0 else encoding.countTokens(text)
}
