package dev.armyja.cindylite.im

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.armyja.cindylite.ui.GroupEditor
import dev.armyja.cindylite.ConversationTarget
import dev.armyja.cindylite.Conversations
import dev.armyja.cindylite.ui.groupMessageActions
import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue

class GroupStateTest : LocalizedTest() {
    private fun id(n: Int) = UUID(0, n.toLong()).toString()
    private val room = id(500)
    private val group = ChatGroup(room, "Group", 0, false, "", false)
    private val self = id(100)
    private val peer = id(101)
    private val endpoint = "/v1/conversations/$room"
    private val writes = ConcurrentLinkedQueue<JSONObject>()
    private val routes = ConcurrentLinkedQueue<String>()
    @Volatile private var owner = "account"
    @Volatile private var role = "member"
    @Volatile private var directoryPicture: String? = null
    @Volatile private var directoryDenied = false
    @Volatile private var deletable = false
    @Volatile private var loseReceipt = false
    @Volatile private var compactReceipt = false
    @Volatile private var staleTip = false
    @Volatile private var mismatchedAck = false
    @Volatile private var reactionFails = false
    @Volatile private var gate: CompletableDeferred<Unit>? = null

    private fun line(n: Int, from: String, text: String) = JSONObject().put("id", id(n))
        .put("seq", n.toString()).put("authorId", from).put("conversationId", room)
        .put("author", JSONObject().put("name", "Author").put("kind", "human"))
        .put("revision", 1).put("createdAt", "2026-01-01T00:00:00Z")
        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text)))

    private val rows = mutableListOf(
        line(1, self, "Mine"), line(2, peer, "Other"),
        line(3, peer, "Thread").put("threadRootId", id(2))
    )
    private fun member(id: String, name: String, role: String) = JSONObject()
        .put("id", id).put("kind", "human").put("name", name).put("role", role).put("state", "joined")

    // All endpoints terminate at this interceptor, even if the route or method is unexpected.
    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        val req = chain.request()
        val path = req.url.encodedPath
        routes.add(path)
        val body = req.body?.let { data -> JSONObject(Buffer().apply { data.writeTo(this) }.readUtf8()) }
        if (body != null) writes.add(body)
        val response = when {
            path == "/v1/me" -> JSONObject().put("actor", JSONObject().put("id", self).put("kind", "human"))
                .put("capabilities", JSONObject().put("groupThreadIndex", 1)
                    .put("groupMessageDelete", if (deletable) 1 else 0))
            path == "$endpoint/members" -> JSONArray().put(member(self, "Me", role))
                .put(member(peer, "Peer", "member").put("groupAvatar", directoryPicture))
            path == "$endpoint/threads" -> {
                val older = req.url.queryParameter("before") != null
                val list = JSONArray().put(JSONObject().put("root", rows[1]).put("replyCount", 1)
                    .put("latestReply", rows[2]))
                if (older) list.put(JSONObject().put("root", rows[0]))
                JSONObject().put("threads", list).put("hasMore", !older).put("nextBefore", "2")
            }
            path == "$endpoint/messages" && body == null -> {
                val root = req.url.queryParameter("threadRootId")
                val visible = if (staleTip) rows.dropLast(1) else rows
                JSONArray(visible.asReversed().filter { it.opt("threadRootId") == root })
            }
            path == "$endpoint/messages" && req.method == "POST" && body != null ->
                line(rows.size + 1, self, "Pending").put("content", body.getJSONArray("content"))
                    .put("threadRootId", body.opt("threadRootId")).put("title", body.opt("title")).also { rows.add(it) }
                    .let {
                        if (mismatchedAck) JSONObject(it, arrayOf("id", "seq")).put("authorId", peer)
                        else if (compactReceipt) JSONObject(it, arrayOf("id", "seq")) else it
                    }
            path.endsWith("/reactions") -> if (req.method == "GET") {
                check(req.url.queryParameter("emoji") == "👍" && req.url.queryParameter("limit") == "100")
                JSONArray().put(JSONObject().put("actor_id", peer)).put(JSONObject().put("actor_id", peer))
                    .put(JSONObject().put("actor_id", self))
            } else {
                if (!reactionFails) {
                    val present = requireNotNull(body).getBoolean("present")
                    rows.single { it.opt("id") == path.removeSuffix("/reactions").substringAfterLast('/') }
                        .put("reactions", JSONArray().put(JSONObject().put("emoji", body.getString("emoji"))
                            .put("me", present).put("count", if (present) 2 else 1)))
                }
                JSONObject().put("ok", !reactionFails)
            }
            path.startsWith("$endpoint/messages/") -> {
                val message = rows.single { it.getString("id") == path.substringAfterLast('/') }
                if (req.method == "PATCH" && body != null)
                    message.put("content", body.getJSONArray("content")).put("revision", 2)
                if (req.method == "DELETE") {
                    message.put("deleted", true)
                    rows.find { it.opt("id") == message.opt("threadRootId") }?.put("replyCount", 0)
                    if (loseReceipt) JSONObject() else message
                } else message
            }
            else -> JSONObject()
        }
        val code = if (directoryDenied && path == "$endpoint/members") 403 else 200
        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code).message("mock")
            .body(response.toString().toResponseBody()).build()
    }.build()
    private val api = ChatApi(http, { owner }) { gate?.await(); "fake" }

    private suspend fun TestScope.settle(state: Conversations) {
        testScheduler.runCurrent()
        while (state.historyBusy || state.sending || state.membersLoading || state.threadsLoading) yield()
    }

    private suspend fun TestScope.open(group: ChatGroup = this@GroupStateTest.group): Conversations {
        val state = Conversations(backgroundScope, api)
        state.open(ConversationTarget(group = group))
        settle(state)
        assertTrue(state.ready)
        return state
    }

    @Test fun reopenRestoresCompleteGroupBeforeTheRefreshButDoesNotRestorePermissions() = runTest {
        directoryPicture = PRESET_LIZI
        rows[1].put("revision", 2).put("replyCount", 3)
        rows[1].getJSONArray("content").put(JSONObject().put("type", "card")
            .put("namespace", "cindy.quote").put("schemaRevision", 1).put("data", JSONObject()
                .put("messageId", id(7)).put("authorName", "Note").put("authorKind", "user")
                .put("excerpt", "").put("attachmentName", "demo.png").put("attachmentCount", 1)))
            .put(JSONObject().put("type", "media").put("mediaId", id(9)).put("width", 120).put("height", 80))
        val state = open()
        try {
            state.ensureMembers()
            settle(state)
            val priorMessages = state.messages
            val priorLines = state.groupLines
            state.close()
            gate = CompletableDeferred()
            state.open(ConversationTarget(group = group))
            val row = requireNotNull(state.line(id(2)))
            assertSame(priorMessages, state.messages)
            assertSame(priorLines, state.groupLines)
            assertEquals(3, row.replyCount)
            assertEquals("demo.png", row.quote?.excerpt)
            assertEquals(2L, row.revision)
            assertEquals(120, row.pictureSizes[id(9)]?.width)
            assertEquals(PRESET_LIZI, state.senderAvatar(row))
            assertFalse(state.canReply(row))
            assertFalse(state.ready)
            assertFalse(state.loading)
            assertTrue(state.members.isEmpty())
            assertTrue(state.historyBusy)
            gate?.complete(Unit)
            settle(state)
            assertSame(priorMessages, state.messages)
            assertSame(priorLines, state.groupLines)
            assertTrue(state.canReply(row))
            rows[1].put("replyCount", 4)
            state.refresh(quiet = true)
            settle(state)
            assertEquals(4, state.line(id(2))?.replyCount)
            rows.add(line(7, peer, "removed").put("deleted", true))
            state.refresh(quiet = true)
            settle(state)
            assertEquals(setOf(id(7)), state.removedQuotes)
            state.close()
            state.open(ConversationTarget(group = group))
            assertEquals(4, state.line(id(2))?.replyCount)
            assertEquals(setOf(id(7)), state.removedQuotes)
            state.close()
            owner = "other"
            state.open(ConversationTarget(group = group))
            assertTrue(state.messages.isEmpty())
            assertTrue(state.groupLines.isEmpty())
            assertTrue(state.directory.isEmpty())
        } finally { state.clear() }
    }

    @Test fun deniedMembersEvictsTheRestoredDirectoryEvenWhenHistoryStillRefreshes() = runTest {
        directoryPicture = PRESET_LIZI
        val state = open()
        try {
            state.ensureMembers()
            settle(state)
            assertTrue(state.directoryVerified)
            state.close()
            directoryDenied = true
            state.open(ConversationTarget(group = group))
            assertEquals(PRESET_LIZI, state.groupAvatar(peer))
            assertFalse(state.directoryVerified)
            state.ensureMembers()
            settle(state)
            assertFalse(state.directoryVerified)
            assertTrue(state.directory.isEmpty())
            assertNull(state.groupAvatar(peer))
            rows[1].put("revision", 2)
            state.refresh(quiet = true)
            settle(state)
            state.close()
            gate = CompletableDeferred()
            state.open(ConversationTarget(group = group))
            assertTrue(state.messages.isEmpty())
            assertTrue(state.directory.isEmpty())
            assertNull(state.groupAvatar(peer))
        } finally { state.clear() }
    }

    @Test fun rosterSwitchKeepsPlainDraftsAndGuardsRichInputIncludingTheParentOfAThread() = runTest {
        val state = open()
        try {
            state.draft = "unsent text"
            assertFalse(state.hasTransientDraft)
            state.close()
            state.open(ConversationTarget(group = group))
            settle(state)
            assertEquals("unsent text", state.draft)
            state.reply(requireNotNull(state.line(id(2))))
            assertTrue(state.hasTransientDraft)
            state.openThread(requireNotNull(state.line(id(2))))
            settle(state)
            assertTrue(state.hasTransientDraft)
            assertTrue(state.closeThread())
            settle(state)
            state.cancelAction()
            assertFalse(state.hasTransientDraft)
            state.edit(requireNotNull(state.line(id(1))))
            assertTrue(state.hasTransientDraft)
        } finally { state.clear() }
    }

    @Test fun mentionsKeepExplicitRecipientsAndReadStateIndependentlyFromSuggestions() {
        val row = line(1, peer, "@Me").put("mentions", JSONArray().put(self).put(self).put(peer).put(1))
        val parsed = requireNotNull(row.chatLine(self, room))
        assertEquals(setOf(self, peer), parsed.mentionIds)
        assertTrue(parsed.mentionsSelf)
        assertEquals(emptySet<String>(), row.put("mentions", JSONArray()).chatLine(self, room)?.mentionIds)
        row.remove("mentions")
        assertNull(row.chatLine(self, room)?.mentionIds)
    }

    @Test fun displayDirectoryResolvesTheAuthorWithoutAddingSelfToTheComposer() = runTest {
        val avatar = "https://oss.cindy.app/cindy/public/avatar/demo/face.png"
        rows[1].getJSONObject("author").put("avatar", avatar)
        val state = open()
        try {
            state.ensureMembers()
            settle(state)
            state.ensureMembers()
            settle(state)
            assertEquals(1, routes.count { it.endsWith("/members") })
            assertEquals(setOf(peer, self), state.directory.keys)
            assertEquals(peer, state.members.single().id)
            val line = requireNotNull(state.line(id(2)))
            assertEquals(avatar, state.senderAvatar(line))
            assertNull(state.senderAvatar(line.copy(roomId = "unrelated")))
            assertEquals("https://example.org/x.png", JSONObject().put("avatar", "https://example.org/x.png").memberPicture())
            assertEquals("🌸", JSONObject().put("avatar", "🌸").memberPicture())
            state.close()
            assertTrue(state.directory.isEmpty())
        } finally { state.clear() }
    }

    @Test fun groupReactionsToggleWithoutCreatingMessagesAndLoadPeopleOnlyOnDemand() = runTest {
        rows[1].put("reactions", JSONArray().put(JSONObject().put("emoji", "👍").put("me", false).put("count", 1)))
        val state = open()
        try {
            val line = state.line(id(2))!!
            state.reactions.toggle(line.copy(roomId = id(9)), "👍")
            state.reactions.toggle(line, "bad")
            assertTrue(writes.isEmpty())
            state.reactions.toggle(line, "👍")
            assertEquals(listOf(ChatReaction("👍", 2, true)), state.reactions.shown(line))
            while (state.line(line.id)?.reactions?.firstOrNull()?.me != true) yield()
            assertEquals("$endpoint/messages/${line.id}/reactions", routes.last())
            assertTrue(writes.single().getBoolean("present"))
            assertTrue(chatUuid.matches(writes.single().getString("operationId")))
            assertFalse("$endpoint/members" in routes)
            val updated = state.line(line.id)!!
            assertEquals(listOf("Peer", "Me"), state.reactors(updated, "👍").map { it.member?.name })
            state.reactions.toggle(state.line(line.id)!!, "👍")
            while (writes.size < 2 || state.line(line.id)?.reactions?.firstOrNull()?.me != false) yield()
            assertFalse(writes.last().getBoolean("present"))
            assertEquals(2, state.messages.size)
            assertEquals(1, state.reactions.shown(state.line(line.id)!!).single().count)
            owner = "other"
            state.reactions.toggle(state.line(line.id)!!, "🎉")
            testScheduler.runCurrent()
            assertEquals(2, writes.size)
        } finally { state.clear() }
    }

    @Test fun rejectedReactionsRollBackAndThreadExitDropsInFlightGesture() = runTest {
        val state = open()
        try {
            state.openThread(state.line(id(2))!!)
            settle(state)
            val line = state.line(id(3))!!
            reactionFails = true
            state.reactions.toggle(line, "❤️")
            while (state.reactions.failed == null) yield()
            assertEquals(line.id, state.reactions.failed)
            assertTrue(state.reactions.shown(line).isEmpty())
            assertNull(state.sendError)
            val latch = CompletableDeferred<Unit>()
            gate = latch
            state.reactions.toggle(line, "👏")
            testScheduler.runCurrent()
            state.closeThread()
            latch.complete(Unit)
            settle(state)
            assertEquals(1, writes.size)
            assertTrue(state.reactions.shown(line).isEmpty())
        } finally { state.clear() }
    }

    @Test fun reactionCountsDoNotDuplicateMeOrRenderArbitraryPayloads() {
        val row = JSONObject("""{"reactions":[{"emoji":"🔥","count":2,"me":true},{"emoji":"🔥","count":4},
            {"emoji":"👍","count":-1},{"emoji":"😂","count":2.5},{"emoji":"url","count":1}]}""")
        val list = row.chatReactions()
        assertEquals(listOf(ChatReaction("🔥", 2, true)), list)
        assertSame(list, list.withReaction("🔥", true))
        assertEquals(listOf(ChatReaction("🔥", 1, false)), list.withReaction("🔥", false))
        assertTrue(emptyList<ChatReaction>().withReaction("👍", true).withReaction("👍", false).isEmpty())
    }

    @Test fun shortSendReceiptShowsOnceAndClearsInputWithoutAnErrorDialog() = runTest {
        compactReceipt = true
        val state = open()
        try {
            state.draft = "One post"
            state.send()
            state.send()
            settle(state)
            assertNull(state.sendError)
            assertEquals("", state.draft)
            assertEquals(1, writes.size)
            assertEquals(1, state.messages.count { it.id == id(4) && it.text == "One post" })
            assertEquals("Author", state.line(id(4))?.author)
            state.openThread(state.line(id(2))!!)
            settle(state)
            state.reply(state.line(id(3))!!)
            state.draft = "Thread reply"
            state.send()
            settle(state)
            assertNull(state.sendError)
            assertEquals("", state.draft)
            assertEquals(2, writes.size)
            assertEquals(id(3), state.line(id(5))?.quote?.messageId)
            assertEquals(1, state.messages.count { it.id == id(5) && it.text == "Thread reply" })
        } finally {
            state.clear()
        }
    }

    @Test fun lateHistoryCannotMakeAnAcknowledgedMessageBlinkOut() = runTest {
        compactReceipt = true
        val state = open()
        staleTip = true
        state.draft = "Another post"
        state.send()
        settle(state)
        assertNull(state.sendError)
        assertEquals("Another post", state.messages.last().text)
        assertFalse(state.line(id(4))!!.editable)
        staleTip = false
        state.refresh()
        settle(state)
        assertEquals(1, state.messages.count { it.id == id(4) })
        assertTrue(state.line(id(4))!!.editable)
        assertEquals(1, writes.size)
        state.clear()
    }

    @Test fun conflictingReceiptKeepsDraftAndDoesNotAutoResend() = runTest {
        mismatchedAck = true
        val state = open()
        state.draft = "Unconfirmed"
        state.send()
        settle(state)
        assertEquals(tr(R.string.lite_chat_delivery_unknown), state.sendError)
        assertEquals("Unconfirmed", state.draft)
        assertEquals(1, writes.size)
        state.clear()
    }

    @Test fun mentionFollowsTheCaretAndOnlyAnExplicitSelectionIsSent() = runTest {
        val state = open()
        state.loadMembers()
        settle(state)
        val editor = GroupEditor("", emptyList())
        fun change(text: String, caret: Int = text.length) {
            editor.change(TextFieldValue(text, TextRange(caret)), state) { fail("group editor bypassed") }
        }
        change("mail@example.org")
        assertNull(editor.query(state.members))
        change("请看这行")
        change("请看这行", 2)
        change("请看@这行", 3)
        assertEquals("", editor.query(state.members)?.query)
        editor.dismiss()
        assertNull(editor.query(state.members))
        change("请看这行", 2)
        change("请看＠这行", 3)
        editor.choose(state, state.members.single())
        assertEquals("请看@Peer 这行", state.draft)
        assertEquals(8, editor.value.selection.end)
        assertNull(editor.query(state.members))
        assertEquals(listOf(peer), state.mentions.map { it.id })
        change("请看@Pee 这行", 6)
        assertTrue(state.mentions.isEmpty())
        change("@Peer ")
        assertTrue(state.mentions.isEmpty())
        change("@Peer @")
        editor.choose(state, state.members.single())
        assertTrue(editor.matches(state.draft, state.mentions))
        state.send()
        settle(state)
        val body = writes.single()
        assertEquals(1, body.getJSONArray("mentions").length())
        assertEquals(peer, body.getJSONArray("mentions").getString(0))
        assertEquals("@Peer @Peer", body.getJSONArray("content").getJSONObject(0).getString("text"))
        assertTrue(state.mentions.isEmpty())
        state.clear()
    }

    @Test fun deleteActionAsksForConfirmationAndRespectsServerCapabilityAndOwner() = runTest {
        deletable = true
        val state = open()
        var prompted = false
        val own = groupMessageActions(state, state.line(id(1))!!) { prompted = true }
        assertFalse(R.string.group_delete in groupMessageActions(state, state.line(id(2))!!) { fail() })
        own.getValue(R.string.group_delete)()
        assertTrue(prompted)
        assertTrue(writes.isEmpty())
        assertNotNull(state.line(id(1)))
        state.clear()
    }

    @Test fun messageMenuHonorsAuthorshipAndThreadDepth() = runTest {
        val state = open()
        val own = state.line(id(1))!!
        val peer = state.line(id(2))!!
        assertEquals(setOf(R.string.group_reply, R.string.group_start, R.string.group_edit),
            groupMessageActions(state, own).keys)
        val actions = groupMessageActions(state, peer)
        assertFalse(R.string.group_edit in actions)
        actions.getValue(R.string.group_reply)()
        assertEquals(peer, state.replyingTo)
        actions.getValue(R.string.group_start)()
        settle(state)
        assertEquals(setOf(R.string.group_reply), groupMessageActions(state, state.line(id(3))!!).keys)
        state.closeThread()
        settle(state)
        assertEquals(peer, state.replyingTo)
        state.clear()
    }

    @Test fun editableTextRestoresThePreviousReplyAndMentionDraftAfterConfirmation() = runTest {
        val state = open()
        state.loadMembers()
        state.loadMembers()
        settle(state)
        val member = state.members.single()
        assertEquals(peer, member.id)
        assertEquals(1, routes.count { it.endsWith("/members") })
        state.mention(member.copy(id = id(999)))
        state.mention(member)
        state.mention(member)
        assertEquals(listOf(member), state.mentions)
        state.draft = "Reply draft"
        val mine = state.line(id(1))!!
        val other = state.line(id(2))!!
        assertFalse(state.canEdit(other))
        state.reply(other)
        state.edit(mine)
        assertFalse(state.canMention)
        assertEquals("Mine", state.draft)
        assertNull(state.replyingTo)
        state.draft = "Edited"
        state.send()
        state.send()
        settle(state)
        assertEquals(1, writes.size)
        assertEquals(1L, writes.single().getLong("expectedRevision"))
        assertEquals(listOf("Edited", "Other"), state.messages.map { it.text })
        assertNull(state.editing)
        assertEquals("Reply draft", state.draft)
        assertEquals(listOf(member), state.mentions)
        assertEquals(other, state.replyingTo)
        state.send()
        settle(state)
        assertNull(state.sendError)
        assertTrue(state.mentions.isEmpty())
        assertNull(state.replyingTo)
        assertEquals(peer, writes.last().getJSONArray("mentions").getString(0))
        assertEquals(id(2), state.line(id(4))?.quote?.messageId)
        state.clear()
    }

    @Test fun inlineSelectionCanBeRemovedOfflineButCannotAcquireNewRecipients() = runTest {
        val state = open()
        state.loadMembers()
        settle(state)
        val member = state.members.single()
        state.editDraft("@Peer hello", listOf(member, member.copy(name = "Old"), member))
        assertEquals(listOf(member), state.mentions)
        state.foreground(false)
        state.editDraft("@Peer hello there", listOf(member))
        assertEquals(listOf(member), state.mentions)
        state.editDraft("hello there", emptyList())
        assertTrue(state.mentions.isEmpty())
        state.editDraft("@Peer hello there", listOf(member))
        assertTrue(state.mentions.isEmpty())
        state.foreground(true)
        settle(state)
        state.editDraft("@Peer hello there", listOf(member))
        state.edit(state.line(id(1))!!)
        state.editDraft("@Peer edited", listOf(member))
        assertTrue(state.mentions.isEmpty())
        state.cancelAction()
        assertEquals(listOf(member), state.mentions)
        state.editDraft("@Old", listOf(member.copy(name = "Old")))
        assertTrue(state.mentions.isEmpty())
        state.clear()
    }

    @Test fun confirmedDeletionRemovesFirstRowAndQuoteButLeavesDraftAndCacheIntact() = runTest {
        deletable = true
        val state = open()
        val first = state.line(id(1))!!
        assertTrue(state.canDelete(first))
        assertFalse(state.canDelete(state.line(id(2))!!))
        state.reply(first)
        state.draft = "Keep my draft"
        state.delete(first)
        state.delete(first)
        settle(state)
        assertNull(state.sendError)
        assertEquals(1, writes.size)
        assertNull(state.replyingTo)
        assertNull(state.line(first.id))
        assertEquals("Other", state.preview(group))
        state.open(ConversationTarget(group = group))
        assertEquals(listOf("Other"), state.messages.map { it.text })
        assertEquals("Keep my draft", state.draft)
        settle(state)
        state.clear()
    }

    @Test fun deletingTheActiveRootReturnsToTheMainDraftAndDropsTheTopicAndPreview() = runTest {
        deletable = true
        rows[1] = line(2, self, "Topic").put("replyCount", 1)
        val state = open()
        state.loadThreads()
        settle(state)
        assertEquals("Topic", state.preview(group))
        state.draft = "Main"
        state.openThread(state.threads.single().root)
        settle(state)
        state.draft = "Child"
        state.delete(state.thread!!)
        settle(state)
        assertNull(state.sendError)
        assertNull(state.thread)
        assertEquals("Main", state.draft)
        assertTrue(state.threads.isEmpty())
        assertEquals(listOf("Mine"), state.messages.map { it.text })
        assertEquals("Mine", state.preview(group))
        state.clear()
    }

    @Test fun deletingAReplyKeepsTheTopicButClearsItsStalePreview() = runTest {
        deletable = true
        rows[1].put("replyCount", 1)
        rows[2] = line(3, self, "Reply").put("threadRootId", id(2))
        val state = open()
        state.loadThreads()
        settle(state)
        assertEquals("Reply", state.threads.single().latestReply?.text)
        state.openThread(state.threads.single().root)
        settle(state)
        state.draft = "Child"
        state.delete(state.line(id(3))!!)
        settle(state)
        assertNull(state.sendError)
        assertEquals("Child", state.draft)
        assertTrue(state.messages.isEmpty())
        assertEquals(0, state.thread?.replyCount)
        assertNull(state.threads.single().latestReply)
        assertEquals("Other", state.preview(group))
        state.clear()
    }

    @Test fun staleConfirmationsAndRevokedPermissionsCannotDeleteMessages() = runTest {
        deletable = true
        val state = open()
        val stale = state.line(id(1))!!
        rows[0] = line(1, self, "Changed elsewhere").put("revision", 2)
        state.refresh()
        settle(state)
        state.delete(stale)
        assertFalse(state.sending)
        deletable = false
        state.delete(state.line(id(1))!!)
        settle(state)
        assertNotNull(state.sendError)
        assertTrue(writes.isEmpty())
        state.clear()
    }

    @Test fun lostDeleteReceiptsOnlyTriggerARead() = runTest {
        deletable = true
        loseReceipt = true
        val state = open()
        state.draft = "Draft"
        state.delete(state.line(id(1))!!)
        settle(state)
        assertNotNull(state.sendError)
        assertEquals(1, writes.size)
        assertEquals("Draft", state.draft)
        assertEquals(listOf("Other"), state.messages.map { it.text })
        state.clear()
    }

    @Test fun remoteDeletionOfOpenRootRestoresMainAndNeverRepostsTheDraft() = runTest {
        val state = open()
        state.draft = "Main"
        state.openThread(state.line(id(2))!!)
        settle(state)
        state.draft = "Unsent"
        rows[1].put("deleted", true)
        state.refresh()
        settle(state)
        assertTrue(state.ready)
        assertNull(state.thread)
        assertEquals("Main", state.draft)
        assertEquals("Mine", state.preview(group))
        assertTrue(writes.isEmpty())
        state.clear()
    }

    @Test fun aRemoteEditCannotOverwriteOurDraftOrBecomeANewMessage() = runTest {
        val state = open()
        state.draft = "Unrelated"
        state.edit(state.line(id(1))!!)
        state.draft = "Local edit"
        rows[0] = line(1, self, "Changed elsewhere").put("revision", 2)
        state.refresh()
        settle(state)
        state.send()
        settle(state)
        assertEquals(tr(R.string.group_api_edit_conflict), state.sendError)
        assertTrue(writes.isEmpty())
        assertNotNull(state.editing)
        assertEquals("Local edit", state.draft)
        state.cancelAction()
        assertEquals("Unrelated", state.draft)
        state.clear()
    }

    @Test fun openingAndPostingToAThreadKeepsTheMainTimelineAndDraftSeparate() = runTest {
        val state = open()
        state.draft = "Main draft"
        val root = state.line(id(2))!!
        state.openThread(root.copy(roomId = id(900)))
        assertNull(state.thread)
        state.openThread(root)
        settle(state)
        assertEquals(listOf("Thread"), state.messages.map { it.text })
        assertEquals("", state.draft)
        assertFalse(state.canReply(root.copy(id = id(999))))
        state.reply(state.line(id(3))!!)
        state.draft = "Child reply"
        state.send()
        settle(state)
        assertNull(state.sendError)
        assertEquals(id(2), writes.single().getString("threadRootId"))
        assertEquals(id(3), writes.single().getString("replyToId"))
        assertEquals("Child reply", state.messages.last().text)
        assertEquals("Other", state.preview(group))
        state.draft = "Child draft"
        assertTrue(state.closeThread())
        assertEquals("Main draft", state.draft)
        assertEquals(listOf("Mine", "Other"), state.messages.map { it.text })
        settle(state)
        assertFalse(state.closeThread())
        state.openThread(state.line(id(2))!!)
        settle(state)
        assertEquals("Child draft", state.draft)
        state.clear()
    }

    @Test fun threadIndexPaginatesWithoutDuplicatesAndLockedThreadsCannotSend() = runTest {
        rows[1].put("locked", true)
        val state = open()
        state.loadThreads()
        state.loadThreads()
        settle(state)
        assertEquals(1, state.threads.size)
        assertTrue(state.hasOlderThreads)
        state.loadThreads(older = true)
        settle(state)
        assertEquals(listOf(id(2), id(1)), state.threads.map { it.root.id })
        assertFalse(state.hasOlderThreads)
        state.openThread(state.threads.first().root)
        settle(state)
        assertTrue(state.readOnly)
        assertFalse(state.canMention)
        state.draft = "Blocked"
        state.send()
        settle(state)
        assertTrue(writes.isEmpty())
        assertEquals("Blocked", state.draft)
        state.clear()
        assertTrue(state.threads.isEmpty())
    }

    @Test fun onlyEligibleMembersCanStartTopicsButOthersCanReplyToExistingOnes() = runTest {
        val state = open(group.copy(topicMode = true, canPostTopic = false))
        assertTrue(state.readOnly)
        state.startTopic()
        assertFalse(state.composingTopic)
        state.reply(state.line(id(2))!!)
        settle(state)
        assertFalse(state.readOnly)
        state.draft = "In topic"
        state.send()
        settle(state)
        assertEquals(id(2), writes.single().getString("threadRootId"))
        assertFalse(writes.single().has("title"))
        state.closeThread()
        settle(state)
        role = "admin"
        state.loadMembers()
        settle(state)
        assertTrue(state.canPostTopic)
        state.startTopic()
        state.draft = "Topic text"
        state.send()
        settle(state)
        assertNull(state.sendError)
        assertEquals(2, writes.size)
        assertFalse(writes.last().has("title"))
        state.startTopic()
        state.draft = "Another topic"
        state.topicTitle = "  First   topic  "
        state.send()
        settle(state)
        assertEquals("First topic", writes.last().getString("title"))
        assertFalse(writes.last().has("threadRootId"))
        assertFalse(state.composingTopic)
        state.clear()
    }

    @Test fun backgroundCancelsSheetLoadsAndChangingAccountPreventsPosting() = runTest {
        val state = open()
        gate = CompletableDeferred()
        state.loadMembers()
        state.loadThreads()
        testScheduler.runCurrent()
        state.foreground(false)
        gate!!.complete(Unit)
        settle(state)
        assertTrue(state.members.isEmpty())
        assertTrue(state.threads.isEmpty())
        owner = "other"
        state.draft = "Do not send"
        state.send()
        settle(state)
        assertTrue(writes.isEmpty())
        state.clear()
    }
}
