package dev.armyja.cindylite.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontFamily
import dev.armyja.cindylite.im.ChatMember
import org.junit.Assert.*
import org.junit.Test

class MessageMentionsTest {
    private val members = listOf(
        ChatMember("a", "小林", "bot", false, "member"),
        ChatMember("b", "Ana Li", "human", true, "owner"),
        ChatMember("c", "小林", "human", false, "member"),
        ChatMember("d", "Ana", "human", false, "member")
    ).associateBy { it.id }

    @Test fun exactNamesResolveToRoomIdsAndTapsDoNotChangeCopiedText() {
        val text = "👋 @Ana Li，@小林 由我来确认 @Ana。"
        val labels = messageMentionLabels(members, setOf("a", "b", "d"), null)
        val selected = mutableListOf<String>()
        val body = decorateMentions(AnnotatedString(text), labels, Color.Blue) { selected.add(it) }
        assertEquals(text, body.text)
        val links = body.getLinkAnnotations(0, body.length)
        assertEquals(listOf("@Ana Li", "@小林", "@Ana"), links.map { text.substring(it.start, it.end) })
        assertTrue(body.spanStyles.all { it.item == mentionStyle(Color.Blue) })
        links.forEach { it.item.linkInteractionListener?.onClick(it.item) }
        assertEquals(listOf("b", "a", "d"), selected)
    }

    @Test fun ambiguousLegacyNamesAndBroadcastsDoNotTargetAnArbitraryMember() {
        val text = AnnotatedString("@小林 @所有人")
        val labels = messageMentionLabels(members, setOf("a", "c"), "humans")
        val result = decorateMentions(text, labels, Color.Blue) { fail() }
        assertEquals(2, result.spanStyles.size)
        assertTrue(result.getLinkAnnotations(0, result.length).isEmpty())
        assertNull(messageMentionLabels(members, null, null)["小林"])
        assertEquals("b", messageMentionLabels(members, null, null)["Ana Li"])
        assertTrue(messageMentionLabels(members, setOf("missing"), null).isEmpty())
        assertTrue(messageMentionLabels(members, emptySet(), null).isEmpty())
    }

    @Test fun mailInlineCodeExistingLinksAndLongerIdentifiersKeepTheirMeaning() {
        val body = buildAnnotatedString {
            append("a@Ana.io @Anabel ")
            withStyle(SpanStyle(fontFamily = FontFamily.Monospace)) { append("@Ana") }
            append(" ")
            withLink(LinkAnnotation.Url("https://example.org")) { append("@Ana") }
            append("\n```\n@Ana\n```\n@Ana")
        }
        val result = decorateMentions(body, mapOf("Ana" to "d"), Color.Blue) { fail() }
        val links = result.getLinkAnnotations(0, result.length)
        assertEquals(2, links.size)
        assertTrue(links.first().item is LinkAnnotation.Url)
        assertEquals(body.length - 4, links.last().start)
        assertEquals(body.text, result.text)
    }
}
