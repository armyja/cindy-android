package dev.armyja.cindylite.benchmark

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.ConversationTarget
import dev.armyja.cindylite.auth.AndroidVault
import dev.armyja.cindylite.auth.VaultSlot
import dev.armyja.cindylite.tasks.BuddyReadCache
import dev.armyja.cindylite.Conversations
import dev.armyja.cindylite.im.ChatApi
import dev.armyja.cindylite.im.CompanionActor
import dev.armyja.cindylite.tasks.TaskChange
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.tasks.Buddy
import dev.armyja.cindylite.tasks.BuddyUnread
import dev.armyja.cindylite.tasks.CloudPartner
import dev.armyja.cindylite.tasks.buildBuddyRoster
import dev.armyja.cindylite.ui.RoomTimeline
import dev.armyja.cindylite.ui.RosterRow
import kotlinx.coroutines.delay
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.isActive
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

private const val SAMPLE_OWNER = "offline-read-receipt"
private val SAMPLE_REPLY_AT: Long = Instant.parse("2026-01-03T09:00:02Z").toEpochMilli()

/**
 * --ez readReceipt true.
 *
 * No-network end-to-end buddy read receipt regression:
 * - production Conversations.open / refreshRoster / close and ChatScreen(group=state)
 * - production VisibleMessage inside ChatScreen issues the read receipt
 * - production buildBuddyRoster + RosterRow render the green unread dot
 * - production OkHttp client talks only to ReadReceiptFixture; every unmatched request is rejected.
 *
 * Controls: delayed receipt + release, stale snapshot roster refresh, new incoming message,
 * and reset. Nothing here calls markVisible or edits unread state directly.
 */
@Composable
internal fun OfflineReadReceipt(persistent: Boolean = false) {
    var run by remember { mutableIntStateOf(0) }
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val cache = remember(persistent) {
        if (persistent) BuddyReadCache(scope, AndroidVault(context, VaultSlot.BUDDY_READS)) else null
    }
    key(run) {
        ReadReceiptSample(cache, onReset = { cache?.clear(); run++ })
    }
}

private data class ReadReceiptStats(
    val requests: Int,
    val unmatched: Int,
    val readCalls: Int,
    val readFinished: Int,
    val pending: Boolean,
    val latestSeq: String,
    val readSeq: String?
)

