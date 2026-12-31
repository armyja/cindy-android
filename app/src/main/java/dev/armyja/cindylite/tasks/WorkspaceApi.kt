package dev.armyja.cindylite.tasks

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
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

private const val DELEGATION_CACHE_NANOS = 60_000_000_000L
private const val DELEGATION_BUDGET_MS = 1_800L
private const val DELEGATION_BATCH = 12

data class Buddy(
    val id: String,
    val name: String,
    val detail: String,
    val sessionId: String? = null,
    val avatar: String? = null
)
data class Attention(val taskId: String, val text: String, val kind: String)

/** Read-only views of the selected desktop. Limit reads to its public, mobile-visible roster. */
class WorkspaceApi(private val rpc: TaskRpc) {
    private data class Conversation(val bot: String, val session: String)
    private data class Delegations(val checkedAt: Long, val children: Set<String>)
    private val recent = ConcurrentHashMap<Conversation, Delegations>()
    private val slots = Semaphore(4)

    suspend fun buddies(): List<Buddy> {
        val client = JSONObject().put("protocolVersion", 1).put("locale", "zh-CN")
            .put("primitives", JSONArray(listOf("status", "session-link")))
        val request = JSONObject().put("collectionId", "teammates").put("client", client).put("limit", 200)
        val reply = rpc.invoke("maker:remote-resources:list", JSONArray().put(request)) as? JSONObject
        val items = reply?.takeIf { it.string("collectionId") == "teammates" }?.optJSONArray("items")
            ?: throw IOException("无法读取电脑上的伙伴列表")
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
                ?.firstOrNull { it.string("kind") == "session" }?.string("sessionId")
            val activity = display.optJSONObject("teammateActivity")
            val status = when {
                activity?.optBoolean("hasPendingChoice") == true -> "等待选择"
                else -> when (activity?.string("phase")) {
                    "needs-interaction" -> "等待回复"
                    "running" -> "进行中"
                    "error" -> "需要关注"
                    else -> display.optJSONObject("status")?.localized("label")
                }
            }
            val description = display.localized("subtitle") ?: display.localized("preview")
            Buddy(id, name.take(120), listOfNotNull(status, description).distinct().joinToString(" · ").take(200),
                conversation, display.avatarValue())
        }.distinctBy { it.id }.toList()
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

    /** One activity snapshot covers all active sessions, including tasks outside the first page. */
    suspend fun pending(): List<Attention> {
        val options = JSONObject().put("summary", true).put("snapshotVersion", 2)
        val result = rpc.invoke("maker:list-active", JSONArray().put(options))
        val rows = result as? JSONArray ?: (result as? JSONObject)
            ?.takeIf { it.string("format") == "active-sessions-v2" }?.optJSONArray("sessions")
            ?: throw IOException("无法读取电脑上的任务状态")
        return rows.objects().mapNotNull { row ->
            val id = row.string("sessionId") ?: return@mapNotNull null
            val phase = row.string("activityPhase") ?: return@mapNotNull null
            if (phase != "needs-interaction" && !row.optBoolean("activityAttention")) return@mapNotNull null
            val text = when (phase) {
                "needs-interaction" -> "等待回复或确认"
                "error" -> "任务执行出错"
                "completed" -> "有新的任务结果"
                else -> return@mapNotNull null
            }
            Attention(id, row.string("activityCurrentActionSummary")?.take(120) ?: text, phase)
        }.distinctBy { it.taskId }.sortedBy { it.kind != "needs-interaction" }.toList()
    }

    private fun JSONObject.localized(key: String): String? {
        string(key)?.let { return it }
        val value = optJSONObject(key) ?: return null
        return value.optJSONObject("translations")?.string("zh-CN") ?: value.string("fallback")
    }
}
