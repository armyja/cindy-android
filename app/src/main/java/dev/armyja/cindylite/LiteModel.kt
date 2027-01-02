package dev.armyja.cindylite

import android.app.Application
import android.os.Build
import androidx.compose.runtime.*
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.armyja.cindylite.auth.CindyAuth
import dev.armyja.cindylite.auth.AccountChoice
import dev.armyja.cindylite.auth.AndroidVault
import dev.armyja.cindylite.auth.VaultSlot
import dev.armyja.cindylite.agentnet.AgentIdentity
import dev.armyja.cindylite.agentnet.AgentAccount
import dev.armyja.cindylite.agentnet.enrollmentRevoked
import dev.armyja.cindylite.im.CompanionActor
import dev.armyja.cindylite.im.streamCompanion
import dev.armyja.cindylite.ui.preloadBuddyAvatars
import dev.armyja.cindylite.ui.BoardSearchHit
import dev.armyja.cindylite.ui.SearchScope
import dev.armyja.cindylite.ui.SearchStore
import dev.armyja.cindylite.ui.BoardFilterState
import dev.armyja.cindylite.ui.SavedTaskViews
import dev.armyja.cindylite.ui.boardViewScope
import dev.armyja.cindylite.ui.source
import dev.armyja.cindylite.net.*
import dev.armyja.cindylite.notify.*
import dev.armyja.cindylite.tasks.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import okhttp3.OkHttpClient
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

enum class Page { START, LOGIN, TASKS, CHAT, CREATE, ROOM }

enum class Tab { PEOPLE, TASKS, PROFILE }

class LiteModel(app: Application) : AndroidViewModel(app) {
    private val http = OkHttpClient.Builder()
        .followRedirects(false).retryOnConnectionFailure(false)
        .pingInterval(18, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).build()
    private val auth = CindyAuth(app, http)
    internal val boardFilters = BoardFilterState(SavedTaskViews(app))
    internal val filterOwner get() = auth.accountId?.takeUnless { signingOut }
    internal val releases by lazy { dev.armyja.cindylite.update.ReleaseClient() }
    internal val cardActions = AnswerInteractions(viewModelScope, AndroidVault(app, VaultSlot.CARD_RECEIPTS))
    private val buddyPositions = BuddyReadCache(viewModelScope, AndroidVault(app, VaultSlot.BUDDY_READS))
    private val imageDisk = PreviewDisk(app, viewModelScope)
    val conversations = Conversations(viewModelScope, dev.armyja.cindylite.im.ChatApi(http, auth), buddyPositions, imageDisk) {
        preloadBuddyAvatars(app, it)
    }
    private val directory = Directory(http, auth::accessToken)

    private val identity = AgentIdentity(app, http, auth)
    private val prefs = app.getSharedPreferences("settings", 0)
    var encrypted by mutableStateOf(prefs.getBoolean("agentnet", true))
        private set
    var tab by mutableStateOf(Tab.TASKS)
    private val legacyDark: Boolean? = runCatching {
        if (prefs.contains("dark")) prefs.getBoolean("dark", false) else null
    }.getOrNull()
    var themeMode by mutableStateOf(parseThemeMode(
        runCatching { prefs.getString("themeMode", null) }.getOrNull(),
        legacyDark
    ))
        private set
    var compact by mutableStateOf(prefs.getBoolean("compact", true))
        private set
    var fontStep by mutableIntStateOf(prefs.getInt("fontStep", 2).coerceIn(0, 4))
        private set
    fun setFontSize(index: Int) {
        fontStep = index.coerceIn(0, 4)
        prefs.edit { putInt("fontStep", fontStep) }
    }

    var frosted by mutableStateOf(prefs.getBoolean("frostedDock", Build.VERSION.SDK_INT >= 31))
        private set
    var animate by mutableStateOf(prefs.getBoolean("animate", true))
        private set

    fun chooseTheme(value: ThemeMode) {
        themeMode = value
        prefs.edit { putString("themeMode", value.name) }
    }
    fun density(value: Boolean) { compact = value; prefs.edit { putBoolean("compact", value) } }
    fun frost(value: Boolean) { frosted = value; prefs.edit { putBoolean("frostedDock", value) } }
    fun motion(value: Boolean) { animate = value; prefs.edit { putBoolean("animate", value) } }

    fun switchProtocol(useAgentNet: Boolean) {
        if (encrypted == useAgentNet || sending) return
        tab = Tab.TASKS
        forgetBoards()
        disconnect()
        computers = emptyList()
        phones = emptyList()
        encrypted = useAgentNet
        prefs.edit { putBoolean("agentnet", useAgentNet) }
        chooseScope(null)
    }

    fun navigate(destination: Tab) {
        tab = destination
        when (destination) {
            Tab.PEOPLE -> {
                if (allDevices) retryAfterResume() else loadBuddies()
                conversations.refreshRoster()
            }
            Tab.TASKS -> when {
                allDevices -> retryAfterResume()
                connected -> refreshList(true)
                computer == null -> chooseScope(null)
                else -> Unit
            }
            Tab.PROFILE -> Unit
        }
        if (allDevices) ensureAllDevicesSync()
    }

    var page by mutableStateOf(Page.START)
    var busy by mutableStateOf<String?>(null)
    var signingOut by mutableStateOf(false)
        private set
    var loginError by mutableStateOf<String?>(null)
    var sentTo by mutableStateOf<String?>(null)
    var account by mutableStateOf("")
    internal val accountPortrait = auth.portrait
    var phones by mutableStateOf(emptyList<Computer>())
    var computers by mutableStateOf(emptyList<Computer>())
    var computer by mutableStateOf<Computer?>(null)
    var allDevices by mutableStateOf(false)
        private set
    private var collected by mutableStateOf(emptyList<BoardSnapshot>())
    private val boardDisk = BoardDisk(app)
    private val boardIo = Dispatchers.IO.limitedParallelism(1)
    private var diskWrite: Job? = null
    private var restoredBoards = false
    private var collectionJob: Job? = null
    private var collectionInterrupted = false
    private var retryComputers = emptySet<String>()
    private var failedAt = 0L
    private var boardWindow = BoardRefreshWindow()
    private enum class BoardStage { IDLE, DIRECTORY, CONNECT, LIST, DETAILS, DONE, FAILED }
    private var boardStage = BoardStage.IDLE
    private var boardStarted = 0L
    private var boardElapsed = 0L
    private var boardFaults = emptyList<BoardFault>()
    internal var boardProgress by mutableStateOf<String?>(null)
        private set

    // Opt-in ADB snapshot only. Never expose account IDs, device names, titles or exception text.
    internal fun syncDiagnostic(): String {
        if (auth.accountId == null || signingOut) return "signed-out"
        val protocol = if (encrypted) "AgentNet" else "DeviceLink"
        val running = collectionJob?.isActive == true
        val ms = if (running) android.os.SystemClock.elapsedRealtime() - boardStarted else boardElapsed
        val listing = if (encrypted) identity.listingStatus else "n/a"
        return "transport=$protocol registration=$listing stage=${boardStage.name} active=$running elapsedMs=$ms " +
            "desktops=${computers.availableDesktops().size} boards=${collected.size} faults=${boardFaults.joinToString { it.name }}"
    }
    var collectionIssue by mutableStateOf<String?>(null)
        private set
    private var localRoster by mutableStateOf(emptyMap<Computer, List<Buddy>>())
    val buddyLists get() = if (allDevices) localRoster else computer?.let { mapOf(it to buddies) }.orEmpty()
    val boards get() = if (allDevices) collected else computer?.let {
        listOf(BoardSnapshot(it, tasks, attention, inboxError != null, unreadRuns).withoutPrivateRooms(buddies))
    }.orEmpty()
    val boardReady get() = if (allDevices) !loading || collected.isNotEmpty() else connected
    private data class Origin(
        val pc: Computer?, val task: Task?, val buddy: Boolean, val files: List<TaskAttachment>,
        val visit: ChatVisit
    )
    internal var visit by mutableStateOf(ChatVisit())
        private set
    private val origins = mutableStateListOf<Origin>()
    internal val inTaskLink get() = origins.isNotEmpty()
    internal val canSwitchTask get() = page == Page.CHAT && tab == Tab.TASKS && !inTaskLink &&
        !readingBuddy && !verifyingLink && !sending && editJob?.isActive != true && attachments.isEmpty()
    val scopeId get() = if (allDevices) "all" else if (origins.isNotEmpty()) origins.first().pc?.id else computer?.id
    var verifyingLink by mutableStateOf(false)
        private set
    private class MessageTarget(val id: String, val query: String? = null)
    private var messageTarget by mutableStateOf<MessageTarget?>(null)
    val targetMessage get() = messageTarget?.id
    internal val searchQuery get() = messageTarget?.query
    fun consumeTarget() { messageTarget = null }
    internal fun focusHistoryTurn(id: String, rpc: TaskRpc, clientId: String) {
        if (foreground && connected && !verifyingLink && selected?.id == id && sessionRpc === rpc &&
            page == Page.CHAT && !readingBuddy && workerPreview == null) {
            // The index returns client ids only. An empty search uses strict client-id matching.
            messageTarget = MessageTarget(clientId, "")
        }
    }
    private var resolveJob: Job? = null
    private var enrichment: Job? = null
    var tasks by mutableStateOf(emptyList<Task>())
    var selected by mutableStateOf<Task?>(null)
    var attention by mutableStateOf(emptyList<Attention>())
    private var unreadRuns by mutableStateOf(emptyMap<String, UnreadRuns>())
    var buddies by mutableStateOf(emptyList<Buddy>())
    var buddyError by mutableStateOf<String?>(null)
    var inboxError by mutableStateOf<String?>(null)
    var buddyLoading by mutableStateOf(false)
    var readingBuddy by mutableStateOf(false)
    var attachments by mutableStateOf(emptyList<TaskAttachment>())
        private set
    private var modelApi: ModelOptions? = null
    internal var sessionRpc by mutableStateOf<TaskRpc?>(null)
        private set
    internal var queueState by mutableStateOf<QueueState?>(null)
        private set
    internal var sendingInput by mutableStateOf<QueuedInput?>(null)
        private set
    private var workspace: WorkspaceApi? = null
    private var rosterJob: Job? = null
    private var lookup: Job? = null
    var projects by mutableStateOf(emptyList<String>())
    var messages by mutableStateOf(emptyList<Message>())
    internal val reply = StreamingReply()
    var live: String
        get() = reply.text
        private set(value) { reply.text = value }
    var draft by mutableStateOf("")
    internal var leadWorkers by mutableStateOf(emptyList<WorkerMember>())
        private set
    internal var workerSignal by mutableLongStateOf(0L)
        private set
    internal var workerPreview by mutableStateOf<WorkerPreview?>(null)
        private set
    internal var historyCursor by mutableStateOf<String?>(null)
        private set
    val hasOlder get() = historyCursor != null
    internal var historyBusy by mutableStateOf(false)
        private set
    private var failedHistoryCursor by mutableStateOf<String?>(null)
    private val taskCursorTrail = HistoryCursorTrail()
    private val workerCursorTrail = HistoryCursorTrail()
    internal val olderReadFailed get() = historyCursor != null && historyCursor == failedHistoryCursor
    var loading by mutableStateOf(false)
    var sending by mutableStateOf(false)
    var connected by mutableStateOf(false)
    var issue by mutableStateOf<String?>(null)
    val notices = Channel<String>(8)

    private val recent = RecentHistory()
    private val historyDisk = HistoryDisk.create(app, viewModelScope)
    internal var keepHistory by mutableStateOf(prefs.getBoolean("encryptedHistory", true))
        private set
    internal var clearingHistory by mutableStateOf<Job?>(null)
        private set
    private var cachedText by mutableStateOf(emptyList<Message>())
    internal val displayedMessages: List<Message>
        get() = if (cachedText.isNotEmpty() && messages.isEmpty() && issue != null &&
            connected && !verifyingLink && !readingBuddy && live.isBlank()) cachedText else messages

    internal suspend fun historyBytes() = historyDisk.size()

    internal fun keepRecentHistory(enabled: Boolean) {
        keepHistory = enabled
        prefs.edit { putBoolean("encryptedHistory", enabled) }
        if (!enabled) clearHistoryCache()
    }

    internal fun clearHistoryCache() {
        recent.clear()
        cachedText = emptyList()
        workerPreview?.takeIf { it.failurePreview.isNotEmpty() }?.let {
            workerPreview = it.copy(failurePreview = emptyList())
        }
        clearingHistory = historyDisk.remove()
    }

    private fun discardHistory(key: RecentHistory.Key) {
        recent.remove(key)
        historyDisk.remove(key, encrypted)
        if (key.worker == null && selected?.id == key.id && computer?.id == key.source) cachedText = emptyList()
    }

    private fun authorizedHistory(key: RecentHistory.Key): Boolean {
        if (signingOut || verifyingLink || !connected || auth.accountId != key.owner || computer?.id != key.source)
            return false
        if (computers.none { it.id == key.source && it.enabled && it.online }) return false
        val target = key.worker?.host
        return target == null || computers.any { it.id == target && it.enabled && it.online }
    }

    private fun historyTicket(key: RecentHistory.Key): HistoryDisk.Ticket? {
        if (!keepHistory || readingBuddy || !authorizedHistory(key) || selected?.id != key.id ||
            selected?.orcaRole == "worker" || buddies.any { it.sessionId == key.id }) return null
        return historyDisk.ticket(key, encrypted)
    }

    private val sentImages = PreviewImages()
    internal val imageCache = ImageCache(app, imageDisk, viewModelScope) {
        sentImages.clear()
        conversations.clearImages()
    }
    internal fun sentPictures(client: String) = selected?.let { sentImages[keyFor(it.id), "sent/$client"] }.orEmpty()
    internal fun canShareDelivery(opened: ChatVisit, rowId: String, file: DeliveredFile): Boolean {
        val task = selected ?: return false
        return visit === opened && foreground && page == Page.CHAT && connected && !verifyingLink &&
            !signingOut && auth.accountId != null && file.validForSession(task.id) &&
            messages.any { it.id == rowId && it.tool != null && file in it.deliveredFiles }
    }

    internal suspend fun downloadTaskFile(
        rowId: String, file: DeliveredFile, output: java.io.OutputStream, progress: (Long, Long) -> Unit
    ) {
        val task = selected ?: throw IOException()
        val rpc = sessionRpc ?: throw IOException()
        val scope = keyFor(task.id)
        val opened = visit
        if (scope.owner.isEmpty() || scope.source.isEmpty() || !file.validForSession(task.id)) throw IOException()
        var verified: List<Message>? = null
        fun authorized(): Boolean {
            if (!foreground || page != Page.CHAT || !connected || verifyingLink || opened !== visit ||
                sessionRpc !== rpc || task.id != selected?.id || scope != keyFor(task.id)) return false
            val history = messages
            if (verified !== history) {
                if (history.none { it.id == rowId && it.tool != null && file in it.deliveredFiles }) return false
                verified = history
            }
            return true
        }
        rpc.readDeliveredFile(file, output, ::authorized, progress)
    }

    internal fun taskPictureSize(url: String) = selected?.let {
        val scope = keyFor(it.id)
        sentImages[scope, "task-media/$url"].firstOrNull()?.pictureSize ?:
            sentImages[scope, "task-preview/$url"].firstOrNull()?.pictureSize
    }

    internal suspend fun downloadVideo(
        row: String, file: MessageAttachment?, delivery: DeliveredFile?,
        output: java.io.OutputStream, progress: (Long, Long) -> Unit
    ) {
        val task = selected ?: throw IOException()
        val rpc = sessionRpc ?: throw IOException()
        val scope = keyFor(task.id)
        val opened = visit
        if ((file == null) == (delivery == null) || scope.owner.isEmpty() || scope.source.isEmpty()) throw IOException()
        fun authorized() = foreground && page == Page.CHAT && connected && !verifyingLink &&
            !signingOut && auth.accountId != null && sessionRpc === rpc && visit === opened &&
            selected?.id == task.id && scope == keyFor(task.id) && workerPreview == null &&
            messages.any { it.id == row && !it.id.startsWith("pending/") && when {
                delivery != null -> it.tool != null && delivery in it.deliveredFiles
                else -> (it.role == "user" || it.tool != null) && file in it.attachments
            } }
        if (!authorized()) throw IOException()
        if (file != null) rpc.readTaskVideo(task.id, file, output, ::authorized, progress)
        else rpc.readDeliveryVideo(task.id, requireNotNull(delivery), output, ::authorized, progress)
    }

    internal suspend fun taskPicture(rowId: String, url: String, thumbnail: Boolean): TaskAttachment? {
        val task = selected ?: return null
        val rpc = sessionRpc ?: return null
        val scope = keyFor(task.id)
        val opened = visit
        fun visible(id: String, ref: String) = foreground && page == Page.CHAT && connected && !verifyingLink &&
            opened === visit && sessionRpc === rpc && id == selected?.id && id == task.id &&
            scope.owner.isNotEmpty() && scope.source.isNotEmpty() && scope == keyFor(id) &&
            messages.any { it.id == rowId && (
                (it.role == "assistant" || it.tool != null || it.work != null) && ref in it.taskImages ||
                    it.role == "user" && it.attachments.any { file -> file.image && file.ref == ref }) }
        return fetchAuthorizedPicture(task, rpc, scope, url, thumbnail, ::visible)
    }

    private suspend fun fetchAuthorizedPicture(
        task: Task, rpc: TaskRpc, scope: RecentHistory.Key, url: String,
        thumbnail: Boolean, authorized: (String, String) -> Boolean
    ): TaskAttachment? {
        if (!authorized(task.id, url)) return null
        val fullKey = "task-media/$url"
        val thumbKey = "task-preview/$url"
        sentImages[scope, fullKey].firstOrNull()?.let { return it }
        if (thumbnail) sentImages[scope, thumbKey].firstOrNull()?.let { return it }
        val ticket = if (thumbnail) imageDisk.ticket(scope, url) else null
        val hit = ticket?.read()
        if (!authorized(task.id, url)) return null
        if (hit != null) {
            sentImages.put(scope, thumbKey, listOf(hit))
            return hit
        }
        val file = try {
            if (thumbnail) rpc.readTaskImagePreview(task.id, url, authorized)
            else rpc.readTaskImage(task.id, url, authorized)
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            if (thumbnail && authorized(task.id, url)) throw e
            return null
        }
        if (!authorized(task.id, url)) return null
        file.previewTicket = ticket
        sentImages.put(scope, if (file.name == "preview.webp") thumbKey else fullKey, listOf(file))
        return file
    }

    private suspend fun fetchAuthorizedWorkspacePicture(
        rpc: TaskRpc, address: AnswerAddress, ref: AnswerWorkspaceFile,
        thumbnail: Boolean, authorized: () -> Boolean
    ): TaskAttachment? {
        if (!authorized()) return null
        val scope = address.task
        // Thumbnails are scoped to this exact card address; originals are never reused across messages.
        val thumbKey = "answer-ws-preview/${address.message}/${address.ordinal}/${ref.fullPath}"
        if (thumbnail) sentImages[scope, thumbKey].firstOrNull()?.let { return it }
        val file = if (thumbnail) {
            val preview = try {
                ComputerFiles(rpc, authorized).open(ref.fullPath) as? ComputerPreview
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                return null
            } ?: return null
            if (preview.path != ref.fullPath || preview.file.bytes.size !in 1..TaskAttachment.MAX_BYTES) return null
            preview.file
        } else {
            rpc.readWorkspaceOriginalImage(ref, authorized) ?: return null
        }
        if (!authorized()) return null
        if (thumbnail) sentImages.put(scope, thumbKey, listOf(file))
        return file
    }

    internal fun answerMedia(
        address: AnswerAddress, source: String, card: AnswerCard, width: Int
    ): AnswerMedia? {
        val task = selected ?: return null
        val rpc = sessionRpc ?: return null
        val owner = auth.accountId?.takeIf { it.isNotBlank() } ?: return null
        val protocol = encrypted
        val scope = keyFor(task.id)
        val opened = visit
        val taskWorkdir = task.workingDir
        val taskClearedAt = task.clearedAt
        if (readingBuddy || !connected || verifyingLink || signingOut || page != Page.CHAT ||
            !foreground || workerPreview != null || card.incomplete ||
            source.isEmpty() || card.source != source ||
            scope.owner.isEmpty() || scope.source.isEmpty() ||
            scope != address.task || address.message.isBlank() || address.message.startsWith("pending/") ||
            address.ordinal < 0 || !renderableCard(card.roots) || !address.matches(messages, source)
        ) return null
        val fields = cardActions.fields(address)
        val safeWidth = width.coerceAtLeast(0)
        return ScopedAnswerMedia(
            address = address,
            source = source,
            card = card,
            isSessionCurrent = {
                foreground && page == Page.CHAT && connected && !verifyingLink && !signingOut &&
                    !readingBuddy && workerPreview == null &&
                    auth.accountId == owner && encrypted == protocol &&
                    sessionRpc === rpc && visit === opened &&
                    selected?.id == task.id && selected?.workingDir == taskWorkdir &&
                    selected?.clearedAt == taskClearedAt &&
                    scope == keyFor(task.id) && task.id == address.task.id
            },
            history = { messages },
            fields = { fields.values + (ANSWER_WIDTH_KEY to safeWidth) },
            workdir = taskWorkdir,
            readManagedPicture = { url, thumbnail, visible ->
                fetchAuthorizedPicture(task, rpc, scope, url, thumbnail, visible)
            },
            readWorkspacePicture = { ref, thumbnail, authorized ->
                fetchAuthorizedWorkspacePicture(rpc, address, ref, thumbnail, authorized)
            },
            readClip = { kind, src, workdir, output, authorized, progress ->
                rpc.readAnswerClip(task.id, kind, src, workdir, output, authorized, progress)
            }
        )
    }

    private val previews = TaskPreviews()
    private class Reading(var start: Long?, val tracker: TurnRateTracker = TurnRateTracker()) {
        private var speedState by mutableStateOf<Double?>(null)
        var stats by mutableStateOf(TurnRateStats())
            private set
        var speed: Double?
            get() = speedState
            set(value) {
                speedState = value
                stats = tracker.stats()
            }
        val segment = SegmentClock(android.os.SystemClock.elapsedRealtime())
        var since by mutableLongStateOf(segment.since)
    }
    private val rates = mutableStateMapOf<RecentHistory.Key, Reading>()
    private var activityRevision = 0L
    private var liveContext = LiveContext()
    private val boardAttentionOverlay = BoardAttentionOverlay()
    internal data class SyncedTail(
        val key: RecentHistory.Key, val visit: ChatVisit, val revision: Long, val message: String,
        val buddyAtRequest: Buddy?
    )
    private data class BuddyReadKey(val owner: String, val source: String, val bot: String, val session: String)
    private val buddyReads = mutableMapOf<BuddyReadKey, Job>()
    private val taskReads = mutableMapOf<Pair<RecentHistory.Key, TaskReadState>, Job>()
    internal var syncedTail by mutableStateOf<SyncedTail?>(null)
        private set
    internal fun lastRate(task: Task): Double? = rates[keyFor(task.id)]
        ?.takeIf { it.start == task.startedAt && task.running }?.speed
    internal fun turnRateStats(task: Task): TurnRateStats = rates[keyFor(task.id)]
        ?.takeIf { it.start == task.startedAt && task.running }?.stats ?: TurnRateStats()
    internal fun observedStart(task: Task): Long? = rates[keyFor(task.id)]
        ?.takeIf { it.start == task.startedAt && task.running }?.since

    private fun observe(key: RecentHistory.Key, task: Task): Reading? {
        if (!task.running) {
            rates.remove(key)
            return null
        }
        return rates[key]?.takeIf { it.start == task.startedAt } ?: Reading(task.startedAt).also {
            if (rates.size >= 64) rates.remove(rates.keys.first())
            rates[key] = it
        }
    }

    private fun syncTurn(old: Task, next: Task) {
        val key = keyFor(next.id)
        val reading = rates[key]
        if (reading != null && old.running && old.estimatedStart && reading.start == old.startedAt)
            reading.start = next.startedAt
        observe(key, next)
    }
    private fun keyFor(id: String) = RecentHistory.Key(auth.accountId.orEmpty(), computer?.id.orEmpty(), id)

    /** Only the visible row observes a live preview. No list sorting, storage or RPC on a text delta. */
    internal fun taskPreview(source: String, task: Task): String {
        val current = selected?.takeIf {
            source == computer?.id && it.id == task.id && it.clearedAt == task.clearedAt && page == Page.CHAT
        }
        val key = RecentHistory.Key(auth.accountId.orEmpty(), source, task.id)
        return previews.displayed(key, current ?: task)
    }

