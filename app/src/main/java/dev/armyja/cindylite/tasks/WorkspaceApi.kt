package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.uiLanguageTag
import dev.armyja.cindylite.net.LinkError
import dev.armyja.cindylite.net.LoginRequired
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

private const val DELEGATION_CACHE_NANOS = 60_000_000_000L
private const val DELEGATION_BUDGET_MS = 1_800L
private const val DELEGATION_BATCH = 12
private const val ALERT_READ_MS = 2_500L
private const val ALERT_BUDGET_MS = 6_000L
private const val ALERT_PARALLELISM = 4

data class Buddy(
    val id: String,
    val name: String,
    val detail: String,
    val sessionId: String? = null,
    val avatar: String? = null,
    val preview: String = "",
    val unread: BuddyUnread = BuddyUnread(),
    val referenceable: Boolean = true,
    val messageAt: Long? = null
)
data class Attention(val taskId: String, val text: String, val kind: String, val completionToken: String? = null)
internal data class TaskAlerts(
    val items: List<Attention>,
    val extraTasks: List<Task>,
    val incomplete: Boolean,
    val unreadRuns: Map<String, UnreadRuns> = emptyMap(),
    val runsAuthoritative: Boolean = true
)

/** Read-only views of the selected desktop. Limit reads to its public, mobile-visible roster. */
class WorkspaceApi(private val rpc: TaskRpc) {
    private data class Conversation(val bot: String, val session: String)
    private data class Delegations(val checkedAt: Long, val children: Set<String>)
    private val recent = ConcurrentHashMap<Conversation, Delegations>()
    private val slots = Semaphore(4)

    suspend fun buddies(): List<Buddy> = roster().distinctBy { it.id }

    /** Resolve only a unique main conversation from this host, never a followed task. */
    internal suspend fun companionSession(botId: String): String? {
        val rows = roster()
        val id = rows.singleOrNull { it.id == botId }?.sessionId?.takeIf { it.isNotBlank() } ?: return null
        return id.takeIf { rows.count { it.sessionId == id } == 1 }
    }

    private suspend fun roster(): List<Buddy> {
        val request = JSONObject().put("collectionId", "teammates").put("client", buddyClient()).put("limit", 200)
        val reply = rpc.invoke("maker:remote-resources:list", JSONArray().put(request)) as? JSONObject
        val items = reply?.takeIf { it.string("collectionId") == "teammates" }?.optJSONArray("items")
            ?: throw IOException(tr(R.string.task_buddy_list_failed))
        return items.objects().mapNotNull { item ->
            val ref = item.optJSONObject("ref") ?: return@mapNotNull null
            if (ref.string("collectionId") != "teammates" || ref.string("kind") != "bot") return@mapNotNull null
            val id = ref.string("id") ?: return@mapNotNull null
            val display = item.optJSONObject("display") ?: return@mapNotNull null
            val name = display.localized("title") ?: return@mapNotNull null
            // A following link points to a task watched by the buddy, not its conversation.
            val conversation = item.optJSONArray("links")?.objects()
                ?.filter { it.string("rel") == "conversation" }
                ?.mapNotNull { it.optJSONObject("target") }
                ?.singleOrNull { it.string("kind") == "session" }?.string("sessionId")
            val activity = display.optJSONObject("teammateActivity")
            val status = when {
                activity?.optBoolean("hasPendingChoice") == true -> tr(R.string.task_buddy_choice)
                else -> when (activity?.string("phase")) {
                    "needs-interaction" -> tr(R.string.task_buddy_reply)
                    "running" -> tr(R.string.task_buddy_running)
                    "error" -> tr(R.string.task_buddy_attention)
                    else -> display.optJSONObject("status")?.localized("label")
                }
            }
            val description = display.localized("subtitle")
            // This directory also lists paused and retiring teammates. The host exposes status
            // through a stable tone, while the label can be in any language. Older peers omit it.
            val tone = display.optJSONObject("status")?.string("tone")
            val referenceable = item.opt("enabled") != false && display.opt("enabled") != false &&
                (tone == null || tone == "positive" || tone == "warning")
            val preview = previewLine(display.localized("preview").orEmpty())
            val unread = display.buddyUnread()
            // timestamp may also reflect editing the session. lastReplyAt belongs to this
            // preview only when the last message was the reply, not a later user message.
            val time = display.millis("lastMessageAt") ?: unread.lastReplyAt.takeIf {
                activity?.string("phase") == "completed" || display.millis("timestamp") == it
            }
            Buddy(id, name.take(120), listOfNotNull(status, description).distinct().joinToString(" · ").take(200),
                conversation, display.avatarValue(), preview, unread, referenceable && name.length <= 120,
                time?.takeIf { it in 1..253402300799999L && preview.isNotBlank() })
        }.toList()
    }

