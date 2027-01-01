package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

internal fun mentionRoster(id: String = "bot_2", name: String = "Mia"): JSONObject {
    val item = JSONObject()
        .put("ref", JSONObject().put("kind", "bot").put("collectionId", "teammates").put("id", id))
        .put("display", JSONObject().put("title", name))
    return JSONObject().put("collectionId", "teammates").put("items", JSONArray().put(item))
}

class BuddyReferencesTest : LocalizedTest() {
    private val tag = BuddyReference(0, 4, "bot_2", "Mia")
    private val roster = listOf(Buddy("bot_1", "Mia", ""), Buddy("bot_2", "Mia", ""))

    @Test fun offsetsAreUtf16AfterTrimmingWithEscapedLabelsAndSeveralChoices() {
        val name = "A [B]\\C"
        val raw = "  👋 @Mia 请 @A [B]\\C 到场  "
        val at = raw.lastIndexOf('@')
        val second = BuddyReference(at, at + 1 + name.length, "bot_3", name)
        val result = buddyPrompt(raw, listOf(tag.copy(start = 5, end = 9), second), roster + Buddy("bot_3", name, ""))
        val expected = "👋 [Mia](cindy://bot/bot_2) 请 [A \\[B\\]\\\\C](cindy://bot/bot_3) 到场"
        assertEquals(expected, result.text)
        val refs = requireNotNull(result.references)
        assertEquals(2, refs.length())
        assertEquals(3, refs.getJSONObject(0).getInt("start"))
        for (i in 0..1) {
            val item = refs.getJSONObject(i)
            val token = expected.substring(item.getInt("start"), item.getInt("end"))
            assertTrue(token.endsWith("(" + item.getString("href") + ")"))
        }
        val restored = requireNotNull(restoreBuddies(expected, refs))
        assertEquals(raw.trim(), restored.first)
        assertEquals(listOf(tag.shiftedForTest(3), second.shiftedForTest(-2)), restored.second)
        assertEquals(expected, buddyPrompt(restored.first, restored.second, roster + Buddy("bot_3", name, "")).text)
    }

    private fun BuddyReference.shiftedForTest(delta: Int) = copy(start = start + delta, end = end + delta)

    @Test fun literalAtAndEmailsNeverLookUpBuddies() = runTest {
        val rpc = TaskRpc { _, _ -> error("plain text must not fetch a roster") }
        val result = rpc.buddyPrompt("  @Mia a@company.example  ", emptyList())
        assertEquals("@Mia a@company.example", result.text)
        assertNull(result.references)
    }

    @Test fun nonActiveBuddiesStayInTheDirectoryButNotInSuggestionsOrWrites() = runTest {
        val data = mentionRoster()
        val display = data.getJSONArray("items").getJSONObject(0).getJSONObject("display")
        val rpc = TaskRpc { channel, _ ->
            assertEquals("maker:remote-resources:list", channel)
            data
        }
        for (tone in listOf("neutral", "critical", "positive", "warning")) {
            display.put("status", JSONObject().put("tone", tone).put("label", "Localized"))
            val buddy = WorkspaceApi(rpc).buddies().single()
            assertEquals("Mia", buddy.name)
            assertEquals(tone == "positive" || tone == "warning", buddy.canReference())
        }
        display.put("enabled", false)
        assertFalse(WorkspaceApi(rpc).buddies().single().canReference())
        assertTrue(runCatching { TaskApi(rpc).send("s", "@Mia", references = listOf(tag)) }.exceptionOrNull() is IOException)
    }

    @Test fun oldOrModifiedNamesAndOverlappingTagsCannotRetargetTheSend() = runTest {
        for (tags in listOf(listOf(tag.copy(start = -1)), listOf(tag, tag), listOf(tag.copy(end = 6)),
            listOf(tag.copy(id = "missing")), listOf(tag.copy(name = "Sam")))) {
            assertTrue(runCatching { buddyPrompt("@Mia", tags, roster) }.exceptionOrNull() is IOException)
        }
        val api = TaskApi { channel, _ ->
            assertEquals("maker:remote-resources:list", channel)
            mentionRoster("bot_1")
        }
        assertTrue(runCatching { api.send("s", "@Mia", references = listOf(tag)) }.exceptionOrNull() is IOException)
    }

    @Test fun sendWritesBothProjectionsAndHistoryAndQueueRecoverTheSelectedIdentity() = runTest {
        val desktop = AttachmentTest.Desktop()
        val api = TaskApi { channel, args ->
            if (channel == "maker:remote-resources:list") mentionRoster() else desktop.invoke(channel, args)
        }
        api.send("s", "@Mia help", "req", references = listOf(tag))
        val row = desktop.input
        val refs = row.getJSONArray("agentReferences")
        val meta = refs.getJSONObject(0)
        assertEquals("bot", meta.getString("kind"))
        assertEquals(tag.id, meta.getString("botId"))
        assertEquals("cindy://bot/bot_2", meta.getString("href"))
        assertEquals("[Mia](cindy://bot/bot_2) help", row.getString("text"))
        val saved = JSONObject(row.getString("persistedContent"))
        assertEquals(refs.toString(), saved.getJSONArray("agentReferences").toString())
        val chat = row.getJSONObject("chatMessage")
        assertFalse(chat.has("agentReferences"))
        assertEquals(row.getString("text"), chat.getString("content"))
        val history = JSONObject().put("id", "m").put("role", "user").put("clientId", "req").put("content", saved)
        assertEquals("@Mia help", history.message()?.text)
        assertFalse(requireNotNull(history.message()).canEdit)
        val pending = JSONObject().put("sessionId", "s").put("pendingQueue", JSONArray().put(row))
            .put("queueSnapshot", JSONObject().put("host", "host").put("sequence", 1)).put("turnInProgress", true)
        val queued = TaskQueue.parse("s", pending).entries.single()
        assertEquals("@Mia help", queued.text)
        assertEquals(listOf(tag), queued.buddyReferences)
        assertTrue(queued.canSteer && queued.canCancel)
        assertFalse(queued.canEdit)
        meta.put("botId", "bot_1")
        val unknown = TaskQueue.parse("s", pending).entries.single()
        assertFalse(unknown.canCancel || unknown.canSteer)
        assertTrue(unknown.buddyReferences.isEmpty())
    }

    @Test fun incorrectLinkOrRangeIsNotTurnedIntoASelectedBuddy() {
        val prompt = buddyPrompt("@Mia", listOf(tag), roster)
        val refs = requireNotNull(prompt.references)
        assertNull(restoreBuddies("X" + prompt.text, refs))
        assertNull(restoreBuddies(prompt.text.replace("bot_2", "bot_1"), refs))
        refs.getJSONObject(0).put("end", Int.MAX_VALUE)
        assertNull(restoreBuddies(prompt.text, refs))
    }
}