@Composable
private fun ReadReceiptSample(cache: BuddyReadCache?, onReset: () -> Unit) {
    val scope = rememberCoroutineScope()
    val fixture = remember { ReadReceiptFixture() }
    val state = remember {
        val http = OkHttpClient.Builder().addInterceptor(fixture).build()
        Conversations(scope, ChatApi(http, { SAMPLE_OWNER }) { "offline-token" }, cache)
    }
    val computer = remember { Computer("offline-mac", "离线电脑", "darwin", true, true, false) }
    val peer = remember {
        CompanionActor(
            id = fixture.peerId,
            externalId = "writer",
            name = "小安",
            homeDeviceId = computer.id,
            avatar = "🐱"
        )
    }
    // A stale local computer cursor stays unread; only the server-confirmed cloud read may
    // suppress it through the real merged roster computation.
    val local = remember(computer, peer) {
        mapOf(computer to listOf(
            Buddy(
                id = peer.externalId,
                name = peer.name,
                detail = "",
                sessionId = "offline-session",
                avatar = peer.avatar,
                preview = "电脑本地旧预览",
                unread = BuddyUnread(
                    lastReplyAt = SAMPLE_REPLY_AT,
                    lastReadAt = 0L,
                    unreadCount = 1
                )
            )
        ))
    }

    LaunchedEffect(state) {
        cache?.restore()
        state.rosterForeground(true, true)
        state.refreshRoster()
    }
    DisposableEffect(state) {
        onDispose {
            fixture.releaseReceipts()
            state.clear()
        }
    }
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(fixture) {
        while (isActive) {
            delay(200L)
            tick++
        }
    }
    val stats = remember(tick) { fixture.stats() }
    val target = state.target
    val room = target
    fun backToList() {
        if (state.target == null) return
        state.close()
        state.rosterForeground(true, true)
    }
    BackHandler(enabled = target != null) { backToList() }

    val actors = state.currentActors
    val owner = state.currentOwner
    val cloud = actors.map { actor ->
        CloudPartner(
            actor = actor,
            unread = state.unread(actor),
            preview = state.preview(actor),
            confirmedMainReadAt = state.confirmedMainReadAt(actor),
            optimisticMainReadAt = state.optimisticMainReadAt(actor)
        )
    }
    val mergedLocal = if (actors.isEmpty()) emptyMap() else local
    val rows = remember(cloud, mergedLocal, owner) {
        buildBuddyRoster(cloud, mergedLocal, emptyList(), account = owner, cloudAccount = SAMPLE_OWNER)
    }
    val dotLit = rows.any { it.unread }
    val status = when {
        target != null -> when {
            state.error != null -> "聊天出错"
            !state.ready -> "聊天加载中"
            state.historyBusy -> "聊天同步中"
            else -> "聊天已显示最新消息"
        }
        state.rosterError != null -> "名单出错"
        state.rosterLoading -> "列表刷新中"
        dotLit -> "列表 · 未读亮"
        else -> "列表 · 未读灭"
    }

    val uriHandler = remember {
        object : UriHandler {
            override fun openUri(uri: String) = Unit
        }
    }
    CompositionLocalProvider(LocalUriHandler provides uriHandler) {
        Column(Modifier.fillMaxSize()) {
            Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "伙伴已读离线回归",
                            Modifier.weight(1f),
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            status,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1
                        )
                    }
                    Text(
                        "合成请求 ${stats.requests} · 未匹配 ${stats.unmatched} · " +
                            "读回执 ${stats.readFinished}/${stats.readCalls} · " +
                            "最新 seq ${stats.latestSeq} · " +
                            (if (stats.pending) "回执等待中" else "空闲") +
                            (stats.readSeq?.let { " · 已确认 seq $it" }.orEmpty()),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(
                            onClick = {
                                fixture.setDelay(!fixture.delayEnabled)
                                tick++
                            },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp)
                        ) {
                            Text(
                                if (fixture.delayEnabled) "延迟回执：开" else "延迟回执：关",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        TextButton(
                            onClick = {
                                fixture.releaseReceipts()
                                tick++
                            },
                            enabled = stats.pending,
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp)
                        ) { Text("放行回执", maxLines = 1) }
                        TextButton(
                            onClick = {
                                fixture.releaseReceipts()
                                onReset()
                            },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp)
                        ) { Text("重置", maxLines = 1) }
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(
                            onClick = {
                                fixture.markStaleRefresh()
                                state.rosterForeground(true, true)
                                state.refreshRoster()
                                tick++
                            },
                            enabled = target == null && !state.rosterLoading,
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp)
                        ) { Text("旧快照刷新", maxLines = 1) }
                        TextButton(
                            onClick = {
                                fixture.addIncoming()
                                if (state.target == null) {
                                    state.rosterForeground(true, true)
                                    state.refreshRoster()
                                } else {
                                    state.refresh()
                                }
                                tick++
                            },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp)
                        ) { Text("新消息 +1", maxLines = 1) }
                    }
                    state.rosterError?.let { message ->
                        Text(
                            "名单错误：$message",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    state.error?.let { message ->
                        if (target != null) Text(
                            "聊天错误：$message",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
            if (room != null) {
                Box(Modifier.fillMaxWidth().weight(1f)) {
                    key(room.key) {
                        SampleBuddyModelProvider { RoomTimeline(state, "", ::backToList) }
                    }
                }
            } else {
                Column(
                    Modifier.fillMaxWidth().weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    Text(
                        "点击小安进入实际聊天；等最新消息显示后点返回或系统返回。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(8.dp))
                    rows.forEachIndexed { index, row ->
                        RosterRow(
                            index = index,
                            size = rows.size,
                            title = row.title,
                            detail = row.detail,
                            group = false,
                            unread = row.unread,
                            avatar = row.avatar
                        ) {
                            row.actor?.let { actor ->
                                state.open(ConversationTarget(actor = actor))
                            }
                        }
                    }
                    if (!state.rosterLoading && rows.isEmpty() && state.rosterError == null) {
                        Text(
                            "暂无合成伙伴",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

/** In-memory fake server. It never calls chain.proceed; unknown routes are rejected offline. */
@Composable
internal fun OfflineCompanionReplies(checked: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    val fixture = remember { ReadReceiptFixture() }
    val state = remember {
        val http = OkHttpClient.Builder().addInterceptor(fixture).build()
        Conversations(scope, ChatApi(http, { SAMPLE_OWNER }) { "offline-fixture" })
    }
    val view = androidx.compose.ui.platform.LocalView.current
    DisposableEffect(state) { onDispose { state.clear() } }
    LaunchedEffect(state) {
        val prefix = "伙伴正在"
        val full = prefix + "逐段回复"
        var frames = 0
        state.companionSource = { _, sink ->
            delay(250)
            sink(listOf(TaskChange("main", false, true, prefix, true)))
            delay(550)
            if (countVisible(view, prefix) == 1) frames++
            sink(listOf(TaskChange("main", false, true, full.removePrefix(prefix), true)))
            delay(550)
            if (countVisible(view, full) == 1) frames++
            fixture.addIncoming(full)
            sink(listOf(TaskChange("main", running = false)))
            awaitCancellation()
        }
        state.open(ConversationTarget(CompanionActor(fixture.peerId, "writer", "小安", "offline-mac")))
        repeat(50) {
            delay(100)
            if (state.live.isEmpty() && state.messages.lastOrNull()?.text == full) {
                repeat(4) { withFrameNanos { } }
                checked("buddy=$frames/2 committed=" + countVisible(view, full) + " unmatched=" + fixture.unmatched.get())
                return@LaunchedEffect
            }
        }
        checked("buddy=$frames/2 committed=timeout")
    }
    SampleBuddyModelProvider { RoomTimeline(state, "", {}) }
}

private class ReadReceiptFixture : Interceptor {
    private fun id(n: Int) = UUID(0L, n.toLong()).toString()
    val selfId = id(1)
    val peerId = id(2)
    private val roomId = id(3)
    private fun sampleTime(seq: Int): String =
        Instant.parse("2026-01-03T09:00:00Z").plusSeconds(seq.toLong()).toString()

    private fun member(who: String, kind: String, name: String) = JSONObject()
        .put("id", who).put("kind", kind).put("name", name)
    private fun message(seq: Int, author: String, kind: String, text: String) = JSONObject()
        .put("id", id(100 + seq))
        .put("seq", seq.toString())
        .put("authorId", author)
        .put("conversationId", roomId)
        .put("revision", 1)
        .put("createdAt", sampleTime(seq))
        .put("author", member(author, kind, if (kind == "bot") "小安" else "我"))
        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text)))

    private val lock = Any()
    private var nextSeq = 2
    private var rows: List<JSONObject> = listOf(
        message(2, peerId, "bot", "伙伴新消息"),
        message(1, selfId, "human", "之前消息")
    )
    private var snapshotIsStale = false
    private var directoryRevision = 1L

    val requests = AtomicInteger()
    val unmatched = AtomicInteger()
    val readCalls = AtomicInteger()
    val readFinished = AtomicInteger()
    @Volatile var delayEnabled = false
        private set
    private val gates = mutableListOf<CountDownLatch>()
    @Volatile private var confirmedReadSeq: String? = null

    fun setDelay(enabled: Boolean) { delayEnabled = enabled }

    fun releaseReceipts() {
        val waiting = synchronized(gates) { gates.toList() }
        waiting.forEach { it.countDown() }
    }

    fun markStaleRefresh() = synchronized(lock) {
        snapshotIsStale = true
        directoryRevision++
    }

    fun addIncoming(text: String? = null) = synchronized(lock) {
        snapshotIsStale = false
        nextSeq++
        rows = listOf(message(nextSeq, peerId, "bot", text ?: "新消息 #$nextSeq")) + rows
        directoryRevision++
    }

    fun stats(): ReadReceiptStats = synchronized(lock) {
        ReadReceiptStats(
            requests = requests.get(),
            unmatched = unmatched.get(),
            readCalls = readCalls.get(),
            readFinished = readFinished.get(),
            pending = synchronized(gates) { gates.isNotEmpty() },
            latestSeq = rows.firstOrNull()?.optString("seq").orEmpty(),
            readSeq = confirmedReadSeq
        )
    }

    private fun response(request: okhttp3.Request, payload: Any, code: Int = 200): Response =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
            .code(code).message(if (code == 200) "offline" else "offline-rejected")
            .body(payload.toString().toResponseBody()).build()

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        requests.incrementAndGet()
        val path = request.url.encodedPath
        val method = request.method
        val body = request.body?.let { data ->
            JSONObject(Buffer().apply { data.writeTo(this) }.readUtf8())
        }
        val currentRows: List<JSONObject>
        val currentRevision: Long
        val staleSnapshot: Boolean
        synchronized(lock) {
            currentRows = rows
            currentRevision = directoryRevision
            staleSnapshot = snapshotIsStale
        }
        val snapshotRows = if (staleSnapshot) {
            listOf(
                message(2, peerId, "bot", "旧快照"),
                message(1, selfId, "human", "之前消息")
            )
        } else currentRows
        val reply: Any? = when {
            method == "GET" && path == "/v1/me" ->
                JSONObject().put("actor", member(selfId, "human", "我"))
            method == "GET" && path == "/v1/actors" -> JSONArray().put(
                JSONObject().put("id", peerId).put("kind", "bot")
                    .put("externalId", "writer").put("name", "小安")
                    .put("homeDeviceId", "offline-mac").put("avatar", "🐱")
            )
            method == "POST" && path == "/v1/conversations" ->
                JSONObject().put("id", roomId)
            method == "GET" && path == "/v1/conversations" -> JSONArray().put(
                JSONObject().put("id", roomId).put("kind", "direct").put("state", "joined")
                    .put("updated_at", sampleTime(currentRows.firstOrNull()?.optString("seq")?.toIntOrNull() ?: 1))
                    .put("head", currentRows.firstOrNull()?.optString("seq") ?: "1")
                    .put("revision", currentRevision)
            )
            method == "GET" && path == "/v1/preferences" -> JSONArray()
            method == "GET" && path == "/v1/conversations/$roomId/snapshot" ->
                JSONObject()
                    .put("reads", JSONArray().put(JSONObject()
                        .put("thread_key", "main").put("read_seq", "1")))
                    .put("room", JSONObject().put("id", roomId).put("kind", "direct"))
                    .put("members", JSONArray()
                        .put(JSONObject().put("id", selfId).put("kind", "human").put("state", "joined"))
                        .put(JSONObject().put("id", peerId).put("kind", "bot").put("state", "joined")
                            .put("ownerActorId", selfId)))
                    .put("messages", JSONArray(snapshotRows))
            method == "GET" && path == "/v1/conversations/$roomId/messages" -> {
                val limit = request.url.queryParameter("limit")?.toIntOrNull() ?: 100
                val before = request.url.queryParameter("before")?.toBigIntegerOrNull()
                JSONArray(currentRows.filter { row ->
                    before == null || row.optString("seq").toBigInteger() < before
                }.take(limit))
            }
            method == "POST" && path == "/v1/conversations/$roomId/read" -> {
                readCalls.incrementAndGet()
                if (delayEnabled) {
                    val latch = CountDownLatch(1)
                    synchronized(gates) { gates += latch }
                    try {
                        latch.await(8, TimeUnit.SECONDS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    } finally {
                        synchronized(gates) { gates -= latch }
                    }
                }
                val seq = body?.optString("readSeq")?.takeIf { it.isNotBlank() } ?: "1"
                confirmedReadSeq = seq
                readFinished.incrementAndGet()
                JSONObject().put("conversationId", roomId).put("readSeq", seq)
            }
            else -> null
        }
        if (reply != null) return response(request, reply)
        unmatched.incrementAndGet()
        throw IOException("offline readReceipt rejected unmatched $method ${request.url.encodedPath}")
    }
}
