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
import dev.armyja.cindylite.im.CompanionActor
import dev.armyja.cindylite.tasks.Task
import dev.armyja.cindylite.ui.ChatScreen
import dev.armyja.cindylite.ui.BuddyCreateSheet
import dev.armyja.cindylite.ui.RosterSearch
import dev.armyja.cindylite.ui.PeopleCreation
import dev.armyja.cindylite.ui.GroupCreateSheet
import dev.armyja.cindylite.ui.BuddySettingsHost
import dev.armyja.cindylite.ui.LocalBuddySettingsHost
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

/** --ez buddy true. A cloud companion private conversation with the official + Context sheet
 * and a non-image file message rendered by its authenticated name. */
@Composable
internal fun OfflineBuddy(long: Boolean = false, settings: Boolean = false, onClose: (() -> Unit)? = null) {
    val scope = rememberCoroutineScope()
    val demo = remember(long) { BuddySample(long) }
    val state = remember {
        val http = OkHttpClient.Builder().addInterceptor(demo).build()
        Conversations(scope, ChatApi(http, { "offline" }) { "sample" })
    }
    val task = remember { Task(demo.room.key, demo.room.name, null, "", "伙伴", 0L, false, "") }
    LifecycleStartEffect(state) {
        if (state.target == null) state.open(demo.room) else state.foreground(true)
        onStopOrDispose { state.foreground(false) }
    }
    DisposableEffect(state) { onDispose { state.clear() } }
    val activity = LocalActivity.current
    BackHandler { if (onClose != null) onClose() else activity?.finish() }
    var destination by remember { mutableStateOf("离线伙伴私聊") }
    val handler = remember { object : UriHandler {
        override fun openUri(uri: String) { destination = uri }
    } }
    val controls = remember(settings, state) {
        if (settings) {
            val devices = OfflineBuddySettings(requireNotNull(demo.room.actor))
            BuddySettingsHost(devices, state, devices.target,
                onChanged = { destination = "已保存样例设置" }, onDeleted = { destination = "已模拟删除" })
        } else null
    }
    CompositionLocalProvider(LocalUriHandler provides handler, LocalBuddySettingsHost provides controls) {
        Column {
            if (controls != null) {
                var create by remember { mutableStateOf<PeopleCreation?>(null) }
                var query by remember { mutableStateOf<String?>(null) }
                RosterSearch(query, onCreate = { create = it }) { query = it }
                if (create == PeopleCreation.GROUP) GroupCreateSheet(controls.devices, controls.devices.computers,
                    { emptyList() }, { create = null }) { id ->
                    check(id == "sample-room")
                    destination = "已模拟建群并打开"
                    true
                }
                if (create == PeopleCreation.BUDDY) BuddyCreateSheet(controls.devices, controls.devices.computers, { create = null }) { id, pc ->
                    check(id == "created-sample" && pc.id == controls.target.deviceId)
                    destination = "已模拟新建并打开"
                    true
                }
            }
            Text(state.error ?: state.sendError ?: destination, maxLines = 1)
            key(state.target?.key) {
                ChatScreen(task, state.messages, "", state.draft, state.ready, state.sending,
                    state.loading, state.hasOlder, { state.draft = it },
                    { if (onClose != null) onClose() else activity?.finish() }, { state.refresh() },
                    { state.refresh(older = true) }, state::send, {}, group = state,
                    historyCursor = state.cursor, historyBusy = state.historyBusy, readOnly = state.readOnly)
            }
        }
    }
}

private class BuddySample(long: Boolean) : Interceptor {
    private fun id(n: Int) = UUID(0L, n.toLong()).toString()
    val room = ConversationTarget(actor = CompanionActor(id(400), "offline-buddy", "离线伙伴", "host"))
    private val roomId = id(500)
    private val base = "/v1/conversations/$roomId"
    private val me = id(101)
    private val peer = id(102)
    private val media = id(44)
    private fun member(who: String, name: String) = JSONObject()
        .put("id", who).put("kind", "human").put("name", name).put("state", "joined").put("role", "member")
    private fun text(value: String) = JSONObject().put("type", "text").put("text", value)
    private fun message(n: Int, who: String, name: String, content: JSONArray) = JSONObject()
        .put("id", id(n)).put("seq", n.toString()).put("authorId", who).put("author", member(who, name))
        .put("revision", 1).put("createdAt", Instant.now().toString()).put("conversationId", roomId)
        .put("content", content)
    private val rows = mutableListOf(
        message(1, me, "我", JSONArray().put(text("你好，帮我整理一下附件。"))),
        message(2, peer, "离线伙伴", JSONArray().put(text("请查收"))
            .put(JSONObject().put("type", "media").put("mediaId", media).put("caption", "季度报告.pdf"))),
        message(3, me, "我", JSONArray().put(text(if (long) {
            (1..17).joinToString("\n") { "核对事项 $it，打开 https://example.org/ 查看" }
        } else "收到，稍后查看。")))
    )
    private val fileMeta = JSONObject().put("name", "季度报告.pdf").put("type", "application/pdf")
        .put("size", "12").put("url", "https://oss.cindy.app/fixture/report.pdf?signature=offline")

    @Synchronized
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val path = request.url.encodedPath
        val body = request.body?.let { JSONObject(Buffer().apply { it.writeTo(this) }.readUtf8()) }
        val result = when {
            path == "/v1/me" -> JSONObject().put("actor", member(me, "我"))
                .put("capabilities", JSONObject().put("conversationListStateVersion", 1))
            path == "/v1/preferences" -> JSONArray()
            path == "/v1/conversations" && request.method == "POST" -> JSONObject().put("id", roomId)
            path == "/v1/conversations" && request.method == "GET" -> JSONArray()
            path == "$base/messages" && request.method == "GET" ->
                JSONArray(rows.asReversed())
            path == "$base/messages" && request.method == "POST" && body != null -> {
                val next = (rows.maxOfOrNull { it.getInt("seq") } ?: 0) + 1
                message(next, me, "我", body.getJSONArray("content")).also { rows.add(it) }
            }
            path == "$base/media/$media" -> JSONObject(fileMeta.toString()).apply {
                if (request.url.queryParameter("variant") == "thumbnail") put("variant", "thumbnail")
            }
            else -> null
        }
        return Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
            .code(if (result == null) 404 else 200).message("offline")
            .body((result?.toString() ?: "{}").toResponseBody()).build()
    }
}