    internal fun buddyPreview(row: RosterBuddy): String {
        val current = selected ?: return row.detail
        if (!readingBuddy || page != Page.CHAT || row.computer?.id != computer?.id ||
            row.buddy?.sessionId != current.id) return row.detail
        return previews.displayed(keyFor(current.id), current).ifBlank { row.detail }
    }
    private val drafts = mutableMapOf<RecentHistory.Key, String>()
    private val taskTags = mutableStateMapOf<RecentHistory.Key, List<BuddyReference>>()
    private val plugins = mutableMapOf<RecentHistory.Key, ComposerPlugin>()
    private var loginJob: Job? = null
    private var devicesJob: Job? = null
    private var linkJob: Job? = null
    private var linkTarget: String? = null
    private var retryWait: CompletableDeferred<Unit>? = null
    private var backgroundJob: Job? = null
    private var api: TaskApi? = null
    private var listJob: Job? = null
    private var historyJob: Job? = null
    private var workerListJob: Job? = null
    private var workerListLeadId: String? = null
    private var workerLoadDebounce: Job? = null
    private var workerJob: Job? = null
    private var workerHistoryJob: Job? = null
    private var workerRefreshJob: Job? = null
    private var workerPollJob: Job? = null
    private var workerHistoryDue = false
    private var workerSubscribed = false
    private var workerOwner: String? = null
    private var workerSource: String? = null
    private var workerLeadRpc: TaskRpc? = null
    private var workerTargetRpc: TaskRpc? = null
    private val workerTracker = WorkerPreviewTracker()
    private val workerInput = WorkerInterventionEngine(viewModelScope, fileTransferAllowed = { encrypted })
    private val workerInteractions = WorkerInteractions(viewModelScope)
    internal val workerQuestions get() = workerInteractions.state
    private val visibleQuestions get() = if (workerPreview == null) questions else workerQuestions
    private val workerActivity = OrcaWorkerActivityStore()
    private val taskRunningOverlay = OrcaTaskRunningOverlay()
    private val allDevicesSyncPlanner = OrcaBoardSyncPlanner()
    private val allDevicesSyncWake = Channel<Unit>(Channel.CONFLATED)
    private var allDevicesSyncJob: Job? = null
    private var allDevicesSyncScope: Pair<String, Boolean>? = null
    private var boardIdentityEpoch = 0L
    private var collectionEpoch = 0L
    private var visibleTaskBoards = 0
    private val taskBoardVisible get() = visibleTaskBoards > 0
    private var workerActivitySyncRequested = false
    private var urgentListQueued = false
    private var pushHistoryRefresh = false
    private var pushListRefresh = false
    private var listRefreshQueued = false
    private var boardReadSequence = 0L
    private val boardReadGeneration = mutableMapOf<String, Long>()
    private var subscription: Job? = null
    private var pendingRefresh: Job? = null
    private var pendingRefreshDeadline = 0L
    private var pendingRefreshUrgent = false
    private var sendingJob: Job? = null
    private var editJob: Job? = null
    private var titleRevision = 0L
    private var metadataRevision = 0L
    internal var liveId by mutableStateOf<String?>(null)
        private set
    private var historyDue = false
    private var initialHistoryRead = false
    private var openingHistory: OpeningHistory? = null
    internal var questions by mutableStateOf<QuestionState?>(null)
        private set
    private var foreground by mutableStateOf(true)
    private var sessionSubscribed by mutableStateOf(false)
    private var listSubscribed by mutableStateOf(false)
    private val listWindow = RefreshWindow()
    private val historyWindow = RefreshWindow()
    private var resumeRead = false
    private var restoreOpen = false

    internal var savedAccounts by mutableStateOf(emptyList<AccountChoice>())
        private set
    internal var memberships by mutableStateOf(emptyList<AccountChoice>())
        private set
    private var membershipResult: CompletableDeferred<String>? = null

    init {
        // Clean up an interrupted disable even if the previous process exited before I/O finished.
        if (!keepHistory) clearHistoryCache()
        conversations.companionSource = ::observeCompanion
        auth.chooseMembership = { choices ->
            withContext(Dispatchers.Main.immediate) {
                val result = CompletableDeferred<String>()
                memberships = choices
                membershipResult = result
                try { result.await() } finally {
                    if (membershipResult === result) {
                        memberships = emptyList()
                        membershipResult = null
                    }
                }
            }
        }
        loginJob = viewModelScope.launch {
            try {
                savedAccounts = auth.savedAccounts()
                if (auth.accessToken() == null) {
                    savedAccounts = auth.savedAccounts()
                    page = Page.LOGIN
                } else signedIn()
            } catch (e: Exception) {
                ensureActive()
                if (savedAccounts.isNotEmpty() && auth.accountId == null) {
                    optional { auth.pauseAccount() }
                }
                loginError = explain(e)
                page = Page.LOGIN
            }
        }
    }

    fun google(open: (String) -> Unit) = signIn(tr(R.string.lite_google_continue)) {
        auth.loginGoogle(open)
    }
    fun qr(url: String) = signIn(tr(R.string.lite_verifying_code)) {
        auth.loginQr(url) { busy = tr(R.string.lite_verify_device) }
    }
    fun email(address: String, code: String) = signIn(tr(R.string.lite_signing_in)) { auth.loginEmail(address, code) }
    suspend fun code(address: String, captcha: suspend () -> String) {
        if (busy != null) return
        val request = currentCoroutineContext().job
        loginJob = request
        loginError = null
        busy = tr(R.string.lite_request_code)
        try {
            auth.requestEmailCode(address, captcha())
            sentTo = address.trim()
            notices.trySend(tr(R.string.lite_check_email))
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            loginError = explain(e)
        } finally {
            if (loginJob === request) {
                loginJob = null
                busy = null
            }
        }
    }

    fun cancelLogin() {
        if (signingOut || page != Page.LOGIN) return
        val operation = loginJob ?: return
        loginJob = null
        signingOut = true
        viewModelScope.launch {
            try {
                operation.cancelAndJoin()
                // A cancellation can race a committed token rotation. Do not leave a hidden active login.
                if (auth.accountId != null) {
                    auth.pauseAccount()
                    savedAccounts = auth.savedAccounts()
                }
            } catch (e: Exception) {
                ensureActive()
                loginError = explain(e)
            } finally {
                busy = null
                signingOut = false
            }
        }
    }
    private fun signIn(label: String, action: suspend () -> Unit) {
        if (busy != null) return
        busy = label
        loginError = null
        loginJob = viewModelScope.launch {
            try {
                action()
                ensureActive()
                signedIn()
            } catch (e: Exception) {
                ensureActive()
                loginError = explain(e)
            } finally { if (isActive) busy = null }
        }
    }

    private suspend fun signedIn() {
        buddyPositions.restore()
        savedAccounts = emptyList()
        account = auth.account ?: "Cindy"
        NoticeBackground.onLogin(getApplication(), noticeSession(), foreground)
        viewModelScope.launch { optional { auth.refreshPortrait() } }
        sentTo = null
        tab = Tab.TASKS
        chooseScope(null)
        conversations.refreshRoster()
    }

    internal fun chooseMembership(id: String) {
        if (memberships.any { it.id == id }) membershipResult?.complete(id)
    }

    internal fun resumeAccount(id: String) {
        if (page != Page.LOGIN || busy != null || savedAccounts.none { it.id == id }) return
        signingOut = true
        busy = tr(R.string.lite_signing_in)
        loginError = null
        loginJob = viewModelScope.launch {
            try {
                auth.resumeAccount(id)
                ensureActive()
                signedIn()
            } catch (e: Exception) {
                ensureActive()
                optional { savedAccounts = auth.savedAccounts() }
                loginError = explain(e)
            } finally {
                signingOut = false
                busy = null
            }
        }
    }

    internal fun forgetAccount(id: String) {
        if (page != Page.LOGIN || busy != null || savedAccounts.none { it.id == id }) return
        busy = tr(R.string.lite_signing_out)
        signingOut = true
        viewModelScope.launch {
            try {
                auth.forgetAccount(id)
                boardFilters.forget(id)
                savedAccounts = auth.savedAccounts()
                loginError = null
            } catch (e: Exception) {
                ensureActive()
                loginError = explain(e)
            } finally {
                busy = null
                signingOut = false
            }
        }
    }

    fun logout() = leaveAccount(false)
    internal fun switchAccount() = leaveAccount(true)

    private fun leaveAccount(keep: Boolean) {
        if (signingOut) return
        val leaving = auth.accountId
        signingOut = true
        NoticeBackground.onLogout(getApplication())
        conversations.clear()
        buddyPositions.clear()
        imageCache.clear()
        if (keep) cardActions.clearInputs() else cardActions.clear()
        previews.clear()
        rates.clear()
        drafts.clear()
        taskTags.clear()
        plugins.clear()
        forgetBoards()
        loginJob?.cancel()
        loginJob = null
        disconnect()
        devicesJob?.cancel()
        computers = emptyList()
        phones = emptyList()
        account = ""
        loginError = null
        page = Page.LOGIN
        busy = tr(if (keep) R.string.accounts_switch else R.string.lite_signing_out)
        viewModelScope.launch {
            try {
                if (keep) auth.pauseAccount() else {
                    if (leaving != null) boardFilters.forget(leaving)
                    auth.logout()
                }
                savedAccounts = auth.savedAccounts()
            } catch (e: Exception) {
                ensureActive()
                loginError = explain(e)
            } finally {
                busy = null
                signingOut = false
            }
        }
    }

    var devicesLoading by mutableStateOf(false)
        private set
    var devicesIssue by mutableStateOf<String?>(null)
        private set

    // This index outlives individual relay connections. A scope change must not discard it.
    private fun forgetBoards() {
        taskReads.values.toList().forEach { it.cancel() }
        taskReads.clear()
        clearHistoryCache()
        boardStage = BoardStage.IDLE
        boardElapsed = 0L
        boardFaults = emptyList()
        boardProgress = null
        searchStore.clear()
        boardFilters.reset()
        activeArchiveLeases.clear()
        cancelArchives()
        archives = emptyList()
        stopUsage()
        usage = emptyList()
        usageIssue = null
        lastUsage = 0L
        sentImages.clear()
        workerActivity.clear()
        taskRunningOverlay.clear()
        boardAttentionOverlay.clear()
        boardIdentityEpoch++
        stopAllDevicesSync()
        allDevicesSyncPlanner.reset(clearHistory = true)
        boardReadGeneration.clear()
        workerActivitySyncRequested = false
        urgentListQueued = false
        pushHistoryRefresh = false
        pushListRefresh = false
        listRefreshQueued = false
        collected = emptyList()
        localRoster = emptyMap()
        restoredBoards = false
        boardWindow = BoardRefreshWindow()
        retryComputers = emptySet()
        collectionInterrupted = false
        diskWrite?.cancel()
        viewModelScope.launch(boardIo) { boardDisk.clear() }
    }

    private fun saveBoards() {
        val owner = auth.accountId ?: return
        val agentNet = encrypted
        val boards = collected
        diskWrite?.cancel()
        diskWrite = viewModelScope.launch {
            delay(500)
            withContext(boardIo) { boardDisk.write(owner, agentNet, boards) }
        }
    }

    private fun cacheCurrent() {
        val pc = computer ?: return
        if (allDevices || !connected || !pc.enabled || !pc.online) return
        val authorized = computers.firstOrNull { it.id == pc.id && it.enabled && it.online } ?: return
        val current = BoardSnapshot(authorized, tasks, attention, inboxError != null, unreadRuns).withoutPrivateRooms(buddies)
        if (buddies.isNotEmpty() && localRoster[pc] != buddies)
            localRoster = localRoster.filterKeys { it.id != pc.id } + (pc to buddies)
        if (collected.firstOrNull { it.computer.id == pc.id } == current) return
        collected = collected.filterNot { it.computer.id == pc.id } + current
        saveBoards()
    }

    private fun restrictBoards(roster: List<Computer>) {
        archives = archives.filter { board -> roster.any { it.id == board.computer.id && it.enabled && it.online } }
        usage = usage.filter { result -> roster.any { it.id == result.computer.id && it.enabled && it.online } }
        val availableIds = roster.availableDesktops().mapTo(hashSetOf()) { it.id }
        workerActivity.retainDevices(availableIds)
        taskRunningOverlay.retainDevices(availableIds)
        boardAttentionOverlay.retainDevices(availableIds)
        allDevicesSyncPlanner.retainDevices(availableIds)
        boardReadGeneration.keys.retainAll(availableIds)
        val allowed = mergeBoards(roster, collected)
        if (allowed.size < collected.size) {
            sentImages.clear()
            val allowedIds = roster.filter { it.enabled }.mapTo(hashSetOf()) { it.id }
            val revoked = collected.map { it.computer.id }.filterNot { it in allowedIds }
            if (revoked.isNotEmpty()) {
                auth.accountId?.let { owner -> imageDisk.revoke(owner, revoked) }
                clearHistoryCache()
            }
            cardActions.clearInputs()
            previews.clear()
            collected = allowed
            saveBoards()
        } else collected = allowed
        val people = localRoster.entries.associate { it.key.id to it.value }
        localRoster = allowed.mapNotNull { board ->
            people[board.computer.id]?.let { board.computer to it }
        }.toMap()
    }

    private fun revokeBoard(id: String, accessLost: Boolean = true) {
        // A Worker record may also depend on a second, remote execution computer.
        if (accessLost) {
            if (collected.none { it.computer.id == id }) clearHistoryCache()
            computers = computers.map { if (it.id == id) it.copy(enabled = false) else it }
        }
        workerActivity.clearDevice(id)
        taskRunningOverlay.clearDevice(id)
        boardAttentionOverlay.clearDevice(id)
        boardIdentityEpoch++
        allDevicesSyncPlanner.clearDevice(id)
        boardReadGeneration.remove(id)
        restrictBoards(computers)
        if (computer?.id == id) {
            disconnect(resetScope = false)
            origins.clear()
            verifyingLink = false
            consumeTarget()
            page = Page.TASKS
            allDevices = true
            collectionIssue = tr(R.string.lite_device_changed)
        }
    }

    private fun checkEnrollment(error: Exception) {
        if (!error.enrollmentRevoked()) return
        forgetBoards()
        cardActions.clearInputs()
        previews.clear()
        rates.clear()
        computers = emptyList()
        phones = emptyList()
        disconnect()
        page = Page.TASKS
        allDevices = true
        collectionIssue = explain(error)
    }

    internal var usage by mutableStateOf(emptyList<UsageSnapshot>())
        private set
    internal var usageLoading by mutableStateOf(false)
        private set
    internal var usageIssue by mutableStateOf<String?>(null)
        private set
    private var usageJob: Job? = null
    private var lastUsage = 0L

    internal fun stopUsage() {
        usageJob?.cancel()
        usageJob = null
        usageLoading = false
    }

    /** This view has its own scope. It must never switch the task's selected computer. */
    internal fun refreshUsage(force: Boolean = false) {
        val owner = auth.accountId ?: return
        if (tab != Tab.PROFILE || usageJob?.isActive == true) return
        if (!force && lastUsage != 0L && android.os.SystemClock.elapsedRealtime() - lastUsage < 60_000L &&
            usage.isNotEmpty() && usageIssue == null && usage.none { it.error != null }) return
        val protocol = encrypted
        usageLoading = true
        usageIssue = null
        usageJob = viewModelScope.launch {
            try {
                val roster = if (protocol) identity.open().use { account -> account.peers.map { it.computer } }
                    else directory.computers()
                ensureActive()
                if (owner != auth.accountId || encrypted != protocol) return@launch
                val targets = roster.filter { it.online && it.enabled }.distinctBy { it.id }
                val previous = usage.associateBy { it.computer.id }
                val current = mutableListOf<UsageSnapshot>()
                usage = targets.mapNotNull { previous[it.id] }
                if (targets.isEmpty()) usageIssue = tr(R.string.lite_no_computers)
                for ((index, pc) in targets.withIndex()) {
                    val result = try {
                        withTimeoutOrNull(12_000L) {
                            val active = sessionRpc?.takeIf { connected && computer?.id == pc.id }
                            if (active != null) UsageApi(active).load(pc)
                            else withBoardLink(pc) { UsageApi(it).load(pc) }
                        } ?: UsageSnapshot(pc, error = tr(R.string.lite_computer_timeout))
                    } catch (error: Exception) {
                        ensureActive()
                        if (error is LoginRequired || error.enrollmentRevoked()) throw error
                        if (error is LinkError && error.code in revokedCodes) {
                            revokeBoard(pc.id)
                            UsageSnapshot(pc, error = tr(R.string.lite_access_changed))
                        } else UsageSnapshot(pc, error = tr(R.string.lite_usage_unavailable))
                    }
                    ensureActive()
                    if (owner != auth.accountId || encrypted != protocol) return@launch
                    current.add(result)
                    usage = current + targets.drop(index + 1).mapNotNull { previous[it.id] }
                }
                lastUsage = android.os.SystemClock.elapsedRealtime()
            } catch (e: LoginRequired) {
                ensureActive()
                logout()
                loginError = e.message
            } catch (e: Exception) {
                ensureActive()
                checkEnrollment(e)
                usageIssue = tr(R.string.lite_usage_refresh_failed)
            } finally {
                if (isActive) usageLoading = false
            }
        }
    }

    internal suspend fun refreshComputersAndWait() {
        if (devicesJob?.isActive != true) refreshComputers()
        devicesJob?.join()
    }

    fun refreshComputers() {
        devicesJob?.cancel()
        devicesLoading = true
        devicesIssue = null
        val owner = auth.accountId
        val protocol = encrypted
        devicesJob = viewModelScope.launch {
            try {
                val available = if (protocol) identity.open().use { account ->
                    phones = account.phones
                    account.peers.map { it.computer }
                } else directory.computers()
                ensureActive()
                if (owner != auth.accountId || protocol != encrypted) return@launch
                computers = available
                restrictBoards(computers)
                if (allDevices) ensureAllDevicesSync()
                computer?.let { pc ->
                    val authorized = computers.singleOrNull { it.id == pc.id && it.enabled }
                    if (authorized?.online != true) revokeBoard(pc.id, accessLost = authorized == null)
                }
            } catch (e: LoginRequired) {
                ensureActive()
                if (owner != auth.accountId || protocol != encrypted) return@launch
                logout()
                loginError = e.message
            } catch (e: Exception) {
                ensureActive()
                checkEnrollment(e)
                devicesIssue = explain(e)
            } finally { if (isActive) devicesLoading = false }
        }
    }

    fun chooseScope(pc: Computer?) {
        if (pc != null) {
            choose(pc)
            tab = Tab.TASKS
            return
        }
        if (allDevices && page == Page.TASKS) {
            ensureAllDevicesSync()
            return
        }
        devicesJob?.cancel()
        disconnect()
        allDevices = true
        tab = Tab.TASKS
        page = Page.TASKS
        collectAll()
    }

