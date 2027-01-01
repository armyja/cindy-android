package dev.armyja.cindylite.im

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.auth.CindyAuth
import dev.armyja.cindylite.net.LoginRequired
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class ChatError(val status: Int, val code: String) : IOException(when {
    code == "REVISION_CONFLICT" -> tr(R.string.group_api_edit_conflict)
    code in setOf("MESSAGE_DELETED", "MESSAGE_NOT_EDITABLE", "AUTHOR_REQUIRED") -> tr(R.string.group_api_edit_blocked)
    code == "QUOTE_UNAVAILABLE" -> tr(R.string.group_api_quote_missing)
    code == "THREAD_UNAVAILABLE" -> tr(R.string.group_api_topic_missing)
    code == "THREAD_INDEX_UNAVAILABLE" -> tr(R.string.group_api_topic_index)
    code in setOf("THREAD_LOCKED", "TOPIC_LOCKED") -> tr(R.string.group_api_topic_locked)
    code in setOf("TOPIC_TITLE_REQUIRED", "INVALID_TITLE") -> tr(R.string.group_api_title)
    code == "TOPIC_POST_FORBIDDEN" -> tr(R.string.group_api_manager)
    code == "OWNER_CHANGED" -> tr(R.string.lite_chat_owner_changed)
    code == "INVALID_CHAT_RESPONSE" -> tr(R.string.lite_chat_invalid)
    code == "INVALID_CHAT_REQUEST" -> tr(R.string.lite_chat_input_invalid)
    code == "INVALID_MEDIA_URL" -> tr(R.string.lite_image_invalid_address)
    code == "TOO_LONG" -> tr(R.string.lite_chat_length)
    code == "MESSAGE_UNCONFIRMED" -> tr(R.string.lite_chat_delivery_unknown)
    code == "OPERATION_CONFLICT" -> tr(R.string.lite_chat_conflict)
    code == "SLOWMODE_ACTIVE" -> tr(R.string.lite_chat_slow_mode)
    code == "CONVERSATION_ARCHIVED" -> tr(R.string.lite_chat_archived)
    status == 401 -> tr(R.string.lite_chat_expired)
    status == 403 -> tr(R.string.lite_chat_denied)
    status == 404 || status == 410 -> tr(R.string.lite_chat_deleted)
    status == 429 -> tr(R.string.lite_chat_rate)
    status == 0 -> tr(R.string.lite_chat_network)
    else -> tr(R.string.lite_chat_unavailable, status)
})

