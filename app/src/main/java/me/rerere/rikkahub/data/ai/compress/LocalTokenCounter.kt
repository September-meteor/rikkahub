package me.rerere.rikkahub.data.ai.compress

import com.knuddels.jtokkit.Encodings
import com.knuddels.jtokkit.api.EncodingType
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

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

    /**
     * 一条消息里能拿去计数的内容：文字、思考、工具调用与结果、服务端工具、附件文件名。
     *
     * 图片、视频、音频没法用词表量，不在这里（这类内容会被数少）。旧版本留下的
     * 搜索 / tool_call / tool_result 三种类型按文本处理，避免老会话被少算。
     */
    fun countableText(message: UIMessage): String = buildString {
        message.parts.forEach { part -> append(part.countableText()) }
    }

    @Suppress("DEPRECATION")
    private fun UIMessagePart.countableText(): String = when (this) {
        is UIMessagePart.Text -> text.line()
        is UIMessagePart.Reasoning -> reasoning.line()
        is UIMessagePart.Document -> fileName.line()
        is UIMessagePart.Tool -> buildString {
            append(toolName)
            append('\n')
            append(input)
            append('\n')
            output.forEach { output -> append(output.countableText()) }
        }

        is UIMessagePart.ServerTool -> buildString {
            append(toolName)
            append('\n')
            input?.let { append(it.toString()) }
            append('\n')
            output?.let { append(it.toString()) }
            append('\n')
        }

        is UIMessagePart.ToolCall -> buildString {
            append(toolName)
            append('\n')
            append(arguments)
            append('\n')
        }

        is UIMessagePart.ToolResult -> buildString {
            append(toolName)
            append('\n')
            append(arguments.toString())
            append('\n')
            append(content.toString())
            append('\n')
        }

        // 图片、视频、音频，以及已废弃且不带内容的搜索：都量不了
        else -> ""
    }

    private fun String.line(): String = if (isNotBlank()) "$this\n" else ""
}