    /** Optional second pass after publishing the task list. Only explicit relationships count. */
    suspend fun attribute(tasks: List<Task>, buddies: List<Buddy>): List<Task> {
        currentCoroutineContext().ensureActive()
        if (tasks.isEmpty() || buddies.isEmpty()) return tasks
        val roster = buddies.filter { it.id.isNotBlank() }.associateBy { it.id }
        val unknown = tasks.filter { it.buddyId == null }.mapTo(mutableSetOf()) { it.id }
        val owners = mutableMapOf<String, String?>()
        if (unknown.isNotEmpty()) {
            val targets = roster.values.mapNotNull { buddy ->
                buddy.sessionId?.takeIf { it.isNotBlank() }?.let { Conversation(buddy.id, it) }
            }
            refreshDelegations(targets, unknown)
            for (target in targets) {
                for (id in recent[target]?.children.orEmpty()) {
                    // Disagreeing histories should not attribute the same child to either bot.
                    owners[id] = if (id in owners) null else target.bot
                }
            }
        }
        return tasks.map { task ->
            val id = task.buddyId ?: owners[task.id] ?: return@map task
            val buddy = roster[id] ?: return@map task
            task.copy(buddyId = id, buddyName = buddy.name, avatar = buddy.avatar ?: task.avatar)
        }
    }

    private suspend fun refreshDelegations(targets: List<Conversation>, unknown: Set<String>) {
        // Scope to this connection and its visible roster. Keep only listed child IDs,
        // never objectives, artifacts, permission snapshots or the full history.
        val now = System.nanoTime()
        recent.keys.retainAll(targets.toSet())
        val cached = recent.toMap()
        val batch = targets.filter { target ->
            val previous = cached[target]?.checkedAt
            previous == null || now - previous >= DELEGATION_CACHE_NANOS
        }.sortedBy { cached[it]?.checkedAt ?: Long.MIN_VALUE }.take(DELEGATION_BATCH)
        coroutineScope {
            batch.map { target ->
                async {
                    // Include the queue wait so a slow roster cannot multiply the deadline.
                    val children = withTimeoutOrNull(DELEGATION_BUDGET_MS) {
                        slots.withPermit { delegatedChildren(target, unknown) }
                    }
                    currentCoroutineContext().ensureActive()
                    recent[target] = Delegations(now, children.orEmpty())
                }
            }.awaitAll()
        }
    }

    private suspend fun delegatedChildren(target: Conversation, unknown: Set<String>): Set<String> {
        val reply = try {
            rpc.invoke("maker:bot-delegations:list", JSONArray().put(target.session)) as? JSONObject
        } catch (e: CancellationException) {
            throw e
        } catch (e: LoginRequired) {
            throw e
        } catch (e: LinkError) {
            if (e.code in setOf("ACCESS_REVOKED", "DEVICE_REVOKED", "REMOTE_DISABLED")) throw e
            null
        } catch (_: Exception) {
            null
        }
        val rows = reply?.takeIf { it.opt("ok") == true }?.optJSONArray("delegations") ?: return emptySet()
        return rows.objects().filter { it.string("requestingBotId") == target.bot }
            .mapNotNull { it.string("childSessionId") }.filter { it in unknown }.toSet()
    }

    /** Fetch the compact schedule index in parallel with activity. Older desktops may
     * not expose it. Never fan out to individual schedules, tasks or message histories. */
    internal suspend fun boardAlerts(
        tasks: List<Task>, people: List<Buddy>, previous: BoardSnapshot?
    ): TaskAlerts = coroutineScope {
        val runs = async {
            try {
                // Bound only the IPC/network call by ALERT_READ_MS so thread-pool scheduling
                // on Dispatchers.Default cannot race the RPC timeout (or runTest virtual time).
                val rows = withTimeoutOrNull(ALERT_READ_MS) { rpc.readUnreadRunsJson() } ?: return@async null
                currentCoroutineContext().ensureActive()
                withContext(Dispatchers.Default) { unreadScheduleRuns(rows) }
            } catch (error: Exception) {
                checkAlertFailure(error)
                null
            }
        }
        val active = taskAlerts(tasks, people)
        val visible = (tasks + active.extraTasks).mapTo(hashSetOf()) { it.id }
        visible.removeAll(people.mapNotNull { it.sessionId }.toSet())
        val freshRuns = runs.await()
        val fallback = previous?.attention.orEmpty().filter { it.taskId in visible }
        active.copy(
            items = if (active.incomplete && active.items.isEmpty()) fallback else active.items,
            unreadRuns = (freshRuns ?: previous?.unreadRuns.orEmpty()).filterKeys { it in visible },
            runsAuthoritative = freshRuns != null
        )
    }