/** The auth membership and the chat service's human actor are different identifiers. */
class ChatApi internal constructor(
    client: OkHttpClient,
    private val account: () -> String?,
    private val access: suspend (Boolean) -> String?
) {
    constructor(http: OkHttpClient, auth: CindyAuth) : this(http, { auth.accountId }, auth::accessToken)

    private val http = client.newBuilder()
        .followRedirects(false)
        .retryOnConnectionFailure(false)
        .cache(null)
        .callTimeout(25, TimeUnit.SECONDS)
        .build()

    private class Profile(val owner: String, val id: String, val hasListState: Boolean, val hasThreads: Boolean,
                          val independentReplies: Boolean) {
        val receivedAt = System.nanoTime()
    }
    private var profile: Profile? = null
    private val profileLock = Mutex()

    internal fun owner() = account() ?: throw LoginRequired()
    internal fun belongsTo(owner: String?) = owner != null && account() == owner

    internal suspend fun checkOwner(expected: String) {
        currentCoroutineContext().ensureActive()
        if (account() != expected) throw ChatError(0, "OWNER_CHANGED")
    }

    suspend fun get(path: String, actorId: String? = null): Any =
        request(owner(), path, actorId = actorId)

    suspend fun post(path: String, body: JSONObject): Any = request(owner(), path, body)

    suspend fun me(): String = identity(owner()).id

    private suspend fun identity(owner: String): Profile = profileLock.withLock {
        checkOwner(owner)
        val saved = profile
        if (saved != null && saved.owner == owner &&
            System.nanoTime() - saved.receivedAt < TimeUnit.MINUTES.toNanos(1)) return@withLock saved
        val response = request(owner, "/me") as? JSONObject ?: invalidResponse()
        val actor = response.optJSONObject("actor") ?: invalidResponse()
        if (actor.opt("kind") != "human") invalidResponse()
        val caps = response.optJSONObject("capabilities")
        Profile(owner, actor.chatId("id"), caps?.optInt("conversationListStateVersion") == 1,
            caps?.optInt("groupThreadIndex") == 1, caps?.optInt("independentReplies") == 1)
            .also { profile = it }
    }

    suspend fun groups(): List<ChatGroup> = directory().groups

    internal suspend fun directory(): ChatDirectory {
        val owner = owner()
        return withContext(Dispatchers.IO) {
            val hidden = HashSet<String>()
            val profile = identity(owner)
            if (profile.hasListState) {
                pages(owner, "/conversation-list-state", "conversationId") { id, value ->
                    when (value.opt("hidden")) {
                        true -> hidden.add(id)
                        false -> hidden.remove(id)
                        else -> invalidResponse()
                    }
                }
            }
            val groups = LinkedHashMap<String, ChatGroup>()
            val rooms = LinkedHashMap<String, RoomHead>()
            pages(owner, "/conversations", "id") { id, value ->
                val kind = value.opt("kind")
                if ((kind != "group" && kind != "direct") || value.opt("state") != "joined" ||
                    id in hidden || value.optBoolean("list_hidden")) return@pages
                val room = value.group(id)
                if (kind == "group") groups[id] = room
                if (!room.archived) rooms[id] = RoomHead(id, kind == "direct", room.updatedAt,
                    (value.opt("head") as? String)?.takeIf(chatCursor::matches),
                    (value.opt("revision") as? Number)?.toLong())
            }
            checkOwner(owner)
            ChatDirectory(owner, profile.id, groups.values.sortedByDescending { it.updatedAt },
                rooms.values.sortedByDescending { it.updatedAt })
        }
    }

    // Cursors are taken from the unfiltered page, including hidden and direct rooms.
    private suspend fun pages(
        owner: String, path: String, key: String, visit: (String, JSONObject) -> Unit
    ) {
        var cursor = ""
        val seen = HashSet<String>()
        while (true) {
            val url = "$path?limit=100" + if (cursor.isEmpty()) "" else "&after=$cursor"
            val page = request(owner, url) as? JSONArray ?: invalidResponse()
            if (page.length() > 100) invalidResponse()
            for (index in 0 until page.length()) {
                val row = page.optJSONObject(index) ?: invalidResponse()
                cursor = row.chatId(key)
                visit(cursor, row)
            }
            if (page.length() < 100) return
            if (!seen.add(cursor)) invalidResponse()
        }
    }

    suspend fun history(roomId: String, before: String? = null, threadRootId: String? = null): ChatPage =
        readHistory(roomId, before, 100, threadRootId)

    internal suspend fun probeHistory(roomId: String, threadRootId: String? = null): ChatPage =
        readHistory(roomId, null, CHAT_PROBE_SIZE, threadRootId)

    private suspend fun readHistory(roomId: String, before: String?, limit: Int, threadRootId: String?): ChatPage {
        val owner = owner()
        if (!chatUuid.matches(roomId) || (before != null && !chatCursor.matches(before)) ||
            threadRootId != null && !chatUuid.matches(threadRootId)) invalidRequest()
        return withContext(Dispatchers.IO) {
            val self = identity(owner).id
            val path = "/conversations/$roomId/messages?limit=$limit" + (before?.let { "&before=$it" } ?: "") +
                (threadRootId?.let { "&threadRootId=$it" } ?: "")
            val page = request(owner, path) as? JSONArray ?: invalidResponse()
            if (page.length() > limit) invalidResponse()
            page.chatPage(self, before, roomId, threadRootId).also { checkOwner(owner) }
        }
    }

    suspend fun members(roomId: String): List<ChatMember> {
        if (!chatUuid.matches(roomId)) invalidRequest()
        val owner = owner()
        return joinedMembers(owner, roomId, identity(owner).id)
    }

    suspend fun threads(roomId: String, before: String? = null): ChatThreadPage {
        if (!chatUuid.matches(roomId) || before != null && !chatCursor.matches(before)) invalidRequest()
        val owner = owner()
        val profile = identity(owner)
        if (!profile.hasThreads) throw ChatError(0, "THREAD_INDEX_UNAVAILABLE")
        return readThreads(owner, roomId, profile.id, before)
    }

    suspend fun threadRoot(roomId: String, rootId: String): ChatLine {
        if (!chatUuid.matches(roomId) || !chatUuid.matches(rootId)) invalidRequest()
        val owner = owner()
        val self = identity(owner).id
        return originalMessage(owner, roomId, rootId).chatLine(self, roomId)
            ?: throw ChatError(0, "THREAD_UNAVAILABLE")
    }

    suspend fun edit(roomId: String, line: ChatLine, text: String,
                     operationId: String = UUID.randomUUID().toString()): ChatLine {
        if (!chatUuid.matches(roomId) || !chatUuid.matches(line.id) || line.roomId != roomId ||
            !operation.matches(operationId)) invalidRequest()
        val owner = owner()
        if (!line.mine || !line.editable || line.revision <= 0) throw ChatError(0, "MESSAGE_NOT_EDITABLE")
        return editOwnMessage(owner, roomId, identity(owner).id, line, text, operationId)
    }

    /** Use the same operation ID only when retrying the same message to the same room. */
    suspend fun send(
        roomId: String, text: String, operationId: String = UUID.randomUUID().toString(),
        mentions: List<String> = emptyList(), replyToId: String? = null, threadRootId: String? = null,
        title: String? = null
    ): ChatLine {
        val owner = owner()
        if (!operation.matches(operationId) || text.isBlank()) invalidRequest()
        val pending = prepareMessage(owner, roomId, operationId, text, mentions, replyToId, threadRootId, title)
        return pending.deliver(this)
    }

    internal suspend fun prepareMessage(owner: String, roomId: String, operationId: String, text: String,
        mentions: List<String>, replyToId: String?, threadRootId: String?, title: String?): OutgoingChat {
        val outgoing = OutgoingChat(owner, roomId, operationId, text, mentions, replyToId, threadRootId, title)
        val profile = identity(owner)
        outgoing.prepare(this, profile.id, profile.independentReplies)
        return outgoing
    }

    internal suspend fun request(owner: String, path: String, body: JSONObject? = null, actorId: String? = null,
                                 edit: Boolean = false): Any {
        val route = path.substringBefore('?')
        if (!chatRoute.matches(route) || ".." in route || "//" in route || '#' in path ||
            (actorId != null && !chatUuid.matches(actorId))) invalidRequest()
        val url = "https://chat.cindy.app/v1$path".toHttpUrlOrNull() ?: invalidRequest()
        if (url.encodedPath != "/v1$route") invalidRequest()
        val payload = body?.toString()?.toByteArray()
        val repeatable = body == null || body.opt("operationId") is String
        for (refresh in listOf(false, true)) {
            checkOwner(owner)
            val token = access(refresh) ?: throw LoginRequired()
            checkOwner(owner)
            val request = Request.Builder().url(url)
                .header("Authorization", "Bearer $token")
                .header("X-Chat-Join-Control", "1")
                .header("Cache-Control", "no-cache, no-store")
                .header("Pragma", "no-cache")
                .apply {
                    if (actorId != null) header("X-Chat-Actor", actorId)
                    if (payload != null) {
                        if (edit) patch(ChatBody(payload)) else post(ChatBody(payload))
                    }
                }.build()
            try {
                val reply = exchange(request)
                checkOwner(owner)
                return reply
            } catch (error: ChatError) {
                checkOwner(owner)
                if (!refresh && repeatable && error.status == 401 && error.code in refreshable) continue
                throw error
            }
        }
        throw LoginRequired()
    }

    private suspend fun exchange(request: Request): Any = suspendCancellableCoroutine { pending ->
        val call = http.newCall(request)
        pending.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                pending.resumeWithException(ChatError(0, "NETWORK"))
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    pending.resume(response.use { it.readChatResult() })
                } catch (e: ChatError) {
                    pending.resumeWithException(e)
                } catch (_: IOException) {
                    pending.resumeWithException(ChatError(0, "NETWORK"))
                }
            }
        })
    }
}

