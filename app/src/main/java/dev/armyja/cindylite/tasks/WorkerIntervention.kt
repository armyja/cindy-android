package dev.armyja.cindylite.tasks

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.armyja.cindylite.QueueState
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.UUID

internal const val WORKER_INPUT_MAX_CHARS = 16_000

private class WorkerInputBlocked(val reason: String) : IOException(reason)

/** Only the upload protocol sees the verified peer. Session RPCs stay on the Worker allowlist. */
internal class WorkerUpload(
    private val peer: TaskRpc,
    private val files: List<TaskAttachment>,
    private val checkTarget: suspend (beforeEnqueue: Boolean) -> Unit
) {
    init {
        require(files.isNotEmpty())
        validateAttachments(files)
    }

    suspend fun enqueue(item: JSONObject, submit: suspend () -> Any?) =
        peer.enqueueAttachments(files, item, checkTarget, submit)
}

private val workerBindingChannels = setOf(
    "local-db:sessions:get",
    "maker:input:get-projection",
    "maker:input:enqueue",
    "maker:input:stop",
    "maker:input:steer",
    "maker:input:remove",
    "maker:input:set-hold",
    "maker:input:move",
    "maker:input:resume",
    "maker:input:set-edit-lock",
    "maker:input:update-text"
)

internal fun WorkerTarget.executionSessionId(): String? = when (this) {
    is WorkerTarget.Local -> sessionId.takeIf { it.isNotBlank() }
    is WorkerTarget.Remote -> remoteSessionId.takeIf { it.isNotBlank() }
    is WorkerTarget.Unavailable -> null
}

/** Drafts are memory-only and scoped by account, Lead host, member and execution target. */
internal fun workerInputDraftKey(
    owner: String,
    leadDeviceId: String,
    leadSessionId: String,
    workerId: String,
    workerSessionId: String,
    target: WorkerTarget
): String = listOf(owner, leadDeviceId, leadSessionId, workerId, workerSessionId, when (target) {
    is WorkerTarget.Local -> "local:${target.sessionId}"
    is WorkerTarget.Remote -> "remote:${target.deviceId}:${target.remoteSessionId}"
    is WorkerTarget.Unavailable -> "unavailable:${target.reason}"
}).joinToString("\u0000")

internal class WorkerDraftStore(private val limit: Int = 32) {
    private data class Stored(val text: String, val references: List<BuddyReference>)
    private val entries = LinkedHashMap<String, Stored>(16, .75f, true)

    fun read(key: String): String = entries[key]?.text.orEmpty()
    fun references(key: String) = entries[key]?.references.orEmpty()

    fun write(key: String, value: String, references: List<BuddyReference> = emptyList()) {
        if (key.isBlank()) return
        if (value.isBlank()) {
            entries.remove(key)
            return
        }
        entries[key] = Stored(value, references.toList())
        while (entries.size > limit) entries.remove(entries.keys.first())
    }

    fun clear() = entries.clear()
}

/** A draft is kept per member/target while the Lead connection stays the same. */
private data class WorkerInputSelection(
    val token: Long,
    val leadSessionId: String,
    val workerId: String,
    val workerSessionId: String,
    val target: WorkerTarget,
    val draftKey: String
) {
    fun matches(preview: WorkerPreview): Boolean =
        token == preview.token && leadSessionId == preview.leadSessionId &&
            workerId == preview.worker.id && workerSessionId == preview.worker.sessionId &&
            target == preview.target
}

private data class ActiveWorkerInput(
    val bindingId: Long,
    val token: Long,
    val owner: String,
    val leadSessionId: String,
    val leadDeviceId: String,
    val worker: WorkerMember,
    val target: WorkerTarget,
    val targetSessionId: String,
    val leadRpc: TaskRpc,
    val targetRpc: TaskRpc,
    val draftKey: String,
    val guard: () -> String?
) {
    fun accepts(preview: WorkerPreview): Boolean =
        token == preview.token && leadSessionId == preview.leadSessionId &&
            worker.id == preview.worker.id && worker.sessionId == preview.worker.sessionId &&
            target == preview.target &&
            targetSessionId == target.executionSessionId()
}

/**
 * Human intervention in a verified Worker's own conversation. It never calls Lead dispatch,
 * never shares Lead draft/queue state, and re-verifies the member and target before every write.
 */
