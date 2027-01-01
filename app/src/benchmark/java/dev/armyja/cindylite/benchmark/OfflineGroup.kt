package dev.armyja.cindylite.benchmark

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.lifecycle.compose.LifecycleStartEffect
import dev.armyja.cindylite.ConversationTarget
import dev.armyja.cindylite.Conversations
import dev.armyja.cindylite.im.ChatApi
import dev.armyja.cindylite.im.ChatGroup
import dev.armyja.cindylite.tasks.Task
import dev.armyja.cindylite.ui.ChatScreen
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.UUID

/** --ez group true. Exercise real parsing, selection, navigation and writes in memory. */
@Composable
internal fun OfflineGroup() {
    val scope = rememberCoroutineScope()
    val demo = remember { GroupSample() }
    val state = remember {
        val http = OkHttpClient.Builder().addInterceptor(demo).build()
        Conversations(scope, ChatApi(http, { "offline" }) { "sample" })
    }
    val task = remember { Task(demo.room.key, demo.room.name, null, "", "", 0L, false, "") }
    LifecycleStartEffect(state) {
        if (state.target == null) state.open(demo.room) else state.foreground(true)
        onStopOrDispose { state.foreground(false) }
    }
    DisposableEffect(state) { onDispose { state.clear() } }
    val activity = LocalActivity.current
    BackHandler(state.thread != null) { state.closeThread() }
    var destination by remember { mutableStateOf("离线预览") }
    val handler = remember { object : UriHandler {
        override fun openUri(uri: String) { destination = uri }
    } }
    CompositionLocalProvider(LocalUriHandler provides handler) {
        Column {
            Text(state.error ?: state.sendError ?: destination, maxLines = 1)
            key(state.thread?.id) {
                ChatScreen(task, state.messages, "", state.draft, state.ready, state.sending,
                    state.loading, state.hasOlder, { state.draft = it },
                    { if (!state.closeThread()) activity?.finish() }, { state.refresh() },
                    { state.refresh(older = true) }, state::send, {}, group = state,
                    historyCursor = state.cursor, historyBusy = state.historyBusy, readOnly = state.readOnly)
            }
        }
    }
}

private class GroupSample : Interceptor {
    private fun id(n: Int) = UUID(0L, n.toLong()).toString()
    val room = ConversationTarget(group = ChatGroup(id(500), "离线测试群", 0L, false, "", false))
    private val base = "/v1/conversations/${id(500)}"
    private val me = id(101)
    private val peer = id(102)
    private fun member(who: String) = JSONObject().put("id", who).put("kind", "human")
        .put("name", if (who == me) "我" else "小林").put("state", "joined").put("role", "member")
    private fun message(n: Int, who: String, text: String) = JSONObject().put("id", id(n))
        .put("seq", n.toString()).put("authorId", who).put("author", member(who)).put("revision", 1)
        .put("createdAt", Instant.now().toString()).put("conversationId", id(500))
        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text)))
    private val rows = mutableListOf(
        message(1, peer, "预览 http://example.org/peer。\n代码 `http://example.org/code`").put("replyCount", 1),
        message(2, me, "我的 https://example.org/me\n示例 `https://example.org/test`"),
        message(3, peer, "话题里的第一条回复").put("threadRootId", id(1))
    )

    // All routes stop here, including unknown operations and media requests.
    @Synchronized
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val path = request.url.encodedPath
        val body = request.body?.let { JSONObject(Buffer().apply { it.writeTo(this) }.readUtf8()) }
        val result = when {
            path == "/v1/me" -> JSONObject().put("actor", member(me))
                .put("capabilities", JSONObject().put("groupThreadIndex", 1).put("independentReplies", 1))
            path == "$base/members" -> JSONArray().put(member(me)).put(member(peer))
            path == "$base/threads" -> {
                val topics = rows.filter { it.optInt("replyCount") > 0 || it.has("title") }.map { root ->
                    JSONObject().put("root", root).put("latestReply", rows.lastOrNull {
                        it.opt("threadRootId") == root.opt("id")
                    })
                }
                JSONObject().put("threads", JSONArray(topics.take(20)))
            }
            path == "$base/messages" && request.method == "GET" -> {
                val root = request.url.queryParameter("threadRootId")
                val limit = request.url.queryParameter("limit")?.toIntOrNull() ?: 100
                val before = request.url.queryParameter("before")?.toIntOrNull() ?: Int.MAX_VALUE
                JSONArray(rows.asReversed().filter { it.opt("threadRootId") == root && it.optInt("seq") < before }.take(limit))
            }
            path == "$base/messages" && request.method == "POST" && body != null -> {
                rows.find { it.opt("id") == body.opt("threadRootId") }?.let {
                    it.put("replyCount", it.optInt("replyCount") + 1)
                }
                message(rows.size + 1, me, "").put("content", body.getJSONArray("content"))
                    .put("threadRootId", body.opt("threadRootId")).put("title", body.opt("title")).also { rows.add(it) }
            }
            path.startsWith("$base/messages/") -> rows.find { it.opt("id") == path.substringAfterLast('/') }?.also {
                if (request.method == "PATCH" && body != null && it.opt("authorId") == me)
                    it.put("content", body.getJSONArray("content")).put("revision", it.optInt("revision") + 1)
            }
            else -> null
        }
        return Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
            .code(if (result == null) 404 else 200).message("offline")
            .body((result?.toString() ?: "{}").toResponseBody()).build()
    }
}