private val operation = Regex("[A-Za-z0-9_.:-]{8,160}")
private val chatRoute = Regex("/[A-Za-z0-9_./:-]+")
private val refreshable = setOf("TOKEN_EXPIRED", "INVALID_TOKEN", "UNAUTHORIZED", "HTTP_401")
private val serverCode = Regex("[A-Z0-9_]{1,80}")

// Only an explicit expired-token response can cause a second POST. Do not
// transparently replay a write on a new connection or a 503 Retry-After: 0.
private class ChatBody(private val bytes: ByteArray) : RequestBody() {
    override fun contentType() = "application/json".toMediaType()
    override fun contentLength() = bytes.size.toLong()
    override fun writeTo(sink: BufferedSink) { sink.write(bytes) }
    override fun isOneShot() = true
}

private fun Response.readChatResult(): Any {
    if (code == 204 || code == 205) return JSONObject.NULL
    val input = body?.source()
    val data = try {
        if (input == null || input.request(8_388_609L)) null
        else JSONTokener(input.readUtf8()).nextValue()
    } catch (_: JSONException) { null }
    if (!isSuccessful) {
        val obj = data as? JSONObject
        val reason = (obj?.optJSONObject("error") ?: obj)?.opt("code") as? String
        throw ChatError(code, reason?.takeIf(serverCode::matches) ?: "HTTP_$code")
    }
    if (data !is JSONObject && data !is JSONArray) invalidResponse()
    return data
}

internal fun invalidResponse(): Nothing = throw ChatError(0, "INVALID_CHAT_RESPONSE")
private fun invalidRequest(): Nothing = throw ChatError(0, "INVALID_CHAT_REQUEST")