internal class WorkerInterventionEngine(
    private val scope: CoroutineScope,
    private val fileTransferAllowed: () -> Boolean = { false },
    private val queueFactory: (TaskRpc) -> TaskQueue = { TaskQueue(it) },
    private val workerApiFactory: (TaskRpc) -> WorkerApi = { WorkerApi(it) },
    private val taskApiFactory: (TaskRpc) -> TaskApi = { TaskApi(it) },
    private val describe: (Exception) -> String = { error ->
        (error as? WorkerIssue)?.message ?: error.message?.take(180)?.takeIf { it.isNotBlank() }
            ?: tr(R.string.worker_input_failed)
    }
) {
    private val drafts = WorkerDraftStore()

    var references by mutableStateOf(emptyList<BuddyReference>())
        private set
    var draft by mutableStateOf("")
        private set
    var files by mutableStateOf<List<TaskAttachment>>(emptyList())
        private set
    var queue by mutableStateOf<QueueSnapshot?>(null)
        private set
    var issue by mutableStateOf<String?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var ready by mutableStateOf(false)
        private set

    private var selection: WorkerInputSelection? = null
    private var active: ActiveWorkerInput? = null
    private var bindingId = 0L
    private var queueState: QueueState? = null
    private var actionJob: Job? = null
    private val checkContext = scope.coroutineContext.minusKey(Job)

    /** Select the visible member and restore only its own draft; closes the old binding/queue. */
    fun selectPreview(preview: WorkerPreview, draftKey: String) {
        val oldKey = selection?.draftKey
        closeActiveState()
        selection = WorkerInputSelection(
            token = preview.token,
            leadSessionId = preview.leadSessionId,
            workerId = preview.worker.id,
            workerSessionId = preview.worker.sessionId,
            target = preview.target,
            draftKey = draftKey
        )
        if (oldKey != draftKey) {
            draft = drafts.read(draftKey)
            references = drafts.references(draftKey)
            files = emptyList()
        }
        issue = null
    }

    /** Bind the target RPC only after WorkerApi verified the member and its real session. */
    fun bind(
        preview: WorkerPreview,
        draftKey: String,
        owner: String,
        leadDeviceId: String,
        leadRpc: TaskRpc,
        targetRpc: TaskRpc,
        guard: () -> String?
    ) {
        if (selection?.matches(preview) != true || selection?.draftKey != draftKey) {
            selectPreview(preview, draftKey)
        }
        closeActiveState()
        issue = null
        if (selection?.matches(preview) != true || selection?.draftKey != draftKey) return
        val targetSession = preview.target.executionSessionId() ?: return
        if (preview.worker.target != preview.target || owner.isBlank() || leadDeviceId.isBlank() ||
            preview.leadSessionId.isBlank() || draftKey.isBlank()) return
        val id = ++bindingId
        val binding = ActiveWorkerInput(
            bindingId = id,
            token = preview.token,
            owner = owner,
            leadSessionId = preview.leadSessionId,
            leadDeviceId = leadDeviceId,
            worker = preview.worker,
            target = preview.target,
            targetSessionId = targetSession,
            leadRpc = leadRpc,
            targetRpc = targetRpc,
            draftKey = draftKey,
            guard = guard
        )
        active = binding
        ready = true
        val scoped = scopedRpc(binding, id, preview)
        var created: QueueState? = null
        val state = QueueState(scope, targetSession, queueFactory(scoped)) { snapshot ->
            if (active === binding && queueState === created) queue = snapshot
        }
        created = state
        queueState = state
        state.refresh()
    }

    /** Backgrounding or a temporary link drop cancels work but keeps the member's draft. */
    fun suspendActive() {
        closeActiveState()
        issue = null
    }

    /** Closing the preview preserves the saved draft unless the account/host scope changed. */
    fun closePreview(clearDrafts: Boolean = false) {
        closeActiveState()
        selection = null
        draft = ""
        references = emptyList()
        files = emptyList()
        issue = null
        if (clearDrafts) drafts.clear()
    }

    private fun closeActiveState() {
        actionJob?.cancel()
        actionJob = null
        queueState?.close()
        queueState = null
        active = null
        queue = null
        ready = false
        busy = false
        bindingId++
    }

    suspend fun mentionBuddies(preview: WorkerPreview): List<Buddy> {
        val binding = active ?: throw WorkerIssue(R.string.worker_changed)
        if (!binding.accepts(preview) || binding.guard() != null) throw WorkerIssue(R.string.worker_changed)
        val roster = WorkspaceApi(binding.targetRpc).buddies()
        currentCoroutineContext().ensureActive()
        if (!current(binding, binding.bindingId, preview)) throw WorkerIssue(R.string.worker_changed)
        return roster
    }

    fun updateDraft(preview: WorkerPreview, value: String, tags: List<BuddyReference> = emptyList()) {
        val selected = selection ?: return
        if (!selected.matches(preview)) return
        val bounded = value.take(WORKER_INPUT_MAX_CHARS)
        draft = bounded
        references = tags.filter { it.end <= bounded.length }
        drafts.write(selected.draftKey, bounded, references)
        if (issue != null) issue = null
    }

    fun addFiles(preview: WorkerPreview, incoming: List<TaskAttachment>): AttachmentBatch<TaskAttachment> {
        if (busy || selection?.matches(preview) != true || !fileTransferAllowed() || incoming.isEmpty()) {
            return AttachmentBatch(emptyList())
        }
        val batch = fitAttachmentBatch(files, incoming)
        if (batch.accepted.isNotEmpty()) files = files + batch.accepted
        issue = batch.error
        return batch
    }

    fun addFile(preview: WorkerPreview, file: TaskAttachment) {
        addFiles(preview, listOf(file))
    }

    fun removeFile(preview: WorkerPreview, file: TaskAttachment) {
        if (busy || selection?.matches(preview) != true) return
        val index = files.indexOfFirst { it === file }
        if (index >= 0) {
            files = files.filterIndexed { i, _ -> i != index }
            issue = null
        }
    }

    fun pushed(preview: WorkerPreview, payload: Any?) {
        val binding = active ?: return
        if (!binding.accepts(preview) || binding.guard() != null) return
        queueState?.pushed(payload)
    }

    fun send(preview: WorkerPreview, onAccepted: () -> Unit = {}) {
        if (busy) return
        val binding = active ?: return reject(preview, R.string.worker_input_stale)
        if (!binding.accepts(preview)) return reject(preview, R.string.worker_input_changed)
        binding.guard()?.let { issue = it; return }
        val text = draft.trim()
        val pendingFiles = files
        if (pendingFiles.isNotEmpty() && !fileTransferAllowed()) {
            issue = tr(R.string.chat_files_unsupported)
            return
        }
        if (text.isEmpty() && pendingFiles.isEmpty()) {
            issue = tr(R.string.worker_input_empty)
            return
        }
        val sentDraft = draft
        val sentRefs = references
        val id = binding.bindingId
        val state = queueState
        val at = state?.epoch
        val scoped = scopedRpc(binding, id, preview)
        busy = true
        issue = null
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val prompt = binding.targetRpc.buddyPrompt(sentDraft, sentRefs)
                if (!current(binding, id, preview)) return@launch
                val verified = workerApiFactory(binding.leadRpc).verify(
                    binding.leadSessionId, binding.leadDeviceId, binding.worker, scoped
                )
                if (!current(binding, id, preview)) return@launch
                val targetSession = verified.member.target.executionSessionId() ?: throw WorkerIssue(
                    R.string.worker_unavailable_remote_session
                )
                if (targetSession != binding.targetSessionId || verified.member.target != binding.target ||
                    verified.member.id != binding.worker.id || verified.member.sessionId != binding.worker.sessionId
                ) throw WorkerIssue(R.string.worker_changed)
                binding.guard()?.let { blocked ->
                    if (active === binding && binding.bindingId == id) issue = blocked
                    return@launch
                }
                val upload = if (pendingFiles.isEmpty()) null else WorkerUpload(binding.targetRpc, pendingFiles) { submit ->
                    withContext(checkContext) {
                        if (!fileTransferAllowed() || !current(binding, id, preview)) throw WorkerIssue(R.string.worker_changed)
                        if (submit) {
                            val fresh = workerApiFactory(binding.leadRpc).verify(
                                binding.leadSessionId, binding.leadDeviceId, binding.worker, scoped
                            )
                            if (!current(binding, id, preview) || !fileTransferAllowed() ||
                                fresh.member.target != binding.target || fresh.task.id != targetSession ||
                                fresh.task.clearedAt != verified.task.clearedAt || fresh.task.archived ||
                                fresh.task.agent != verified.task.agent || fresh.task.providerId != verified.task.providerId ||
                                fresh.task.model != verified.task.model) throw WorkerIssue(R.string.worker_changed)
                        }
                    }
                }
                taskApiFactory(scoped).sendWorker(
                    expected = verified,
                    sessionId = targetSession,
                    text = prompt.text,
                    references = prompt.references,
                    upload = upload,
                    clientId = UUID.randomUUID().toString(),
                    leadSessionId = binding.leadSessionId,
                    leadDeviceId = binding.leadDeviceId,
                    onQueue = { snapshot ->
                        if (active === binding && binding.bindingId == id && binding.guard() == null &&
                            state != null && state === queueState && at != null
                        ) state.apply(snapshot, at)
                    }
                )
                if (!current(binding, id, preview)) return@launch
                if (draft == sentDraft && references == sentRefs) {
                    draft = ""
                    references = emptyList()
                    drafts.write(binding.draftKey, "")
                }
                if (files === pendingFiles) files = emptyList()
                issue = null
                queueState?.refresh()
                onAccepted()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (active === binding && binding.bindingId == id && binding.accepts(preview)) {
                    issue = (e as? WorkerInputBlocked)?.reason ?: binding.guard() ?: describe(e)
                }
            } finally {
                if (actionJob === currentCoroutineContext()[Job]) {
                    actionJob = null
                    if (active === binding && binding.bindingId == id) busy = false
                }
            }
        }
        actionJob = job
        if (!job.start() && actionJob === job) {
            actionJob = null
            if (active === binding && binding.bindingId == id) busy = false
        }
    }

    fun stop(preview: WorkerPreview, onStopped: () -> Unit = {}) {
        if (busy) return
        val binding = active ?: return reject(preview, R.string.worker_input_stale)
        if (!binding.accepts(preview)) return reject(preview, R.string.worker_input_changed)
        binding.guard()?.let { issue = it; return }
        val id = binding.bindingId
        val scoped = scopedRpc(binding, id, preview)
        busy = true
        issue = null
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val verified = workerApiFactory(binding.leadRpc).verify(
                    binding.leadSessionId, binding.leadDeviceId, binding.worker, scoped
                )
                if (!current(binding, id, preview)) return@launch
                val targetSession = verified.member.target.executionSessionId() ?: throw WorkerIssue(
                    R.string.worker_unavailable_remote_session
                )
                if (targetSession != binding.targetSessionId || verified.member.target != binding.target ||
                    verified.member.id != binding.worker.id || verified.member.sessionId != binding.worker.sessionId
                ) throw WorkerIssue(R.string.worker_changed)
                if (!verified.task.running && verified.member.status != "running") {
                    if (active === binding && binding.bindingId == id) issue = tr(R.string.worker_input_not_running)
                    return@launch
                }
                binding.guard()?.let { blocked ->
                    if (active === binding && binding.bindingId == id) issue = blocked
                    return@launch
                }
                taskApiFactory(scoped).stop(targetSession)
                if (!current(binding, id, preview)) return@launch
                issue = null
                queueState?.refresh()
                onStopped()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (active === binding && binding.bindingId == id && binding.accepts(preview)) {
                    issue = (e as? WorkerInputBlocked)?.reason ?: binding.guard() ?: describe(e)
                }
            } finally {
                if (actionJob === currentCoroutineContext()[Job]) {
                    actionJob = null
                    if (active === binding && binding.bindingId == id) busy = false
                }
            }
        }
        actionJob = job
        if (!job.start() && actionJob === job) {
            actionJob = null
            if (active === binding && binding.bindingId == id) busy = false
        }
    }

    fun steer(preview: WorkerPreview, item: QueuedInput, onAccepted: () -> Unit = {}) {
        queueWrite(
            preview, item,
            allowed = { snapshot -> item.canSteer && (snapshot.running ?: preview.running) == true },
            write = { state, current -> state.api.steer(state.sessionId, current!!); null },
            apply = { state, _, _, _ -> state.refresh(); onAccepted() }
        )
    }

    fun cancel(preview: WorkerPreview, item: QueuedInput) {
        queueWrite(
            preview, item,
            allowed = { item.canCancel },
            write = { state, current -> state.api.cancel(state.sessionId, current!!) },
            apply = { state, at, result, binding ->
                val withdrawal = result as? QueueWithdrawal ?: throw IOException(tr(R.string.lite_cancel_unknown))
                state.apply(withdrawal.snapshot, at)
                if (withdrawal.text.isNotBlank() && active === binding &&
                    selection?.draftKey == binding.draftKey
                ) {
                    val next = listOf(draft, withdrawal.text).filter { it.isNotBlank() }
                        .joinToString("\n").take(WORKER_INPUT_MAX_CHARS)
                    val offset = if (draft.isBlank()) 0 else draft.length + 1
                    references = references + withdrawal.buddyReferences.shifted(offset).filter { it.end <= next.length }
                    draft = next
                    drafts.write(binding.draftKey, next, references)
                }
            }
        )
    }

    fun toggleHold(preview: WorkerPreview, item: QueuedInput) {
        queueWrite(
            preview, item,
            allowed = { item.canToggleHold },
            write = { state, current -> state.api.toggleHold(state.sessionId, current!!) },
            apply = { state, at, result, _ ->
                val snapshot = result as? QueueSnapshot ?: throw IOException(tr(R.string.lite_queue_changed))
                state.apply(snapshot, at)
            }
        )
    }

    fun moveFirst(preview: WorkerPreview, item: QueuedInput) {
        queueWrite(
            preview, item,
            allowed = { item.canMoveFirst },
            write = { state, current -> state.api.moveFirst(state.sessionId, current!!) },
            apply = { state, at, result, _ ->
                val snapshot = result as? QueueSnapshot ?: throw IOException(tr(R.string.lite_queue_changed))
                state.apply(snapshot, at)
            }
        )
    }

    fun resume(preview: WorkerPreview) {
        queueWrite(
            preview, null,
            allowed = { snapshot -> snapshot.paused && snapshot.entries.isNotEmpty() },
            write = { state, _ -> state.api.resume(state.sessionId); null },
            apply = { state, _, _, _ -> state.refresh() }
        )
    }

    suspend fun editQueued(
        preview: WorkerPreview,
        item: QueuedInput,
        replacement: suspend () -> String?
    ): String? {
        val binding = active ?: throw IOException(rejectMessage(preview, R.string.worker_input_stale))
        if (!binding.accepts(preview)) throw IOException(rejectMessage(preview, R.string.worker_input_changed))
        binding.guard()?.let { blocked -> issue = blocked; throw IOException(blocked) }
        if (busy) throw IOException(tr(R.string.lite_queue_busy))
        val state = queueState ?: throw IOException(tr(R.string.worker_input_stale))
        val id = binding.bindingId
        val scoped = scopedRpc(binding, id, preview)
        busy = true
        issue = null
        try {
            val verified = workerApiFactory(binding.leadRpc).verify(
                binding.leadSessionId, binding.leadDeviceId, binding.worker, scoped
            )
            if (!current(binding, id, preview)) throw IOException(tr(R.string.worker_input_stale))
            val targetSession = verified.member.target.executionSessionId() ?: throw WorkerIssue(
                R.string.worker_unavailable_remote_session
            )
            if (targetSession != binding.targetSessionId || verified.member.target != binding.target ||
                verified.member.id != binding.worker.id || verified.member.sessionId != binding.worker.sessionId
            ) throw WorkerIssue(R.string.worker_changed)
            binding.guard()?.let { blocked -> issue = blocked; throw IOException(blocked) }
            val text = state.api.edit(state.sessionId, item) {
                val next = replacement()
                if (next != null && !current(binding, id, preview)) {
                    throw IOException(binding.guard() ?: tr(R.string.worker_input_stale))
                }
                next
            }
            if (current(binding, id, preview)) {
                issue = null
                state.refresh()
            }
            return text
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (active === binding && binding.bindingId == id && binding.accepts(preview)) {
                issue = (e as? WorkerInputBlocked)?.reason ?: binding.guard() ?: describe(e)
            }
            throw e
        } finally {
            if (active === binding && binding.bindingId == id) busy = false
        }
    }

    private fun queueWrite(
        preview: WorkerPreview,
        item: QueuedInput?,
        allowed: (QueueSnapshot) -> Boolean,
        write: suspend (QueueState, QueuedInput?) -> Any?,
        apply: (QueueState, Long, Any?, ActiveWorkerInput) -> Unit
    ) {
        if (busy) return
        val binding = active ?: return reject(preview, R.string.worker_input_stale)
        if (!binding.accepts(preview)) return reject(preview, R.string.worker_input_changed)
        binding.guard()?.let { issue = it; return }
        val state = queueState ?: return reject(preview, R.string.worker_input_stale)
        val snapshot = state.snapshot
        if (item != null && (item.sessionId != binding.targetSessionId ||
                snapshot == null || snapshot.entries.none { it == item })
        ) {
            state.refresh()
            issue = tr(R.string.lite_queue_updated)
            return
        }
        if (snapshot == null || !allowed(snapshot)) {
            issue = tr(R.string.lite_queue_changed)
            return
        }
        val id = binding.bindingId
        val scoped = scopedRpc(binding, id, preview)
        busy = true
        issue = null
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val verified = workerApiFactory(binding.leadRpc).verify(
                    binding.leadSessionId, binding.leadDeviceId, binding.worker, scoped
                )
                if (!current(binding, id, preview)) return@launch
                val targetSession = verified.member.target.executionSessionId() ?: throw WorkerIssue(
                    R.string.worker_unavailable_remote_session
                )
                if (targetSession != binding.targetSessionId || verified.member.target != binding.target ||
                    verified.member.id != binding.worker.id || verified.member.sessionId != binding.worker.sessionId
                ) throw WorkerIssue(R.string.worker_changed)
                val live = if (item != null) {
                    state.snapshot?.entries?.singleOrNull { it == item }
                        ?: throw IOException(tr(R.string.lite_queue_changed))
                } else null
                if (!currentlyAllowed(state, live, allowed)) throw IOException(tr(R.string.lite_queue_changed))
                binding.guard()?.let { blocked ->
                    if (active === binding && binding.bindingId == id) issue = blocked
                    return@launch
                }
                val at = state.epoch
                val result = write(state, live)
                if (!current(binding, id, preview)) return@launch
                apply(state, at, result, binding)
                issue = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (active === binding && binding.bindingId == id && binding.accepts(preview)) {
                    issue = (e as? WorkerInputBlocked)?.reason ?: binding.guard() ?: describe(e)
                }
            } finally {
                if (actionJob === currentCoroutineContext()[Job]) {
                    actionJob = null
                    if (active === binding && binding.bindingId == id) busy = false
                }
            }
        }
        actionJob = job
        if (!job.start() && actionJob === job) {
            actionJob = null
            if (active === binding && binding.bindingId == id) busy = false
        }
    }

    private fun currentlyAllowed(
        state: QueueState,
        live: QueuedInput?,
        allowed: (QueueSnapshot) -> Boolean
    ): Boolean {
        val snapshot = state.snapshot ?: return false
        return if (live == null) allowed(snapshot)
        else snapshot.entries.any { it == live } && allowed(snapshot)
    }

    /** Only this binding's target session/channels are reachable. All writes re-check on the
     * engine's original dispatcher after the last suspended read, without replacing the Job.
     * Releasing an already acquired edit lock in a finally block must not be blocked. */
    private fun scopedRpc(binding: ActiveWorkerInput, id: Long, preview: WorkerPreview): TaskRpc =
        object : TaskRpc {
            override suspend fun invoke(channel: String, args: JSONArray): Any? {
                if (channel !in workerBindingChannels) throw IOException(tr(R.string.worker_changed))
                if ((args.opt(0) as? String) != binding.targetSessionId) throw IOException(tr(R.string.worker_changed))
                val releaseLock = channel == "maker:input:set-edit-lock" && (args.opt(2) as? Boolean) == false
                if (releaseLock) return binding.targetRpc.invoke(channel, args)
                val write = channel != "local-db:sessions:get" &&
                    channel != "maker:input:get-projection"
                if (write) {
                    return withContext(checkContext) {
                        val blocked = when {
                            active !== binding || binding.bindingId != id -> tr(R.string.worker_input_stale)
                            !binding.accepts(preview) -> tr(R.string.worker_input_changed)
                            else -> binding.guard()
                        }
                        if (blocked != null) throw WorkerInputBlocked(blocked)
                        binding.targetRpc.invoke(channel, args)
                    }
                }
                val blocked = withContext(checkContext) {
                    when {
                        active !== binding || binding.bindingId != id -> tr(R.string.worker_input_stale)
                        !binding.accepts(preview) -> tr(R.string.worker_input_changed)
                        else -> binding.guard()
                    }
                }
                if (blocked != null) throw WorkerInputBlocked(blocked)
                return binding.targetRpc.invoke(channel, args)
            }
        }

    private fun reject(preview: WorkerPreview, reason: Int) {
        issue = tr(reason)
    }

    private fun rejectMessage(preview: WorkerPreview, reason: Int): String {
        reject(preview, reason)
        return issue ?: tr(reason)
    }

    private fun current(binding: ActiveWorkerInput, id: Long, preview: WorkerPreview): Boolean {
        if (active !== binding || binding.bindingId != id || !binding.accepts(preview)) {
            if (active === binding && binding.bindingId == id) {
                issue = tr(R.string.worker_input_stale)
            }
            return false
        }
        val blocked = binding.guard()
        if (blocked != null) {
            issue = blocked
            return false
        }
        return true
    }
}