    /** Activity spans every session. It can update a known task, but does not establish
     * that an unlisted conversation is a task. Only check actionable off-page entries. */
    internal suspend fun taskAlerts(tasks: List<Task>, people: List<Buddy>): TaskAlerts {
        currentCoroutineContext().ensureActive()
        val ids = tasks.mapTo(hashSetOf()) { it.id }
        val rooms = people.mapNotNullTo(hashSetOf()) { it.sessionId }
        val waiting = tasks.filter { it.needsInput }.mapTo(hashSetOf()) { it.id }
        val alerts = try {
            val snapshot = withTimeoutOrNull(ALERT_READ_MS) { pending() }
                ?: return TaskAlerts(emptyList(), emptyList(), incomplete = true)
            snapshot.filterNot { it.taskId in rooms || it.kind == "completed" && it.taskId in waiting }
        } catch (error: Exception) {
            checkAlertFailure(error)
            return TaskAlerts(emptyList(), emptyList(), incomplete = true)
        }
        val unlisted = alerts.filter { it.kind != "completed" && it.taskId !in ids }
        if (unlisted.isEmpty()) return TaskAlerts(alerts.filter { it.taskId in ids }, emptyList(), false)
        val api = TaskApi(rpc)
        val next = AtomicInteger()
        val checked = AtomicInteger()
        val verified = ConcurrentHashMap<String, Task>()
        // Start each timeout when the read actually begins. A separate overall deadline
        // keeps one desktop from blocking the others, retaining every completed lookup.
        withTimeoutOrNull(ALERT_BUDGET_MS) {
            List(minOf(ALERT_PARALLELISM, unlisted.size)) {
                async {
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val item = unlisted.getOrNull(next.getAndIncrement()) ?: break
                        try {
                            withTimeoutOrNull(ALERT_READ_MS) {
                                val task = api.visibleTask(item.taskId)
                                currentCoroutineContext().ensureActive()
                                if (task != null) verified[item.taskId] = task
                                checked.incrementAndGet()
                            }
                        } catch (error: Exception) {
                            checkAlertFailure(error)
                        }
                    }
                }
            }.awaitAll()
        }
        currentCoroutineContext().ensureActive()
        val extra = unlisted.mapNotNull { verified[it.taskId] }
        val items = alerts.filter { it.taskId in ids || verified.containsKey(it.taskId) }
        return TaskAlerts(items, extra, incomplete = checked.get() != unlisted.size)
    }

    private suspend fun checkAlertFailure(error: Exception) {
        currentCoroutineContext().ensureActive()
        if (error is CancellationException || error is LoginRequired ||
            error is LinkError && error.code in setOf("ACCESS_REVOKED", "DEVICE_REVOKED", "REMOTE_DISABLED")) throw error
    }

    /** One activity snapshot covers all active sessions, including tasks outside the first page. */
    suspend fun pending(): List<Attention> {
        val options = JSONObject().put("summary", true).put("snapshotVersion", 2)
        val result = rpc.invoke("maker:list-active", JSONArray().put(options))
        val rows = result as? JSONArray ?: (result as? JSONObject)
            ?.takeIf { it.string("format") == "active-sessions-v2" }?.optJSONArray("sessions")
            ?: throw IOException(tr(R.string.task_status_unavailable))
        val alerts = rows.objects().mapNotNull { row ->
            val id = row.string("sessionId") ?: return@mapNotNull null
            val phase = row.string("activityPhase") ?: return@mapNotNull null
            if (phase != "needs-interaction" && !row.optBoolean("activityAttention")) return@mapNotNull null
            val text = when (phase) {
                "needs-interaction" -> tr(R.string.task_alert_interaction)
                "error" -> tr(R.string.task_alert_error)
                "completed" -> tr(R.string.task_alert_result)
                else -> return@mapNotNull null
            }
            Attention(id, row.string("activityCurrentActionSummary")?.take(120) ?: text, phase,
                if (phase == "completed") row.taskCompletionToken() else null)
        }.toList()
        val actionable = alerts.filter { it.kind != "completed" }.mapTo(hashSetOf()) { it.taskId }
        return alerts.filterNot { it.kind == "completed" && it.taskId in actionable }
            .sortedBy { it.kind != "needs-interaction" }.distinctBy { it.taskId }
    }

    private fun JSONObject.localized(key: String): String? {
        string(key)?.let { return it }
        val value = optJSONObject(key) ?: return null
        return value.optJSONObject("translations")?.string(uiLanguageTag()) ?: value.string("fallback")
    }
}