    private fun retryAfterResume() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (boardWindow.expired(now)) collectAll()
        else if (retryComputers.isNotEmpty() && now - failedAt >= 15_000) collectAll(retryOnly = retryComputers)
    }

    fun retryBoardReads() {
        if (allDevices && page == Page.TASKS) collectAll(retryOnly = retryComputers)
    }

    private fun beginBoardRead(deviceId: String): Long {
        val sequence = ++boardReadSequence
        boardReadGeneration[deviceId] = sequence
        return sequence
    }

    private fun isLatestBoardRead(deviceId: String, sequence: Long): Boolean =
        boardReadGeneration[deviceId] == sequence

    private fun collectAll(retryOnly: Set<String> = emptySet()) {
        if (collectionJob?.isActive == true || sending) return
        collectionEpoch++
        allDevicesSyncJob?.cancel()
        allDevicesSyncJob = null
        collectionInterrupted = false
        retryComputers = emptySet()
        loading = true
        boardStage = BoardStage.DIRECTORY
        boardStarted = android.os.SystemClock.elapsedRealtime()
        boardFaults = emptyList()
        boardProgress = null
        collectionIssue = null
        val owner = auth.accountId
        val protocol = encrypted
        collectionJob = viewModelScope.launch {
            var firstAccount: AgentAccount? = null
            try {
                val archive = if (owner != null && !restoredBoards) async(boardIo) {
                    boardDisk.read(owner, protocol)
                } else null
                // The authenticated directory already owns an unused engine. Transfer it
                // to the first link only. Every subsequent peer gets a fresh engine.
                val roster = if (protocol) {
                    val account = identity.open()
                    firstAccount = account
                    phones = account.phones
                    account.peers.map { it.computer }
                } else directory.computers()
                val disk = archive?.await().orEmpty()
                ensureActive()
                if (owner != auth.accountId || protocol != encrypted) return@launch
                computers = roster
                restoredBoards = true
                if (disk.isNotEmpty()) {
                    collected = mergeBoards(roster, disk, collected).withWorkerActivity()
                    for (board in collected) for (task in board.tasks) {
                        previews.resolve(RecentHistory.Key(owner.orEmpty(), board.computer.id, task.id), task)
                    }
                }
                restrictBoards(roster)
                val targets = if (retryOnly.isEmpty()) roster else roster.filter { pc ->
                    pc.id in retryOnly || collected.none { it.computer.id == pc.id }
                }
                var failures = emptyList<BoardFailure>()
                val count = targets.availableDesktops().size
                val boardReads = mutableMapOf<String, Long>()
                var attempt = 0
                collectBoards(targets, read = { pc ->
                    boardStage = BoardStage.CONNECT
                    attempt++
                    boardProgress = when {
                        attempt > count -> tr(R.string.board_reconnecting)
                        count > 1 -> tr(R.string.board_sync_progress, attempt, count)
                        else -> null
                    }
                    val account = firstAccount
                    firstAccount = null
                    withBoardLink(pc, account) { link ->
                        connected()
                        boardStage = BoardStage.LIST
                        val known = localRoster.entries.firstOrNull { it.key.id == pc.id }?.value.orEmpty()
                        val snapshotAt = android.os.SystemClock.elapsedRealtime()
                        val boardRead = beginBoardRead(pc.id)
                        boardReads[pc.id] = boardRead
                        val liveRevision = taskRunningOverlay.revision(pc.id)
                        val liveAttentionRev = boardAttentionOverlay.revision(pc.id)
                        val previewEpoch = previews.epoch
                        val taskPage = TaskApi(link, pc.id).page()
                        val now = android.os.SystemClock.elapsedRealtime()
                        ensureActive()
                        if (owner != auth.accountId || protocol != encrypted) {
                            throw CancellationException("account changed")
                        }
                        if (!isLatestBoardRead(pc.id, boardRead) ||
                            computers.none { it.id == pc.id && it.enabled && it.online }) {
                            return@withBoardLink collected.firstOrNull { it.computer.id == pc.id }
                                ?: BoardSnapshot(pc, emptyList(), emptyList(), inboxUnavailable = true)
                        }
                        workerActivity.updateSnapshot(pc.id, taskPage.workers, snapshotAt, now)
                        val sessions = workerActivity.applyTasks(pc.id,
                            taskRunningOverlay.overlay(pc.id, taskPage.tasks, liveRevision)).map {
                            val key = RecentHistory.Key(owner.orEmpty(), pc.id, it.id)
                            observe(key, it)
                            previews.resolve(key, it, readEpoch = previewEpoch)
                        }
                        val old = collected.firstOrNull { it.computer.id == pc.id }
                        val previous = old?.tasks.orEmpty().associateBy { it.id }
                        val visibleIds = sessions.mapTo(hashSetOf()) { it.id }
                        val primary = BoardSnapshot(pc, sessions.map { it.withCachedBuddy(previous[it.id]) },
                            old?.attention.orEmpty().filter { it.taskId in visibleIds },
                            inboxUnavailable = true,
                            unreadRuns = old?.unreadRuns.orEmpty().filterKeys { it in visibleIds }).withoutPrivateRooms(known)
                        val appliedPrimary = boardAttentionOverlay.overlay(pc.id, primary, liveAttentionRev)
                            .let { it.copy(tasks = workerActivity.applyTasks(pc.id, it.tasks)) }
                        publish(appliedPrimary) { snapshot ->
                            if (owner != auth.accountId || protocol != encrypted ||
                                !isLatestBoardRead(pc.id, boardRead) ||
                                computers.none { it.id == pc.id && it.enabled && it.online }) return@publish
                            boardStage = BoardStage.DETAILS
                            collected = mergeBoards(computers, collected, listOf(snapshot)).withWorkerActivity()
                            saveBoards()
                        }
                        var alertsMeta: TaskAlerts? = null
                        WorkspaceApi(link).enrichBoard(pc, sessions, known, old,
                            onAlerts = { alertsMeta = it }
                        ) { list ->
                            if (owner != auth.accountId || protocol != encrypted ||
                                !isLatestBoardRead(pc.id, boardRead) ||
                                computers.none { it.id == pc.id && it.enabled && it.online }) return@enrichBoard
                            val latest = localRoster.entries.firstOrNull { it.key.id == pc.id }?.value ?: known
                            val restored = buddyPositions.local(owner, pc.id, list.withReadPositions(latest))
                            localRoster = localRoster.filterKeys { it.id != pc.id } + (pc to restored)
                            preloadBuddyAvatars(getApplication(), list.map { it.avatar })
                        }.let { snapshot ->
                            ensureActive()
                            if (owner != auth.accountId || protocol != encrypted) {
                                throw CancellationException("account changed")
                            }
                            if (!isLatestBoardRead(pc.id, boardRead) ||
                                computers.none { it.id == pc.id && it.enabled && it.online }) {
                                return@withBoardLink collected.firstOrNull { it.computer.id == pc.id } ?: appliedPrimary
                            }
                            val withRunning = snapshot.copy(tasks = workerActivity.applyTasks(pc.id,
                                taskRunningOverlay.overlay(pc.id, snapshot.tasks, liveRevision)))
                            val updated = boardAttentionOverlay.overlay(pc.id, withRunning, liveAttentionRev)
                            taskRunningOverlay.pruneThrough(pc.id, liveRevision)
                            val meta = alertsMeta
                            boardAttentionOverlay.pruneThrough(
                                pc.id, liveAttentionRev,
                                pruneAlerts = meta != null && !meta.incomplete,
                                pruneRuns = meta?.runsAuthoritative == true
                            )
                            allDevicesSyncPlanner.noteCollected(pc.id, android.os.SystemClock.elapsedRealtime())
                            updated
                        }
                    }
                }) { snapshots, failed ->
                    if (owner != auth.accountId || protocol != encrypted) return@collectBoards
                    for (failure in failed) {
                        allDevicesSyncPlanner.noteFailed(failure.computer.id, android.os.SystemClock.elapsedRealtime())
                        if (failure.fault == BoardFault.ACCESS && computers.any { it.id == failure.computer.id && it.enabled })
                            revokeBoard(failure.computer.id)
                        if (failure.fault == BoardFault.OFFLINE && computers.any { it.id == failure.computer.id && it.online }) {
                            computers = computers.map { if (it.id == failure.computer.id) it.copy(online = false) else it }
                            restrictBoards(computers)
                        }
                    }
                    failures = failed
                    boardFaults = failed.map { it.fault }
                    val validSnapshots = snapshots.filter { snap ->
                        val id = snap.computer.id
                        val seq = boardReads[id]
                        seq != null && isLatestBoardRead(id, seq) &&
                            computers.any { it.id == id && it.enabled && it.online }
                    }
                    collected = mergeBoards(computers, collected, validSnapshots).withWorkerActivity()
                }
                ensureActive()
                saveBoards()
                retryComputers = failures.filter { it.fault.retry }.mapTo(mutableSetOf()) { it.computer.id }
                failedAt = android.os.SystemClock.elapsedRealtime()
                boardWindow.finished(failedAt, retryOnly.isNotEmpty())
                boardStage = if (failures.isEmpty()) BoardStage.DONE else BoardStage.FAILED
                inboxError = if (collected.any { board -> board.inboxUnavailable &&
                    failures.none { it.computer.id == board.computer.id } }) tr(R.string.lite_inbox_partial) else null
                collectionIssue = when {
                    failures.isNotEmpty() -> failures.summary(collected)
                    collected.isEmpty() -> tr(R.string.lite_no_remote)
                    else -> null
                }
            } catch (e: LoginRequired) {
                ensureActive()
                if (owner != auth.accountId || protocol != encrypted) return@launch
                logout()
                loginError = e.message
            } catch (e: Exception) {
                ensureActive()
                checkEnrollment(e)
                boardStage = BoardStage.FAILED
                collectionIssue = explain(e)
            } finally {
                firstAccount?.close()
                if (isActive) {
                    boardElapsed = android.os.SystemClock.elapsedRealtime() - boardStarted
                    boardProgress = null
                    loading = false
                    viewModelScope.launch {
                        yield()
                        if (allDevices) ensureAllDevicesSync()
                    }
                }
            }
        }
    }

    private class Peer(val link: DeviceLink, val account: AgentAccount?) : AutoCloseable {
        override fun close() {
            link.close()
            account?.close()
        }
    }

    private val links = PeerLinks<Peer>(
        uplink = { if (foreground && !signingOut && encrypted) it.link.uplink else null },
        park = { it.link.park() },
        resume = { it.link.resume() },
        retire = { try { it.link.retire() } finally { it.close() } },
        usable = { it.link.isOpen }
    )

    private suspend fun <T> withPeer(
        pc: Computer, initial: AgentAccount? = null, force: Boolean = false, block: suspend (DeviceLink) -> T
    ): T {
        var unused = initial
        try {
            val owner = auth.accountId ?: throw LoginRequired()
            val key = PeerLinks.Key(owner, auth.deviceId, pc.id, encrypted)
            fun checkIdentity() {
                if (auth.accountId != key.owner || auth.deviceId != key.phone || encrypted != key.encrypted)
                    throw CancellationException("Session changed")
            }
            return links.use(key, open = {
                checkIdentity()
                val link = DeviceLink(http, key.phone, pc.id, "${Build.MODEL} · Cindy Lite")
                var agent: AgentAccount? = null
                try {
                    if (key.encrypted) {
                        val account = unused ?: identity.open()
                        unused = null
                        agent = account
                        checkIdentity()
                        link.connectEncrypted(account)
                    } else {
                        val token = auth.accessToken(force) ?: throw LoginRequired()
                        checkIdentity()
                        identity.legacySigner().use { link.connect(token, it) }
                    }
                    Peer(link, agent)
                } catch (e: Throwable) {
                    link.close()
                    agent?.close()
                    throw e
                }
            }) { connection ->
                checkIdentity()
                block(connection.link)
            }
        } finally {
            unused?.close()
        }
    }

    private suspend fun <T> withBoardLink(
        pc: Computer, initial: AgentAccount? = null, block: suspend (TaskRpc) -> T
    ): T {
        val owner = auth.accountId
        val protocol = encrypted
        val epoch = boardIdentityEpoch
        return withPeer(pc, initial) { link ->
            val detach = if (owner != null && allDevices) {
                link.addAttentionTap { push, _ ->
                    val data = push.data as? org.json.JSONObject ?: return@addAttentionTap
                    viewModelScope.launch {
                        if (!shouldAcceptBufferedAttentionPush(
                                pushValid = link.pushValid,
                                sameSession = sessionRpc === link,
                                sameAccountAndProtocol = auth.accountId == owner && encrypted == protocol,
                                sameGeneration = boardIdentityEpoch == epoch,
                                deviceAvailable = computers.any { it.id == pc.id && it.enabled && it.online },
                                foreground = foreground,
                                allDevices = allDevices,
                                signingOut = signingOut
                            )
                        ) return@launch
                        if (applyBoardAttentionPush(pc.id, push.channel, data, interruptSync = false) &&
                            push.channel == "maker:interaction-dismissed") {
                            noteDevicesBoardChanged(pc.id, interruptActive = false)
                        }
                    }
                }
            } else {
                {}
            }
            try {
                block(link)
            } finally {
                detach()
            }
        }
    }

    internal val searchStore = SearchStore()
    internal val searchScope: SearchScope?
        get() {
            val owner = auth.accountId ?: return null
            if (signingOut || tab != Tab.TASKS || inTaskLink || readingBuddy ||
                page != Page.TASKS && page != Page.CHAT) return null
            val device = if (allDevices) null else computer?.id ?: return null
            val targets = computers.availableDesktops().filter { device == null || it.id == device }
            return SearchScope(owner, encrypted, device, targets)
        }

    internal suspend fun searchComputer(
        expected: SearchScope, pc: Computer, keyword: String, archived: Boolean
    ): List<BoardSearchHit> {
        fun checkAccess() {
            if (!foreground || searchScope != expected || pc !in expected.desktops) throw LoginRequired()
        }
        checkAccess()
        suspend fun read(rpc: TaskRpc): List<TaskContentHit> {
            checkAccess()
            return withContext(Dispatchers.Default) {
                rpc.searchTaskContent(keyword, pc.id, expected.owner, archived)
            }
        }
        val active = sessionRpc?.takeIf { connected && computer?.id == pc.id }
        val rows = if (active != null) read(active) else withBoardLink(pc) { read(it) }
        currentCoroutineContext().ensureActive()
        checkAccess()
        val reserved = buddyLists.entries.firstOrNull { it.key.id == pc.id }?.value.orEmpty()
            .mapNotNullTo(hashSetOf()) { it.sessionId }
        return rows.filterNot { it.task.id in reserved }
            .map { BoardSearchHit(pc, it.task, it.snippet, it.clientId, expected, keyword) }
    }

    internal fun openSearchHit(hit: BoardSearchHit) {
        val scope = searchScope ?: return
        if (hit.scope != scope || !foreground || sending || page != Page.TASKS && !canSwitchTask) return
        val target = scope.desktops.singleOrNull { it.id == hit.computer.id } ?: return
        val id = hit.task.id
        if (buddyLists.any { (pc, list) -> pc.id == target.id && list.any { it.sessionId == id } }) return
        if (page == Page.CHAT && selected?.id == id && computer?.id == target.id) {
            messageTarget = hit.clientId?.let { MessageTarget(it, hit.keyword) }
            return
        }
        val listed = (if (hit.task.archived) archivedBoards else boards).singleOrNull { it.computer.id == target.id }
            ?.tasks?.singleOrNull { it.id == id }
        selected?.let { publishTask(previews.resolve(keyFor(it.id), it, messages, live, readEpoch = 0)) }
        if (allDevices) {
            collectionInterrupted = collectionJob?.isActive == true
            devicesJob?.cancel()
        }
        depart(target)
        messageTarget = hit.clientId?.let { MessageTarget(it, hit.keyword) }
        loading = true
        verifyingLink = listed == null
        enterTask(listed ?: hit.task, false, ChatVisit())
        if (!connected) startLink()
    }

    internal class AutomationLink(
        val key: RecentHistory.Key, val host: Computer, val visit: ChatVisit, val message: String,
        val origin: AutomationOrigin, val encrypted: Boolean
    )

    internal fun automationLink(message: String, origin: AutomationOrigin): AutomationLink? {
        val task = selected ?: return null
        val host = computer ?: return null
        if (origin.id == null || page != Page.CHAT || workerPreview != null ||
            messages.none { it.id == message && it.automation == origin }) return null
        return AutomationLink(keyFor(task.id), host, visit, message, origin, encrypted)
    }

    // A task link never borrows the profile's selected host or reconnects on a different PC.
    private fun linked(link: AutomationLink, pc: Computer, rpc: TaskRpc): Boolean =
        foreground && connected && !signingOut && !verifyingLink && !readingBuddy && workerPreview == null &&
            page == Page.CHAT && visit === link.visit && sessionRpc === rpc && link.encrypted == encrypted &&
            selected?.let { keyFor(it.id) } == link.key && link.key.source == pc.id &&
            link.key.owner.isNotBlank() && computers.any { it.id == pc.id && it.enabled && it.online } &&
            messages.any { it.id == link.message && it.automation == link.origin }

    internal suspend fun runAutomation(pc: Computer, schedule: Automation, link: AutomationLink? = null): TriggerResult {
        if (link != null) {
            val rpc = sessionRpc ?: return TriggerResult.STALE
            if (schedule.id != link.origin.id) return TriggerResult.STALE
            return AutomationApi(rpc).runNow(schedule) { linked(link, pc, rpc) }
        }
        val owner = auth.accountId ?: return TriggerResult.STALE
        val protocol = encrypted
        fun visible() = foreground && owner == auth.accountId && protocol == encrypted &&
            tab == Tab.PROFILE && page == Page.TASKS && computers.any { it.id == pc.id && it.enabled && it.online }
        if (!visible()) return TriggerResult.STALE
        return readProfileDevice(pc) { rpc -> AutomationApi(rpc).runNow(schedule, ::visible) }
    }

    internal suspend fun <T> readAutomations(
        pc: Computer, link: AutomationLink? = null, read: suspend (TaskRpc) -> T
    ): T {
        if (link == null) return readProfileDevice(pc, read)
        val rpc = sessionRpc ?: throw IOException()
        if (!linked(link, pc, rpc)) throw IOException()
        val result = read(rpc)
        currentCoroutineContext().ensureActive()
        if (!linked(link, pc, rpc)) throw IOException()
        return result
    }

    /** Open a verified link to the partner's own authorized computer for its model settings. */
    internal suspend fun <T> withBuddyDevice(
        pc: Computer, target: BuddyModelTarget, read: suspend (TaskRpc) -> T
    ): T = withBoundBuddyDevice(pc, target, read)

    /** Creation has no actor until its receipt is confirmed. Keep that scope separate
     * from existing buddies and check the opaque action's resource immediately before use. */
    internal suspend fun <T> withBuddyCreationDevice(
        pc: Computer, read: suspend (TaskRpc) -> T
    ): T = withBoundBuddyDevice(pc, null, read)

    internal suspend fun buddyDestinations(pc: Computer, target: BuddyModelTarget): List<BuddyDestination> =
        withBuddyDevice(pc, target) { it.buddyHomes(pc.id, auth.deviceId) }

    internal suspend fun switchBuddyHome(
        pc: Computer, target: BuddyModelTarget, destination: BuddyDestination,
        choice: BuddyBusyChoice?, verifyOnly: Boolean
    ): BuddyMoveResult {
        val actor = conversations.target?.actor?.takeIf {
            it.id == target.actorId && it.externalId == target.botId && it.homeDeviceId == pc.id
        } ?: return BuddyMoveResult.CHANGED
        if (conversations.hasTransientDraft || conversations.sending) return BuddyMoveResult.CHANGED
        val originalVisit = visit
        val owner = auth.accountId ?: return BuddyMoveResult.CHANGED
        var fresh: CompanionActor? = null
        val readHome: suspend () -> String? = {
            fresh = conversations.roomActorNow(actor)
            fresh?.homeDeviceId
        }
        val result = if (verifyOnly) {
            when (readHome()) {
                destination.id -> BuddyMoveResult.MOVED
                pc.id, null -> BuddyMoveResult.UNKNOWN
                else -> BuddyMoveResult.CHANGED
            }
        } else withBuddyDevice(pc, target) {
            it.requestBuddyMove(target, auth.deviceId, destination, choice, readHome)
        }
        if (result != BuddyMoveResult.MOVED) return result
        val confirmed = fresh ?: return BuddyMoveResult.UNKNOWN
        currentCoroutineContext().ensureActive()
        if (auth.accountId != owner || visit !== originalVisit || page != Page.ROOM || !foreground ||
            !conversations.adoptMovedActor(actor, confirmed)) return BuddyMoveResult.UNKNOWN
        refreshPeople()
        return BuddyMoveResult.MOVED
    }

    private suspend fun <T> withBoundBuddyDevice(
        pc: Computer, target: BuddyModelTarget?, read: suspend (TaskRpc) -> T
    ): T {
        val owner = auth.accountId ?: throw LoginRequired()
        val phone = auth.deviceId
        val protocol = encrypted
        fun allowed(): Boolean {
            if (auth.accountId != owner || auth.deviceId != phone || encrypted != protocol || verifyingLink ||
                sending || signingOut || !foreground) return false
            if (!computers.any { it.id == pc.id && it.online && it.enabled }) return false
            if (target == null) return page == Page.TASKS && tab == Tab.PEOPLE && !inTaskLink &&
                computers.availableDesktops().any { it.id == pc.id } && !pc.id.startsWith("share:") && !pc.id.startsWith("[")
            if (!(connected || allDevices) || pc.id != target.deviceId) return false
            val people = page == Page.TASKS && tab == Tab.PEOPLE && (
                target.actorId != null && conversations.currentActors.any {
                    it.id == target.actorId && it.homeDeviceId == target.deviceId && it.externalId == target.botId
                } || buddyLists.entries.any { entry ->
                    entry.key.id == target.deviceId && entry.value.any { it.id == target.botId }
                })
            val room = page == Page.ROOM && tab == Tab.PEOPLE && target.actorId != null &&
                conversations.target?.actor?.let {
                    it.id == target.actorId && it.homeDeviceId == target.deviceId && it.externalId == target.botId
                } == true
            return people || room
        }
        val active = sessionRpc?.takeIf { connected && computer?.id == pc.id }
        fun checkBinding() {
            if (!allowed() || active != null && sessionRpc !== active)
                throw IOException(tr(R.string.lite_source_unavailable))
        }
        suspend fun runBound(rpc: TaskRpc): T {
            checkBinding()
            return read(TaskRpc { channel, args ->
                if (target == null && !allowedCreationResource(channel, args))
                    throw IOException(tr(R.string.lite_source_unavailable))
                // Refreshing the provider catalog can outlive the sheet. Recheck
                // the account, host and buddy at the point of the only writes.
                if (channel == "maker:remote-resources:invoke" || channel == "maker:model-favorites:apply" ||
                    channel == BUDDY_HAND_OVER) {
                    withContext(Dispatchers.Main.immediate) {
                        checkBinding()
                        if (channel == BUDDY_HAND_OVER && (page != Page.ROOM || target?.actorId == null ||
                                conversations.hasTransientDraft || conversations.sending))
                            throw IOException(tr(R.string.lite_source_unavailable))
                    }
                    currentCoroutineContext().ensureActive()
                }
                rpc.invoke(channel, args)
            })
        }
        checkBinding()
        val result = if (active != null) runBound(active) else withBoardLink(pc) { runBound(it) }
        currentCoroutineContext().ensureActive()
        checkBinding()
        return result
    }

    /** A plugin can outlive the first RPC. Pin authority to the original phone and account. */
    internal fun pluginPageBinding(pc: Computer): () -> Boolean {
        val owner = auth.accountId
        val phone = auth.deviceId
        val protocol = encrypted
        return {
            owner != null && !signingOut && auth.accountId == owner && auth.deviceId == phone &&
                encrypted == protocol && page == Page.TASKS && tab == Tab.PROFILE &&
                computers.singleOrNull { it.id == pc.id }?.let { it.enabled && it.online } == true
        }
    }

    /** Called only after a native confirmation. Resolve on this plugin's computer before
     * leaving the profile, excluding buddy conversations and auxiliary sessions. */
    internal suspend fun openPluginTask(pc: Computer, id: String, current: () -> Boolean) {
        fun available() = current() && foreground && !sending && selected == null &&
            !verifyingLink && buddyLists.none { (host, list) -> host.id == pc.id && list.any { it.sessionId == id } }
        if (!available()) throw IOException()
        val task = readProfileDevice(pc) { rpc ->
            if (!available()) throw IOException()
            TaskApi(rpc).visibleTask(id)
        } ?: throw IOException()
        currentCoroutineContext().ensureActive()
        if (!available() || task.id != id) throw IOException()
        if (allDevices) collectionInterrupted = collectionJob?.isActive == true
        devicesJob?.cancel()
        depart(pc)
        tab = Tab.TASKS
        loading = true
        enterTask(task, false, ChatVisit())
        if (!connected) startLink()
    }

    internal suspend fun <T> readProfileDevice(pc: Computer, read: suspend (TaskRpc) -> T): T {
        val owner = auth.accountId ?: throw LoginRequired()
        val protocol = encrypted
        fun allowed() = auth.accountId == owner && encrypted == protocol && tab == Tab.PROFILE &&
            page == Page.TASKS && computers.any { it.id == pc.id && it.online && it.enabled }
        if (!allowed()) throw IOException(tr(R.string.lite_source_unavailable))
        val active = sessionRpc?.takeIf { connected && computer?.id == pc.id }
        val result = if (active != null) read(active) else withBoardLink(pc) { rpc ->
            if (!allowed()) throw IOException(tr(R.string.lite_source_unavailable))
            read(rpc)
        }
        currentCoroutineContext().ensureActive()
        if (!allowed()) throw IOException(tr(R.string.lite_source_unavailable))
        return result
    }

    private var archives by mutableStateOf(emptyList<BoardSnapshot>())
    private var archiveJob: Job? = null
    private var archiveGeneration = 0L
    private var archiveLeaseSequence = 0L
    private val activeArchiveLeases = mutableMapOf<Long, Pair<String, String>>()
    internal var archiveLoading by mutableStateOf(false)
        private set
    internal var archiveIssue by mutableStateOf<String?>(null)
        private set
    internal val archivedBoards get() = archives.filter { board ->
        (allDevices || computer?.id == board.computer.id) &&
            computers.any { it.id == board.computer.id && it.enabled && it.online }
    }

    private fun archiveScopeMatches(expectedOwner: String, expectedScope: String): Boolean =
        !signingOut &&
            filterOwner == expectedOwner &&
            boardViewScope == expectedScope &&
            tab == Tab.TASKS &&
            boardFilters.filter(expectedOwner, expectedScope).source.archive

    internal fun acquireArchiveLease(owner: String?, scope: String): Long? {
        if (owner == null || !archiveScopeMatches(owner, scope)) return null
        val id = ++archiveLeaseSequence
        activeArchiveLeases[id] = owner to scope
        return id
    }

    internal fun releaseArchiveLease(id: Long) {
        activeArchiveLeases.remove(id)
        val owner = filterOwner
        val scope = boardViewScope
        // During dual-pane transitions the outgoing board may dispose after the incoming
        // board has already acquired its lease for the current scope.
        val wanted = owner != null && archiveScopeMatches(owner, scope) &&
            activeArchiveLeases.values.any { it.first == owner && it.second == scope }
        if (!wanted) cancelArchives()
    }

    private fun cancelArchives() {
        archiveGeneration++
        archiveJob?.cancel()
        archiveJob = null
        archiveLoading = false
        archiveIssue = null
    }

    /** Archives are requested only for the archive filter and never enter the persisted active board. */
    internal fun refreshArchives() = refreshArchivesFor(null)

    internal fun refreshArchivesFor(expectedTargets: Set<String>?) {
        val owner = filterOwner ?: run { cancelArchives(); return }
        val scope = boardViewScope
        val protocol = encrypted
        if (!archiveScopeMatches(owner, scope)) {
            cancelArchives()
            return
        }
        cancelArchives()
        val generation = archiveGeneration
        val targets = (if (allDevices) computers else listOfNotNull(computer))
            .filter { it.enabled && it.online && (expectedTargets == null || it.id in expectedTargets) }
            .distinctBy { it.id }
        if (targets.isEmpty()) {
            archiveIssue = tr(R.string.lite_no_computers)
            return
        }
        val self = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                for (pc in targets) {
                    fun current() = archiveReadAllowed(
                        expectedOwner = owner,
                        currentOwner = filterOwner,
                        expectedProtocol = protocol,
                        currentProtocol = encrypted,
                        expectedGeneration = generation,
                        currentGeneration = archiveGeneration,
                        expectedScope = scope,
                        currentScope = boardViewScope,
                        onTasksTab = tab == Tab.TASKS,
                        sourceWantsArchive = boardFilters.filter(owner, scope).source.archive,
                        hasTarget = computers.any { it.id == pc.id && it.enabled && it.online },
                        signingOut = signingOut
                    )
                    if (!current()) return@launch
                    try {
                        val rows = withTimeoutOrNull(15_000) {
                            val active = sessionRpc?.takeIf { connected && computer?.id == pc.id }
                            if (active != null) TaskApi(active).archived()
                            else withBoardLink(pc) { TaskApi(it).archived() }
                        } ?: throw IOException(tr(R.string.lite_computer_timeout))
                        ensureActive()
                        if (!current()) return@launch
                        val roster = buddyLists.entries.firstOrNull { it.key.id == pc.id }?.value.orEmpty()
                        archives = archives.filterNot { it.computer.id == pc.id } +
                            BoardSnapshot(pc, rows, emptyList()).withoutPrivateRooms(roster)
                    } catch (e: Exception) {
                        ensureActive()
                        if (!current()) return@launch
                        if (e is LoginRequired) { logout(); return@launch }
                        if (e.enrollmentRevoked()) { checkEnrollment(e); return@launch }
                        if (e is LinkError && e.code in revokedCodes) revokeBoard(pc.id)
                        if (archiveGeneration == generation) archiveIssue = tr(R.string.archive_load_failed)
                    }
                }
            } finally {
                if (archiveGeneration == generation) {
                    archiveLoading = false
                    archiveJob = null
                }
            }
        }
        archiveLoading = true
        archiveJob = self
        self.start()
    }

    internal fun pinFromMenu(task: Task) {
        val rpc = sessionRpc ?: return
        if (!connected || page != Page.CHAT || readingBuddy || task.archived || verifyingLink ||
            selected?.id != task.id || selected?.pinnedAt != task.pinnedAt) return
        perform {
            val changed = rpc.changeTask(task, if (task.pinnedAt == null) TaskAction.PIN else TaskAction.UNPIN)
            currentCoroutineContext().ensureActive()
            if (rpc !== sessionRpc || selected?.id != task.id) return@perform
            metadataRevision++
            val next = selected?.copy(pinnedAt = changed.pinnedAt) ?: return@perform
            selected = next
            publishTask(next)
        }
    }

    internal fun menuAction(task: Task, action: TaskMenuAction) {
        val rpc = sessionRpc ?: return
        val pc = computer ?: return
        if (!connected || page != Page.CHAT || readingBuddy || verifyingLink || task != selected || sending) return
        perform {
            rpc.applyTaskMenu(task, action)
            currentCoroutineContext().ensureActive()
            if (sessionRpc !== rpc || pc.id != computer?.id || selected?.id != task.id) return@perform
            cancelArchives()
            metadataRevision++
            listJob?.cancel()
            enrichment?.cancel()
            val id = task.id
            val next = checkNotNull(selected).copy(archived = action == TaskMenuAction.ARCHIVE)
            fun List<Task>.activeRows() = filterNot { it.id == id }.let {
                if (action == TaskMenuAction.RESTORE) listOf(next) + it else it
            }
            fun BoardSnapshot.updated() = if (computer.id != pc.id) this else
                copy(tasks = tasks.activeRows(), attention = attention.filterNot { it.taskId == id },
                    unreadRuns = unreadRuns - id)
            collected = collected.map { it.updated() }
            if (!allDevices) {
                tasks = tasks.activeRows()
                attention = attention.filterNot { it.taskId == id }
                unreadRuns = unreadRuns - id
                cacheCurrent()
            } else {
                saveBoards()
                noteDevicesBoardChanged(pc.id)
            }
            val archived = archives.firstOrNull { it.computer.id == pc.id }?.tasks.orEmpty().filterNot { it.id == id }
            archives = archives.filterNot { it.computer.id == pc.id } +
                BoardSnapshot(pc, if (next.archived) listOf(next) + archived else archived, emptyList())
            if (action == TaskMenuAction.DELETE) {
                val key = keyFor(id)
                drafts.remove(key)
                taskTags.remove(key)
                plugins.remove(key)
                rates.remove(key)
                previews.remove(key)
                discardHistory(key)
                sentImages.remove(key)
                imageDisk.remove(key)
                origins.removeAll { it.pc?.id == pc.id && it.task?.id == id }
                // Leave the deleted session without caching its last visible row on back.
                selected = null
                draft = ""
                sending = false
                back()
            } else {
                selected = next
                clearQueue()
                enterChat()
            }
        }
    }

    fun changeTask(computer: Computer, task: Task, action: TaskAction) {
        if (page != Page.TASKS || sending) return
        val source = boards.singleOrNull { it.computer.id == computer.id } ?: return
        val item = source.tasks.singleOrNull { it.id == task.id } ?: return
        if (!computer.online || !computer.enabled || item != task) {
            notices.trySend(tr(R.string.lite_task_changed))
            return
        }
        val multiple = allDevices
        val service = sessionRpc
        if (!multiple && (!connected || service == null)) {
            notices.trySend(tr(R.string.lite_reconnecting))
            return
        }
        perform {
            if (multiple) collectionJob?.cancelAndJoin() else listJob?.cancelAndJoin()
            loading = false
            val changed = if (multiple) withBoardLink(computer) { it.changeTask(item, action) }
                else checkNotNull(service).changeTask(item, action)
            currentCoroutineContext().ensureActive()
            fun List<Task>.merge() = map {
                if (it.id == changed.id) it.copy(pinnedAt = changed.pinnedAt, inboxHandledAt = changed.inboxHandledAt)
                else it
            }
            if (multiple && allDevices) {
                collected = collected.map {
                    if (it.computer.id == computer.id) it.copy(tasks = it.tasks.merge()) else it
                }
                saveBoards()
                noteDevicesBoardChanged(computer.id)
            } else if (this.computer?.id == computer.id && !allDevices) {
                tasks = tasks.merge()
                cacheCurrent()
            }
            notices.trySend(when (action) {
                TaskAction.PIN -> tr(R.string.lite_pinned)
                TaskAction.UNPIN -> tr(R.string.lite_unpinned)
                TaskAction.COMPLETE -> tr(R.string.lite_completed)
                TaskAction.REOPEN -> tr(R.string.lite_reopened)
            })
        }
    }

    fun openBoardTask(pc: Computer, task: Task?, id: String) {
        if (page != Page.TASKS || sending) return
        if (!allDevices) {
            if (computer?.id != pc.id) return
            if (task == null) openId(id) else if (task.id == id) open(task)
            return
        }
        val board = (if (task?.archived == true) archivedBoards else collected)
            .singleOrNull { it.computer.id == pc.id } ?: return
        val item = board.tasks.singleOrNull { it.id == id }
        val alert = board.attention.firstOrNull { it.taskId == id }
        val partner = if (tab == Tab.PEOPLE) localRoster[pc]?.firstOrNull { it.sessionId == id } else null
        if (item == null && alert == null && partner == null) return
        collectionInterrupted = collectionJob?.isActive == true
        collectionJob?.cancel()
        devicesJob?.cancel()
        historyJob?.cancel()
        historyJob = null
        historyBusy = false
        historyDue = false
        resolveJob?.cancel()
        resolveJob = null
        subscription?.cancel()
        subscription = null
        computer = pc
        loading = true
        open(item ?: Task(id, partner?.name ?: alert?.text.orEmpty(), null, "", "", 0, false, ""))
        ensureAllDevicesSync()
        startLink()
    }

    fun refreshPeople() {
        if (allDevices) collectAll() else loadBuddies()
    }

    internal suspend fun refreshPeopleAndWait() = coroutineScope {
        // The cloud directory (including groups) and local roster are independent reads.
        launch(start = CoroutineStart.UNDISPATCHED) { conversations.refreshRosterAndWait() }
        if (page == Page.TASKS) awaitBoardRead(people = true)
        else if (!allDevices && connected) {
            if (rosterJob?.isActive != true) loadBuddies()
            rosterJob?.join()
        }
    }

    internal suspend fun refreshTasksAndWait(archived: Boolean) {
        if (archived) {
            val owner = filterOwner ?: return
            val scope = boardViewScope
            if (tab != Tab.TASKS || !boardFilters.filter(owner, scope).source.archive) return
            if (archiveJob?.isActive != true) refreshArchives()
            archiveJob?.join()
        } else if (page == Page.TASKS) awaitBoardRead(people = false)
    }

    /** Join the actual read, including an automatic refresh already in flight.
     * Never join the connection monitor: it lives until disconnect. */
    private suspend fun awaitBoardRead(people: Boolean) {
        if (allDevices) {
            collectAll()
            collectionJob?.join()
            return
        }
        if (!connected) {
            val target = computer?.id ?: return
            val expectedTab = if (people) Tab.PEOPLE else Tab.TASKS
            issue = null
            startLink()
            // On success startLink starts the appropriate request itself.
            withTimeoutOrNull(15_000L) {
                snapshotFlow {
                    connected || computer?.id != target || allDevices || page != Page.TASKS ||
                        tab != expectedTab || issue != null
                }.first { it }
            }
            if (!connected || computer?.id != target || allDevices || page != Page.TASKS || tab != expectedTab) return
        } else if (people) {
            if (rosterJob?.isActive != true) loadBuddies()
        } else refreshList()
        (if (people) rosterJob else listJob)?.join()
    }

    internal fun showTaskBesideList(pc: Computer, task: Task) {
        if (!canSwitchTask) return
        val current = selected ?: return
        val source = computer ?: return
        if (current.id == task.id && source.id == pc.id) return
        val target = computers.singleOrNull { it.id == pc.id && it.enabled && it.online } ?: return
        val next = (if (task.archived) archivedBoards else boards).singleOrNull { it.computer.id == pc.id }
            ?.tasks?.singleOrNull { it.id == task.id } ?: return
        publishTask(previews.resolve(keyFor(current.id), current, messages, live, readEpoch = 0))
        depart(target)
        enterTask(next, false, ChatVisit())
        if (!connected) startLink()
    }

    private fun publishTask(task: Task, insert: Boolean = false) {
        val source = computer?.id ?: return
        fun List<Task>.updated() = if (insert) listOf(task) + filterNot { it.id == task.id }
            else map { if (it.id == task.id) task else it }
        if (allDevices) {
            collected = collected.map {
                if (it.computer.id == source) it.copy(tasks = it.tasks.updated()) else it
            }
            saveBoards()
            noteDevicesBoardChanged(source)
        } else {
            tasks = tasks.updated()
            cacheCurrent()
        }
    }

    fun createOn(pc: Computer) {
        if (!allDevices || collected.none { it.computer.id == pc.id }) return
        choose(pc)
        page = Page.CREATE
    }

    private suspend fun observeCompanion(actor: CompanionActor, receive: (List<TaskChange>) -> Unit) {
        val owner = auth.accountId ?: return
        val protocol = encrypted
        val room = conversations.target ?: return
        fun current() = foreground && !signingOut && page == Page.ROOM &&
            owner == auth.accountId && protocol == encrypted && room === conversations.target &&
            actor == room.actor && conversations.currentOwner == owner
        fun host() = computers.singleOrNull { it.id == actor.homeDeviceId && it.enabled && it.online }
        val pc = snapshotFlow { if (current()) host() else null }.first { it != null } ?: return
        withPeer(pc) { link ->
            coroutineScope {
                val heartbeat = if (!protocol && sessionRpc !== link) launch { link.monitor() } else null
                try {
                    streamCompanion(actor, pc.id, link, link.companionInbox,
                        { current() && host() != null && link.isOpen }, receive)
                } finally {
                    heartbeat?.cancel()
                }
            }
        }
    }

    /** The roster stays mounted on wide windows. Switching rows is one navigation,
     * even inside a topic. Never unwind a task link or discard an in-flight edit. */
    internal fun fromRoster(action: () -> Unit) {
        if (tab != Tab.PEOPLE || inTaskLink || workerPreview != null || signingOut) return
        if (sending || conversations.sending || verifyingLink || editJob?.isActive == true) {
            notices.trySend(tr(R.string.lite_confirm_wait))
            return
        }
        when (page) {
            Page.ROOM -> {
                if (conversations.hasTransientDraft) {
                    notices.trySend(tr(R.string.panes_finish_draft))
                    return
                }
                conversations.close()
                page = Page.TASKS
            }
            Page.CHAT -> if (readingBuddy && attachments.isEmpty()) back() else return
            Page.TASKS -> Unit
            else -> return
        }
        lookup?.cancel()
        if (page == Page.TASKS) action()
    }

    fun openRoom(room: ConversationTarget) {
        if (tab != Tab.PEOPLE || page != Page.TASKS) return
        visit = ChatVisit()
        conversations.open(room)
        page = Page.ROOM
    }

    fun choose(item: Computer) {
        if (!item.online || !item.enabled) {
            notices.trySend(if (!item.online) tr(R.string.lite_wake_desktop) else tr(R.string.lite_enable_control))
            return
        }
        devicesJob?.cancel()
        if (item.id == computer?.id && connected) { tab = Tab.TASKS; loading = false; return }
        if (item != computer || allDevices) disconnect()
        tab = Tab.TASKS
        computer = item
        collected.firstOrNull { it.computer.id == item.id }?.let { cached ->
            tasks = workerActivity.applyTasks(item.id, cached.tasks)
            attention = cached.attention
            unreadRuns = cached.unreadRuns
            buddies = localRoster.entries.firstOrNull { it.key.id == item.id }?.value.orEmpty()
        }
        page = Page.TASKS
        loading = true
        startLink()
    }

    internal fun noticeSession(): NoticeSession? = NoticeBackground.session(http, auth)

    override fun onCleared() {
        NoticeBackground.onHolderCleared(getApplication())
        super.onCleared()
    }

    fun onForeground(active: Boolean) {
        val returning = active && !foreground
        foreground = active
        NoticeBackground.onForeground(getApplication(), active, noticeSession())
        conversations.rosterForeground(active, tab == Tab.PEOPLE && page == Page.TASKS)
        conversations.foreground(active && page == Page.ROOM)
        backgroundJob?.cancel()
        if (!active) {
            allDevicesSyncJob?.cancel()
            allDevicesSyncJob = null
            suspendWorkerPreview()
            workerListJob?.cancel()
            workerListJob = null
            workerListLeadId = null
            // Release the desktop's edit lock before a background link can be closed.
            editJob?.cancel()
            if (pendingRefresh?.isActive == true) {
                pendingRefresh?.cancel()
                resumeRead = true
            }
            pushHistoryRefresh = false
            pushListRefresh = false
            listRefreshQueued = false
            backgroundJob = viewModelScope.launch {
                // Keep a brief grace period for app switches and external pickers.
                delay(5_000)
                if (sending || conversations.sending) delay(10_000)
                if (!foreground) {
                    sentImages.trimDownloads()
                    conversations.clearImages()
                    stopUsage()
                    devicesJob?.cancel()
                    devicesLoading = false
                    if (archiveLoading) cancelArchives()
                }
                if (!foreground && allDevices && page != Page.CHAT) {
                    if (collectionJob?.isActive == true) collectionInterrupted = true
                    collectionJob?.cancel()
                    loading = false
                }
                if (!foreground && computer != null) {
                    restoreOpen = true
                    linkJob?.cancel()
                }
            }
        } else {
            val missed = resumeRead
            resumeRead = false
            if (restoreOpen && computer != null) startLink()
            else if (page == Page.CHAT) {
                if (workerPreview != null) resumeWorkerPreview()
                else selected?.takeIf { it.orcaRole == "lead" }?.let { ensureWorkers(it) }
                if (returning) visibleQuestions?.refresh()
                if (missed && !verifyingLink) {
                    queueState?.refresh()
                    refreshHistory(quiet = true)
                    if (tab == Tab.TASKS && !readingBuddy) refreshList(quiet = true)
                }
            } else if (allDevices && page == Page.TASKS) {
                if (collectionInterrupted || collected.isEmpty()) collectAll()
                else if (tab != Tab.PROFILE) retryAfterResume()
            } else if (missed && page == Page.TASKS && tab == Tab.TASKS) refreshList(quiet = true)
            if (allDevices) ensureAllDevicesSync(immediate = true)
        }
    }

    private fun fallbackMode(): RefreshMode {
        val task = selected
        val preview = workerPreview
        val busy = visibleQuestions?.hasPending == true || if (preview != null) preview.running else
            task?.running == true || task?.needsInput == true || !queueState?.snapshot?.entries.isNullOrEmpty()
        return refreshMode(foreground && connected && !verifyingLink, page, tab, allDevices,
            if (page == Page.CHAT) preview?.subscribed ?: sessionSubscribed else listSubscribed, busy)
    }

    private suspend fun reconcileVisibleScreen() {
        observeRefreshMode(snapshotFlow { fallbackMode() }) { mode ->
            if (mode != fallbackMode()) return@observeRefreshMode
            val now = android.os.SystemClock.elapsedRealtime()
            if (page == Page.TASKS) {
                if (listWindow.due(now, mode) && pendingRefresh?.isActive != true) refreshList(true)
            } else if (page == Page.CHAT) {
                visibleQuestions?.refresh()
                if (workerPreview != null) return@observeRefreshMode
                if (historyWindow.due(now, mode) && pendingRefresh?.isActive != true && historyJob?.isActive != true)
                    refreshHistory(quiet = true)
                if (selected?.running == true || !queueState?.snapshot?.entries.isNullOrEmpty())
                    queueState?.refresh()
            }
        }
    }

    private fun startLink() {
        val target = computer ?: return
        val owner = auth.accountId
        val protocol = encrypted
        restoreOpen = false
        // Manual retry shortens backoff. It must not abort a handshake already in progress.
        if (linkTarget == target.id && linkJob?.isActive == true) {
            retryWait?.complete(Unit)
            return
        }
        linkJob?.cancel()
        linkTarget = target.id
        issue = null
        linkJob = viewModelScope.launch {
            var attempt = 0
            var force = false
            fun currentSession() = auth.accountId == owner && encrypted == protocol &&
                computer?.id == target.id && linkTarget == target.id
            while (isActive) {
                if (!foreground) snapshotFlow { foreground }.first { it }
                var linkedAt: Long? = null
                try {
                    withPeer(target, force = force) { link ->
                        ensureActive()
                        force = false
                        linkedAt = android.os.SystemClock.elapsedRealtime()
                        connected = true
                        live = ""
                        liveId = null
                        issue = null
                        val remote = TaskApi(link, target.id)
                        api = remote
                        workspace = WorkspaceApi(link)
                        modelApi = ModelOptions(link)
                        sessionRpc = link
                        link.sessionConsumerActive = true
                        listSubscribed = false
                        sessionSubscribed = false
                        if (tab == Tab.PEOPLE && !allDevices && page != Page.CHAT) loadBuddies()
                        coroutineScope {
                            launch { listen(link, target.id) }
                            // Desktop metadata (including live context) is on the sessions topic
                            // even when the open chat was selected from All devices.
                            launch {
                                optional {
                                    remote.subscribe()
                                    if (api === remote) listSubscribed = true
                                }
                            }
                            if (tab == Tab.TASKS) {
                                if (!allDevices && page == Page.TASKS) refreshList()
                                if (page == Page.CHAT && !readingBuddy) refreshList(quiet = true)
                            }
                            if (page == Page.CHAT) enterChat()
                            if (page == Page.CHAT && workerPreview != null) resumeWorkerPreview()
                            if (page == Page.CREATE) newTask()
                            if (allDevices) ensureAllDevicesSync()
                            launch { reconcileVisibleScreen() }
                            link.monitor()
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    ensureActive()
                    if (!currentSession()) break
                    val login = e is LoginRequired
                    if (login && force) {
                        loading = false
                        logout()
                        loginError = e.message
                        break
                    }
                    if (login) force = true
                    val silent = foreground && !login && !e.enrollmentRevoked() &&
                        LinkRecovery.shouldSilenceLinkFailure(e, attempt)
                    if (!silent) loading = false
                    if ((login || !silent) && foreground) issue = explain(e)
                    checkEnrollment(e)
                    if (e is LinkError && e.code in revokedCodes) revokeBoard(target.id)
                    if (e is LinkError && (e.code in revokedCodes || e.code == "VERSION_MISMATCH")) break
                } finally {
                    if (computer?.id == target.id && (isActive || restoreOpen)) {
                        api = null
                        workspace = null
                        modelApi = null
                        (sessionRpc as? DeviceLink)?.sessionConsumerActive = false
                        sessionRpc = null
                        connected = false
                        cancelReads()
                    }
                }
                // Short-lived handshakes must not restart a one-second reconnect loop.
                if (linkedAt?.let { android.os.SystemClock.elapsedRealtime() - it >= 30_000L } == true) attempt = 0
                val wait = CompletableDeferred<Unit>()
                retryWait = wait
                try {
                    withTimeoutOrNull(1000L shl attempt.coerceAtMost(5)) { wait.await() }
                } finally {
                    if (retryWait === wait) retryWait = null
                }
                attempt++
            }
        }
    }

    private suspend fun listen(link: DeviceLink, sourceDeviceId: String) {
        for (event in link.events) {
            val batch = pushChanges(event, sourceDeviceId, link).toMutableList()
            // Coalesce bursts. The wire is consumed off the renderer's frame clock.
            if (batch.any { it.text != null }) {
                delay(48)
                for (n in 0 until 128) {
                    val next = link.events.tryReceive().getOrNull() ?: break
                    batch += pushChanges(next, sourceDeviceId, link)
                }
            }
            var historyRefresh = false
            var listRefresh = false
            var terminal = false
            var buffer: StringBuilder? = null
            if (sessionRpc !== link || computer?.id != sourceDeviceId) return
            val previewEvents = mutableListOf<TaskChange>()
            val workerOpen = workerPreview?.takeIf { workerPreviewCurrent(it.token, it) }
            val localWorkerTarget = (workerOpen?.target as? WorkerTarget.Local)
                ?.sessionId?.takeIf { workerTargetRpc === link }
            val listSurface = !readingBuddy && tab == Tab.TASKS && (page == Page.TASKS || page == Page.CHAT)
            for (change in batch) {
                if (change.workerChanged) {
                    change.sessionId?.let(::onWorkerChangedSignal)
                    if (listSurface) listRefresh = true
                    continue
                }
                if (workerOpen != null && localWorkerTarget != null && change.sessionId == localWorkerTarget) {
                    applyWorkerChanges(workerOpen.token, listOf(change), link, localWorkerTarget)
                    continue
                }
                val inChat = page == Page.CHAT && change.sessionId == selected?.id
                if (!inChat && change.sessionId != null && (change.previewRow != null ||
                        change.previewTool != null || change.text != null || change.workPatch != null)) {
                    previewEvents += change
                }
                change.running?.let { running ->
                    change.sessionId?.let { taskId ->
                        applyLiveRunning(sourceDeviceId, taskId, running, change.startedAt)
                    }
                }
                if (page == Page.CHAT && change.sessionId == selected?.id) {
                    val current = selected ?: continue
                    if (change.historyOnly) {
                        if (openingHistory?.receive(change) == true) continue
                        val patched = if (historyBusy) null else change.workPatch?.let(messages::applyWorkPatch)
                        if (patched == null) historyRefresh = true else {
                            messages = patched
                            if (patched.lastOrNull()?.work == change.workPatch?.work) previewEvents += change
                        }
                        continue
                    }
                    if (change.hostTurn != null) {
                        val reading = rates[keyFor(current.id)]
                        if (reading != null) {
                            if (!reading.segment.accept(change.hostTurn, android.os.SystemClock.elapsedRealtime())) continue
                            if (reading.since != reading.segment.since) {
                                reading.since = reading.segment.since
                                reading.tracker.reset()
                                reading.speed = null
                            }
                        }
                    }
                    if (change.context != null) selected = liveContext.push(current, change)
                    change.running?.let { running ->
                        val task = selected ?: return@let
                        activityRevision++
                        val next = task.copy(running = running, startedAt = when {
                            !running -> null
                            change.startedAt != null -> change.startedAt
                            task.running && task.startedAt != null -> task.startedAt
                            else -> System.currentTimeMillis()
                        }, estimatedStart = running && change.startedAt == null &&
                            (!task.running || task.startedAt == null || task.estimatedStart))
                        syncTurn(task, next)
                        if (running && !task.running) {
                            rates[keyFor(task.id)]?.segment?.accept(change.hostTurn, android.os.SystemClock.elapsedRealtime())
                        }
                        selected = next
                        if (!running) terminal = true
                    }
                    if (change.tokenRate != null || change.generation != null || change.generationReliable != null ||
                        change.tokenSpeed != null || change.outputTokens != null || change.generationDurationMs != null
                    ) {
                        selected?.takeIf { it.running }?.let { task ->
                            val reading = observe(keyFor(task.id), task) ?: return@let
                            reading.speed = reading.tracker.update(change)
                        }
                    }
                    if (change.previewRow != null || change.previewTool != null || change.text != null)
                        previewEvents += change
                    change.text?.let { text ->
                        val stream = buffer ?: StringBuilder(live).also { buffer = it }
                        if (!change.append || change.messageId != null && liveId != change.messageId) stream.clear()
                        liveId = change.messageId ?: liveId
                        stream.append(text)
                    }
                    historyRefresh = historyRefresh || change.refresh
                }
                if (change.refresh && !change.historyOnly && listSurface) listRefresh = true
            }
            val urgentList = urgentListQueued
            urgentListQueued = false
            if (urgentList && listSurface) listRefresh = true
            if (workerActivitySyncRequested) {
                workerActivitySyncRequested = false
                if (listSurface) listRefresh = true
            }
            buffer?.let { live = it.toString().takeLast(100_000) }
            if (foreground && !signingOut && sessionRpc === link && computer?.id == sourceDeviceId) {
                for ((id, events) in previewEvents.groupBy { it.sessionId }) {
                    val current = selected?.takeIf { it.id == id && page == Page.CHAT }
                    val target = current ?: (if (allDevices) collected.firstOrNull { it.computer.id == sourceDeviceId }
                        ?.tasks.orEmpty() else tasks).firstOrNull { it.id == id } ?: continue
                    previews.push(keyFor(target.id), target, events, if (current != null && buffer != null) live else null)
                }
            }
            if (!foreground && (historyRefresh || listRefresh)) {
                resumeRead = true
                continue
            }
            if (page == Page.TASKS && tab != Tab.TASKS) continue
            if (historyRefresh || listRefresh) schedulePushRefresh(terminal || urgentList, historyRefresh, listRefresh)
        }
    }

    private fun schedulePushRefresh(terminal: Boolean, history: Boolean, list: Boolean) {
        if (!history && !list) return
        pushHistoryRefresh = pushHistoryRefresh || history
        pushListRefresh = pushListRefresh || list
        val now = android.os.SystemClock.elapsedRealtime()
        val decision = decidePushRefresh(
            active = pendingRefresh?.isActive == true,
            urgent = terminal,
            currentUrgent = pendingRefreshUrgent,
            currentDeadlineMs = pendingRefreshDeadline,
            nowMs = now
        )
        if (!decision.reschedule) return
        pendingRefresh?.cancel()
        pendingRefreshDeadline = decision.deadlineMs
        pendingRefreshUrgent = terminal
        pendingRefresh = viewModelScope.launch {
            val self = currentCoroutineContext()[Job]
            try {
                delay(decision.delayMs)
                val doHistory = pushHistoryRefresh
                val doList = pushListRefresh
                pushHistoryRefresh = false
                pushListRefresh = false
                if (doHistory && page == Page.CHAT && !verifyingLink) refreshHistory(quiet = true)
                if (doList && tab == Tab.TASKS && (page == Page.TASKS || page == Page.CHAT)) {
                    refreshList(quiet = true)
                }
            } finally {
                if (pendingRefresh === self) {
                    pendingRefresh = null
                    pendingRefreshDeadline = 0L
                    pendingRefreshUrgent = false
                }
                if (currentCoroutineContext().isActive && (pushHistoryRefresh || pushListRefresh)) {
                    val h = pushHistoryRefresh
                    val l = pushListRefresh
                    pushHistoryRefresh = false
                    pushListRefresh = false
                    viewModelScope.launch {
                        yield()
                        schedulePushRefresh(false, h, l)
                    }
                }
            }
        }
    }

    private fun List<BoardSnapshot>.withWorkerActivity(): List<BoardSnapshot> = map { board ->
        val updated = workerActivity.applyTasks(board.computer.id, board.tasks)
        if (updated == board.tasks) board else board.copy(tasks = updated)
    }

    private fun applyLiveRunning(sourceDeviceId: String, taskId: String, running: Boolean, startedAt: Long?) {
        val patch = taskRunningOverlay.record(
            sourceDeviceId, taskId, running, startedAt, System.currentTimeMillis()
        )
        if (!allDevices && computer?.id == sourceDeviceId) {
            val updated = tasks.map { if (it.id == taskId) it.withRunningPatch(patch) else it }
            if (updated != tasks) tasks = updated
        }
        if (collected.any { it.computer.id == sourceDeviceId }) {
            val updated = collected.map { board ->
                if (board.computer.id != sourceDeviceId) board else {
                    val rows = board.tasks.map { if (it.id == taskId) it.withRunningPatch(patch) else it }
                    if (rows == board.tasks) board else board.copy(tasks = rows)
                }
            }
            if (updated != collected) collected = updated
        }
    }

    private fun refreshSelectedWorkerFlag(source: String? = computer?.id) {
        val current = selected ?: return
        val device = source ?: return
        val updated = workerActivity.applyTasks(device, listOf(current)).singleOrNull() ?: return
        if (updated != current) selected = updated
    }

    private fun refreshWorkerActivityViews() {
        if (collected.isNotEmpty()) {
            val updated = collected.withWorkerActivity()
            if (updated != collected) {
                collected = updated
                saveBoards()
            }
        }
        val source = computer?.id
        if (source != null) {
            refreshSelectedWorkerFlag(source)
            if (tasks.isNotEmpty()) {
                val updated = workerActivity.applyTasks(source, tasks)
                if (updated != tasks) {
                    tasks = updated
                    if (connected && !allDevices) cacheCurrent()
                }
            }
        }
    }

    private fun applyBoardAttentionPush(
        sourceDeviceId: String,
        channel: String,
        data: org.json.JSONObject,
        interruptSync: Boolean = true
    ): Boolean {
        if (channel == "local-db:sessions:activity") {
            val activityId = data.string("sessionId") ?: return false
            if (isPrivateRoom(sourceDeviceId, activityId)) return false
            val op = data.liveAttentionOp() ?: return false
            recordAndApplyAttention(sourceDeviceId, op, interruptSync = interruptSync)
            return op.phase == "needs-interaction" || op.phase == "completed" || op.phase == "error"
        }
        if (channel == "maker:interaction-request" || channel == "maker:interaction-dismissed") {
            val interactionId = data.string("sessionId") ?: return false
            if (isPrivateRoom(sourceDeviceId, interactionId) ||
                !data.interactionScopeValid(interactionId, sourceDeviceId)) return false
            if (channel == "maker:interaction-request") {
                recordAndApplyAttention(
                    sourceDeviceId,
                    BoardAttentionOp.LivePhase(interactionId, "needs-interaction", null, null),
                    interruptSync = interruptSync
                )
            }
            return true
        }
        return false
    }

    private fun pushChanges(push: Push, sourceDeviceId: String, link: TaskRpc): List<TaskChange> {
        if (sessionRpc !== link || computer?.id != sourceDeviceId) return emptyList()
        val data = push.data as? org.json.JSONObject
        if (data != null && workerTargetRpc === link) workerInteractions.onEvent(link, push.channel, data)
        if (data != null && push.channel == "maker:input:projection") {
            val worker = workerPreview?.takeIf { preview ->
                preview.target is WorkerTarget.Local &&
                    (preview.target as WorkerTarget.Local).sessionId == data.optString("sessionId") &&
                    workerSource == sourceDeviceId && workerTargetRpc === sessionRpc && workerTargetRpc != null
            }
            if (worker != null) workerInput.pushed(worker, data)
        }
        if (data != null && push.channel == "local-db:sessions:activity") {
            val activityId = data.string("sessionId")
            if (page == Page.CHAT && selected?.id == activityId) syncedTail = null
            if (applyBoardAttentionPush(sourceDeviceId, push.channel, data)) {
                urgentListQueued = true
            }
            parseOrcaWorkerActivity(data)?.let { activity ->
                when (workerActivity.applyActivityResult(
                    sourceDeviceId, activity, android.os.SystemClock.elapsedRealtime()
                )) {
                    OrcaWorkerActivityResult.CHANGED -> refreshWorkerActivityViews()
                    OrcaWorkerActivityResult.NEEDS_SNAPSHOT -> workerActivitySyncRequested = true
                    OrcaWorkerActivityResult.UNCHANGED -> Unit
                }
            }
        }
        if (data != null && (push.channel == "maker:interaction-request" || push.channel == "maker:interaction-dismissed")) {
            if (applyBoardAttentionPush(sourceDeviceId, push.channel, data)) {
                urgentListQueued = true
            }
        }
        if (data != null && selected?.id == data.optString("sessionId")) {
            if (push.channel == "maker:input:projection") queueState?.pushed(data)
            questions?.onInteractionEvent(push.channel, data)
        }
        return TaskPush.parse(push.channel, push.data)
    }

    private suspend fun optional(block: suspend () -> Unit) {
        try { block() } catch (_: Exception) { currentCoroutineContext().ensureActive() }
    }

    fun refresh() {
        when {
            page == Page.TASKS && allDevices -> collectAll()
            page == Page.TASKS && tab == Tab.PEOPLE && connected -> loadBuddies()
            !connected -> startLink()
            page == Page.CHAT && verifyingLink -> enterChat()
            page == Page.CHAT && workerPreview != null -> { workerQuestions?.refresh(); refreshWorkerHistory() }
            page == Page.CHAT -> { queueState?.refresh(); questions?.refresh(); refreshHistory() }
            else -> refreshList()
        }
    }

    private fun refreshList(quiet: Boolean = false) {
        val remote = api ?: return
        val source = computer?.id ?: return
        val all = allDevices
        if (all) {
            if (page != Page.CHAT || !connected || !foreground || readingBuddy) return
        } else if (!foreground) {
            resumeRead = true
            return
        }
        if (listJob?.isActive == true) {
            if (quiet) listRefreshQueued = true
            return
        }
        if (!all) listWindow.started(android.os.SystemClock.elapsedRealtime())
        if (!quiet && page == Page.TASKS && !all) loading = true
        val owner = auth.accountId
        val protocol = encrypted
        listJob = viewModelScope.launch {
            try {
                val readRevision = taskRunningOverlay.revision(source)
                val readAttentionRev = boardAttentionOverlay.revision(source)
                val snapshotAt = android.os.SystemClock.elapsedRealtime()
                val boardRead = beginBoardRead(source)
                val previewEpoch = previews.epoch
                val taskPage = remote.page()
                val now = android.os.SystemClock.elapsedRealtime()
                ensureActive()
                if (api !== remote || computer?.id != source || allDevices != all ||
                    !isLatestBoardRead(source, boardRead)) return@launch
                if (all && (auth.accountId != owner || encrypted != protocol ||
                        !foreground || page != Page.CHAT || !connected || readingBuddy)) return@launch
                workerActivity.updateSnapshot(source, taskPage.workers, snapshotAt, now)
                val list = workerActivity.applyTasks(source,
                    taskRunningOverlay.overlay(source, taskPage.tasks, readRevision)).map {
                    previews.resolve(keyFor(it.id), it, readEpoch = previewEpoch, selected = it.id == selected?.id)
                }
                taskRunningOverlay.pruneThrough(source, readRevision)
                if (all) {
                    val current = computers.firstOrNull { it.id == source && it.enabled && it.online } ?: return@launch
                    val known = localRoster.entries.firstOrNull { it.key.id == source }?.value.orEmpty()
                    val initialOld = collected.firstOrNull { it.computer.id == source }
                    val merged = boardAttentionOverlay.overlay(
                        source,
                        mergeLightBoardSnapshot(initialOld, current, list).withoutPrivateRooms(known),
                        readAttentionRev
                    )
                    val next = mergeBoards(computers, collected, listOf(merged)).withWorkerActivity()
                    if (next != collected) {
                        collected = next
                        saveBoards()
                    }
                    allDevicesSyncPlanner.noteCollected(source, android.os.SystemClock.elapsedRealtime(), resetIdle = false)
                    refreshSelectedWorkerFlag(source)
                    val space = workspace
                    if (space != null) {
                        val runRevAfterPage = taskRunningOverlay.revision(source)
                        try {
                            val alerts = space.boardAlerts(merged.tasks, known, merged)
                            ensureActive()
                            if (api !== remote || workspace !== space || computer?.id != source || !allDevices ||
                                auth.accountId != owner || encrypted != protocol || !foreground ||
                                page != Page.CHAT || readingBuddy || !isLatestBoardRead(source, boardRead)) return@launch
                            val latestPc = computers.firstOrNull { it.id == source && it.enabled && it.online } ?: return@launch
                            val latestOld = collected.firstOrNull { it.computer.id == source }
                            val latestKnown = localRoster.entries.firstOrNull { it.key.id == source }?.value ?: known
                            val latestTasks = taskRunningOverlay.overlay(source, list, runRevAfterPage)
                            val updatedBoard = boardAttentionOverlay.overlay(
                                source,
                                mergeLightBoardSnapshot(latestOld, latestPc, latestTasks, alerts).withoutPrivateRooms(latestKnown),
                                readAttentionRev
                            )
                            boardAttentionOverlay.pruneThrough(
                                source, readAttentionRev,
                                pruneAlerts = !alerts.incomplete,
                                pruneRuns = alerts.runsAuthoritative
                            )
                            val refreshed = mergeBoards(computers, collected, listOf(updatedBoard)).withWorkerActivity()
                            if (refreshed != collected) {
                                collected = refreshed
                                saveBoards()
                            }
                            refreshSelectedWorkerFlag(source)
                        } catch (e: Exception) {
                            ensureActive()
                            if (e is LoginRequired || e is LinkError && e.code in revokedCodes) throw e
                            if (api !== remote || workspace !== space || computer?.id != source || !allDevices ||
                                auth.accountId != owner || encrypted != protocol || !foreground ||
                                page != Page.CHAT || readingBuddy || !isLatestBoardRead(source, boardRead) ||
                                computers.none { it.id == source && it.enabled && it.online }) return@launch
                            val latestOld = collected.firstOrNull { it.computer.id == source }
                            if (latestOld != null && !latestOld.inboxUnavailable) {
                                collected = collected.map {
                                    if (it.computer.id == source) it.copy(inboxUnavailable = true) else it
                                }
                                saveBoards()
                            }
                        }
                    }
                    return@launch
                }
                val previous = tasks.associateBy { it.id }
                tasks = list.map {
                    if (it.id != selected?.id) observe(keyFor(it.id), it)
                    it.withCachedBuddy(previous[it.id])
                }
                refreshSelectedWorkerFlag(source)
                cacheCurrent()
                val space = workspace
                if (space != null) {
                    enrichment?.cancel()
                    enrichment = viewModelScope.launch {
                        optional {
                            val peers = space.buddies()
                            ensureActive()
                            if (workspace !== space || api !== remote || computer?.id != source || allDevices ||
                                auth.accountId != owner || encrypted != protocol || !isLatestBoardRead(source, boardRead) ||
                                computers.none { it.id == source && it.enabled && it.online }) return@optional
                            buddies = buddyPositions.local(auth.accountId, computer?.id, peers.withReadPositions(buddies))
                            preloadBuddyAvatars(getApplication(), peers.map { it.avatar })
                            val updated = space.attribute(list, peers)
                            ensureActive()
                            if (workspace === space && api === remote && computer?.id == source && !allDevices &&
                                auth.accountId == owner && encrypted == protocol && isLatestBoardRead(source, boardRead) &&
                                computers.any { it.id == source && it.enabled && it.online }) {
                                val names = updated.associateBy { it.id }
                                tasks = tasks.map { task ->
                                    val ref = names[task.id]
                                    if (ref == null) task else task.copy(buddyId = ref.buddyId,
                                        buddyName = ref.buddyName, avatar = ref.avatar)
                                }
                                cacheCurrent()
                            }
                        }
                    }
                    try {
                        val alerts = space.boardAlerts(list, buddies, boards.firstOrNull())
                        ensureActive()
                        if (workspace !== space || api !== remote || computer?.id != source || allDevices ||
                            auth.accountId != owner || encrypted != protocol || !isLatestBoardRead(source, boardRead)) return@launch
                        val currentPc = computers.firstOrNull { it.id == source && it.enabled && it.online } ?: return@launch
                        val mergedTasks = workerActivity.applyTasks(source, (tasks + alerts.extraTasks).distinctBy { it.id })
                        val freshBoard = BoardSnapshot(
                            currentPc, mergedTasks, alerts.items, alerts.incomplete, alerts.unreadRuns
                        ).withoutPrivateRooms(buddies)
                        val overlaid = boardAttentionOverlay.overlay(source, freshBoard, readAttentionRev)
                        attention = overlaid.attention
                        unreadRuns = overlaid.unreadRuns
                        inboxError = if (alerts.incomplete) tr(R.string.lite_task_attention_partial) else null
                        tasks = overlaid.tasks
                        boardAttentionOverlay.pruneThrough(
                            source, readAttentionRev,
                            pruneAlerts = !alerts.incomplete,
                            pruneRuns = alerts.runsAuthoritative
                        )
                    } catch (e: Exception) {
                        ensureActive()
                        if (e is LoginRequired || e is LinkError && e.code in revokedCodes) throw e
                        if (workspace !== space || api !== remote || computer?.id != source || allDevices ||
                            auth.accountId != owner || encrypted != protocol || !isLatestBoardRead(source, boardRead)) return@launch
                        inboxError = explain(e)
                    }
                }
                cacheCurrent()
                if (page == Page.TASKS) issue = null
            } catch (e: Exception) {
                ensureActive()
                if (e is LinkError && e.code in revokedCodes) computer?.let { revokeBoard(it.id) }
                if (page == Page.TASKS) issue = explain(e)
            } finally {
                if (isActive && page == Page.TASKS) loading = false
                if (isActive && listRefreshQueued && api === remote && computer?.id == source &&
                    allDevices == all && (all || foreground) &&
                    (!all || page == Page.CHAT)) {
                    listRefreshQueued = false
                    viewModelScope.launch {
                        yield()
                        refreshList(quiet = true)
                    }
                }
            }
        }
    }

    // During a pane transition both the outgoing and incoming board can be composed.
    internal fun setTaskBoardVisible(visible: Boolean) {
        val wasVisible = taskBoardVisible
        visibleTaskBoards = if (visible) visibleTaskBoards + 1 else (visibleTaskBoards - 1).coerceAtLeast(0)
        if (wasVisible != taskBoardVisible) ensureAllDevicesSync()
    }

    private fun liveBoardInForeground() = taskBoardVisible && allDevices && foreground &&
        tab == Tab.TASKS && (page == Page.TASKS || page == Page.CHAT)

    private fun stopAllDevicesSync() {
        allDevicesSyncJob?.cancel()
        allDevicesSyncJob = null
        allDevicesSyncScope = null
        while (allDevicesSyncWake.tryReceive().isSuccess) { }
    }

    /** Foreground-only, adaptive lightweight validation. One reused-peer read at a time,
     * woken by resume/activity/visibility changes without interrupting an in-flight RPC. */
    private fun ensureAllDevicesSync(immediate: Boolean = false) {
        if (immediate) allDevicesSyncPlanner.requestImmediate()
        val owner = auth.accountId
        val protocol = encrypted
        val active = liveBoardInForeground() && !signingOut &&
            computers.availableDesktops().isNotEmpty() &&
            collectionJob?.isActive != true && !sending
        if (!active || owner == null) {
            stopAllDevicesSync()
            return
        }
        val scope = owner to protocol
        if (allDevicesSyncJob?.isActive == true && allDevicesSyncScope == scope) {
            allDevicesSyncWake.trySend(Unit)
            return
        }
        stopAllDevicesSync()
        allDevicesSyncScope = scope
        allDevicesSyncJob = viewModelScope.launch {
            runAllDevicesSync(owner, protocol)
        }
    }

    private suspend fun runAllDevicesSync(owner: String?, protocol: Boolean) {
        val context = currentCoroutineContext()
        val self = context[Job]
        try {
            while (context.isActive) {
                while (allDevicesSyncWake.tryReceive().isSuccess) { }
                if (!liveBoardInForeground() || signingOut || auth.accountId != owner ||
                    encrypted != protocol || collectionJob?.isActive == true || sending) break
                val peers = computers.availableDesktops()
                if (peers.isEmpty()) break
                val now = android.os.SystemClock.elapsedRealtime()
                val peerStates = peers.map { pc ->
                    val board = collected.firstOrNull { it.computer.id == pc.id }
                    OrcaBoardSyncPeer(
                        deviceId = pc.id,
                        hasSnapshot = board != null && workerActivity.hasSnapshot(pc.id) && !board.inboxUnavailable,
                        active = board?.tasks?.any { task ->
                            !task.archived && (task.running ||
                                task.orcaRole == "lead" && task.workerRunning)
                        } == true,
                        pushConnected = (computer?.id == pc.id && page == Page.CHAT) ||
                            (computer?.id == pc.id && connected && api != null)
                    )
                }
                val plan = allDevicesSyncPlanner.decide(
                    visible = liveBoardInForeground(), foreground = foreground,
                    collectionActive = collectionJob?.isActive == true,
                    peers = peerStates, now = now
                )
                if (plan.mode == OrcaBoardSyncMode.STOPPED || plan.deviceId == null || plan.delayMs == null) break
                if (awaitBoardSyncDelay(plan.delayMs, allDevicesSyncWake)) continue
                if (!liveBoardInForeground() || signingOut || auth.accountId != owner ||
                    encrypted != protocol || collectionJob?.isActive == true || sending) break
                val pc = computers.availableDesktops().firstOrNull { it.id == plan.deviceId } ?: break
                if ((computer?.id == pc.id && page == Page.CHAT) ||
                    (computer?.id == pc.id && connected && api != null)) continue
                allDevicesSyncPlanner.markStarted(plan, android.os.SystemClock.elapsedRealtime())
                var outcome = BoardLightSyncOutcome.FAILED
                try {
                    outcome = withTimeoutOrNull(12_000L) {
                        validateBoardLight(pc, owner, protocol)
                    } ?: BoardLightSyncOutcome.FAILED
                } catch (e: CancellationException) {
                    throw e
                } catch (e: LoginRequired) {
                    if (allDevices && auth.accountId == owner && encrypted == protocol) {
                        logout()
                        loginError = e.message
                    }
                    break
                } catch (e: Exception) {
                    context.ensureActive()
                    if (e is LinkError && e.code in revokedCodes) revokeBoard(pc.id)
                } finally {
                    if (context.isActive && auth.accountId == owner && protocol == encrypted &&
                        computers.any { it.id == pc.id && it.online && it.enabled }) {
                        allDevicesSyncPlanner.applyOutcome(plan, android.os.SystemClock.elapsedRealtime(), outcome)
                    }
                }
            }
        } finally {
            if (allDevicesSyncJob === self) {
                allDevicesSyncJob = null
                allDevicesSyncScope = null
            }
        }
    }

    private suspend fun validateBoardLight(pc: Computer, owner: String?, protocol: Boolean): BoardLightSyncOutcome {
        val snapshotAt = android.os.SystemClock.elapsedRealtime()
        val readRevision = taskRunningOverlay.revision(pc.id)
        val readAttentionRev = boardAttentionOverlay.revision(pc.id)
        val boardRead = beginBoardRead(pc.id)
        val epoch = collectionEpoch
        val previewEpoch = previews.epoch
        val cachedOld = collected.firstOrNull { it.computer.id == pc.id }
        val known = localRoster.entries.firstOrNull { it.key.id == pc.id }?.value.orEmpty()
        val (pageResult, alerts) = withBoardLink(pc) { rpc ->
            val taskPage = TaskApi(rpc, pc.id).page()
            val taskIds = taskPage.tasks.mapTo(hashSetOf()) { it.id }
            val candidates = taskPage.tasks + cachedOld?.tasks.orEmpty().filterNot { it.id in taskIds }
            val boardAlerts = try {
                WorkspaceApi(rpc).boardAlerts(candidates, known, cachedOld)
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (e is LoginRequired || e is CancellationException ||
                    e is LinkError && e.code in revokedCodes) throw e
                null
            }
            taskPage to boardAlerts
        }
        currentCoroutineContext().ensureActive()
        if (!liveBoardInForeground() ||
            signingOut || auth.accountId != owner || encrypted != protocol ||
            collectionEpoch != epoch || collectionJob?.isActive == true || sending ||
            !isLatestBoardRead(pc.id, boardRead)) return BoardLightSyncOutcome.SKIPPED
        if ((computer?.id == pc.id && page == Page.CHAT) ||
            (computer?.id == pc.id && connected && api != null)) return BoardLightSyncOutcome.SKIPPED
        val currentPc = computers.firstOrNull { it.id == pc.id && it.enabled && it.online }
            ?: return BoardLightSyncOutcome.SKIPPED
        val now = android.os.SystemClock.elapsedRealtime()
        workerActivity.updateSnapshot(pc.id, pageResult.workers, snapshotAt, now)
        val tasks = workerActivity.applyTasks(pc.id,
            taskRunningOverlay.overlay(pc.id, pageResult.tasks, readRevision)).map {
            previews.resolve(RecentHistory.Key(owner.orEmpty(), pc.id, it.id), it, readEpoch = previewEpoch)
        }
        taskRunningOverlay.pruneThrough(pc.id, readRevision)
        val old = collected.firstOrNull { it.computer.id == pc.id }
        val latestKnown = localRoster.entries.firstOrNull { it.key.id == pc.id }?.value ?: known
        val mergedBase = mergeLightBoardSnapshot(old, currentPc, tasks, alerts).let {
            if (alerts == null) it.copy(inboxUnavailable = true) else it
        }.withoutPrivateRooms(latestKnown)
        val merged = boardAttentionOverlay.overlay(pc.id, mergedBase, readAttentionRev)
        boardAttentionOverlay.pruneThrough(
            pc.id, readAttentionRev,
            pruneAlerts = alerts != null && !alerts.incomplete,
            pruneRuns = alerts?.runsAuthoritative == true
        )
        val next = mergeBoards(computers, collected, listOf(merged)).withWorkerActivity()
        if (next != collected) {
            collected = next
            saveBoards()
        }
        return if (alerts == null || alerts.incomplete) BoardLightSyncOutcome.FAILED
            else BoardLightSyncOutcome.MERGED
    }

    private fun noteDevicesBoardChanged(deviceId: String, interruptActive: Boolean = true) {
        if (!liveBoardInForeground()) return
        allDevicesSyncPlanner.noteChanged(deviceId, android.os.SystemClock.elapsedRealtime())
        if (interruptActive || allDevicesSyncJob?.isActive != true) ensureAllDevicesSync()
        else allDevicesSyncWake.trySend(Unit)
    }

    private fun isPrivateRoom(sourceDeviceId: String, sessionId: String): Boolean =
        (computer?.id == sourceDeviceId && buddies.any { it.sessionId == sessionId }) ||
            localRoster.entries.firstOrNull { it.key.id == sourceDeviceId }
                ?.value?.any { it.sessionId == sessionId } == true

    private fun recordAndApplyAttention(
        sourceDeviceId: String,
        op: BoardAttentionOp,
        interruptSync: Boolean = true
    ) {
        if (signingOut || computers.none { it.id == sourceDeviceId && it.enabled && it.online }) return
        if (isPrivateRoom(sourceDeviceId, op.taskId)) return
        boardAttentionOverlay.record(sourceDeviceId, op)
        if (allDevices) {
            val before = collected.firstOrNull { it.computer.id == sourceDeviceId } ?: return
            val next = before.applyAttentionOp(op)
            if (before != next) {
                collected = collected.map { if (it.computer.id == sourceDeviceId) next else it }
                saveBoards()
            }
            noteDevicesBoardChanged(sourceDeviceId, interruptActive = interruptSync)
        } else {
            if (computer?.id != sourceDeviceId) return
            val before = boards.firstOrNull { it.computer.id == sourceDeviceId } ?: return
            val next = before.applyAttentionOp(op)
            if (before == next) return
            attention = next.attention
            unreadRuns = next.unreadRuns
            cacheCurrent()
        }
    }

    internal suspend fun markVisible(tail: SyncedTail) {
        val rpc = sessionRpc ?: return
        val id = tail.key.id
        fun current() = syncedTail == tail && tail.key == keyFor(id) && visit === tail.visit &&
            connected && sessionRpc === rpc && page == Page.CHAT && foreground && !verifyingLink &&
            !signingOut && computer?.enabled == true && selected?.id == id && selected?.archived == false &&
            messages.lastOrNull()?.id == tail.message && targetMessage == null && live.isEmpty()
        if (!current()) return
        if (readingBuddy) {
            val key = tail.key
            val source = key.source
            val owner = key.owner
            val partner = buddyLists.entries.firstOrNull { it.key.id == source }
                ?.value?.singleOrNull { it.sessionId == id } ?: return
            val listed = tail.buddyAtRequest?.takeIf { it.id == partner.id && it.sessionId == id } ?: return
            val at = partner.lastVisibleReplyAt(messages) ?: return
            if (owner.isBlank() || source.isBlank() || auth.accountId != owner) return
            fun applyLocal() {
                if (!allDevices && computer?.id == source)
                    buddies = buddies.localReadThrough(listed, at)
                localRoster = localRoster.mapValues { (pc, rows) ->
                    if (pc.id == source) rows.localReadThrough(listed, at) else rows
                }
            }
            // Record what this phone actually rendered before waiting for the host.
            applyLocal()
            buddyPositions.saveLocal(owner, source, listed, at)
            val hostAt = partner.unread.lastReadAt
            if (hostAt != null && at > hostAt) {
                val receiptKey = BuddyReadKey(owner, source, partner.id, id)
                if (buddyReads[receiptKey]?.isActive != true) {
                    val job = viewModelScope.launch {
                        try {
                            val acknowledged = rpc.markBuddyRead(partner, id, at)
                            if (acknowledged != null) {
                                applyBuddyHostRead(owner, source, partner.id, id, acknowledged)
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            currentCoroutineContext().ensureActive()
                        } finally {
                            if (buddyReads[receiptKey] === currentCoroutineContext()[Job]) buddyReads.remove(receiptKey)
                        }
                    }
                    buddyReads[receiptKey] = job
                }
            }
            return
        }
        fun target() = selected?.let { task ->
            boards.firstOrNull { it.computer.id == tail.key.source }?.readTarget(task)
        }
        val original = target() ?: return
        val key = tail.key
        val pending = key to original
        if (taskReads[pending]?.isActive == true) return
        val protocol = encrypted
        val epoch = boardIdentityEpoch
        fun sameBoard() = !signingOut && auth.accountId == key.owner && encrypted == protocol &&
            epoch == boardIdentityEpoch && (allDevices || computer?.id == key.source) &&
            computers.any { it.id == key.source && it.enabled && it.online }
        // Leaving this row cancels its visibility effect. Keep an already sent, versioned
        // receipt alive, but re-check the actual visible target before every new write.
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                val result = original.send(rpc, ::sameBoard) { sameBoard() && current() && target() == original }
                if (sameBoard() && (result.alert != null || result.runs != null)) {
                    recordAndApplyAttention(key.source, BoardAttentionOp.ReadReceipt(result))
                }
            } finally {
                if (taskReads[pending] === currentCoroutineContext()[Job]) taskReads.remove(pending)
            }
        }
        taskReads[pending] = job
        job.start()
    }

    private fun applyBuddyHostRead(owner: String, source: String, bot: String, session: String, at: Long) {
        if (owner.isBlank() || source.isBlank() || auth.accountId != owner) return
        if (computers.any { it.id == source && !it.enabled }) return
        if (!allDevices && computer?.id == source)
            buddies = buddies.hostReadAcknowledged(bot, session, at)
        localRoster = localRoster.mapValues { (pc, rows) ->
            if (pc.id == source) rows.hostReadAcknowledged(bot, session, at) else rows
        }
    }

    fun loadBuddies() {
        val space = workspace ?: return
        rosterJob?.cancel()
        buddyLoading = true
        buddyError = null
        rosterJob = viewModelScope.launch {
            try {
                val peers = space.buddies()
                ensureActive()
                if (workspace !== space) return@launch
                buddies = buddyPositions.local(auth.accountId, computer?.id, peers.withReadPositions(buddies))
                cacheCurrent()
                preloadBuddyAvatars(getApplication(), buddies.map { it.avatar })
            }
            catch (e: Exception) { ensureActive(); buddyError = explain(e) }
            finally { if (isActive) buddyLoading = false }
        }
    }

    fun openId(id: String) {
        val remote = api ?: return
        val origin = tab
        lookup?.cancel()
        lookup = viewModelScope.launch {
            try {
                val item = remote.get(id)
                if (page == Page.TASKS && tab == origin) open(item)
            } catch (e: Exception) { ensureActive(); notices.trySend(explain(e)) }
        }
    }

    fun open(task: Task) = enterTask(task, tab == Tab.PEOPLE, ChatVisit())

    private fun enterTask(task: Task, buddy: Boolean, entry: ChatVisit) {
        stopWorkerPreview()
        clearWorkers()
        clearQueue()
        visit = entry
        readingBuddy = buddy
        selected = task
        attachments = emptyList()
        historyDue = false
        val key = keyFor(task.id)
        observe(key, task)
        cachedText = emptyList()
        val snapshot = if (!verifyingLink && computers.any { it.id == key.source && it.enabled && it.online })
            recent.get(key, task.clearedAt) else null
        messages = snapshot?.rows.orEmpty()
        live = ""
        liveId = null
        draft = drafts[key].orEmpty()
        historyCursor = snapshot?.cursor
        taskCursorTrail.clear()
        failedHistoryCursor = null
        issue = null
        page = Page.CHAT
        enterChat()
    }

    private fun enterChat() {
        openingHistory = null
        liveContext = LiveContext()
        syncedTail = null
        historyJob?.cancel()
        historyJob = null
        historyBusy = false
        historyDue = false
        initialHistoryRead = true
        subscription?.cancel()
        subscription = null
        sessionSubscribed = false
        val remote = api ?: return
        val id = selected?.id ?: return
        if (verifyingLink) {
            val opened = visit
            val owner = auth.accountId
            val protocol = encrypted
            resolveJob?.cancel()
            resolveJob = viewModelScope.launch {
                try {
                    val found = if (inTaskLink) remote.get(id)
                    else remote.searchTask(id, archived = selected?.archived == true)
                    ensureActive()
                    if (api !== remote || selected?.id != id || visit !== opened ||
                        auth.accountId != owner || encrypted != protocol || page != Page.CHAT) return@launch
                    selected = found
                    verifyingLink = false
                    enterChat()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    ensureActive()
                    if (api !== remote || selected?.id != id || visit !== opened ||
                        auth.accountId != owner || encrypted != protocol || page != Page.CHAT) return@launch
                    loading = false
                    issue = tr(R.string.lite_link_missing)
                }
            }
            return
        }
        subscription = viewModelScope.launch {
            for (attempt in 0..2) {
                if (api !== remote || selected?.id != id) break
                try {
                    remote.subscribe(id)
                    ensureActive()
                    if (api === remote && selected?.id == id) {
                        sessionSubscribed = true
                        questions?.invalidate()
                    }
                    break
                } catch (e: Exception) {
                    ensureActive()
                    if (e is LoginRequired || e is LinkError && e.code in revokedCodes || attempt == 2) break
                    delay(500L shl attempt)
                }
            }
        }
        if (!readingBuddy && selected?.archived != true) sessionRpc?.let { rpc ->
            clearQueue()
            val source = computer?.id
            val owner = auth.accountId
            questions = QuestionState(viewModelScope, id, rpc, source) {
                owner != null && owner == auth.accountId && source != null && source == computer?.id &&
                    sessionRpc === rpc && page == Page.CHAT && connected && foreground && !readingBuddy && selected?.id == id &&
                    computer?.enabled == true && selected?.archived == false && !signingOut &&
                    !verifyingLink && workerPreview == null
            }.also { it.refresh() }
            queueState = QueueState(viewModelScope, id, TaskQueue(rpc)) { snapshot ->
                // The queue temporarily hides the local echo. Keep it through dispatch until
                // the history page confirms persistence, unless the host withdrew it.
                if (snapshot.withdrawn.isNotEmpty())
                    messages = messages.filterNot { it.id.startsWith("pending/") && it.clientId in snapshot.withdrawn }
            }.also { it.refresh() }
        }
        refreshHistory()
    }

    private suspend fun waitRecoveryForeground(ms: Long): Boolean =
        withTimeoutOrNull(ms) {
            snapshotFlow { foreground }.first { !it }
            false
        } ?: true

    fun refreshHistory(older: Boolean = false, quiet: Boolean = false) {
        val remote = api ?: return
        val id = selected?.id ?: return
        if (!foreground) { resumeRead = true; return }
        if (historyJob?.isActive == true) {
            if (!older) historyDue = true
            return
        }
        historyDue = false
        val before = if (older) historyCursor ?: return else null
        if (older) failedHistoryCursor = null
        if (!older) historyWindow.started(android.os.SystemClock.elapsedRealtime())
        historyBusy = true
        if (!quiet && !older) loading = true
        val opened = visit
        val address = keyFor(id)
        val owner = auth.accountId
        val protocol = encrypted
        val firstRead = !older && initialHistoryRead
        if (!older) initialHistoryRead = false
        fun sameContext() = api === remote && visit === opened && address == keyFor(id) &&
            selected?.id == id && auth.accountId == owner && encrypted == protocol && page == Page.CHAT
        val ticket = if (!older) historyTicket(address) else null
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            var retries = 0
            val boundary = selected?.clearedAt ?: 0L
            var receivedPage = false
            try {
                while (true) {
                    if (!sameContext()) return@launch
                    try {
                        val revisionAtStart = activityRevision
                        // A roster refresh during history load or the visibility dwell can already
                        // describe a reply beyond the displayed page. Keep the earlier boundary.
                        val listed = if (readingBuddy && !older) buddyLists.entries
                            .firstOrNull { it.key.id == address.source }?.value?.singleOrNull { it.sessionId == id }
                        else null
                        val previewEpoch = previews.epoch
                        val history = if (!firstRead) remote.history(id, before) else {
                            val opening = OpeningHistory(id)
                            openingHistory = opening
                            try {
                                opening.read({ foreground && sameContext() },
                                    { schedulePushRefresh(terminal = false, history = true, list = false) }
                                ) { remote.history(id, null) }
                            } finally {
                                if (openingHistory === opening) openingHistory = null
                            }
                        }
                        val rows = history.messages
                        ensureActive()
                        if (!sameContext()) return@launch
                        receivedPage = true
                        cachedText = emptyList()
                        if (older) {
                            taskCursorTrail.advance(requireNotNull(before), history.before)
                            val combined = prependHistory(rows, messages)
                            historyCursor = history.before?.takeIf { it != before }
                            messages = combined
                        } else {
                            val first = rows.firstOrNull()?.id
                            val overlap = if (history.hasOlder) messages.indexOfFirst { it.id == first } else -1
                            if (overlap <= 0) {
                                if (historyCursor != history.before) taskCursorTrail.clear()
                                historyCursor = history.before
                            }
                            val optimistic = messages.filter { old -> old.id.startsWith("pending/") &&
                                rows.none { it.clientId == old.clientId || (it.clientId.isEmpty() && it.role == "user" && it.text == old.text &&
                                    kotlin.math.abs(it.createdAt - old.createdAt) < 60_000) } }
                            messages = (messages.take(overlap.coerceAtLeast(0)).filterNot { it.id.startsWith("pending/") } +
                                rows + optimistic).distinctBy { it.id }
                            if (live.isNotBlank() && rows.any { it.role == "assistant" &&
                                    (it.text == live || ((it.id == liveId || it.clientId == liveId) && it.text.length >= live.length)) }) {
                                live = ""
                                liveId = null
                            }
                            selected?.let { selected = previews.resolve(address, it, rows, live, previewEpoch) }
                            optional {
                                val revision = activityRevision
                                val titleAtRead = titleRevision
                                val metadataAtRead = metadataRevision
                                val contextAtRead = liveContext.revision
                                val received = remote.get(id)
                                if (sameContext()) {
                                    val latest = checkNotNull(selected)
                                    val named = if (titleAtRead == titleRevision) received else received.copy(title = latest.title)
                                    val current = if (metadataAtRead == metadataRevision) named else
                                        named.copy(archived = latest.archived, pinnedAt = latest.pinnedAt)
                                    val status = if (revision == activityRevision) current else current.copy(
                                        running = latest.running, startedAt = latest.startedAt,
                                        estimatedStart = latest.estimatedStart, needsInput = latest.needsInput)
                                    val resolved = liveContext.merge(status, latest, contextAtRead)
                                    syncTurn(latest, resolved)
                                    selected = previews.resolve(address, resolved.withCachedBuddy(latest), rows, live, previewEpoch)
                                    if (resolved.orcaRole != "lead") {
                                        if (workerPreview != null) stopWorkerPreview()
                                        if (leadWorkers.isNotEmpty() || workerListLeadId != null) clearWorkers()
                                    }
                                    if (!resolved.running && !historyDue && rows.any {
                                            it.role == "assistant" && (it.id == liveId || it.clientId == liveId ||
                                                live.isNotBlank() && it.text.startsWith(live))
                                        }) {
                                        live = ""
                                        liveId = null
                                    }
                                }
                            }
                        }
                        ensureActive()
                        if (!sameContext()) return@launch
                        if (!older && revisionAtStart == activityRevision && !historyDue) {
                            syncedTail = rows.lastOrNull()?.let { SyncedTail(address, opened, revisionAtStart, it.id, listed) }
                        }
                        val cleared = selected?.clearedAt ?: 0L
                        if (cleared != boundary) {
                            discardHistory(address)
                            messages = messages.filter { it.createdAt > cleared || it.id.startsWith("pending/") }
                        } else if (authorizedHistory(address)) {
                            recent.put(address, messages, historyCursor, cleared, history, paging = older)
                            if (!readingBuddy && buddies.none { it.sessionId == id }) ticket?.save(rows, cleared)
                        }
                        issue = null
                        break
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        ensureActive()
                        if (!sameContext()) return@launch
                        if (e is LinkError && e.code in revokedCodes) {
                            computer?.let { revokeBoard(it.id) }
                            previews.clear()
                            cachedText = emptyList()
                            messages = emptyList()
                            issue = explain(e)
                            break
                        }
                        if (!foreground) {
                            if (firstRead) initialHistoryRead = true
                            resumeRead = true
                            break
                        }
                        if (older) {
                            failedHistoryCursor = before
                            break
                        }
                        if (firstRead && !e.enrollmentRevoked() && LinkRecovery.canRetryHistory(e, retries)) {
                            val delayMs = LinkRecovery.historyDelayMs(retries)
                            retries++
                            if (!waitRecoveryForeground(delayMs)) {
                                if (firstRead) initialHistoryRead = true
                                resumeRead = true
                                return@launch
                            }
                            if (!sameContext()) return@launch
                            if (!foreground) {
                                if (firstRead) initialHistoryRead = true
                                resumeRead = true
                                return@launch
                            }
                            continue
                        }
                        if (!older && !LinkRecovery.retryable(e)) cachedText = emptyList()
                        if (firstRead && !receivedPage && ticket != null) {
                            val preview = historyFailurePreview(e, {
                                ticket.valid() && sameContext() && authorizedHistory(address) && foreground &&
                                    buddies.none { it.sessionId == id } && selected?.clearedAt == boundary &&
                                    messages.isEmpty() && live.isBlank()
                            }) { ticket.restore(boundary) }
                            if (!sameContext()) return@launch
                            cachedText = preview
                        }
                        issue = explain(e)
                        break
                    }
                }
            } finally {
                val self = currentCoroutineContext()[Job]
                if (historyJob === self) {
                    historyJob = null
                    loading = false
                    historyBusy = false
                    if (historyDue && selected?.id == id && foreground && sameContext()) refreshHistory(quiet = true)
                }
            }
        }
        historyJob = job
        job.start()
    }

    fun addAttachments(incoming: List<TaskAttachment>) {
        if (!encrypted || sending || page != Page.CHAT || readingBuddy || incoming.isEmpty()) return
        val batch = fitAttachmentBatch(attachments, incoming)
        if (batch.accepted.isNotEmpty()) attachments = attachments + batch.accepted
        batch.error?.let(notices::trySend)
    }

    fun addAttachment(file: TaskAttachment) = addAttachments(listOf(file))

    fun removeAttachment(file: TaskAttachment) {
        if (!sending) attachments = attachments - file
    }

    fun usePlugin(task: Task, plugin: ComposerPlugin, roster: List<ComposerPlugin>) {
        if (selected?.id != task.id || sending || !connected || readingBuddy || verifyingLink) return
        plugins[keyFor(task.id)] = plugin
        val before = draft
        draft = plugin.insert(before, roster)
        // Inserting/replacing the command changes only the prefix of the prompt.
        val key = keyFor(task.id)
        taskTags[key]?.let { taskTags[key] = it.shifted(draft.length - before.length) }
    }

    internal suspend fun mentionBuddies(rpc: TaskRpc, taskId: String? = null): List<Buddy> {
        val pc = computer?.id ?: throw IOException(tr(R.string.task_buddy_list_failed))
        fun valid() = rpc === sessionRpc && connected && !signingOut && computer?.id == pc &&
            if (taskId == null) page == Page.CREATE else page == Page.CHAT && selected?.id == taskId && !readingBuddy
        if (!valid()) throw IOException(tr(R.string.task_buddy_list_failed))
        val roster = buddyLists.entries.firstOrNull { it.key.id == pc }?.value?.takeIf { it.isNotEmpty() }
            ?: WorkspaceApi(rpc).buddies()
        currentCoroutineContext().ensureActive()
        if (!valid()) throw IOException(tr(R.string.task_buddy_list_failed))
        return roster
    }

    internal fun taskReferences(id: String) = taskTags[keyFor(id)].orEmpty()

    private fun storeTags(key: RecentHistory.Key, tags: List<BuddyReference>) {
        if (tags.isEmpty()) taskTags.remove(key) else taskTags[key] = tags
    }

    internal fun editTaskInput(id: String, text: String, tags: List<BuddyReference>) {
        if (selected?.id != id || page != Page.CHAT || readingBuddy || signingOut) return
        editDraft(text)
        if (tags.isNotEmpty()) storeTags(keyFor(id), tags)
    }

    fun editDraft(text: String) {
        draft = text
        val key = selected?.let { keyFor(it.id) } ?: return
        taskTags.remove(key)
        if (plugins[key]?.matches(text) == false) plugins.remove(key)
    }

    suspend fun models(): List<ModelOption> {
        val current = selected ?: return emptyList()
        return modelApi?.list(current).orEmpty()
    }

    internal suspend fun menuUsage(task: Task): UsageSource? {
        val rpc = sessionRpc ?: return null
        val pc = computer ?: return null
        val owner = auth.accountId ?: return null
        fun current() = owner == auth.accountId && rpc === sessionRpc && connected && page == Page.CHAT &&
            !readingBuddy && selected?.let {
                it.id == task.id && it.providerId == task.providerId && it.agent == task.agent && it.model == task.model
            } == true
        if (!current()) return null
        return rpc.readMenuUsage(task, pc) { targetId, read ->
            val target = computers.singleOrNull { it.id == targetId && it.enabled && it.online }
            if (!current() || target == null) null
            else withBoardLink(target) { link ->
                if (current() && computers.any { it.id == targetId && it.enabled && it.online }) read(link, target) else null
            }
        }?.takeIf { current() }
    }

    internal suspend fun readTeamModels(id: String): List<TeamModel> =
        withTeamDevice(id) { readTeamModelsForDevice(it, id) }

    internal suspend fun teamFavorites(id: String, change: FavoriteChange?): List<SavedModel> =
        withTeamDevice(id) { it.modelFavorites(change, includeFast = true) }

    private suspend fun <T> withTeamDevice(id: String, block: suspend (TaskRpc) -> T): T {
        val owner = auth.accountId ?: throw LoginRequired()
        val source = computer?.id ?: throw TeamIssue(tr(R.string.lite_not_connected))
        val session = selected?.id ?: throw TeamIssue(tr(R.string.lite_task_closed))
        val rpc = sessionRpc ?: throw TeamIssue(tr(R.string.lite_not_connected))
        fun target(): Computer {
            if (owner != auth.accountId || rpc !== sessionRpc || source != computer?.id ||
                page != Page.CHAT || selected?.id != session || readingBuddy || verifyingLink || !connected)
                throw TeamIssue(tr(R.string.lite_link_switched))
            return computers.singleOrNull { it.id == id && it.id != source && it.online && it.enabled }
                ?: throw TeamIssue(tr(R.string.lite_source_unavailable))
        }
        val rows = withBoardLink(target()) { rpcOnDevice ->
            target()
            if (!foreground || signingOut) throw TeamIssue(tr(R.string.lite_link_switched))
            block(rpcOnDevice)
        }
        currentCoroutineContext().ensureActive()
        target()
        return rows
    }

    /** Expanded history is a read-only view. Bind both detail channels to the displayed
     * group and actual execution computer, including remote Worker previews. */
    internal fun historyWorkReader(workerToken: Long? = null): WorkReader = object : WorkReader {
        private val opened = visit
        private val owner = auth.accountId
        private val lead = sessionRpc
        private val source = if (workerToken == null) lead else workerTargetRpc

        private fun current(work: HistoryWork, list: Boolean, completed: Boolean = false): Boolean {
            if (visit !== opened || owner == null || auth.accountId != owner || sessionRpc !== lead ||
                !foreground || !connected || verifyingLink || signingOut || page != Page.CHAT) return false
            fun matches(row: Message) = row.work?.acceptsRead(work, list, completed) == true
            if (workerToken == null) return selected?.id == work.session && workerPreview == null &&
                messages.any(::matches)
            val preview = workerPreview ?: return false
            val id = when (val target = preview.target) {
                is WorkerTarget.Local -> target.sessionId
                is WorkerTarget.Remote -> target.remoteSessionId
                is WorkerTarget.Unavailable -> return false
            }
            return source === workerTargetRpc && workerPreviewCurrent(workerToken, preview) &&
                preview.connected && !preview.suspended && preview.issue == null && id == work.session &&
                preview.messages.any(::matches)
        }

        private suspend fun <T> read(work: HistoryWork, list: Boolean = false, block: suspend (TaskRpc) -> T): T {
            val rpc = source ?: throw IOException(tr(R.string.lite_not_connected))
            if (!current(work, list)) badHistory()
            if (workerToken != null) {
                val preview = workerPreview ?: badHistory()
                WorkerApi(lead ?: badHistory()).verify(preview.leadSessionId, workerSource ?: badHistory(), preview.worker, rpc)
                if (!current(work, list)) badHistory()
            }
            val result = block(rpc)
            currentCoroutineContext().ensureActive()
            if (!current(work, list, completed = true)) badHistory()
            return result
        }

        override suspend fun page(work: HistoryWork, window: WorkWindow) =
            read(work, list = true) { it.workPage(work, window) }

        override suspend fun details(work: HistoryWork, call: ToolCall) =
            read(work) { it.readToolDetails(work.session, call) }
    }

    suspend fun toolDetails(call: ToolCall): ToolCall {
        val service = api ?: throw IOException(tr(R.string.lite_not_connected))
        val id = selected?.id ?: throw IOException(tr(R.string.lite_task_closed))
        if (verifyingLink || messages.none { it.tool == call }) throw IOException(tr(R.string.lite_record_changed))
        val detail = service.toolDetails(id, call)
        if (api !== service || selected?.id != id) throw IOException(tr(R.string.lite_link_switched))
        return detail
    }

    fun selectModel(choice: ModelOption, effort: String) {
        val current = selected ?: return
        val service = modelApi ?: return
        if (!connected || verifyingLink || sending || readingBuddy) return
        perform {
            val result = service.select(current, choice, effort)
            val latest = selected
            if (modelApi === service && latest?.id == current.id) {
                if (!result.deferred) {
                    val updated = latest.copy(agent = result.task.agent, model = result.task.model,
                        providerId = result.task.providerId, effort = result.task.effort)
                    selected = updated
                    tasks = tasks.map { if (it.id == updated.id) updated else it }
                }
                notices.trySend(if (result.deferred) tr(R.string.lite_model_deferred)
                    else tr(R.string.lite_model_saved))
                refreshHistory(quiet = true)
            }
        }
    }

    internal fun titleSaved(rpc: TaskRpc, id: String, title: String) {
        val pc = computer ?: return
        if (sessionRpc !== rpc || selected?.id != id || readingBuddy) return
        titleRevision++
        selected = selected?.copy(title = title)
        fun List<Task>.renamed() = map { if (it.id == id) it.copy(title = title) else it }
        tasks = tasks.renamed()
        collected = collected.map { if (it.computer.id == pc.id) it.copy(tasks = it.tasks.renamed()) else it }
        saveBoards()
        noteDevicesBoardChanged(pc.id)
    }

    /** Recheck ownership when the tap runs and after suspension. Keep each error on its card. */
    internal fun submitInteraction(state: QuestionState, action: suspend QuestionState.() -> Boolean) {
        val preview = workerPreview
        fun active(): Boolean {
            if (visibleQuestions !== state || signingOut || !connected || !foreground || verifyingLink ||
                readingBuddy || page != Page.CHAT || selected?.archived != false) return false
            if (preview == null) return workerPreview == null && selected?.id == state.sessionId
            val lead = workerLeadRpc ?: return false
            val target = workerTargetRpc ?: return false
            return state.sessionId == preview.target.executionSessionId() &&
                workerInputGuard(preview.token, preview.worker.id, preview.worker.sessionId,
                    preview.target, lead, target) == null
        }
        if (sending || !active() || state.submitting) return
        perform {
            if (active() && state.action() && active()) {
                if (preview == null) refreshHistory(quiet = true) else refreshWorkerHistory(quiet = true)
            }
        }
    }

    private fun clearQueue() {
        questions?.close()
        questions = null
        editJob?.cancel()
        queueState?.close()
        queueState = null
    }

    private fun queueAction(item: QueuedInput? = null, action: suspend (QueueState) -> Unit) {
        val state = queueState ?: return
        if (!connected || readingBuddy || verifyingLink || sending || selected?.id != state.sessionId) return
        if (item != null && state.snapshot?.entries?.contains(item) != true) {
            state.refresh()
            notices.trySend(tr(R.string.lite_queue_updated))
            return
        }
        perform {
            try {
                action(state)
            } finally {
                if (queueState === state) {
                    state.refresh()
                    refreshHistory(quiet = true)
                }
            }
        }
    }

    internal fun steer(item: QueuedInput) = queueAction(item) { state ->
        if ((state.snapshot?.running ?: selected?.running) != true || !item.canSteer) return@queueAction
        state.api.steer(state.sessionId, item)
    }

    internal suspend fun editQueued(item: QueuedInput, replacement: suspend () -> String?) {
        val state = queueState
        if (state == null || !connected || readingBuddy || verifyingLink || sending || editJob?.isActive == true ||
            state.sessionId != selected?.id || state.snapshot?.entries?.contains(item) != true) {
            throw IOException(tr(R.string.lite_queue_message_changed))
        }
        val job = currentCoroutineContext().job
        editJob = job
        try {
            val text = state.api.edit(state.sessionId, item) {
                withContext(Dispatchers.Main.immediate) {
                    val next = replacement()
                    if (queueState !== state || !connected || !foreground || selected?.id != state.sessionId)
                        throw IOException(tr(R.string.lite_link_changed))
                    next
                }
            }
            if (text != null && queueState === state) {
                messages = messages.map { message ->
                    if (message.id == "pending/" + item.clientId) message.copy(text = text) else message
                }
            }
        } finally {
            if (editJob === job) editJob = null
            if (queueState === state) state.refresh()
        }
    }

    internal fun cancelQueued(item: QueuedInput) = queueAction(item) { state ->
        if (!item.canCancel) return@queueAction
        val at = state.epoch
        val result = state.api.cancel(state.sessionId, item)
        if (queueState === state && selected?.id == state.sessionId) {
            state.apply(result.snapshot, at)
            if (!item.orcaAuthor.isNullOrBlank()) {
                notices.trySend(tr(R.string.lite_withdrawn))
            } else if (result.text.isNotBlank()) {
                val key = keyFor(state.sessionId)
                val offset = if (draft.isBlank()) 0 else draft.length + 1
                storeTags(key, taskTags[key].orEmpty() + result.buddyReferences.shifted(offset))
                draft = listOf(draft, result.text).filter { it.isNotBlank() }.joinToString("\n")
                notices.trySend(tr(R.string.lite_withdrawn_draft))
            } else notices.trySend(tr(R.string.lite_withdrawn))
        }
    }

    internal fun toggleQueueHold(item: QueuedInput) = queueAction(item) { state ->
        if (!item.canToggleHold) return@queueAction
        val at = state.epoch
        val snapshot = state.api.toggleHold(state.sessionId, item)
        if (queueState === state && selected?.id == state.sessionId) state.apply(snapshot, at)
    }

    internal fun moveQueueFirst(item: QueuedInput) = queueAction(item) { state ->
        if (!item.canMoveFirst) return@queueAction
        val at = state.epoch
        val snapshot = state.api.moveFirst(state.sessionId, item)
        if (queueState === state && selected?.id == state.sessionId) state.apply(snapshot, at)
    }

    internal fun resumeQueue() = queueAction { state ->
        if (state.snapshot?.paused == true) state.api.resume(state.sessionId)
    }

    internal fun cardAddress(message: String, ordinal: Int): AnswerAddress? {
        val task = selected ?: return null
        if (message.isBlank() || ordinal < 0 || auth.accountId.isNullOrBlank() || computer?.id.isNullOrBlank()) return null
        return AnswerAddress(keyFor(task.id), message, ordinal)
    }

    internal fun respondToCard(address: AnswerAddress, source: String, text: String) {
        val current = selected ?: return
        val remote = api ?: return
        if (keyFor(current.id) != address.task || current.archived || readingBuddy || verifyingLink ||
            page != Page.CHAT || !foreground || sending || !connected || draft.isNotEmpty() ||
            attachments.isNotEmpty() || plugins[address.task] != null || text.isBlank() || text.length > 16_000 ||
            !cardActions.ready || !address.matches(messages, source)) return
        val token = address.token(text)
        if (cardActions.submitted(token)) return
        perform { sendNow(remote, current, text.trim(), emptyList(), token) }
    }

    fun send() {
        if (readingBuddy || verifyingLink) return
        val remote = api ?: return
        val item = selected ?: return
        val references = taskReferences(item.id)
        val text = if (references.isEmpty()) draft.trim() else draft
        val files = attachments
        if (text.isBlank() && files.isEmpty() || sending) return
        perform { sendNow(remote, item, text, files, references = references) }
    }

    private suspend fun sendNow(
        remote: TaskApi, item: Task, text: String, files: List<TaskAttachment>, receipt: String? = null,
        references: List<BuddyReference> = emptyList()
    ) {
        val client = UUID.randomUUID().toString()
        val display = (files.map { tr(R.string.lite_attachment_named, it.name) } + text).joinToString("\n").trim()
        val optimistic = Message("pending/$client", "user", text, System.currentTimeMillis(), client,
            attachments = files.map { it.pendingFile() })
        if (files.isNotEmpty()) sentImages.put(keyFor(item.id), "sent/$client", files)
        if (item.running || !queueState?.snapshot?.entries.isNullOrEmpty()) {
            sendingInput = QueuedInput(item.id, client, display, QueueStatus.SENDING, files.isNotEmpty(), false, false)
        }
        messages = messages + optimistic
        draft = ""
        val key = keyFor(item.id)
        drafts.remove(key)
        taskTags.remove(key)
        val plugin = plugins[key]
        val beforeSend = previews.epoch
        val queued = item.running || !queueState?.snapshot?.entries.isNullOrEmpty()
        try {
            val queue = queueState
            val at = queue?.epoch
            remote.send(item.id, text, client, files, plugin, references) { snapshot ->
                if (queue != null && at != null) queue.apply(snapshot, at)
            }
            currentCoroutineContext().ensureActive()
            if (keyFor(item.id) != key || api !== remote) return
            if (receipt != null) cardActions.accept(receipt)
            plugins.remove(key)
            if (selected?.id == item.id) {
                attachments = emptyList()
                if (!queued && previews.epoch == beforeSend &&
                    queue?.snapshot?.entries?.none { it.clientId == client } != false) {
                    previews.push(key, item, listOf(TaskChange(item.id, previewRow = optimistic)))
                }
                queue?.refresh()
                if (queue?.snapshot?.entries?.none { it.clientId == client } != false) {
                    selected = selected?.let { it.copy(running = true,
                        estimatedStart = it.startedAt == null || it.estimatedStart,
                        startedAt = it.startedAt ?: System.currentTimeMillis()) }?.also { observe(key, it) }
                }
                refreshHistory(quiet = true)
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (keyFor(item.id) != key || api !== remote) throw e
            sentImages.put(key, "sent/$client", emptyList())
            val stillHere = selected?.id == item.id
            val next = if (stillHere) draft else drafts[key].orEmpty()
            val recovered = listOf(text, next).filter { it.isNotBlank() }.joinToString("\n")
            storeTags(key, references + taskTags[key].orEmpty().shifted(if (text.isBlank()) 0 else text.length + 1))
            if (stillHere) {
                messages = messages.filterNot { it.id == optimistic.id }
                draft = recovered
            } else if (computer != null) drafts[key] = recovered
            throw e
        } finally {
            if (sendingInput?.clientId == client) sendingInput = null
        }
    }

    private fun canChangeMessage(task: Task, message: Message) =
        page == Page.CHAT && connected && !readingBuddy && !verifyingLink && !sending &&
            selected?.id == task.id && message.role == "user" && message in messages &&
            !message.id.startsWith("pending/") && editJob?.isActive != true

    internal fun forkMessage(task: Task, message: Message) {
        val remote = api ?: return
        if (!canChangeMessage(task, message) || !message.canFork ||
            (!hasOlder && messages.firstOrNull { it.role == "user" } == message)) return
        if (origins.size >= 12) { notices.trySend(tr(R.string.lite_link_depth)); return }
        val source = computer ?: return
        perform {
            val fork = remote.forkMessage(task, message)
            currentCoroutineContext().ensureActive()
            if (api !== remote || selected?.id != task.id || computer?.id != source.id) return@perform
            val current = selected ?: return@perform
            publishTask(fork, insert = true)
            origins.add(Origin(source, current, false, attachments, visit))
            depart(source)
            drafts[keyFor(fork.id)] = message.text
            enterTask(fork, false, ChatVisit())
        }
    }

    internal fun editMessage(task: Task, message: Message, text: String) {
        val remote = api ?: return
        val replacement = text.trim()
        if (!canChangeMessage(task, message) || !message.canEdit || replacement.isEmpty() ||
            replacement == message.text.trim() || selected?.running != false || draft.isNotEmpty() ||
            attachments.isNotEmpty() || !queueState?.snapshot?.entries.isNullOrEmpty() ||
            messages.lastOrNull { it.role == "user" } != message) return
        val key = keyFor(task.id)
        perform {
            val rewound = try {
                remote.rewindMessage(task, message)
            } catch (e: Exception) {
                if (api === remote && selected?.id == task.id) {
                    if (draft.isEmpty()) draft = replacement
                    refreshHistory(quiet = true)
                }
                throw e
            }
            currentCoroutineContext().ensureActive()
            if (api !== remote || selected?.id != task.id || key != keyFor(task.id)) return@perform
            historyJob?.cancel()
            historyBusy = false
            historyDue = false
            historyCursor = null
            messages = emptyList()
            live = ""
            liveId = null
            discardHistory(key)
            previews.remove(key)
            plugins.remove(key)
            rates.remove(key)
            selected = rewound
            publishTask(rewound)
            enterChat()
            if (draft.isNotEmpty() || attachments.isNotEmpty()) {
                taskTags[key]?.let { taskTags[key] = it.shifted(replacement.length + 1) }
                draft = listOf(replacement, draft).joinToString("\n")
                notices.trySend(tr(R.string.create_rewind_draft))
                return@perform
            }
            sendNow(remote, rewound, replacement, emptyList())
        }
    }

    fun stop() {
        if (readingBuddy || verifyingLink) return
        val remote = api ?: return
        val id = selected?.id ?: return
        perform {
            remote.stop(id)
            if (selected?.id == id) {
                selected = selected?.copy(running = false, startedAt = null)
                rates.remove(keyFor(id))
                queueState?.refresh()
                refreshHistory(quiet = true)
            }
            notices.trySend(tr(R.string.lite_stop_requested))
        }
    }

    fun newTask() {
        val remote = api ?: return
        page = Page.CREATE
        loading = false
        projects = tasks.mapNotNull { it.workingDir }.distinct()
        subscription = viewModelScope.launch { optional { projects = (remote.projects() + projects).distinct() } }
    }

    private fun permissionKey(field: String) = auth.accountId?.let { "creation.$field.$it" }
    internal fun defaultPermission(): String = permissionKey("default")?.let { prefs.getString(it, null) }
        ?.takeIf { it == "auto" || it == "bypassPermissions" }.orEmpty()

    internal fun defaultPermission(value: String) {
        val key = permissionKey("default") ?: return
        if (value in setOf("", "auto", "bypassPermissions")) prefs.edit { putString(key, value) }
    }

    internal suspend fun creationOptions(rpc: TaskRpc): List<NewTaskOption> {
        if (sessionRpc !== rpc || !connected || page != Page.CREATE) return emptyList()
        val suggested = defaultPermission().ifEmpty {
            permissionKey("last")?.let { prefs.getString(it, null) } ?: "auto"
        }
        val agent = tasks.firstOrNull()?.agent ?: "codex"
        val options = readNewTaskOptions(rpc, agent, suggested)
        currentCoroutineContext().ensureActive()
        return if (sessionRpc === rpc && connected && page == Page.CREATE) options else emptyList()
    }

    internal fun create(rpc: TaskRpc, text: String, dir: String?, option: NewTaskOption, effort: String, permission: String,
                        references: List<BuddyReference> = emptyList()) {
        val remote = api ?: return
        val key = permissionKey("last") ?: return
        if (sending || text.isBlank() || page != Page.CREATE || !connected || rpc !== sessionRpc) return
        perform {
            val created = remote.create(text, dir, option, effort, permission, references)
            currentCoroutineContext().ensureActive()
            if (api !== remote || page != Page.CREATE || key != permissionKey("last")) return@perform
            if (permission in setOf("auto", "bypassPermissions", "ask", "default", "acceptEdits")) {
                prefs.edit { putString(key, permission) }
            }
            publishTask(created, insert = true)
            open(created)
        }
    }

    private fun perform(block: suspend () -> Unit) {
        if (sending) return
        sending = true
        sendingJob = viewModelScope.launch {
            try { block() } catch (e: Exception) {
                ensureActive()
                notices.trySend(tr(R.string.lite_verify_before_retry, explain(e)))
            } finally {
                sending = false
                if (isActive && liveBoardInForeground() && allDevicesSyncJob?.isActive != true) {
                    ensureAllDevicesSync()
                }
            }
        }
    }

    internal fun folderComputer(): Computer? {
        val id = when (page) {
            Page.CHAT -> computer?.id
            Page.ROOM -> conversations.target?.actor?.homeDeviceId
            else -> null
        } ?: return null
        return computers.singleOrNull { it.id == id && it.enabled && it.online }
    }

    /** One immutable binding per visit. A passive path check must never bring up another connection. */
    internal fun taskFiles(): ComputerFiles? {
        val rpc = sessionRpc ?: return null
        val task = selected ?: return null
        val source = visit
        val scope = keyFor(task.id)
        val protocol = encrypted
        val owner = auth.accountId ?: return null
        return ComputerFiles(rpc) {
            foreground && !signingOut && !verifyingLink && connected && page == Page.CHAT &&
                source === visit && workerPreview == null && protocol == encrypted && auth.accountId == owner &&
                sessionRpc === rpc && selected?.id == task.id && selected?.clearedAt == task.clearedAt &&
                selected?.workingDir == task.workingDir && keyFor(task.id) == scope &&
                scope.source.isNotEmpty() && folderComputer()?.id == computer?.id && computer != null
        }
    }

    /** Explicit links in a private room may use the buddy's board link. Never guess a host for a group. */
    internal suspend fun <T> withRoomFiles(source: ChatVisit, pc: Computer, block: suspend (ComputerFiles) -> T): T {
        val owner = auth.accountId ?: throw LoginRequired()
        val protocol = encrypted
        val origin = page
        fun current() = foreground && source === visit && origin == Page.ROOM && page == origin &&
            auth.accountId == owner && !signingOut && protocol == encrypted && !verifyingLink && folderComputer()?.id == pc.id
        if (!current()) throw IOException(tr(R.string.lite_source_unavailable))
        val active = sessionRpc?.takeIf { connected && computer?.id == pc.id }
        val result = if (active != null) block(ComputerFiles(active) { current() && connected && sessionRpc === active })
            else withBoardLink(pc) { block(ComputerFiles(it, ::current)) }
        currentCoroutineContext().ensureActive()
        if (!current()) throw IOException(tr(R.string.lite_link_switched))
        return result
    }

    /** Resolve from the current account's snapshots only. A link that changed while the
     * card was on screen must not open a different conversation when tapped. */
    internal fun sessionLetterAction(opened: ChatVisit, id: String, origin: SessionOrigin): (() -> Unit)? {
        val owner = auth.accountId ?: return null
        val protocol = encrypted
        val screen = page
        fun destination(): SessionRoute? {
            if (visit !== opened || page != screen || workerPreview != null || signingOut ||
                auth.accountId != owner || encrypted != protocol) return null
            val home = when (screen) {
                Page.CHAT -> computer?.id
                Page.ROOM -> conversations.target?.actor?.homeDeviceId
                else -> return null
            }
            val mirror = screen == Page.ROOM && conversations.target?.actor != null &&
                conversations.line(id)?.let { it.imported && it.mine && it.kind == "human" && it.sessionOrigin == null } == true
            return origin.resolveSource(home, mirror, { buddyLists }, { boards })
        }
        val route = destination() ?: return null
        return {
            val rows = if (screen == Page.CHAT) messages else conversations.messages
            if (!foreground || destination() != route || rows.none { it.id == id && it.sessionOrigin == origin }) {
                notices.trySend(tr(R.string.lite_source_unavailable))
            } else if (sending || conversations.sending || verifyingLink || editJob?.isActive == true) {
                notices.trySend(tr(R.string.lite_confirm_wait))
            } else jumpTo(route.reference, route.buddy)
        }
    }

    fun jump(ref: TaskReference) = jumpTo(ref, buddy = false)

    private fun jumpTo(ref: TaskReference, buddy: Boolean) {
        if (page !in listOf(Page.CHAT, Page.ROOM) || sending || conversations.sending || verifyingLink) return
        val origin = if (page == Page.CHAT) computer?.id else conversations.target?.actor?.homeDeviceId
        val id = ref.deviceId ?: origin ?: boards.singleOrNull { board ->
            board.tasks.any { it.id == ref.sessionId }
        }?.computer?.id
        val pc = computers.singleOrNull { it.id == id && it.enabled && it.online }
        if (pc == null) {
            notices.trySend(tr(R.string.lite_source_unavailable))
            return
        }
        if (pc.id == computer?.id && selected?.id == ref.sessionId) {
            messageTarget = ref.messageId?.let { MessageTarget(it) }
            return
        }
        if (origins.size >= 12) { notices.trySend(tr(R.string.lite_link_depth)); return }
        val from = Origin(computer, selected, readingBuddy, attachments, visit)
        origins.add(from)
        if (from.task == null) conversations.foreground(false)
        depart(pc)
        verifyingLink = true
        messageTarget = ref.messageId?.let { MessageTarget(it) }
        loading = true
        enterTask(Task(ref.sessionId, tr(R.string.lite_linked_task), null, "", "", 0L, false, ""), buddy, ChatVisit())
        if (!connected) startLink()
    }

    private fun depart(destination: Computer?) {
        stopWorkerPreview()
        clearWorkers()
        clearQueue()
        selected?.let { old ->
            if (draft.isBlank()) drafts.remove(keyFor(old.id)) else drafts[keyFor(old.id)] = draft
            api?.let { remote -> viewModelScope.launch { optional { remote.unsubscribe(old.id) } } }
        }
        collectionJob?.cancel()
        subscription?.cancel()
        historyJob?.cancel()
        historyBusy = false
        resolveJob?.cancel()
        pendingRefresh?.cancel()
        pushHistoryRefresh = false
        pushListRefresh = false
        listRefreshQueued = false
        allDevicesSyncJob?.cancel()
        allDevicesSyncJob = null
        historyDue = false
        selected = null
        issue = null
        loading = false
        verifyingLink = false
        consumeTarget()
        if (destination?.id != computer?.id) {
            disconnect(resetScope = false)
            computer = destination
        }
    }

    private fun workerMessage(error: Exception): String =
        (error as? WorkerIssue)?.message ?: explain(error)

    internal fun clearWorkers() {
        workerListJob?.cancel()
        workerListJob = null
        workerLoadDebounce?.cancel()
        workerLoadDebounce = null
        workerListLeadId = null
        leadWorkers = emptyList()
    }

    internal fun ensureWorkers(task: Task) {
        if (task.orcaRole != "lead") {
            if (workerListLeadId != null || leadWorkers.isNotEmpty()) clearWorkers()
            return
        }
        if (selected?.id != task.id || page != Page.CHAT || !foreground || !connected || verifyingLink) return
        val rpc = sessionRpc ?: return
        val owner = auth.accountId ?: return
        val source = computer?.id ?: return
        if (workerListLeadId == task.id && workerListJob?.isActive == true) return
        workerListLeadId = task.id
        workerListJob?.cancel()
        workerListJob = viewModelScope.launch {
            try {
                val members = WorkerApi(rpc).members(task.id)
                currentCoroutineContext().ensureActive()
                if (owner != auth.accountId || rpc !== sessionRpc || source != computer?.id ||
                    page != Page.CHAT || selected?.id != task.id || selected?.orcaRole != "lead" ||
                    !connected || !foreground || verifyingLink) return@launch
                applyWorkers(task.id, members)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                if (selected?.id == task.id) workerListLeadId = null
            } finally {
                if (workerListJob === currentCoroutineContext()[Job]) workerListJob = null
            }
        }
    }

    private fun applyWorkers(leadId: String, members: List<WorkerMember>) {
        val task = selected ?: return
        if (page != Page.CHAT || task.id != leadId || task.orcaRole != "lead" || !connected || !foreground) return
        val root = keyFor(leadId)
        val currentKeys = members.mapNotNullTo(hashSetOf()) { root.forWorker(it) }
        leadWorkers.mapNotNull { root.forWorker(it) }.filterNot { it in currentKeys }.forEach(::discardHistory)
        val preview = workerPreview
        if (preview != null && preview.leadSessionId == leadId) {
            val latest = members.singleOrNull { it.id == preview.worker.id && it.sessionId == preview.worker.sessionId }
            if (latest == null) {
                closeWorkerPreview()
                notices.trySend(tr(R.string.worker_missing))
            } else if (latest.target != preview.target) {
                closeWorkerPreview()
                notices.trySend(tr(R.string.worker_changed))
            } else if (workerPreview?.token == preview.token) {
                val running = when (latest.status) {
                    "running" -> true
                    "done", "error" -> false
                    else -> preview.running
                }
                workerPreview = preview.copy(
                    worker = latest,
                    title = latest.title?.takeIf { it.isNotBlank() } ?: preview.title,
                    running = running
                )
                if (running && !workerSubscribed && workerTargetRpc != null) startWorkerPolling(preview.token)
            }
        }
        if (selected?.id == leadId && selected?.orcaRole == "lead") leadWorkers = members
    }

    private fun updateWorkerListMember(member: WorkerMember) {
        if (leadWorkers.any { it.id == member.id && it.sessionId == member.sessionId })
            leadWorkers = leadWorkers.map { if (it.id == member.id && it.sessionId == member.sessionId) member else it }
    }

    private fun onWorkerChangedSignal(leadId: String) {
        val task = selected ?: return
        if (page != Page.CHAT || task.id != leadId || task.orcaRole != "lead" ||
            !foreground || !connected || verifyingLink) return
        workerSignal++
        workerLoadDebounce?.cancel()
        workerLoadDebounce = viewModelScope.launch {
            delay(180)
            val current = selected ?: return@launch
            if (current.id == leadId) ensureWorkers(current)
        }
    }

    private fun unavailableWorker(target: WorkerTarget): String? = when (target) {
        is WorkerTarget.Unavailable -> tr(target.reason)
        is WorkerTarget.Local -> if (sessionRpc == null) tr(R.string.worker_disconnected) else null
        is WorkerTarget.Remote -> {
            val device = target.deviceId
            if (device == "local" || device == computer?.id) tr(R.string.worker_wrong_host)
            else if (computers.none { it.id == device && it.enabled && it.online && it.id != computer?.id })
                tr(R.string.worker_unavailable_remote_device)
            else null
        }
    }

    internal fun openWorker(worker: WorkerMember) {
        val task = selected ?: return
        if (task.orcaRole != "lead") { notices.trySend(tr(R.string.worker_lead_closed)); return }
        if (page != Page.CHAT || selected?.id != task.id) return
        if (!foreground || !connected || verifyingLink || sessionRpc == null) {
            notices.trySend(tr(R.string.worker_disconnected))
            return
        }
        val rpc = sessionRpc ?: return
        val owner = auth.accountId ?: return
        val source = computer?.id ?: return
        stopWorkerPreview()
        val token = workerTracker.open(task.id, worker)
        workerOwner = owner
        workerSource = source
        workerLeadRpc = rpc
        val problem = unavailableWorker(worker.target)
        val key = keyFor(task.id).forWorker(worker)
        val warm = if (problem == null && key != null && authorizedHistory(key) &&
            workerTracker.sameMember(leadWorkers, worker.id, worker.sessionId, worker.target) != null)
            recent.get(key)?.rows.orEmpty() else emptyList()
        val initial = WorkerPreview(
            token = token,
            leadSessionId = task.id,
            worker = worker,
            target = worker.target,
            title = worker.title.orEmpty(),
            messages = warm,
            loading = problem == null,
            issue = problem,
            running = worker.status == "running",
            connected = problem == null
        )
        workerPreview = initial
        workerInput.selectPreview(initial, workerInputKey(initial))
        if (problem != null) return
        launchWorkerPreview(initial)
    }

    private var workerOpening: OpeningHistory? = null

    private fun cancelWorkerJobs() {
        workerCursorTrail.clear()
        workerInteractions.close()
        workerOpening = null
        workerJob?.cancel()
        workerJob = null
        workerHistoryJob?.cancel()
        workerHistoryJob = null
        workerRefreshJob?.cancel()
        workerRefreshJob = null
        workerPollJob?.cancel()
        workerPollJob = null
        workerHistoryDue = false
        workerSubscribed = false
        workerTargetRpc = null
    }

    private fun stopWorkerPreview(unsubscribe: Boolean = true, clearDrafts: Boolean = false) {
        val preview = workerPreview
        val targetRpc = workerTargetRpc
        cancelWorkerJobs()
        workerInput.closePreview(clearDrafts)
        if (unsubscribe && preview != null && targetRpc != null) {
            val target = preview.target as? WorkerTarget.Local
            if (target != null) viewModelScope.launch {
                optional { TaskApi(targetRpc).unsubscribe(target.sessionId) }
            }
        }
        workerTracker.close()
        workerPreview = null
        workerOwner = null
        workerSource = null
        workerLeadRpc = null
    }

    internal fun closeWorkerPreview() {
        stopWorkerPreview()
        questions?.refresh()
    }

    internal val workerInputDraft: String get() = workerInput.draft
    internal val workerFiles get() = workerInput.files
    internal val workerInputQueue: QueueSnapshot? get() = workerInput.queue
    internal val workerInputBusy: Boolean get() = workerInput.busy
    internal val workerInputIssue: String? get() = workerInput.issue
    internal val workerInputReady: Boolean get() = workerInput.ready

    internal suspend fun workerModels(preview: WorkerPreview): WorkerModels {
        val lead = workerLeadRpc ?: throw WorkerIssue(R.string.worker_disconnected)
        val target = workerTargetRpc ?: throw WorkerIssue(R.string.worker_disconnected)
        val source = workerSource ?: throw WorkerIssue(R.string.worker_disconnected)
        return WorkerModels.open(preview, source, lead, target) {
            workerInputGuard(preview.token, preview.worker.id, preview.worker.sessionId,
                preview.target, lead, target) == null && !workerInputBusy && !sending
        }
    }

    private fun workerInputKey(preview: WorkerPreview): String = workerInputDraftKey(
        auth.accountId.orEmpty(), computer?.id.orEmpty(), preview.leadSessionId,
        preview.worker.id, preview.worker.sessionId, preview.target
    )

    private fun workerInputGuard(
        token: Long, workerId: String, workerSessionId: String, target: WorkerTarget,
        leadRpc: TaskRpc, targetRpc: TaskRpc
    ): String? {
        if (!foreground) return tr(R.string.worker_input_need_foreground)
        val preview = workerPreview ?: return tr(R.string.worker_input_stale)
        if (preview.token != token || preview.worker.id != workerId ||
            preview.worker.sessionId != workerSessionId || preview.target != target)
            return tr(R.string.worker_input_changed)
        if (preview.issue != null) return tr(R.string.worker_input_stale)
        if (signingOut || auth.accountId.isNullOrBlank() || auth.accountId != workerOwner)
            return tr(R.string.worker_input_changed)
        if (computer?.enabled != true) return tr(R.string.worker_input_no_permission)
        if (!connected || computer?.id != workerSource) return tr(R.string.worker_input_disconnected)
        if (page != Page.CHAT || verifyingLink || readingBuddy || selected?.id != preview.leadSessionId ||
            selected?.orcaRole != "lead" || selected?.archived == true) return tr(R.string.worker_input_stale)
        if (workerLeadRpc !== leadRpc || sessionRpc !== leadRpc || workerTargetRpc !== targetRpc)
            return tr(R.string.worker_input_changed)
        when (target) {
            is WorkerTarget.Local -> if (sessionRpc == null) return tr(R.string.worker_input_disconnected)
            is WorkerTarget.Unavailable -> return tr(R.string.worker_input_target_unavailable)
            is WorkerTarget.Remote -> {
                if (target.deviceId == "local" || target.deviceId == computer?.id)
                    return tr(R.string.worker_wrong_host)
                val device = computers.singleOrNull { it.id == target.deviceId }
                    ?: return tr(R.string.worker_input_no_permission)
                if (!device.enabled) return tr(R.string.worker_input_no_permission)
                if (!device.online || device.id == computer?.id) return tr(R.string.worker_input_disconnected)
            }
        }
        return null
    }

    internal val workerReferences get() = workerInput.references
    internal suspend fun workerBuddies(preview: WorkerPreview) = workerInput.mentionBuddies(preview)
    internal fun setWorkerInputDraft(preview: WorkerPreview, value: String, tags: List<BuddyReference> = emptyList()) =
        workerInput.updateDraft(preview, value, tags)

    internal fun addWorkerFiles(preview: WorkerPreview, incoming: List<TaskAttachment>) {
        if (!encrypted || signingOut || incoming.isEmpty()) return
        val current = workerPreview ?: return
        if (current.token != preview.token || current.leadSessionId != preview.leadSessionId ||
            current.worker.id != preview.worker.id || current.worker.sessionId != preview.worker.sessionId ||
            current.target != preview.target
        ) return
        workerInput.addFiles(preview, incoming)
    }

    internal fun removeWorkerFile(preview: WorkerPreview, file: TaskAttachment) = workerInput.removeFile(preview, file)

    internal fun sendWorkerInput(preview: WorkerPreview) = workerInput.send(preview) {
        val current = workerPreview
        if (current != null && current.token == preview.token && current.leadSessionId == preview.leadSessionId &&
            current.worker.id == preview.worker.id && current.worker.sessionId == preview.worker.sessionId &&
            current.target == preview.target && workerPreviewCurrent(current.token)) refreshWorkerHistory(quiet = true)
    }

    internal fun stopWorkerInput(preview: WorkerPreview) = workerInput.stop(preview) {
        val current = workerPreview
        if (current != null && current.token == preview.token && current.leadSessionId == preview.leadSessionId &&
            current.worker.id == preview.worker.id && current.worker.sessionId == preview.worker.sessionId &&
            current.target == preview.target && workerPreviewCurrent(current.token)) {
            workerPreview = current.copy(running = false)
            refreshWorkerHistory(quiet = true)
        }
    }

    internal fun steerWorkerInput(preview: WorkerPreview, item: QueuedInput) = workerInput.steer(preview, item)
    internal fun cancelWorkerInput(preview: WorkerPreview, item: QueuedInput) = workerInput.cancel(preview, item)
    internal fun toggleWorkerInputHold(preview: WorkerPreview, item: QueuedInput) =
        workerInput.toggleHold(preview, item)
    internal fun moveWorkerInputFirst(preview: WorkerPreview, item: QueuedInput) =
        workerInput.moveFirst(preview, item)
    internal fun resumeWorkerInputQueue(preview: WorkerPreview) = workerInput.resume(preview)
    internal suspend fun editWorkerInputQueued(
        preview: WorkerPreview, item: QueuedInput, replacement: suspend () -> String?
    ): String? = workerInput.editQueued(preview, item, replacement)

    internal fun retryWorker() {
        val preview = workerPreview ?: return
        if (!foreground || page != Page.CHAT || !connected || verifyingLink) return
        if (selected?.id != preview.leadSessionId || selected?.orcaRole != "lead" || workerLeadRpc !== sessionRpc) {
            notices.trySend(tr(R.string.worker_disconnected))
            return
        }
        val rpc = sessionRpc ?: return
        val problem = unavailableWorker(preview.target)
        if (problem != null) {
            workerInteractions.close()
            workerInput.suspendActive()
            workerPreview = preview.copy(issue = problem, loading = false, connected = false, suspended = true)
            return
        }
        val previousRpc = workerTargetRpc
        val oldTarget = preview.target as? WorkerTarget.Local
        cancelWorkerJobs()
        if (previousRpc != null && oldTarget != null) viewModelScope.launch {
            optional { TaskApi(previousRpc).unsubscribe(oldTarget.sessionId) }
        }
        workerLeadRpc = rpc
        val token = workerTracker.open(preview.leadSessionId, preview.worker)
        val next = preview.copy(
            token = token,
            failurePreview = emptyList(),
            issue = null,
            loading = true,
            connected = true,
            suspended = false,
            subscribed = false
        )
        workerPreview = next
        workerInput.selectPreview(next, workerInputKey(next))
        launchWorkerPreview(next)
    }

    private fun workerPreviewCurrent(token: Long, expected: WorkerPreview? = null): Boolean {
        val current = workerPreview ?: return false
        if (current.token != token) return false
        if (expected != null && (current.leadSessionId != expected.leadSessionId ||
                current.worker.id != expected.worker.id || current.worker.sessionId != expected.worker.sessionId ||
                current.target != expected.target)) return false
        val task = selected ?: return false
        return foreground && page == Page.CHAT && connected && !verifyingLink &&
            auth.accountId != null && auth.accountId == workerOwner && computer?.id == workerSource &&
            task.id == current.leadSessionId && task.orcaRole == "lead" && workerLeadRpc === sessionRpc
    }

    private fun workerCacheKey(preview: WorkerPreview) = keyFor(preview.leadSessionId).forWorker(preview.worker)

    private fun checkWorkerBoundary(initial: WorkerPreview, verified: VerifiedWorker) {
        val current = workerPreview ?: return
        val key = workerCacheKey(initial) ?: return
        val boundary = verified.task.clearedAt
        if (current.messages.isNotEmpty() && boundary > 0 && recent.get(key, boundary) == null) {
            workerPreview = current.copy(messages = emptyList(), cursor = null, hasOlder = false)
        }
    }

    private suspend fun firstWorkerHistory(
        initial: WorkerPreview, verified: VerifiedWorker, rpc: TaskRpc, session: String, ticket: HistoryDisk.Ticket?
    ): TaskApi.HistoryPage? {
        fun current() = workerPreviewCurrent(initial.token, initial) && workerTargetRpc === rpc
        val opening = OpeningHistory(session)
        workerOpening = opening
        try {
            val remote = TaskApi(rpc)
            return opening.read(::current, { workerHistoryDue = true }) { remote.history(session, null) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            val key = workerCacheKey(initial)
            val fallback = if (ticket == null || key == null) emptyList() else historyFailurePreview(e, {
                val open = workerPreview
                ticket.valid() && current() && authorizedHistory(key) && open != null &&
                    open.loading && open.messages.isEmpty() && open.live.isEmpty() && open.issue == null
            }) { ticket.restore(verified.task.clearedAt) }
            if (current()) applyWorkerFailure(initial.token, initial, e, fallback)
            return null
        } finally {
            if (workerOpening === opening) workerOpening = null
        }
    }

    private fun cacheWorker(preview: WorkerPreview, verified: VerifiedWorker, history: TaskApi.HistoryPage,
                            ticket: HistoryDisk.Ticket?) {
        val key = workerCacheKey(preview) ?: return
        if (!authorizedHistory(key)) return
        // Only keep the confirmed newest window. Saving paged history would lose the DB boundary.
        recent.put(key, history.messages, history.before, verified.task.clearedAt)
        ticket?.save(history.messages, verified.task.clearedAt)
    }

    private fun applyWorkerFailure(token: Long, expected: WorkerPreview, error: Exception,
                                   fallback: List<Message> = emptyList()) {
        if (!workerPreviewCurrent(token, expected)) return
        workerInteractions.close()
        val current = workerPreview?.takeIf { it.token == token } ?: return
        if (error.invalidatesWorkerHistory()) {
            workerCacheKey(current)?.let(::discardHistory)
            workerInput.suspendActive()
            val local = current.target as? WorkerTarget.Local
            val rpc = workerTargetRpc
            cancelWorkerJobs()
            if (local != null && rpc != null && current.subscribed) viewModelScope.launch {
                optional { TaskApi(rpc).unsubscribe(local.sessionId) }
            }
            workerPreview = current.copy(token = workerTracker.invalidate(), subscribed = false,
                messages = emptyList(), failurePreview = emptyList(), live = "", liveId = null,
                cursor = null, hasOlder = false, loading = false, historyBusy = false, issue = workerMessage(error))
        } else workerPreview = current.copy(loading = false, historyBusy = false, issue = workerMessage(error),
            failurePreview = fallback)
    }

    private fun applyWorkerLoaded(
        token: Long, expected: WorkerPreview, verified: VerifiedWorker,
        history: TaskApi.HistoryPage, subscribed: Boolean, ticket: HistoryDisk.Ticket?
    ) {
        if (!workerPreviewCurrent(token, expected)) return
        val current = workerPreview?.takeIf { it.token == token } ?: return
        cacheWorker(current, verified, history, ticket)
        val member = verified.member
        val title = verified.task.title.takeIf { it.isNotBlank() && it != tr(R.string.task_untitled) }
        val live = current.unconfirmedText(history.messages)
        workerPreview = current.copy(
            messages = history.messages,
            failurePreview = emptyList(),
            live = live,
            liveId = current.liveId.takeIf { live.isNotEmpty() },
            loading = false,
            historyBusy = false,
            hasOlder = history.before != null,
            cursor = history.before,
            issue = null,
            running = verified.task.running || member.status == "running",
            executionModel = verified.task.model,
            executionEffort = verified.task.effort,
            executionProvider = verified.task.providerId,
            worker = member,
            title = title ?: current.title,
            connected = true,
            suspended = false,
            subscribed = subscribed
        )
        workerSubscribed = subscribed
        val loaded = workerPreview ?: return
        bindWorkerControls(loaded)
        updateWorkerListMember(member)
        if (workerHistoryDue) refreshWorkerHistory(quiet = true)
    }

    private fun bindWorkerControls(loaded: WorkerPreview, bindInput: Boolean = true) {
        val owner = workerOwner
        val source = workerSource
        val leadRpc = workerLeadRpc
        val targetRpc = workerTargetRpc
        if (owner != null && source != null && leadRpc != null && targetRpc != null) {
            val guard = {
                workerInputGuard(loaded.token, loaded.worker.id, loaded.worker.sessionId,
                    loaded.target, leadRpc, targetRpc)
            }
            workerInteractions.bind(loaded, owner, source, leadRpc, targetRpc, guard)
            if (!bindInput) return
            workerInput.bind(
                preview = loaded,
                draftKey = workerInputKey(loaded),
                owner = owner,
                leadDeviceId = source,
                leadRpc = leadRpc,
                targetRpc = targetRpc,
                guard = guard
            )
        }
    }

    private fun launchWorkerPreview(initial: WorkerPreview) {
        workerInteractions.close()
        workerJob?.cancel()
        workerHistoryJob?.cancel()
        workerRefreshJob?.cancel()
        workerPollJob?.cancel()
        workerHistoryDue = false
        workerSubscribed = false
        workerTargetRpc = null
        val token = initial.token
        val ticket = workerCacheKey(initial)?.let(::historyTicket)
        val leadRpc = workerLeadRpc ?: return
        val leadDevice = workerSource ?: return
        when (val target = initial.target) {
            is WorkerTarget.Local -> {
                workerJob = viewModelScope.launch {
                    try {
                        val verified = WorkerApi(leadRpc).verify(initial.leadSessionId, leadDevice, initial.worker, leadRpc)
                        if (!workerPreviewCurrent(token, initial)) return@launch
                        workerTargetRpc = leadRpc
                        checkWorkerBoundary(initial, verified)
                        var subscribed = false
                        try {
                            TaskApi(leadRpc).subscribe(target.sessionId)
                            subscribed = true
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                        }
                        if (!workerPreviewCurrent(token, initial)) {
                            if (subscribed) optional { TaskApi(leadRpc).unsubscribe(target.sessionId) }
                            return@launch
                        }
                        val history = firstWorkerHistory(initial, verified, leadRpc, target.sessionId, ticket)
                            ?: return@launch
                        if (!workerPreviewCurrent(token, initial)) return@launch
                        applyWorkerLoaded(token, initial, verified, history, subscribed, ticket)
                        startWorkerPolling(token)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        ensureActive()
                        applyWorkerFailure(token, initial, e)
                    }
                }
            }
            is WorkerTarget.Remote -> {
                val pc = computers.singleOrNull {
                    it.id == target.deviceId && it.enabled && it.online && it.id != computer?.id
                }
                if (pc == null) {
                    applyWorkerFailure(token, initial, WorkerIssue(R.string.worker_unavailable_remote_device))
                    return
                }
                workerJob = viewModelScope.launch {
                    try {
                        val latest = WorkerApi(leadRpc).members(initial.leadSessionId)
                        if (!workerPreviewCurrent(token, initial)) return@launch
                        val member = workerTracker.sameMember(latest, initial.worker.id, initial.worker.sessionId, target)
                            ?: throw WorkerIssue(if (latest.any {
                                it.id == initial.worker.id && it.sessionId == initial.worker.sessionId
                            }) R.string.worker_changed else R.string.worker_missing)
                        if (!workerPreviewCurrent(token, initial)) return@launch
                        withPeer(pc) { link ->
                            if (!workerPreviewCurrent(token, initial)) return@withPeer
                            val verified = WorkerApi(leadRpc).verify(initial.leadSessionId, leadDevice, member, link)
                            if (!workerPreviewCurrent(token, initial)) return@withPeer
                            workerTargetRpc = link
                            checkWorkerBoundary(initial, verified)
                            var subscribed = false
                            try {
                                TaskApi(link).subscribe(target.remoteSessionId)
                                subscribed = true
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                            }
                            if (!workerPreviewCurrent(token, initial)) {
                                if (subscribed) optional { TaskApi(link).unsubscribe(target.remoteSessionId) }
                                return@withPeer
                            }
                            val history = firstWorkerHistory(initial, verified, link, target.remoteSessionId, ticket)
                                ?: return@withPeer
                            if (!workerPreviewCurrent(token, initial)) return@withPeer
                            applyWorkerLoaded(token, initial, verified, history, subscribed, ticket)
                            startWorkerPolling(token)
                            coroutineScope {
                                if (subscribed) launch { listenWorkerLink(link, token, initial, target.remoteSessionId) }
                                launch { link.monitor() }
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        ensureActive()
                        applyWorkerFailure(token, initial, e)
                    } finally {
                        if (workerPreview?.token == token) {
                            workerInteractions.close()
                            workerTargetRpc = null
                            workerSubscribed = false
                        }
                    }
                }
            }
            is WorkerTarget.Unavailable -> applyWorkerFailure(token, initial, WorkerIssue(target.reason))
        }
    }

    private fun startWorkerPolling(token: Long) {
        workerPollJob?.cancel()
        workerPollJob = viewModelScope.launch {
            while (isActive) {
                val preview = workerPreview?.takeIf { it.token == token } ?: break
                val visible = foreground && page == Page.CHAT && !verifyingLink && connected
                val interval = workerPollInterval(visible, foreground, preview.running, preview.subscribed)
                    ?: break
                delay(interval)
                if (!workerPreviewCurrent(token)) break
                val latest = workerPreview ?: break
                if (!foreground || page != Page.CHAT || !connected || verifyingLink ||
                    !latest.running || latest.subscribed) break
                refreshWorkerHistory(quiet = true)
            }
        }
    }

    private suspend fun listenWorkerLink(
        link: DeviceLink, token: Long, initial: WorkerPreview, targetId: String
    ) {
        for (event in link.events) {
            if (!workerPreviewCurrent(token, initial)) break
            workerInteractions.onEvent(link, event.channel, event.data)
            if (event.channel == "maker:input:projection") {
                val data = event.data as? org.json.JSONObject
                val current = workerPreview?.takeIf {
                    val remote = it.target as? WorkerTarget.Remote
                    it.token == token && remote?.remoteSessionId == targetId && workerTargetRpc === link
                }
                if (data != null && current != null && data.optString("sessionId") == targetId) {
                    workerInput.pushed(current, data)
                }
            }
            val changes = TaskPush.parse(event.channel, event.data)
            if (changes.isEmpty()) continue
            applyWorkerChanges(token, changes, link, targetId)
        }
    }

    private fun workerTargetSession(preview: WorkerPreview): String? = when (val target = preview.target) {
        is WorkerTarget.Local -> target.sessionId
        is WorkerTarget.Remote -> target.remoteSessionId
        is WorkerTarget.Unavailable -> null
    }

    private fun applyWorkerChanges(
        token: Long, changes: List<TaskChange>, link: TaskRpc? = null, targetId: String? = null
    ) {
        val preview = workerPreview?.takeIf { it.token == token } ?: return
        if (!workerPreviewCurrent(token, preview)) return
        if (targetId != null && workerTargetSession(preview) != targetId) return
        if (link != null && workerTargetRpc !== link) return
        var current = preview
        var refresh = false
        var touchedLive = false
        val buffer = StringBuilder(current.live)
        for (change in changes) {
            if (change.sessionId != workerTargetSession(current)) continue
            if (workerOpening?.receive(change) == true) continue
            if (change.historyOnly && !current.historyBusy && change.workPatch != null) {
                val patched = current.messages.applyWorkPatch(change.workPatch)
                if (patched != null) {
                    current = current.copy(messages = patched)
                    continue
                }
            }
            change.running?.let { running -> current = current.copy(running = running) }
            change.text?.let { text ->
                if (!change.append || change.messageId != null && current.liveId != change.messageId) {
                    buffer.clear()
                    // A refresh can commit the prefix while the same Worker is still streaming.
                    if (change.append) current.persistedPrefix(change.messageId)?.let { buffer.append(it) }
                }
                current = current.copy(liveId = change.messageId ?: current.liveId)
                buffer.append(text)
                touchedLive = true
            }
            refresh = refresh || change.refresh
        }
        if (touchedLive) current = current.copy(live = buffer.toString().takeLast(100_000))
        workerPreview = current
        if (refresh) {
            if (workerRefreshJob?.isActive == true && changes.all { it.historyOnly }) return
            workerRefreshJob?.cancel()
            workerRefreshJob = viewModelScope.launch {
                delay(450)
                if (workerPreviewCurrent(token, current)) refreshWorkerHistory(quiet = true)
            }
        }
    }

    internal fun refreshWorker(older: Boolean = false) = refreshWorkerHistory(older = older, quiet = false)

    private fun refreshWorkerHistory(older: Boolean = false, quiet: Boolean = false) {
        val preview = workerPreview ?: return
        val leadRpc = workerLeadRpc ?: return
        val targetRpc = workerTargetRpc ?: return
        val leadDevice = workerSource ?: return
        if (!foreground || page != Page.CHAT || !connected || verifyingLink) return
        if (!workerPreviewCurrent(preview.token, preview)) return
        if (preview.loading || workerHistoryJob?.isActive == true) {
            workerHistoryDue = true
            return
        }
        val before = if (older) preview.cursor ?: return else null
        if (older && preview.historyBusy) return
        val token = preview.token
        val ticket = if (older) null else workerCacheKey(preview)?.let(::historyTicket)
        workerHistoryDue = false
        workerPreview = preview.copy(
            loading = preview.messages.isEmpty() && !older,
            failedBefore = if (older) null else preview.failedBefore,
            historyBusy = true
        )
        workerHistoryJob = viewModelScope.launch {
            val job = currentCoroutineContext()[Job]
            try {
                val verified = WorkerApi(leadRpc).verify(preview.leadSessionId, leadDevice, preview.worker, targetRpc)
                if (!workerPreviewCurrent(token, preview)) return@launch
                val targetId = when (val target = verified.member.target) {
                    is WorkerTarget.Local -> target.sessionId
                    is WorkerTarget.Remote -> target.remoteSessionId
                    is WorkerTarget.Unavailable -> throw WorkerIssue(target.reason)
                }
                val history = TaskApi(targetRpc).history(targetId, before)
                if (!workerPreviewCurrent(token, preview)) return@launch
                val current = workerPreview?.takeIf { it.token == token } ?: return@launch
                val rows = history.messages
                val page = current.mergeWorkerPage(history, before, verified.task.clearedAt)
                if (before != null) workerCursorTrail.advance(before, page.cursor)
                else if (page.cursor != current.cursor) workerCursorTrail.clear()
                val combined = page.rows
                val cursor = page.cursor
                if (!older) cacheWorker(current, verified, history, ticket)
                val live = if (older) current.live else current.unconfirmedText(rows)
                val title = verified.task.title.takeIf { it.isNotBlank() && it != tr(R.string.task_untitled) }
                workerPreview = current.copy(
                    messages = combined,
                    live = live,
                    liveId = if (live.isEmpty()) null else current.liveId,
                    cursor = cursor,
                    hasOlder = cursor != null,
                    historyBusy = false,
                    loading = false,
                    issue = null,
                    running = verified.task.running || verified.member.status == "running",
                    executionModel = verified.task.model,
                    executionEffort = verified.task.effort,
                    executionProvider = verified.task.providerId,
                    worker = verified.member,
                    title = title ?: current.title,
                    connected = true,
                    suspended = false
                )
                if (workerQuestions == null && current.issue != null) {
                    workerPreview?.let { bindWorkerControls(it, bindInput = !workerInput.ready) }
                }
                updateWorkerListMember(verified.member)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                if (older && !e.invalidatesWorkerHistory() && workerPreviewCurrent(token, preview)) {
                    workerPreview = workerPreview?.copy(failedBefore = before, historyBusy = false)
                } else applyWorkerFailure(token, preview, e)
            } finally {
                if (isActive) {
                    if (workerHistoryJob === job) workerHistoryJob = null
                    val current = workerPreview?.takeIf { it.token == token }
                    if (current != null && current.historyBusy) workerPreview = current.copy(historyBusy = false)
                    if (workerHistoryDue && workerPreviewCurrent(token, preview)) {
                        workerHistoryDue = false
                        refreshWorkerHistory(quiet = true)
                    }
                }
            }
        }
    }

    private fun suspendWorkerPreview() {
        val preview = workerPreview
        val targetRpc = workerTargetRpc
        val localTarget = preview?.target as? WorkerTarget.Local
        cancelWorkerJobs()
        workerInput.suspendActive()
        if (targetRpc != null && localTarget != null) viewModelScope.launch {
            optional { TaskApi(targetRpc).unsubscribe(localTarget.sessionId) }
        }
        if (preview != null) {
            workerPreview = preview.copy(
                token = workerTracker.invalidate(),
                connected = false,
                suspended = true,
                loading = false,
                historyBusy = false,
                live = "",
                liveId = null,
                subscribed = false
            )
        }
    }

    private fun resumeWorkerPreview() {
        val preview = workerPreview ?: return
        if (!foreground || page != Page.CHAT || !connected || verifyingLink) return
        if (selected?.id != preview.leadSessionId || selected?.orcaRole != "lead") return
        val rpc = sessionRpc ?: return
        if (workerOwner != auth.accountId || workerSource != computer?.id) return
        workerLeadRpc = rpc
        val problem = unavailableWorker(preview.target)
        val token = workerTracker.open(preview.leadSessionId, preview.worker)
        val next = preview.copy(
            token = token,
            failurePreview = emptyList(),
            loading = problem == null,
            historyBusy = false,
            issue = problem,
            connected = problem == null,
            suspended = problem != null,
            subscribed = false
        )
        workerPreview = next
        workerInput.selectPreview(next, workerInputKey(next))
        if (problem != null) return
        launchWorkerPreview(next)
    }

    private fun returnFromLink() {
        val restore = origins.removeAt(origins.lastIndex)
        depart(restore.pc)
        val previous = restore.visit.returning()
        if (restore.task == null) {
            visit = previous
            page = Page.ROOM
            conversations.foreground(true)
        } else {
            enterTask(restore.task, restore.buddy, previous)
            attachments = restore.files
        }
        if (!connected && restore.pc != null) startLink()
    }

    fun back() {
        if (workerPreview != null) { closeWorkerPreview(); return }
        if (sending) { notices.trySend(tr(R.string.lite_confirm_wait)); return }
        if (page == Page.CHAT && origins.isNotEmpty()) { returnFromLink(); return }
        consumeTarget()
        when (page) {
            Page.ROOM -> {
                if (conversations.sending || conversations.closeThread()) return
                conversations.close()
                page = Page.TASKS
            }
            Page.CREATE, Page.CHAT -> {
                stopWorkerPreview()
                clearWorkers()
                clearQueue()
                subscription?.cancel()
                historyJob?.cancel()
                historyBusy = false
                selected?.let { item ->
                    if (draft.isNotBlank()) drafts[keyFor(item.id)] = draft else drafts.remove(keyFor(item.id))
                    api?.let { remote -> viewModelScope.launch { optional { remote.unsubscribe(item.id) } } }
                }
                attachments = emptyList()
                val selectedAtExit = selected?.let { previews.resolve(keyFor(it.id), it, messages, live, readEpoch = 0) }
                if (selectedAtExit != null && readingBuddy && selectedAtExit.preview.isNotBlank()) {
                    val messageAt = messages.latestPreview(selectedAtExit.clearedAt)
                        ?.takeIf { it.previewText() == selectedAtExit.preview }?.previewAt
                    fun List<Buddy>.latest() = map { buddy ->
                        if (buddy.sessionId == selectedAtExit.id) buddy.copy(preview = selectedAtExit.preview,
                            messageAt = messageAt ?: buddy.messageAt.takeIf { buddy.preview == selectedAtExit.preview })
                        else buddy
                    }
                    buddies = buddies.latest()
                    localRoster = localRoster.mapValues { (pc, rows) ->
                        if (pc.id == computer?.id) rows.latest() else rows
                    }
                }
                if (selectedAtExit != null && !readingBuddy && !allDevices) {
                    tasks = tasks.map { if (it.id == selectedAtExit.id) selectedAtExit else it }
                    computer?.id?.let { source -> tasks = workerActivity.applyTasks(source, tasks) }
                    cacheCurrent()
                }
                selected = null
                live = ""
                messages = emptyList()
                draft = ""
                loading = false
                page = Page.TASKS
                if (allDevices) {
                    val source = computer?.id
                    val updated = selectedAtExit
                    if (updated != null && !readingBuddy) collected = collected.map { board ->
                        if (board.computer.id != source) board else board.copy(
                            tasks = board.tasks.map { if (it.id == updated.id) updated else it })
                    }
                    if (updated != null && !readingBuddy) collected = collected.withWorkerActivity()
                    if (updated != null && !readingBuddy) saveBoards()
                    disconnect(resetScope = false)
                    if (collectionInterrupted || tab == Tab.TASKS) collectAll()
                } else if (connected) { issue = null; refreshList(quiet = true) }
            }
            Page.TASKS -> tab = Tab.TASKS
            else -> Unit
        }
        if (allDevices) ensureAllDevicesSync()
    }

    private fun cancelReads() {
        workerListJob?.cancel()
        workerListJob = null
        workerListLeadId = null
        val preview = workerPreview
        cancelWorkerJobs()
        workerInput.suspendActive()
        if (preview != null) workerPreview = preview.copy(
            token = workerTracker.invalidate(),
            connected = false,
            suspended = true,
            loading = false,
            historyBusy = false,
            subscribed = false
        )
        clearQueue()
        resolveJob?.cancel()
        enrichment?.cancel()
        lookup?.cancel()
        rosterJob?.cancel()
        buddyLoading = false
        subscription?.cancel()
        listJob?.cancel()
        historyJob?.cancel()
        buddyReads.values.forEach { it.cancel() }
        buddyReads.clear()
        historyBusy = false
        historyDue = false
        pendingRefresh?.cancel()
        pushHistoryRefresh = false
        pushListRefresh = false
        listRefreshQueued = false
        urgentListQueued = false
        workerActivitySyncRequested = false
    }

    private fun disconnect(resetScope: Boolean = true) {
        stopWorkerPreview(unsubscribe = false, clearDrafts = true)
        clearWorkers()
        collectionJob?.cancel()
        allDevicesSyncJob?.cancel()
        allDevicesSyncJob = null
        pushHistoryRefresh = false
        pushListRefresh = false
        listRefreshQueued = false
        urgentListQueued = false
        workerActivitySyncRequested = false
        if (resetScope) {
            workerActivity.clear()
            taskRunningOverlay.clear()
            boardAttentionOverlay.clear()
            boardIdentityEpoch++
            allDevicesSyncPlanner.reset(clearHistory = true)
            boardReadGeneration.clear()
            cancelArchives()
            origins.clear()
            visit = ChatVisit()
            verifyingLink = false
            consumeTarget()
            allDevices = false
            collectionIssue = null
        }
        restoreOpen = false
        computer = null
        linkJob?.cancel()
        cancelReads()
        sendingJob?.cancel()
        sendingInput = null
        api = null
        connected = false
        issue = null
        loading = false
        sending = false
        selected = null
        modelApi = null
        (sessionRpc as? DeviceLink)?.sessionConsumerActive = false
        sessionRpc = null
        attachments = emptyList()
        workspace = null
        syncedTail = null
        attention = emptyList()
        unreadRuns = emptyMap()
        buddies = emptyList()
        readingBuddy = false
        buddyError = null
        if (resetScope) inboxError = null
        tasks = emptyList()
        projects = emptyList()
        messages = emptyList()
        draft = ""
        live = ""
        liveId = null
    }
}

internal fun explain(e: Exception) = when (e) {
    is java.net.UnknownHostException, is java.net.ConnectException -> tr(R.string.lite_global_network)
    is java.net.SocketTimeoutException -> tr(R.string.lite_network_timeout)
    is IOException, is IllegalArgumentException -> e.message?.take(180) ?: tr(R.string.lite_connect_retry)
    else -> tr(R.string.lite_operation_failed)
}
