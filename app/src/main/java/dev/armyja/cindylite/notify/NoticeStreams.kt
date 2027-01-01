package dev.armyja.cindylite.notify

import dev.armyja.cindylite.auth.CindyAuth
import dev.armyja.cindylite.im.ChatApi
import dev.armyja.cindylite.im.ChatError
import dev.armyja.cindylite.net.LoginRequired
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal enum class NoticeKind { CHAT, DONE, ERROR, REPLY }

internal data class DeliveryNotice(
    val key: String,
    val kind: NoticeKind,
    val title: String?,
    val text: String?
)

/**
 * Two independent background streams for delivery previews: the chat realtime socket with its
 * inbox cursor reader, and the device-link SSE notification stream. Both use the existing
 * [CindyAuth] session and [OkHttpClient]; no token refresh path is created here.
 */
internal object NoticeStreams {
    suspend fun run(http: OkHttpClient, auth: CindyAuth, owner: String, emit: (DeliveryNotice) -> Unit) {
        if (owner.isBlank() || auth.accountId != owner) return
        NoticeRun(http, auth, owner, emit).execute()
    }
}

private class NoticeRun(
    http: OkHttpClient,
    private val auth: CindyAuth,
    private val owner: String,
    private val emit: (DeliveryNotice) -> Unit
) {
    private val baseHttp = http.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .cache(null)
        .build()
    private val sseHttp = baseHttp.newBuilder()
        .readTimeout(45, TimeUnit.SECONDS)
        .build()

    private val actorLock = Mutex()
    @Volatile private var actor: String? = null
    private val tokenLock = Mutex()
    private val forcedTokenHashes = LinkedHashSet<String>()
    private val seen = NoticeSeen()
    private val authStopped = AtomicBoolean(false)
    private var inboxCursor: String = Instant.now().minusSeconds(60).toString()
    private var inboxCursorId: String = NOTICE_ZERO_UUID

    private fun ownerOk() = auth.accountId == owner

    suspend fun execute() {
        val jobs = Collections.synchronizedList(mutableListOf<Job>())
        supervisorScope {
            fun stop() {
                authStopped.set(true)
                val snapshot = synchronized(jobs) { jobs.toList() }
                snapshot.forEach { it.cancel() }
            }
            val chat = launch(Dispatchers.IO) { chatSource(::stop) }
            synchronized(jobs) { jobs += chat }
            if (authStopped.get()) chat.cancel()
            val sse = launch(Dispatchers.IO) { sseSource(::stop) }
            synchronized(jobs) { jobs += sse }
            if (authStopped.get()) sse.cancel()
        }
    }

    private suspend fun currentToken(): String? {
        if (!ownerOk()) return null
        val token = auth.accessToken()
        if (!ownerOk()) return null
        return token
    }

    private suspend fun refreshTokenAfter(failed: String): String? = tokenLock.withLock {
        if (!ownerOk()) return@withLock null
        val current = auth.accessToken()
        if (!ownerOk()) return@withLock null
        if (current != null && current != failed) return@withLock current
        val fingerprint = MessageDigest.getInstance("SHA-256")
            .digest(failed.toByteArray(Charsets.UTF_8)).take(12)
            .joinToString("") { "%02x".format(it) }
        if (fingerprint in forcedTokenHashes || forcedTokenHashes.size >= 8) return@withLock null
        forcedTokenHashes += fingerprint
        val next = auth.accessToken(forceRefresh = true)
        if (!ownerOk()) return@withLock null
        next?.takeIf { it != failed }
    }

    private suspend fun actorId(): String? {
        if (!ownerOk()) return null
        actor?.let { if (ownerOk()) return it }
        return actorLock.withLock {
            if (!ownerOk()) return@withLock null
            actor ?: ChatApi(baseHttp, auth).me().also { actor = it }
        }
    }

    private fun emitNotice(notice: DeliveryNotice) {
        if (!seen.add(notice.key)) return
        try {
            emit(notice)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // A display callback must not terminate either background stream.
        }
    }

    private class NoticeOwnerChanged : IOException("OWNER_CHANGED")

    /**
     * Run one blocking OkHttp call on IO while an unstructured-free guard coroutine cancels it
     * when this scope is cancelled. The guard starts undispatched on an unconfined dispatcher, so
     * cancellation still reaches [okhttp3.Call.cancel] even if the IO pool is saturated.
     */
    private suspend fun <T> withCancellableCall(
        client: OkHttpClient, request: Request, block: suspend (Response) -> T
    ): T = coroutineScope {
        val call = client.newCall(request)
        val guard = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                call.cancel()
            }
        }
        try {
            withContext(Dispatchers.IO) {
                val response = call.execute()
                try {
                    block(response)
                } finally {
                    response.close()
                }
            }
        } finally {
            guard.cancel()
            call.cancel()
        }
    }

    private suspend fun chatSource(stop: () -> Unit) {
        val triggers = Channel<Unit>(Channel.CONFLATED)
        coroutineScope {
            val drainer = launch {
                for (unused in triggers) {
                    currentCoroutineContext().ensureActive()
                    if (!ownerOk()) {
                        stop()
                        return@launch
                    }
                    delay(NOTICE_INBOX_COALESCE_MS)
                    currentCoroutineContext().ensureActive()
                    try {
                        drainInbox(stop)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        currentCoroutineContext().ensureActive()
                        if (!ownerOk()) stop()
                    }
                }
            }
            try {
                chatSocketLoop(stop, triggers)
            } finally {
                triggers.close()
                drainer.cancel()
            }
        }
    }

    private suspend fun chatSocketLoop(stop: () -> Unit, triggers: Channel<Unit>) {
        val backoff = NoticeBackoff(1_000L, 30_000L)
        var authRetried = false
        while (currentCoroutineContext().isActive) {
            if (authStopped.get()) return
            if (!ownerOk()) {
                stop()
                return
            }
            val actor = try {
                actorId()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (!ownerOk() || e is LoginRequired || e is ChatError && e.status in setOf(401, 403)) {
                    stop()
                    return
                }
                delay(backoff.nextDelay())
                continue
            }
            if (actor.isNullOrBlank()) {
                stop()
                return
            }
            val token = try {
                currentToken()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                if (!ownerOk()) stop()
                delay(backoff.nextDelay())
                continue
            }
            if (token == null) {
                stop()
                return
            }
            val outcome = chatSession(actor, token, triggers, stop)
            if (outcome.fatal) return
            if (outcome.unauthorized) {
                if (authRetried) {
                    stop()
                    return
                }
                val next = try {
                    refreshTokenAfter(token)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                if (next == null || next == token) {
                    stop()
                    return
                }
                authRetried = true
                backoff.reset()
                continue
            }
            if (outcome.ready) {
                authRetried = false
                backoff.reset()
            }
            if (authStopped.get()) return
            delay(backoff.nextDelay())
        }
    }

    private data class ChatOutcome(
        val ready: Boolean = false,
        val unauthorized: Boolean = false,
        val fatal: Boolean = false
    )

    private sealed interface SocketEvent {
        data class Message(val text: String) : SocketEvent
        data class Closed(val code: Int?, val httpStatus: Int?, val authFailure: Boolean = false) : SocketEvent
    }

    private suspend fun chatSession(
        actor: String, token: String, triggers: Channel<Unit>, stop: () -> Unit
    ): ChatOutcome {
        val scope = "actor:$actor"
        val events = Channel<SocketEvent>(capacity = 32, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (authStopped.get() || !ownerOk()) {
                    events.trySend(SocketEvent.Closed(1000, null))
                    webSocket.cancel()
                    return
                }
                val authFrame = JSONObject().put("type", "auth").put("token", token).toString()
                if (!webSocket.send(authFrame)) {
                    events.trySend(SocketEvent.Closed(1000, null))
                    webSocket.cancel()
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text.length > NOTICE_WS_MESSAGE_LIMIT) {
                    events.trySend(SocketEvent.Closed(1009, null))
                    webSocket.cancel()
                    return
                }
                events.trySend(SocketEvent.Message(text))
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                events.trySend(SocketEvent.Closed(code, null))
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                events.trySend(SocketEvent.Closed(code, null))
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                events.trySend(SocketEvent.Closed(null, response?.code))
            }
        }
        val request = Request.Builder().url(NOTICE_CHAT_WS).build()
        val socket = baseHttp.newWebSocket(request, listener)
        try {
            var ready = false
            while (currentCoroutineContext().isActive) {
                val event = if (!ready) {
                    withTimeoutOrNull(15_000L) { events.receive() }
                } else {
                    events.receive()
                } ?: return ChatOutcome(ready = ready)
                if (event is SocketEvent.Closed) {
                    if (!ownerOk()) {
                        stop()
                        return ChatOutcome(ready = ready, fatal = true)
                    }
                    val unauthorized = event.httpStatus == 401 || event.code == 4401
                    return ChatOutcome(ready = ready, unauthorized = unauthorized)
                }
                val frame = try {
                    JSONObject((event as SocketEvent.Message).text)
                } catch (_: Exception) {
                    return ChatOutcome(ready = ready)
                }
                val type = frame.opt("type") as? String ?: return ChatOutcome(ready = ready)
                when (type) {
                    "ready" -> {
                        if (ready) continue
                        val actorId = frame.opt("actorId") as? String
                        if (actorId != actor) {
                            stop()
                            return ChatOutcome(ready = false, fatal = true)
                        }
                        ready = true
                        val subscribe = JSONObject().put("type", "subscribe")
                            .put("scope", scope).put("after", "0").toString()
                        if (!socket.send(subscribe)) return ChatOutcome(ready = true)
                        triggers.trySend(Unit)
                    }
                    "changes" -> {
                        if (!ready) return ChatOutcome(ready)
                        val incomingScope = frame.opt("scope") as? String
                        if (incomingScope != scope) continue
                        val cursor = frame.opt("cursor") as? String
                        if (cursor == null || !NOTICE_CHAT_CURSOR.matches(cursor))
                            return ChatOutcome(ready = true)
                        val ack = JSONObject().put("type", "ack").put("scope", scope).put("cursor", cursor)
                            .toString()
                        if (!socket.send(ack)) return ChatOutcome(ready = true)
                        triggers.trySend(Unit)
                    }
                    "scope_error" -> {
                        if (frame.opt("scope") as? String != scope) continue
                        val error = frame.optJSONObject("error")
                        val code = error?.opt("code") as? String
                        val head = error?.optJSONObject("details")?.opt("head") as? String
                        val after = when {
                            code == "CURSOR_AHEAD" -> "0"
                            head != null && NOTICE_CHAT_CURSOR.matches(head) -> head
                            else -> return ChatOutcome(ready = ready)
                        }
                        val subscribe = JSONObject().put("type", "subscribe")
                            .put("scope", scope).put("after", after).toString()
                        if (!socket.send(subscribe)) return ChatOutcome(ready = ready)
                    }
                    "error" -> {
                        val code = (frame.optJSONObject("error")?.opt("code") as? String).orEmpty()
                        val auth = code.contains("AUTH", ignoreCase = true) ||
                            code.contains("TOKEN", ignoreCase = true) ||
                            code.contains("UNAUTH", ignoreCase = true)
                        return ChatOutcome(ready = ready, unauthorized = auth)
                    }
                    else -> Unit
                }
            }
            return ChatOutcome(ready = ready)
        } finally {
            events.close()
            socket.cancel()
        }
    }

    private suspend fun drainInbox(stop: () -> Unit) {
        val actor = actorId()
        if (actor.isNullOrBlank()) {
            stop()
            return
        }
        var pages = 0
        var authRetried = false
        while (currentCoroutineContext().isActive && pages < NOTICE_INBOX_MAX_PAGES) {
            if (authStopped.get()) return
            if (!ownerOk()) {
                stop()
                return
            }
            val token = try {
                currentToken()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                if (!ownerOk()) stop()
                return
            }
            if (token == null) {
                stop()
                return
            }
            val url = HttpUrl.Builder()
                .scheme("https")
                .host("chat.cindy.app")
                .addPathSegments("v1/push/inbox")
                .addQueryParameter("after", inboxCursor)
                .addQueryParameter("afterId", inboxCursorId)
                .build()
            val request = Request.Builder().url(url)
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/json")
                .header("Cache-Control", "no-cache, no-store")
                .build()
            var unauthorized = false
            var body: String? = null
            try {
                withCancellableCall(baseHttp, request) { response ->
                    if (!ownerOk()) throw NoticeOwnerChanged()
                    if (response.code == 401) {
                        unauthorized = true
                    } else {
                        if (!response.isSuccessful) throw IOException("INBOX_UNAVAILABLE")
                        body = readBounded(response, NOTICE_BODY_LIMIT)
                        if (!ownerOk()) throw NoticeOwnerChanged()
                    }
                }
            } catch (e: NoticeOwnerChanged) {
                stop()
                return
            } catch (e: CancellationException) {
                throw e
            }
            if (!ownerOk()) {
                stop()
                return
            }
            if (unauthorized) {
                if (authRetried) {
                    stop()
                    return
                }
                val next = try {
                    refreshTokenAfter(token)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                if (next == null || next == token) {
                    stop()
                    return
                }
                authRetried = true
                continue
            }
            val rows = parseInboxPage(body.orEmpty())
            if (rows.isEmpty()) return
            for (row in rows) {
                currentCoroutineContext().ensureActive()
                if (!ownerOk()) {
                    stop()
                    return
                }
                parseNoticePayload(row.payload, actor, owner)?.let(::emitNotice)
                inboxCursor = row.cursor
                inboxCursorId = row.id
            }
            pages++
            if (rows.size < NOTICE_INBOX_PAGE) return
        }
    }

    private suspend fun readBounded(response: Response, limit: Int): String {
        val payload = response.body ?: throw IOException("EMPTY_BODY")
        if (payload.contentLength() > limit) throw NoticeReadLimit("BODY_LIMIT")
        val source = payload.source()
        val output = ByteArrayOutputStream(minOf(limit, 8192))
        val buffer = ByteArray(8192)
        while (true) {
            currentCoroutineContext().ensureActive()
            val left = limit - output.size()
            val count = source.read(buffer, 0, minOf(left + 1, buffer.size))
            if (count < 0) break
            if (count == 0) throw IOException("EMPTY_READ")
            if (count > left) throw NoticeReadLimit("BODY_LIMIT")
            output.write(buffer, 0, count)
        }
        if (!source.exhausted()) throw NoticeReadLimit("BODY_LIMIT")
        return output.toString(Charsets.UTF_8.name())
    }

    private suspend fun sseSource(stop: () -> Unit) {
        val backoff = NoticeBackoff(1_000L, 60_000L)
        var after: String? = null
        var authRetried = false
        while (currentCoroutineContext().isActive) {
            if (authStopped.get()) return
            if (!ownerOk()) {
                stop()
                return
            }
            val token = try {
                currentToken()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                if (!ownerOk()) stop()
                delay(backoff.nextDelay())
                continue
            }
            if (token == null) {
                stop()
                return
            }
            val builder = HttpUrl.Builder()
                .scheme("https")
                .host("device-link.cindy.app")
                .addPathSegments("api/device-link/push-stream")
                .addQueryParameter("preview", "1")
            after?.takeIf(NOTICE_SSE_AFTER::matches)?.let { builder.addQueryParameter("after", it) }
            val request = Request.Builder().url(builder.build())
                .header("Authorization", "Bearer $token")
                .header("Accept", "text/event-stream")
                .header("Cache-Control", "no-cache, no-store")
                .build()
            var unauthorized = false
            var retryOverride: Long? = null
            try {
                withCancellableCall(sseHttp, request) { response ->
                    if (!ownerOk()) throw NoticeOwnerChanged()
                    if (response.code == 401) {
                        unauthorized = true
                    } else {
                        if (response.code in setOf(403, 404, 405, 429)) retryOverride = 60_000L
                        if (!response.isSuccessful) throw IOException("SSE_UNAVAILABLE")
                        val type = response.header("Content-Type").orEmpty()
                        if (!type.startsWith("text/event-stream", ignoreCase = true))
                            throw IOException("SSE_CONTENT_TYPE")
                        val source = response.body?.source() ?: throw IOException("SSE_EMPTY")
                        val decoder = NoticeSseDecoder()
                        while (currentCoroutineContext().isActive) {
                            if (!ownerOk()) throw NoticeOwnerChanged()
                            if (source.exhausted()) break
                            val line = source.readUtf8LineStrict(NOTICE_SSE_LINE_LIMIT)
                            if (line.startsWith(":")) {
                                backoff.reset()
                                continue
                            }
                            val event = decoder.line(line) ?: continue
                            val name = event.event
                            if (name != "notification" && name != "cursor") continue
                            if (name == "notification") {
                                val data = event.data.trim()
                                if (data.isNotEmpty()) {
                                    val payload = try {
                                        JSONObject(data)
                                    } catch (_: Exception) {
                                        null
                                    }
                                    if (payload != null) {
                                        val actor = if (payload.opt("category") == "chat-message") {
                                            try {
                                                actorId()
                                            } catch (e: CancellationException) {
                                                throw e
                                            } catch (_: Exception) {
                                                if (!ownerOk()) throw NoticeOwnerChanged()
                                                null
                                            }
                                        } else null
                                        parseNoticePayload(payload, actor, owner)?.let(::emitNotice)
                                    }
                                }
                            }
                            sseAfterCandidate(event)?.let { after = it }
                        }
                    }
                }
            } catch (e: NoticeOwnerChanged) {
                stop()
                return
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                if (!ownerOk()) {
                    stop()
                    return
                }
            }
            if (!ownerOk()) {
                stop()
                return
            }
            if (unauthorized) {
                if (authRetried) {
                    stop()
                    return
                }
                val next = try {
                    refreshTokenAfter(token)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                if (next == null || next == token) {
                    stop()
                    return
                }
                authRetried = true
                backoff.reset()
                continue
            }
            if (authStopped.get()) return
            authRetried = false
            val wait = retryOverride ?: backoff.nextDelay()
            if (retryOverride != null) {
                // Preserve the 60s throttled retry instead of escalating again.
                backoff.reset()
            }
            delay(wait)
        }
    }
}
