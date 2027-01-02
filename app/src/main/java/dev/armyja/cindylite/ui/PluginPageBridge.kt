package dev.armyja.cindylite.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.armyja.cindylite.tasks.PluginPageSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * Main-thread state machine for one interactive plugin page session. Only the current
 * WebView port + active foreground run + current account/computer binding may mutate state.
 */
internal class PluginPageBridge(
    val session: PluginPageSession,
    private val drafts: PluginDrafts,
    private val current: () -> Boolean
) : PluginPageClient {
    private var clock: () -> Long = { System.currentTimeMillis() }
    private var activeDelayMs: Long = PLUGIN_PAGE_ACTIVE_POLL_MS

    internal constructor(
        session: PluginPageSession,
        drafts: PluginDrafts,
        current: () -> Boolean,
        clock: () -> Long,
        activePollMillis: Long = PLUGIN_PAGE_ACTIVE_POLL_MS
    ) : this(session, drafts, current) {
        this.clock = clock
        this.activeDelayMs = activePollMillis.coerceAtLeast(1L)
    }

    private var readyState by mutableStateOf(false)
    private var failedState by mutableStateOf(false)
    private var canGoBackState by mutableStateOf(false)
    private var noticeState by mutableStateOf<String?>(null)
    private var titleState by mutableStateOf<String?>(null)
    private var confirmationState by mutableStateOf<PluginConfirmation?>(null)
    private var destinationState by mutableStateOf<PluginDestination?>(null)
    private var submittingState by mutableStateOf(false)
    private var unsupportedState by mutableStateOf(false)

    val ready: Boolean get() = readyState
    val failed: Boolean get() = failedState
    val canGoBack: Boolean get() = canGoBackState
    val notice: String? get() = noticeState
    val title: String? get() = titleState
    val confirmation: PluginConfirmation? get() = confirmationState
    val destination: PluginDestination? get() = destinationState
    val submitting: Boolean get() = submittingState
    val unsupported: Boolean get() = unsupportedState

    private class RunContext(val id: Long) {
        var scope: CoroutineScope? = null
        var job: Job? = null
        var pollJob: Job? = null
    }

    private inner class BridgePort(
        val serial: Long,
        private val sender: (String) -> Unit
    ) : PluginPagePort {
        @Volatile
        private var closed = false

        fun isClosed(): Boolean = closed

        fun invalidate() {
            closed = true
        }

        fun send(text: String): Boolean {
            if (closed) return false
            return try {
                sender(text)
                true
            } catch (_: Exception) {
                false
            }
        }

        override fun receive(message: String) {
            if (!closed) onPortMessage(this, message)
        }

        override fun close() {
            if (closed) return
            closed = true
            onPortClosed(this)
        }
    }

    private object ClosedPort : PluginPagePort {
        override fun receive(message: String) = Unit
        override fun close() = Unit
    }

    private var port: BridgePort? = null
    private var portSerial = 0L
    private var activeRun: RunContext? = null
    private var runSerial = 0L
    private var loadFailedTerminal = false
    private var destinationIntentId: String? = null
    private var expiryJob: Job? = null
    private val operationJobs = LinkedHashMap<Job, String>()
    private val finishedConfirmationIds = PluginBoundedIdSet(128)
    private val finishedIntentIds = PluginBoundedIdSet(128)
    private val seenNotificationIds = PluginBoundedIdSet(128)
    private var sentSequence = 0L
    private var ackedSequence = 0L
    private var firstPollPending = true
    private var lastUnreadAt: Long? = session.unreadAt
    private var seenVersion: Long? = null
    private var activityTick = 0L

    private fun isCurrent(run: RunContext, p: BridgePort): Boolean =
        activeRun === run && run.job?.isActive == true && port === p && !p.isClosed() &&
            current() && !loadFailedTerminal && !failedState

    private fun resetForNewPort() {
        stopPolling(activeRun)
        cancelOperations()
        expiryJob?.cancel()
        expiryJob = null
        readyState = false
        failedState = false
        loadFailedTerminal = false
        canGoBackState = false
        titleState = null
        noticeState = null
        confirmationState = null
        destinationState = null
        destinationIntentId = null
        submittingState = false
        unsupportedState = false
        sentSequence = 0L
        ackedSequence = 0L
        firstPollPending = true
        lastUnreadAt = session.unreadAt
    }

    override fun connect(send: (String) -> Unit): PluginPagePort {
        if (!current()) return ClosedPort
        val old = port
        if (old != null) old.invalidate()
        val serial = ++portSerial
        val fresh = BridgePort(serial, send)
        port = fresh
        resetForNewPort()
        return fresh
    }

    private fun deliver(p: BridgePort, message: JSONObject): Boolean {
        if (port !== p || p.isClosed() || !current()) return false
        val text = try {
            message.toString()
        } catch (_: Exception) {
            return false
        }
        if (text.length > PLUGIN_PAGE_MAX_OUTGOING_CHARS) return false
        return p.send(text)
    }

    private fun lifecycleJson(active: Boolean): JSONObject = JSONObject()
        .put("pageId", session.pageId)
        .put("type", "lifecycle")
        .put("active", active)

    private fun deliverLifecycle(p: BridgePort, active: Boolean) {
        deliver(p, lifecycleJson(active))
    }

    private fun stopPolling(run: RunContext?) {
        val job = run?.pollJob
        run?.pollJob = null
        job?.cancel()
    }

    private fun cancelOperations() {
        val jobs = operationJobs.keys.toList()
        operationJobs.clear()
        jobs.forEach { it.cancel() }
    }

    private fun inFlight(kind: String): Int = operationJobs.values.count { it == kind }

    private fun startOperation(run: RunContext, p: BridgePort, kind: String, block: suspend () -> Unit): Boolean {
        if (!isCurrent(run, p)) return false
        if (operationJobs.size >= PLUGIN_PAGE_MAX_OPERATIONS) return false
        val scope = run.scope ?: return false
        if (!scope.isActive) return false
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                block()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                if (isCurrent(run, p)) failedState = true
            }
        }
        if (!job.isCompleted) {
            operationJobs[job] = kind
            job.invokeOnCompletion { operationJobs.remove(job) }
        }
        return true
    }

    private fun sendOutgoing(run: RunContext, p: BridgePort, message: JSONObject): Boolean {
        if (!isCurrent(run, p)) return false
        return deliver(p, message)
    }

    private fun sendReplyResult(run: RunContext, p: BridgePort, id: String, result: JSONObject) {
        val message = JSONObject()
            .put("pageId", session.pageId)
            .put("type", "reply")
            .put("id", id)
            .put("result", result)
        val text = try {
            message.toString()
        } catch (_: Exception) {
            sendReplyError(run, p, id)
            return
        }
        if (text.length > PLUGIN_PAGE_MAX_OUTGOING_CHARS) {
            sendReplyError(run, p, id)
            return
        }
        if (isCurrent(run, p)) {
            if (!deliver(p, JSONObject(text))) sendReplyError(run, p, id)
        }
    }

    private fun sendReplyError(run: RunContext, p: BridgePort, id: String) {
        sendOutgoing(run, p, JSONObject()
            .put("pageId", session.pageId)
            .put("type", "reply")
            .put("id", id)
            .put("error", true))
    }

    private fun sendDraftReply(run: RunContext, p: BridgePort, id: String, value: Any?) {
        val message = JSONObject()
            .put("pageId", session.pageId)
            .put("type", "draft:reply")
            .put("id", id)
            .put("value", value ?: JSONObject.NULL)
        val text = try {
            message.toString()
        } catch (_: Exception) {
            sendDraftError(run, p, id)
            return
        }
        if (text.length > PLUGIN_PAGE_MAX_OUTGOING_CHARS) {
            sendDraftError(run, p, id)
            return
        }
        if (isCurrent(run, p)) {
            if (!deliver(p, JSONObject(text))) sendDraftError(run, p, id)
        }
    }

    private fun sendDraftError(run: RunContext, p: BridgePort, id: String) {
        sendOutgoing(run, p, JSONObject()
            .put("pageId", session.pageId)
            .put("type", "draft:reply")
            .put("id", id)
            .put("error", true))
    }

    private fun finishConfirmation(id: String) {
        finishedConfirmationIds.remember(id)
    }

    private fun clearConfirmation() {
        expiryJob?.cancel()
        expiryJob = null
        confirmationState = null
    }

    private fun scheduleConfirmationExpiry(run: RunContext, p: BridgePort, confirmation: PluginConfirmation) {
        if (expiryJob?.isActive == true) return
        val remaining = confirmation.expiresAt - clock()
        if (remaining <= 0) {
            finishConfirmation(confirmation.id)
            clearConfirmation()
            return
        }
        if (remaining > 7L * 24 * 60 * 60 * 1000) return
        val scope = run.scope ?: return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            delay(remaining)
            if (!isCurrent(run, p)) return@launch
            if (confirmationState === confirmation && confirmation.expiresAt <= clock()) {
                finishConfirmation(confirmation.id)
                clearConfirmation()
            }
        }
        expiryJob = job
        job.invokeOnCompletion { if (expiryJob === job) expiryJob = null }
        job.start()
    }

    private fun parseConfirm(raw: JSONObject): PluginConfirmation? {
        val pluginId = raw.opt("pluginId") as? String ?: return null
        if (pluginId != session.pluginId) return null
        val id = raw.opt("id") as? String ?: return null
        if (!pluginTokenValid(id)) return null
        val title = raw.opt("title") as? String ?: return null
        if (title.length !in 1..1_024 || title.any { it.isISOControl() }) return null
        val body = raw.opt("body") as? String ?: return null
        if (body.length > 4_096 || body.any { it != '\n' && it.isISOControl() }) return null
        val confirmText = if (!raw.has("confirmText") || raw.isNull("confirmText")) null else {
            val value = raw.opt("confirmText") as? String ?: return null
            if (value.length !in 1..256 || value.any { it.isISOControl() }) return null
            value
        }
        val cancelText = if (!raw.has("cancelText") || raw.isNull("cancelText")) null else {
            val value = raw.opt("cancelText") as? String ?: return null
            if (value.length !in 1..256 || value.any { it.isISOControl() }) return null
            value
        }
        val danger = when (val value = raw.opt("danger")) {
            null -> false
            is Boolean -> value
            else -> return null
        }
        val expiresAt = pluginSafeLong(raw.opt("expiresAt")) ?: return null
        if (expiresAt < 1L) return null
        return PluginConfirmation(id, title, body, confirmText, cancelText, danger, expiresAt)
    }

    private data class PollEvent(val sequence: Long, val channel: String, val data: Any?)
    private data class PollNotice(val id: String, val text: String)
    private data class PollTaskIntent(val id: String, val taskId: String)
    private data class ParsedPoll(
        val events: List<PollEvent>,
        val confirms: List<PluginConfirmation>,
        val notices: List<PollNotice>,
        val taskIntents: List<PollTaskIntent>,
        val unreadAt: Long?,
        val unsupported: Boolean
    )

    private fun parsePoll(raw: JSONObject): ParsedPoll {
        val eventsArray = raw.optJSONArray("events") ?: throw IllegalArgumentException()
        val confirmsArray = raw.optJSONArray("confirms") ?: throw IllegalArgumentException()
        if (eventsArray.length() > PLUGIN_PAGE_MAX_EVENTS || confirmsArray.length() > PLUGIN_PAGE_MAX_CONFIRMS) {
            throw IllegalArgumentException()
        }
        val events = ArrayList<PollEvent>(eventsArray.length())
        for (index in 0 until eventsArray.length()) {
            val item = eventsArray.optJSONObject(index) ?: throw IllegalArgumentException()
            val sequence = pluginSafeLong(item.opt("sequence")) ?: throw IllegalArgumentException()
            if (sequence < 0) throw IllegalArgumentException()
            val channel = item.opt("channel") as? String ?: throw IllegalArgumentException()
            if (channel !in session.channels) throw IllegalArgumentException()
            if (!item.has("data")) throw IllegalArgumentException()
            val data: Any = if (item.isNull("data")) JSONObject.NULL else item.opt("data") ?: throw IllegalArgumentException()
            if (!pluginJsonValueValid(data)) throw IllegalArgumentException()
            events += PollEvent(sequence, channel, data)
        }
        val confirms = ArrayList<PluginConfirmation>(confirmsArray.length())
        val confirmIds = HashSet<String>()
        for (index in 0 until confirmsArray.length()) {
            val item = confirmsArray.optJSONObject(index) ?: continue
            val parsed = parseConfirm(item) ?: continue
            if (confirmIds.add(parsed.id)) confirms += parsed
        }
        val unreadValue = raw.opt("unreadAt")
        val unreadAt = if (!raw.has("unreadAt") || raw.isNull("unreadAt")) null else {
            val value = pluginSafeLong(unreadValue) ?: throw IllegalArgumentException()
            if (value < 0) throw IllegalArgumentException()
            value
        }
        val notices = ArrayList<PollNotice>()
        val noticesValue = raw.opt("notifications")
        if (noticesValue != null && noticesValue != JSONObject.NULL) {
            val array = noticesValue as? JSONArray ?: throw IllegalArgumentException()
            if (array.length() > PLUGIN_PAGE_MAX_NOTIFICATIONS) throw IllegalArgumentException()
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val id = item.opt("id") as? String ?: continue
                val text = item.opt("text") as? String ?: continue
                if (!pluginTokenValid(id)) continue
                if (text.length !in 1..2_048) continue
                notices += PollNotice(id, text)
            }
        }
        var unsupported = false
        for (key in listOf("directories", "modelPickers")) {
            if (!raw.has(key) || raw.isNull(key)) continue
            when (val value = raw.opt(key)) {
                is JSONArray -> if (value.length() > 0) unsupported = true
                else -> unsupported = true
            }
        }
        val taskIntents = ArrayList<PollTaskIntent>()
        val intentsValue = raw.opt("intents")
        if (intentsValue != null && intentsValue != JSONObject.NULL) {
            val array = intentsValue as? JSONArray
            if (array == null) {
                unsupported = true
            } else {
                if (array.length() > PLUGIN_PAGE_MAX_INTENTS) throw IllegalArgumentException()
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index)
                    if (item == null) {
                        unsupported = true
                        continue
                    }
                    val kind = item.opt("kind") as? String
                    if (kind != "task") {
                        unsupported = true
                        continue
                    }
                    val pluginId = item.opt("pluginId") as? String
                    val id = item.opt("id") as? String
                    val taskId = item.opt("taskId") as? String
                    if (pluginId == session.pluginId && id != null && pluginTokenValid(id) &&
                        taskId != null && pluginTaskIdValid(taskId)) {
                        taskIntents += PollTaskIntent(id, taskId)
                    } else {
                        unsupported = true
                    }
                }
            }
        }
        return ParsedPoll(events, confirms, notices, taskIntents, unreadAt, unsupported)
    }

    private data class ApplyOutcome(val ok: Boolean, val changed: Boolean)

    private fun applyPoll(run: RunContext, p: BridgePort, poll: ParsedPoll, now: Long): ApplyOutcome {
        if (!isCurrent(run, p)) return ApplyOutcome(false, false)
        var candidateSent = sentSequence
        val outEvents = ArrayList<JSONObject>()
        for (event in poll.events) {
            if (event.sequence <= candidateSent) continue
            candidateSent = event.sequence
            outEvents += JSONObject()
                .put("sequence", event.sequence)
                .put("channel", event.channel)
                .put("data", event.data)
        }
        val unreadChanged = poll.unreadAt != lastUnreadAt
        val shouldSendEvents = firstPollPending || outEvents.isNotEmpty() || unreadChanged
        val eventsMessage = if (shouldSendEvents) {
            JSONObject()
                .put("pageId", session.pageId)
                .put("type", "events")
                .put("events", JSONArray(outEvents))
                .apply { if (poll.unreadAt != null) put("unreadAt", poll.unreadAt) }
        } else null
        if (eventsMessage != null) {
            val text = try {
                eventsMessage.toString()
            } catch (_: Exception) {
                return ApplyOutcome(false, false)
            }
            if (text.length > PLUGIN_PAGE_MAX_OUTGOING_CHARS) return ApplyOutcome(false, false)
            if (!deliver(p, eventsMessage)) return ApplyOutcome(false, false)
            sentSequence = candidateSent
            firstPollPending = false
            lastUnreadAt = poll.unreadAt
        }
        var changed = outEvents.isNotEmpty() || unreadChanged

        var newNotice: String? = null
        for (notice in poll.notices) {
            if (seenNotificationIds.remember(notice.id) && notice.text.isNotEmpty()) {
                newNotice = notice.text
            }
        }
        if (newNotice != null) {
            noticeState = newNotice
            changed = true
        }

        for (expired in poll.confirms) {
            if (expired.expiresAt <= now) finishConfirmation(expired.id)
        }
        val previousConfirmation = confirmationState
        if (previousConfirmation != null && previousConfirmation.expiresAt <= now) {
            finishConfirmation(previousConfirmation.id)
            clearConfirmation()
            changed = true
        }
        val validConfirms = poll.confirms.filter {
            it.expiresAt > now && !finishedConfirmationIds.contains(it.id)
        }
        val currentConfirmation = confirmationState
        if (currentConfirmation != null) {
            val matched = validConfirms.firstOrNull { it.id == currentConfirmation.id }
            if (matched != currentConfirmation) {
                // Retire an ID whose terms changed while its prompt was on screen.
                finishConfirmation(currentConfirmation.id)
                clearConfirmation()
                changed = true
            }
        }
        if (confirmationState == null) {
            val candidate = validConfirms.firstOrNull { !finishedConfirmationIds.contains(it.id) }
            if (candidate != null) {
                expiryJob?.cancel()
                expiryJob = null
                confirmationState = candidate
                scheduleConfirmationExpiry(run, p, candidate)
                changed = true
            }
        } else {
            confirmationState?.let { scheduleConfirmationExpiry(run, p, it) }
        }

        val validIntents = poll.taskIntents.filter { !finishedIntentIds.contains(it.id) }
        val currentDestination = destinationState
        val currentIntentId = destinationIntentId
        if (currentDestination != null && currentIntentId != null) {
            val matched = validIntents.firstOrNull { it.id == currentIntentId }
            val currentTaskId = (currentDestination as? PluginDestination.Task)?.sessionId
            if (matched == null || matched.taskId != currentTaskId) {
                finishedIntentIds.remember(currentIntentId)
                destinationState = null
                destinationIntentId = null
                changed = true
            }
        }
        if (destinationState == null) {
            val first = validIntents.firstOrNull { !finishedIntentIds.contains(it.id) } ?: null
            if (first != null) {
                destinationState = PluginDestination.Task(first.taskId, first.id)
                destinationIntentId = first.id
                changed = true
            }
        }
        if (poll.unsupported && !unsupportedState) {
            unsupportedState = true
            changed = true
        }
        return ApplyOutcome(true, changed)
    }

    private suspend fun pollLoop(run: RunContext, p: BridgePort) {
        var failures = 0
        var idleCount = 0
        var activityMark = activityTick
        while (activeRun === run && currentCoroutineContext().isActive && current() &&
            port === p && !p.isClosed() && readyState && !loadFailedTerminal) {
            val result = try {
                session.poll(ackedSequence)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                if (!isCurrent(run, p)) return
                failures++
                if (failures >= PLUGIN_PAGE_MAX_POLL_FAILURES) {
                    failedState = true
                    return
                }
                val backoff = minOf(
                    activeDelayMs * (1L shl (failures - 1)),
                    maxOf(PLUGIN_PAGE_MAX_FAILURE_BACKOFF_MS, activeDelayMs)
                )
                delay(backoff)
                continue
            }
            if (!isCurrent(run, p)) return
            val parsed: ParsedPoll = try {
                parsePoll(result)
            } catch (_: Exception) {
                failedState = true
                return
            }
            val outcome = applyPoll(run, p, parsed, clock())
            if (!outcome.ok) {
                if (!isCurrent(run, p)) return
                failures++
                if (failures >= PLUGIN_PAGE_MAX_POLL_FAILURES) {
                    failedState = true
                    return
                }
                val backoff = minOf(
                    activeDelayMs * (1L shl (failures - 1)),
                    maxOf(PLUGIN_PAGE_MAX_FAILURE_BACKOFF_MS, activeDelayMs)
                )
                delay(backoff)
                continue
            }
            failures = 0
            failedState = false
            val hadJsActivity = activityTick != activityMark
            activityMark = activityTick
            idleCount = if (outcome.changed || hadJsActivity) 0 else idleCount + 1
            val waitMs = if (idleCount <= 3) activeDelayMs else {
                val factor = 1L shl (idleCount - 3).coerceIn(0, 3)
                minOf(activeDelayMs * factor, maxOf(PLUGIN_PAGE_IDLE_POLL_MAX_MS, activeDelayMs))
            }
            delay(waitMs)
        }
    }

    private fun ensurePolling(run: RunContext) {
        if (activeRun !== run) return
        val p = port ?: return
        if (p.isClosed() || !current() || !readyState || loadFailedTerminal) return
        if (run.pollJob?.isActive == true) return
        val scope = run.scope ?: return
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) { pollLoop(run, p) }
        if (!job.isCompleted) {
            run.pollJob = job
            job.invokeOnCompletion { if (run.pollJob === job) run.pollJob = null }
        }
    }

    suspend fun runVisible() {
        if (!current()) {
            failedState = true
            return
        }
        val previous = activeRun
        if (previous != null) {
            previous.job?.cancel()
            deactivate(previous)
        }
        val run = RunContext(++runSerial)
        activeRun = run
        run.job = currentCoroutineContext()[Job]
        try {
            coroutineScope {
                run.scope = this
                if (activeRun !== run) return@coroutineScope
                if (!current()) {
                    failedState = true
                    return@coroutineScope
                }
                val p = port
                if (!loadFailedTerminal && readyState && p != null && !p.isClosed()) {
                    deliverLifecycle(p, true)
                }
                ensurePolling(run)
                try {
                    awaitCancellation()
                } finally {
                    if (activeRun === run) deactivate(run)
                }
            }
        } finally {
            if (activeRun === run) deactivate(run)
        }
    }

    private fun deactivate(run: RunContext) {
        if (activeRun !== run) return
        activeRun = null
        // Redeliver only unacknowledged events. The document filters duplicate sequences.
        // Unanswered prompts must be re-read from the host, never replayed from local UI.
        sentSequence = ackedSequence
        firstPollPending = true
        stopPolling(run)
        cancelOperations()
        expiryJob?.cancel()
        expiryJob = null
        confirmationState = null
        destinationState = null
        destinationIntentId = null
        submittingState = false
        noticeState = null
        val p = port
        if (p != null && !p.isClosed() && current() && !loadFailedTerminal) {
            deliverLifecycle(p, false)
        }
    }

    private fun finishIntentId(id: String) {
        finishedIntentIds.remember(id)
    }

    private fun onPortClosed(p: BridgePort) {
        if (port !== p) return
        port = null
        stopPolling(activeRun)
        cancelOperations()
        expiryJob?.cancel()
        expiryJob = null
        confirmationState = null
        destinationState = null
        destinationIntentId = null
        submittingState = false
        noticeState = null
        readyState = false
        canGoBackState = false
        titleState = null
    }

    override fun loadFailed() {
        loadFailedTerminal = true
        failedState = true
        stopPolling(activeRun)
        cancelOperations()
        expiryJob?.cancel()
        expiryJob = null
        confirmationState = null
        destinationState = null
        destinationIntentId = null
        submittingState = false
        noticeState = null
    }

    private fun handleReady(p: BridgePort) {
        if (port !== p || p.isClosed() || !current() || loadFailedTerminal || failedState) return
        val newlyReady = !readyState
        if (newlyReady) {
            readyState = true
            firstPollPending = true
        }
        val run = activeRun
        if (run != null && isCurrent(run, p)) {
            if (newlyReady) deliverLifecycle(p, true)
            ensurePolling(run)
        }
    }

    private fun onPortMessage(p: BridgePort, raw: String) {
        if (port !== p || p.isClosed() || !current() || loadFailedTerminal) return
        if (raw.length > PLUGIN_PAGE_MAX_MESSAGE_CHARS) return
        if (!pluginMessageDepthValid(raw)) return
        val message = try {
            JSONObject(raw)
        } catch (_: Exception) {
            return
        }
        val pageId = message.opt("pageId") as? String ?: return
        if (pageId != session.pageId) return
        val type = message.opt("type") as? String ?: return
        if (type == "ready") {
            handleReady(p)
            return
        }
        if (!readyState) return
        val run = activeRun ?: return
        if (!isCurrent(run, p)) return
        when (type) {
            "navigation" -> handleNavigation(message)
            "draft:get", "draft:set" -> handleDraft(run, p, message, type)
            "fetch" -> handleFetch(run, p, message)
            "post" -> handlePost(run, p, message)
            "link" -> handleLink(message)
            "events-ack" -> handleEventsAck(message)
            "content-rendered" -> handleContentRendered(run, p, message)
            "resource-error" -> {
                activityTick++
                failedState = true
            }
            else -> Unit
        }
    }

    private fun handleNavigation(message: JSONObject) {
        val canGoBack = message.opt("canGoBack") as? Boolean ?: return
        activityTick++
        canGoBackState = canGoBack
        val rawTitle = message.opt("title")
        if (rawTitle is String) {
            val trimmed = rawTitle.trim()
            if (trimmed.length <= 40 && trimmed.none { it.isISOControl() }) {
                titleState = trimmed.takeIf { it.isNotEmpty() }
            }
        }
    }

    private fun handleDraft(run: RunContext, p: BridgePort, message: JSONObject, type: String) {
        val id = message.opt("id") as? String ?: return
        if (!pluginMessageIdValid(id)) return
        val key = message.opt("key") as? String ?: return
        if (!pluginDraftKeyPattern.matches(key)) return
        activityTick++
        if (type == "draft:get") {
            val stored = drafts.get(key)
            if (stored == null) {
                sendDraftReply(run, p, id, JSONObject.NULL)
                return
            }
            val parsed = if (stored == "null") JSONObject.NULL else pluginParseStoredJson(stored)
            if (parsed == null) {
                sendDraftError(run, p, id)
                return
            }
            sendDraftReply(run, p, id, parsed)
            return
        }
        if (!message.has("value")) {
            sendDraftError(run, p, id)
            return
        }
        val value: Any = if (message.isNull("value")) JSONObject.NULL else message.opt("value") ?: JSONObject.NULL
        if (!pluginJsonValueValid(value)) {
            sendDraftError(run, p, id)
            return
        }
        val serialized = pluginJsonSerialize(value)
        if (serialized == null) {
            sendDraftError(run, p, id)
            return
        }
        if (!drafts.put(key, serialized)) {
            sendDraftError(run, p, id)
            return
        }
        sendDraftReply(run, p, id, value)
    }

    private fun handleFetch(run: RunContext, p: BridgePort, message: JSONObject) {
        val id = message.opt("id") as? String ?: return
        if (!pluginMessageIdValid(id)) return
        activityTick++
        val path = message.opt("path") as? String
        val methodRaw = message.opt("method") as? String
        val method = methodRaw?.let(::pluginFetchMethodAllowed)
        if (path == null || !pluginFetchPathAllowed(path) || method == null) {
            sendReplyError(run, p, id)
            return
        }
        var body: String? = null
        if (message.has("body") && !message.isNull("body")) {
            val candidate = message.opt("body") as? String
            if (candidate == null || candidate.toByteArray(Charsets.UTF_8).size > PLUGIN_PAGE_MAX_BODY_BYTES) {
                sendReplyError(run, p, id)
                return
            }
            body = candidate
        }
        val offset = if (message.has("offset") && !message.isNull("offset")) {
            val value = pluginSafeLong(message.opt("offset"))
            if (value == null || value < 0) {
                sendReplyError(run, p, id)
                return
            }
            value
        } else null
        val revision = if (message.has("revision") && !message.isNull("revision")) {
            val value = message.opt("revision") as? String
            if (value == null || !pluginRevisionValid(value)) {
                sendReplyError(run, p, id)
                return
            }
            value
        } else null
        if (inFlight("fetch") >= PLUGIN_PAGE_MAX_FETCH_IN_FLIGHT ||
            operationJobs.size >= PLUGIN_PAGE_MAX_OPERATIONS) {
            sendReplyError(run, p, id)
            return
        }
        val started = startOperation(run, p, "fetch") {
            if (!isCurrent(run, p)) return@startOperation
            val result: JSONObject? = try {
                session.fetch(path, method, body, offset, revision)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                if (isCurrent(run, p)) sendReplyError(run, p, id)
                return@startOperation
            }
            if (!isCurrent(run, p)) return@startOperation
            val validated = pluginFetchResultJson(result)
            if (validated == null) {
                sendReplyError(run, p, id)
                return@startOperation
            }
            sendReplyResult(run, p, id, validated)
        }
        if (!started) sendReplyError(run, p, id)
    }

    private fun handlePost(run: RunContext, p: BridgePort, message: JSONObject) {
        val channel = message.opt("channel") as? String ?: return
        if (channel !in session.channels) return
        val data: Any? = when {
            !message.has("data") || message.isNull("data") -> null
            else -> {
                val value = message.opt("data") ?: return
                if (!pluginJsonValueValid(value)) return
                value
            }
        }
        activityTick++
        if (inFlight("post") >= PLUGIN_PAGE_MAX_POST_IN_FLIGHT ||
            operationJobs.size >= PLUGIN_PAGE_MAX_OPERATIONS) return
        startOperation(run, p, "post") {
            if (!isCurrent(run, p)) return@startOperation
            session.post(channel, data)
        }
    }

    private fun handleLink(message: JSONObject) {
        val url = message.opt("url") as? String ?: return
        val destination = parsePluginDestination(url) ?: return
        activityTick++
        if (destinationState == null) {
            destinationState = destination
            destinationIntentId = null
        }
    }

    private fun handleEventsAck(message: JSONObject) {
        val sequence = pluginSafeLong(message.opt("sequence")) ?: return
        if (sequence < 0) return
        activityTick++
        val bounded = minOf(sequence, sentSequence)
        if (bounded > ackedSequence) ackedSequence = bounded
    }

    private fun handleContentRendered(run: RunContext, p: BridgePort, message: JSONObject) {
        if (session.surface != "panel" || !readyState) return
        val seenAt = pluginSafeLong(message.opt("seenAt")) ?: return
        if (seenAt < 0 || seenAt != lastUnreadAt || seenAt == seenVersion) return
        activityTick++
        if (operationJobs.size >= PLUGIN_PAGE_MAX_OPERATIONS) return
        startOperation(run, p, "seen") {
            if (!isCurrent(run, p)) return@startOperation
            try {
                seenVersion = seenAt
                session.seen(seenAt)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // Seen receipts are best-effort and never replay automatically.
            }
        }
    }

    fun back(): Boolean {
        val run = activeRun ?: return false
        val p = port ?: return false
        if (!isCurrent(run, p) || !canGoBackState) return false
        activityTick++
        return sendOutgoing(run, p, JSONObject()
            .put("pageId", session.pageId)
            .put("type", "back"))
    }

    fun answer(request: PluginConfirmation, confirmed: Boolean) {
        val run = activeRun ?: return
        val p = port ?: return
        if (!isCurrent(run, p) || submittingState) return
        val currentConfirmation = confirmationState ?: return
        if (request !== currentConfirmation) return
        if (currentConfirmation.expiresAt <= clock()) {
            finishConfirmation(currentConfirmation.id)
            clearConfirmation()
            return
        }
        activityTick++
        submittingState = true
        val id = currentConfirmation.id
        val started = startOperation(run, p, "answer") {
            try {
                if (!isCurrent(run, p) || confirmationState?.id != id) return@startOperation
                // A write may have reached the host even if its reply is cancelled.
                finishConfirmation(id)
                session.answer(id, confirmed)
                if (!isCurrent(run, p)) return@startOperation
                finishConfirmation(id)
                if (confirmationState?.id == id) clearConfirmation()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                if (isCurrent(run, p)) {
                    finishConfirmation(id)
                    if (confirmationState?.id == id) clearConfirmation()
                    failedState = true
                }
            } finally {
                if (activeRun === run) submittingState = false
            }
        }
        if (!started) submittingState = false
    }

    fun clearNotice() {
        noticeState = null
    }

    fun resolve(target: PluginDestination, accepted: Boolean, open: (PluginDestination) -> Unit) {
        val run = activeRun ?: return
        val p = port ?: return
        if (!isCurrent(run, p) || submittingState) return
        if (target !== destinationState) return
        if (target !is PluginDestination.External && target !is PluginDestination.Task) return
        if (target is PluginDestination.External) {
            destinationState = null
            destinationIntentId = null
            if (accepted && isCurrent(run, p)) {
                try {
                    open(target)
                } catch (_: Exception) {
                    if (isCurrent(run, p)) failedState = true
                }
            }
            return
        }
        val task = target as PluginDestination.Task
        if (task.sessionId.isEmpty() || !pluginTaskIdValid(task.sessionId)) {
            destinationState = null
            destinationIntentId = null
            return
        }
        val intentId = task.intentId
        if (intentId == null) {
            destinationState = null
            destinationIntentId = null
            if (accepted && isCurrent(run, p)) {
                try {
                    open(task)
                } catch (_: Exception) {
                    if (isCurrent(run, p)) failedState = true
                }
            }
            return
        }
        if (!pluginTokenValid(intentId)) {
            destinationState = null
            destinationIntentId = null
            return
        }
        activityTick++
        submittingState = true
        val started = startOperation(run, p, "intent") {
            var acknowledged = false
            try {
                if (!isCurrent(run, p) || destinationState !== target) return@startOperation
                try {
                    finishIntentId(intentId)
                    session.acknowledgeTask(intentId)
                    acknowledged = true
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    // Ack failure is terminal for this intent; never auto-replay or open.
                }
                if (!isCurrent(run, p)) return@startOperation
                finishIntentId(intentId)
                if (destinationState === target) {
                    destinationState = null
                    destinationIntentId = null
                }
                if (!acknowledged) {
                    failedState = true
                    return@startOperation
                }
                if (accepted && isCurrent(run, p)) {
                    try {
                        open(target)
                    } catch (_: Exception) {
                        if (isCurrent(run, p)) failedState = true
                    }
                }
            } finally {
                if (activeRun === run) submittingState = false
            }
        }
        if (!started) submittingState = false
    }
}
