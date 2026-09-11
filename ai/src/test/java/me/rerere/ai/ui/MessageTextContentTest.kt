package me.rerere.ai.ui

import me.rerere.ai.core.MessageRole
import org.junit.Assert.assertEquals
import org.junit.Test

class MessageTextContentTest {
    private fun messageOf(vararg parts: UIMessagePart) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = parts.toList()
    )

    @Test
    fun `toText should not insert blank lines for image parts`() {
        val message = messageOf(
            UIMessagePart.Text("hello"),
            UIMessagePart.Image(url = "data:image/png;base64,xxx"),
            UIMessagePart.Image(url = "data:image/png;base64,yyy")
        )

        assertEquals("hello", message.toText())
    }

    @Test
    fun `toText should skip blank text parts`() {
        val message = messageOf(
            UIMessagePart.Text("a"),
            UIMessagePart.Text(""),
            UIMessagePart.Text("b")
        )

        assertEquals("a\nb", message.toText())
    }

    @Test
    fun `toText should be empty for image only message`() {
        val message = messageOf(
            UIMessagePart.Image(url = "data:image/png;base64,xxx")
        )

        assertEquals("", message.toText())
    }

    @Test
    fun `toText should keep line breaks inside a text part`() {
        val message = messageOf(UIMessagePart.Text("line1\nline2"))

        assertEquals("line1\nline2", message.toText())
    }

    @Test
    fun `summaryAsText should keep role prefix and skip non-text parts`() {
        val message = messageOf(
            UIMessagePart.Reasoning(reasoning = "thinking"),
            UIMessagePart.Text("hello"),
            UIMessagePart.Image(url = "data:image/png;base64,xxx")
        )

        assertEquals("[ASSISTANT]: hello", message.summaryAsText())
    }
}
