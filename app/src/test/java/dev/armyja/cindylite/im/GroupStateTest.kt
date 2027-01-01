package dev.armyja.cindylite.im

import dev.armyja.cindylite.ConversationTarget
import dev.armyja.cindylite.Conversations
import dev.armyja.cindylite.ui.groupMessageActions
import dev.armyja.cindylite.ui.opensMemberPicker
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
                .put("capabilities", JSONObject().put("groupThreadIndex", 1))
            path == "$endpoint/members" -> JSONArray().put(member(self, "Me", role)).put(member(peer, "Peer", "member"))
            path == "$endpoint/threads" -> {
                val older = req.url.queryParameter("before") != null
                val list = JSONArray().put(JSONObject().put("root", rows[1]).put("replyCount", 1))
                if (older) list.put(JSONObject().put("root", rows[0]))
                JSONObject().put("threads", list).put("hasMore", !older).put("nextBefore", "2")
            }
            path == "$endpoint/messages" && body == null -> {
                val root = req.url.queryParameter("threadRootId")
                JSONArray(rows.asReversed().filter { it.opt("threadRootId") == root })
            }
            path == "$endpoint/messages" && req.method == "POST" && body != null ->
                line(rows.size + 1, self, "Pending").put("content", body.getJSONArray("content"))
                    .put("threadRootId", body.opt("threadRootId")).put("title", body.opt("title")).also { rows.add(it) }
            path.startsWith("$endpoint/messages/") -> {
                val message = rows.single { it.getString("id") == path.substringAfterLast('/') }
                if (req.method == "PATCH" && body != null)
                    message.put("content", body.getJSONArray("content")).put("revision", 2)
                message
            }
            else -> JSONObject()
        }
        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("mock")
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

    @Test fun onlyAStandaloneAtKeystrokeOpensThePicker() {
        assertTrue(opensMemberPicker("", "@"))
        assertTrue(opensMemberPicker("Hey ", "Hey @"))
        assertFalse(opensMemberPicker("name", "name@"))
        assertFalse(opensMemberPicker("", "name@example.invalid"))
        assertFalse(opensMemberPicker("a ", "b @"))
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
        assertEquals(tr(R.string.group_api_title), state.sendError)
        assertEquals(1, writes.size)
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
