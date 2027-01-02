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
internal fun OfflineGroup(onClose: (() -> Unit)? = null) {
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
                    {
                        if (!state.closeThread()) {
                            if (onClose != null) onClose() else activity?.finish()
                        }
                    }, { state.refresh() },
                    { state.refresh(older = true) }, state::send, {}, group = state,
                    historyCursor = state.cursor, historyBusy = state.historyBusy, readOnly = state.readOnly)
            }
        }
    }
}

internal class GroupSample(warm: Boolean = false) : Interceptor {
    private fun id(n: Int) = UUID(0L, n.toLong()).toString()
    val room = ConversationTarget(group = ChatGroup(id(500), "离线测试群", 0L, false, "", false))
    private val base = "/v1/conversations/${id(500)}"
    private val me = id(101)
    private val peer = id(102)
    private val mika = id(103)
    private fun member(who: String) = JSONObject().put("id", who).put("kind", "human")
        .put("name", when (who) {
            me -> "我"
            mika -> "Mika"
            else -> "小林"
        }).put("state", "joined").put("role", "member").apply {
            when (who) {
                me -> put("defaultAvatarUrl", "cindy://avatar/preset/cindy")
                mika -> put("avatarUrl", "👩🏽‍💻")
                peer -> put("groupAvatar", "cindy://avatar/preset/dash")
            }
        }
    private fun message(n: Int, who: String, text: String) = JSONObject().put("id", id(n))
        .put("seq", n.toString()).put("authorId", who).put("author", member(who)).put("revision", 1)
        .put("createdAt", Instant.now().toString()).put("conversationId", id(500))
        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text)))
    private val rows = mutableListOf(
        // Topic A is not related to me. "release"/"Mika"/"小林" find it.
        message(1, peer, "发布前核对清单").put("title", "Release checklist").put("replyCount", 2),
        message(2, mika, "I can check the release notes").put("threadRootId", id(1)),
        message(3, peer, "我来补充发布步骤").put("threadRootId", id(1)),
        // Topic B is related to me. "design"/"layout"/"界面"/"按钮"/"Mika" find it.
        message(4, me, "界面设计评审").put("title", "Design review").put("replyCount", 2),
        message(5, peer, "按钮颜色已核对").put("threadRootId", id(4)),
        message(6, me, "普通消息不会出现在话题列表").put("reactions",
            JSONArray().put(JSONObject().put("emoji", "👍").put("count", 1).put("me", false))),
        message(7, mika, "Mika checked the layout").put("threadRootId", id(4)),
        message(8, peer, "请 @Mika 看一下 [文档](https://example.org)，`@Mika` 是代码。")
            .put("mentions", JSONArray().put(mika)),
        message(9, me, "收到，@小林").put("mentions", JSONArray().put(peer))
    )

    val mediaId = id(600)
    val quotedId = id(83)
    init {
        if (warm) {
            for (n in 10..81) rows += message(n, peer, "History $n")
            rows += message(82, me, "Anchor 82")
            rows += message(83, peer, "Quoted row 83").apply {
                getJSONObject("author").remove("groupAvatar")
                put("replyCount", 2)
                put("revision", 2)
                getJSONArray("content").put(JSONObject().put("type", "card")
                    .put("namespace", "cindy.quote").put("schemaRevision", 1)
                    .put("data", JSONObject().put("messageId", id(80)).put("authorName", "Mika")
                        .put("authorKind", "user").put("excerpt", "Quote 80").put("attachmentCount", 0)))
                    .put(JSONObject().put("type", "media").put("mediaId", mediaId).put("caption", "sample.png"))
            }
            rows += message(84, mika, "Tail 84")
        }
    }

    private fun blockText(row: JSONObject): String {
        val blocks = row.optJSONArray("content") ?: return ""
        return (0 until blocks.length()).mapNotNull { index ->
            blocks.optJSONObject(index)?.optString("text")
        }.joinToString("\n")
    }

    private fun replies(root: JSONObject) = rows.filter { it.opt("threadRootId") == root.opt("id") }

    /** The real service filters by scope and q across the whole thread and its participants. */
    private fun threadSearchText(root: JSONObject): String {
        val parts = mutableListOf<String>()
        fun add(row: JSONObject) {
            row.optString("title").takeIf { it.isNotBlank() }?.let(parts::add)
            blockText(row).takeIf { it.isNotBlank() }?.let(parts::add)
            row.optJSONObject("author")?.optString("name")?.takeIf { it.isNotBlank() }?.let(parts::add)
        }
        add(root)
        for (reply in replies(root)) add(reply)
        return parts.joinToString("\n").lowercase()
    }

    private fun relatedToMe(root: JSONObject): Boolean {
        if (root.optString("authorId") == me) return true
        return replies(root).any { it.optString("authorId") == me }
    }

    @Synchronized
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val path = request.url.encodedPath
        val body = request.body?.let { JSONObject(Buffer().apply { it.writeTo(this) }.readUtf8()) }
        val result = when {
            path == "/v1/me" -> JSONObject().put("actor", member(me))
                .put("capabilities", JSONObject().put("groupThreadIndex", 1)
                    .put("groupMessageDelete", 1).put("independentReplies", 1))
            path == "$base/members" -> JSONArray().put(member(me)).put(member(peer)).put(member(mika))
            path == "$base/snapshot" -> JSONObject()
                .put("room", JSONObject().put("id", id(500)).put("kind", "group").put("state", "joined"))
                .put("members", JSONArray().put(member(me)).put(member(peer)).put(member(mika)))
                .put("messages", JSONArray(rows))
            path.startsWith("$base/messages/") && path.endsWith("/reactions") -> {
                val id = path.removeSuffix("/reactions").substringAfterLast('/')
                val row = rows.single { it.getString("id") == id }
                val emoji = body?.getString("emoji") ?: requireNotNull(request.url.queryParameter("emoji"))
                val items = row.optJSONArray("reactions") ?: JSONArray()
                val other = id == this.id(6) && emoji == "👍"
                val index = (0 until items.length()).firstOrNull { items.getJSONObject(it).getString("emoji") == emoji }
                if (body == null) JSONArray().apply {
                    if (other) put(JSONObject().put("actor_id", peer))
                    if (index != null && items.getJSONObject(index).optBoolean("me"))
                        put(JSONObject().put("actor_id", me))
                } else {
                    check(body.has("operationId"))
                    val active = body.getBoolean("present")
                    if (index != null) items.remove(index)
                    if (active || other) items.put(JSONObject().put("emoji", emoji).put("me", active)
                        .put("count", if (active && other) 2 else 1))
                    row.put("reactions", items)
                    JSONObject().put("ok", true)
                }
            }
            path == "$base/threads" -> {
                val scope = request.url.queryParameter("scope") ?: "all"
                val q = request.url.queryParameter("q").orEmpty().trim().lowercase()
                val roots = rows.filter { row ->
                    row.opt("threadRootId") == null && (row.optInt("replyCount") > 0 || row.has("title"))
                }.filter { root ->
                    (scope != "mine" || relatedToMe(root)) &&
                        (q.isEmpty() || threadSearchText(root).contains(q))
                }
                val list = JSONArray()
                for (root in roots) {
                    val threadReplies = replies(root)
                    list.put(JSONObject().put("root", root).put("replyCount", threadReplies.size)
                        .put("latestReply", threadReplies.lastOrNull() ?: JSONObject.NULL))
                }
                JSONObject().put("threads", list).put("hasMore", false)
            }
            path == "$base/messages" && request.method == "GET" -> {
                val root = request.url.queryParameter("threadRootId")
                val limit = request.url.queryParameter("limit")?.toIntOrNull() ?: 100
                val before = request.url.queryParameter("before")?.toIntOrNull() ?: Int.MAX_VALUE
                JSONArray(rows.asReversed().filter { it.opt("threadRootId") == root && it.optInt("seq") < before }.take(limit))
            }
            path == "$base/messages" && request.method == "POST" && body != null -> {
                val rootId = body.optString("threadRootId").takeIf { it.isNotBlank() }
                rows.find { it.opt("id") == rootId }?.let {
                    it.put("replyCount", it.optInt("replyCount") + 1)
                }
                val next = (rows.maxOfOrNull { it.getInt("seq") } ?: 0) + 1
                val created = message(next, me, "").put("content", body.getJSONArray("content"))
                (body.opt("title") as? String)?.takeIf { it.isNotBlank() }?.let { created.put("title", it) }
                rootId?.let { created.put("threadRootId", it) }
                rows.add(created)
                // The group service can confirm with a compact receipt, then return
                // the full message on the following history request.
                JSONObject().put("id", created.getString("id")).put("seq", created.getString("seq"))
            }
            request.method == "DELETE" && path.startsWith("$base/messages/") -> {
                val target = rows.find {
                    it.opt("id") == path.substringAfterLast('/') && it.opt("authorId") == me
                }
                if (target == null || body?.has("operationId") != true) null else {
                    rows.remove(target)
                    JSONObject().put("deleted", true)
                }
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
