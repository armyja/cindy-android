package dev.armyja.cindylite

import android.app.Application
import android.os.Build
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.armyja.cindylite.auth.CindyAuth
import dev.armyja.cindylite.auth.AccountChoice
import dev.armyja.cindylite.auth.AndroidVault
import dev.armyja.cindylite.auth.VaultSlot
import dev.armyja.cindylite.agentnet.AgentIdentity
import dev.armyja.cindylite.agentnet.AgentAccount
import dev.armyja.cindylite.agentnet.enrollmentRevoked
import dev.armyja.cindylite.ui.preloadBuddyAvatars
import dev.armyja.cindylite.ui.BoardSearchHit
import dev.armyja.cindylite.ui.SearchScope
import dev.armyja.cindylite.ui.SearchStore
import dev.armyja.cindylite.net.*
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
    internal val cardActions = AnswerInteractions(viewModelScope, AndroidVault(app, VaultSlot.CARD_RECEIPTS))
    val conversations = Conversations(viewModelScope, dev.armyja.cindylite.im.ChatApi(http, auth)) {
        preloadBuddyAvatars(app, it)
    }
    private val directory = Directory(http, auth::accessToken)

    private val identity = AgentIdentity(app, http, auth)
    private val prefs = app.getSharedPreferences("settings", 0)
    var encrypted by mutableStateOf(prefs.getBoolean("agentnet", true))
        private set
    var tab by mutableStateOf(Tab.TASKS)
    var dark by mutableStateOf(prefs.getBoolean("dark", true))
        private set
    var compact by mutableStateOf(prefs.getBoolean("compact", true))
        private set
    var fontStep by mutableIntStateOf(prefs.getInt("fontStep", 2).coerceIn(0, 4))
        private set
    fun setFontSize(index: Int) {
        fontStep = index.coerceIn(0, 4)
        prefs.edit().putInt("fontStep", fontStep).apply()
    }

    var frosted by mutableStateOf(prefs.getBoolean("frostedDock", Build.VERSION.SDK_INT >= 31))
        private set
    var animate by mutableStateOf(prefs.getBoolean("animate", true))
        private set

    fun theme(value: Boolean) { dark = value; prefs.edit().putBoolean("dark", value).apply() }
    fun density(value: Boolean) { compact = value; prefs.edit().putBoolean("compact", value).apply() }
    fun frost(value: Boolean) { frosted = value; prefs.edit().putBoolean("frostedDock", value).apply() }
    fun motion(value: Boolean) { animate = value; prefs.edit().putBoolean("animate", value).apply() }

    fun switchProtocol(useAgentNet: Boolean) {
        if (encrypted == useAgentNet || sending) return
        tab = Tab.TASKS
        forgetBoards()
        disconnect()
        computers = emptyList()
        phones = emptyList()
        encrypted = useAgentNet
        prefs.edit().putBoolean("agentnet", useAgentNet).apply()
        chooseScope(null)
    }

    fun navigate(destination: Tab) {
        tab = destination
        when (destination) {
            Tab.PEOPLE -> {
                loadBuddies()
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
    }

    var page by mutableStateOf(Page.START)
    var busy by mutableStateOf<String?>(null)
    var signingOut by mutableStateOf(false)
        private set
    var loginError by mutableStateOf<String?>(null)
    var sentTo by mutableStateOf<String?>(null)
    var account by mutableStateOf("")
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
    var collectionIssue by mutableStateOf<String?>(null)
        private set
    private var localRoster by mutableStateOf(emptyMap<Computer, List<Buddy>>())
    val buddyLists get() = if (allDevices) localRoster else computer?.let { mapOf(it to buddies) }.orEmpty()
    val boards get() = if (allDevices) collected else computer?.let {
        listOf(BoardSnapshot(it, tasks, attention, inboxError != null).withoutPrivateRooms(buddies))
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
    private var resolveJob: Job? = null
    private var enrichment: Job? = null
    var tasks by mutableStateOf(emptyList<Task>())
    var selected by mutableStateOf<Task?>(null)
    var attention by mutableStateOf(emptyList<Attention>())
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
    internal var historyCursor by mutableStateOf<String?>(null)
        private set
    val hasOlder get() = historyCursor != null
    internal var historyBusy by mutableStateOf(false)
        private set
    var loading by mutableStateOf(false)
    var sending by mutableStateOf(false)
    var connected by mutableStateOf(false)
    var issue by mutableStateOf<String?>(null)
    val notices = Channel<String>(8)

    private val recent = RecentHistory()
    private val sentImages = PreviewImages()
    internal fun sentPictures(client: String) = selected?.let { sentImages[keyFor(it.id), client] }.orEmpty()
    private val previews = TaskPreviews()
    private class Reading(var start: Long?, val tracker: TurnRateTracker = TurnRateTracker()) {
        var speed by mutableStateOf<Double?>(null)
        val segment = SegmentClock(android.os.SystemClock.elapsedRealtime())
        var since by mutableLongStateOf(segment.since)
    }
    private val rates = mutableStateMapOf<RecentHistory.Key, Reading>()
    private var activityRevision = 0L
    internal fun lastRate(task: Task): Double? = rates[keyFor(task.id)]
        ?.takeIf { it.start == task.startedAt && task.running }?.speed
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
    private val drafts = mutableMapOf<RecentHistory.Key, String>()
    private val plugins = mutableMapOf<RecentHistory.Key, ComposerPlugin>()
    private var loginJob: Job? = null
    private var devicesJob: Job? = null
    private var linkJob: Job? = null
    private var backgroundJob: Job? = null
    private var api: TaskApi? = null
    private var listJob: Job? = null
    private var historyJob: Job? = null
    private var subscription: Job? = null
    private var pendingRefresh: Job? = null
    private var sendingJob: Job? = null
    private var editJob: Job? = null
    private var titleRevision = 0L
    private var metadataRevision = 0L
    internal var liveId by mutableStateOf<String?>(null)
        private set
    private var historyDue = false
    internal var questions by mutableStateOf<QuestionState?>(null)
        private set
    private var approvalNotified = false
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

    private fun signedIn() {
        savedAccounts = emptyList()
        account = auth.account ?: "Cindy"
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
        signingOut = true
        conversations.clear()
        dev.armyja.cindylite.ui.clearBuddyAvatarCache(getApplication())
        recent.clear()
        if (keep) cardActions.clearInputs() else cardActions.clear()
        previews.clear()
        rates.clear()
        drafts.clear()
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
                if (keep) auth.pauseAccount() else auth.logout()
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
        searchStore.clear()
        cancelArchives()
        archives = emptyList()
        stopUsage()
        usage = emptyList()
        usageIssue = null
        lastUsage = 0L
        sentImages.clear()
        collected = emptyList()
        localRoster = emptyMap()
        restoredBoards = false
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
        val current = BoardSnapshot(authorized, tasks, attention, inboxError != null).withoutPrivateRooms(buddies)
        if (buddies.isNotEmpty() && localRoster[pc] != buddies)
            localRoster = localRoster.filterKeys { it.id != pc.id } + (pc to buddies)
        if (collected.firstOrNull { it.computer.id == pc.id } == current) return
        collected = collected.filterNot { it.computer.id == pc.id } + current
        saveBoards()
    }

    private fun restrictBoards(roster: List<Computer>) {
        archives = archives.filter { board -> roster.any { it.id == board.computer.id && it.enabled && it.online } }
        usage = usage.filter { result -> roster.any { it.id == result.computer.id && it.enabled && it.online } }
        val allowed = mergeBoards(roster, collected)
        if (allowed.size < collected.size) {
            sentImages.clear()
            recent.clear()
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

    private fun revokeBoard(id: String) {
        computers = computers.map { if (it.id == id) it.copy(enabled = false) else it }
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
        recent.clear()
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
                computer?.let { pc ->
                    if (computers.none { it.id == pc.id && it.enabled && it.online }) revokeBoard(pc.id)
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
        if (allDevices && page == Page.TASKS) return
        devicesJob?.cancel()
        disconnect()
        allDevices = true
        tab = Tab.TASKS
        page = Page.TASKS
        collectAll()
    }

    private fun retryAfterResume() {
        if (retryComputers.isNotEmpty() && android.os.SystemClock.elapsedRealtime() - failedAt >= 15_000)
            collectAll(retryOnly = retryComputers)
    }

    fun retryBoardReads() {
        if (allDevices && page == Page.TASKS) collectAll(retryOnly = retryComputers)
    }

    private fun collectAll(retryOnly: Set<String> = emptySet()) {
        if (collectionJob?.isActive == true || sending) return
        collectionInterrupted = false
        retryComputers = emptySet()
        loading = true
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
                    collected = mergeBoards(roster, disk, collected)
                    for (board in collected) for (task in board.tasks) {
                        previews.resolve(RecentHistory.Key(owner.orEmpty(), board.computer.id, task.id), task)
                    }
                }
                restrictBoards(roster)
                val targets = if (retryOnly.isEmpty()) roster else roster.filter { pc ->
                    pc.id in retryOnly || collected.none { it.computer.id == pc.id }
                }
                var failures = emptyList<BoardFailure>()
                collectBoards(targets, read = { pc ->
                    val account = firstAccount
                    firstAccount = null
                    withBoardLink(pc, account) { link ->
                        connected()
                        val known = localRoster[pc].orEmpty()
                        val sessions = TaskApi(link).list().map {
                            val key = RecentHistory.Key(owner.orEmpty(), pc.id, it.id)
                            observe(key, it)
                            previews.resolve(key, it)
                        }
                        val old = collected.firstOrNull { it.computer.id == pc.id }
                        val previous = old?.tasks.orEmpty().associateBy { it.id }
                        val visibleIds = sessions.mapTo(hashSetOf()) { it.id }
                        val primary = BoardSnapshot(pc, sessions.map { it.withCachedBuddy(previous[it.id]) },
                            old?.attention.orEmpty().filter { it.taskId in visibleIds },
                            inboxUnavailable = true).withoutPrivateRooms(known)
                        publish(primary) { snapshot ->
                            collected = mergeBoards(computers, collected, listOf(snapshot))
                            saveBoards()
                        }
                        WorkspaceApi(link).enrichBoard(pc, sessions, known) { list ->
                            localRoster = localRoster + (pc to list)
                            preloadBuddyAvatars(getApplication(), list.map { it.avatar })
                        }
                    }
                }) { snapshots, failed ->
                    for (failure in failed) {
                        if (failure.fault == BoardFault.ACCESS && computers.any { it.id == failure.computer.id && it.enabled })
                            revokeBoard(failure.computer.id)
                        if (failure.fault == BoardFault.OFFLINE && computers.any { it.id == failure.computer.id && it.online }) {
                            computers = computers.map { if (it.id == failure.computer.id) it.copy(online = false) else it }
                            restrictBoards(computers)
                        }
                    }
                    failures = failed
                    collected = mergeBoards(computers, collected, snapshots)
                }
                ensureActive()
                saveBoards()
                retryComputers = failures.filter { it.fault.retry }.mapTo(mutableSetOf()) { it.computer.id }
                failedAt = android.os.SystemClock.elapsedRealtime()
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
                collectionIssue = explain(e)
            } finally {
                firstAccount?.close()
                if (isActive) loading = false
            }
        }
    }

    // Open just one transient relay for a board read or an explicit row action.
    private suspend fun <T> withBoardLink(pc: Computer, initial: AgentAccount? = null, block: suspend (TaskRpc) -> T): T {
        val link = DeviceLink(http, auth.deviceId, pc.id, "${Build.MODEL} · Cindy Lite")
        var agent: AgentAccount? = initial
        try {
            if (encrypted) {
                val active = initial ?: identity.open()
                agent = active
                link.connectEncrypted(active)
            } else {
                val access = auth.accessToken() ?: throw LoginRequired()
                identity.legacySigner().use { link.connect(access, it) }
            }
            currentCoroutineContext().ensureActive()
            return block(link)
        } finally {
            link.close()
            agent?.close()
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
        selected?.let { publishTask(previews.resolve(keyFor(it.id), it, messages, live)) }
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

    internal suspend fun runAutomation(pc: Computer, schedule: Automation): TriggerResult {
        val owner = auth.accountId ?: return TriggerResult.STALE
        val protocol = encrypted
        fun visible() = foreground && owner == auth.accountId && protocol == encrypted &&
            tab == Tab.PROFILE && page == Page.TASKS && computers.any { it.id == pc.id && it.enabled && it.online }
        if (!visible()) return TriggerResult.STALE
        return readProfileDevice(pc) { rpc -> AutomationApi(rpc).runNow(schedule, ::visible) }
    }

    internal suspend fun <T> readAutomations(pc: Computer, read: suspend (TaskRpc) -> T): T =
        readProfileDevice(pc, read)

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
    internal var archiveLoading by mutableStateOf(false)
        private set
    internal var archiveIssue by mutableStateOf<String?>(null)
        private set
    internal val archivedBoards get() = archives.filter { board ->
        (allDevices || computer?.id == board.computer.id) &&
            computers.any { it.id == board.computer.id && it.enabled && it.online }
    }

    private fun cancelArchives() {
        archiveJob?.cancel()
        archiveJob = null
        archiveLoading = false
        archiveIssue = null
    }

    /** Archives are requested only for the archive filter and never enter the persisted active board. */
    internal fun refreshArchives() {
        val owner = auth.accountId ?: return
        val protocol = encrypted
        cancelArchives()
        val targets = (if (allDevices) computers else listOfNotNull(computer))
            .filter { it.enabled && it.online }.distinctBy { it.id }
        if (targets.isEmpty()) {
            archiveIssue = tr(R.string.lite_no_computers)
            return
        }
        archiveLoading = true
        archiveJob = viewModelScope.launch {
            try {
                for (pc in targets) {
                    try {
                        val rows = withTimeoutOrNull(15_000) {
                            val active = sessionRpc?.takeIf { connected && computer?.id == pc.id }
                            if (active != null) TaskApi(active).archived()
                            else withBoardLink(pc) { TaskApi(it).archived() }
                        } ?: throw IOException(tr(R.string.lite_computer_timeout))
                        ensureActive()
                        if (owner != auth.accountId || protocol != encrypted) return@launch
                        if (computers.none { it.id == pc.id && it.enabled && it.online }) continue
                        val roster = buddyLists.entries.firstOrNull { it.key.id == pc.id }?.value.orEmpty()
                        archives = archives.filterNot { it.computer.id == pc.id } +
                            BoardSnapshot(pc, rows, emptyList()).withoutPrivateRooms(roster)
                    } catch (e: Exception) {
                        ensureActive()
                        if (e is LoginRequired) { logout(); return@launch }
                        if (e.enrollmentRevoked()) { checkEnrollment(e); return@launch }
                        if (e is LinkError && e.code in revokedCodes) revokeBoard(pc.id)
                        archiveIssue = tr(R.string.archive_load_failed)
                    }
                }
            } finally {
                if (isActive) archiveLoading = false
            }
        }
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
                copy(tasks = tasks.activeRows(), attention = attention.filterNot { it.taskId == id })
            collected = collected.map { it.updated() }
            if (!allDevices) {
                tasks = tasks.activeRows()
                attention = attention.filterNot { it.taskId == id }
                cacheCurrent()
            } else saveBoards()
            val archived = archives.firstOrNull { it.computer.id == pc.id }?.tasks.orEmpty().filterNot { it.id == id }
            archives = archives.filterNot { it.computer.id == pc.id } +
                BoardSnapshot(pc, if (next.archived) listOf(next) + archived else archived, emptyList())
            if (action == TaskMenuAction.DELETE) {
                val key = keyFor(id)
                drafts.remove(key)
                plugins.remove(key)
                rates.remove(key)
                previews.remove(key)
                recent.remove(key)
                sentImages.remove(key)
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
        computer = pc
        loading = true
        open(item ?: Task(id, partner?.name ?: alert?.text.orEmpty(), null, "", "", 0, false, ""))
        startLink()
    }

    fun refreshPeople() {
        if (allDevices) collectAll() else loadBuddies()
    }

    internal fun showTaskBesideList(pc: Computer, task: Task) {
        if (!canSwitchTask) return
        val current = selected ?: return
        val source = computer ?: return
        if (current.id == task.id && source.id == pc.id) return
        val target = computers.singleOrNull { it.id == pc.id && it.enabled && it.online } ?: return
        val next = (if (task.archived) archivedBoards else boards).singleOrNull { it.computer.id == pc.id }
            ?.tasks?.singleOrNull { it.id == task.id } ?: return
        publishTask(previews.resolve(keyFor(current.id), current, messages, live))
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
            tasks = cached.tasks
            attention = cached.attention
            buddies = localRoster.entries.firstOrNull { it.key.id == item.id }?.value.orEmpty()
        }
        page = Page.TASKS
        loading = true
        startLink()
    }

    fun onForeground(active: Boolean) {
        val returning = active && !foreground
        foreground = active
        conversations.rosterForeground(active, tab == Tab.PEOPLE && page == Page.TASKS)
        conversations.foreground(active && page == Page.ROOM)
        backgroundJob?.cancel()
        if (!active) {
            // Release the desktop's edit lock before a background link can be closed.
            editJob?.cancel()
            if (pendingRefresh?.isActive == true) {
                pendingRefresh?.cancel()
                resumeRead = true
            }
            backgroundJob = viewModelScope.launch {
                // Keep a brief grace period for app switches and external pickers.
                delay(5_000)
                if (sending || conversations.sending) delay(10_000)
                if (!foreground) {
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
                if (returning) questions?.refresh()
                if (missed && !verifyingLink) {
                    queueState?.refresh()
                    refreshHistory(quiet = true)
                }
            } else if (allDevices && page == Page.TASKS) {
                if (collectionInterrupted || collected.isEmpty()) collectAll()
                else if (tab == Tab.TASKS) retryAfterResume()
            } else if (missed && page == Page.TASKS && tab == Tab.TASKS) refreshList(quiet = true)
        }
    }

    private fun fallbackMode(): RefreshMode {
        val task = selected
        val busy = task?.running == true || task?.needsInput == true ||
            !queueState?.snapshot?.entries.isNullOrEmpty() || questions?.pending != null ||
            questions?.permission != null || questions?.plan != null || questions?.setup != null
        return refreshMode(foreground && connected && !verifyingLink, page, tab, allDevices,
            if (page == Page.CHAT) sessionSubscribed else listSubscribed, busy)
    }

    private suspend fun reconcileVisibleScreen() {
        observeRefreshMode(snapshotFlow { fallbackMode() }) { mode ->
            if (mode != fallbackMode()) return@observeRefreshMode
            val now = android.os.SystemClock.elapsedRealtime()
            if (page == Page.TASKS) {
                if (listWindow.due(now, mode) && pendingRefresh?.isActive != true) refreshList(true)
            } else if (page == Page.CHAT) {
                if (historyWindow.due(now, mode) && pendingRefresh?.isActive != true && historyJob?.isActive != true)
                    refreshHistory(quiet = true)
                questions?.refresh()
                if (selected?.running == true || !queueState?.snapshot?.entries.isNullOrEmpty())
                    queueState?.refresh()
            }
        }
    }

    private fun startLink() {
        val target = computer ?: return
        restoreOpen = false
        linkJob?.cancel()
        issue = null
        linkJob = viewModelScope.launch {
            var attempt = 0
            var force = false
            while (isActive) {
                if (!foreground) snapshotFlow { foreground }.first { it }
                val link = DeviceLink(http, auth.deviceId, target.id, "${Build.MODEL} · Cindy Lite")
                var agent: AgentAccount? = null
                try {
                    if (encrypted) {
                        val account = identity.open()
                        agent = account
                        link.connectEncrypted(account)
                    } else {
                        val token = auth.accessToken(force) ?: throw LoginRequired()
                        identity.legacySigner().use { signer -> link.connect(token, signer) }
                    }
                    ensureActive()
                    force = false
                    attempt = 0
                    connected = true
                    live = ""
                    liveId = null
                    issue = null
                    val remote = TaskApi(link)
                    api = remote
                    workspace = WorkspaceApi(link)
                    modelApi = ModelOptions(link)
                    sessionRpc = link
                    listSubscribed = false
                    sessionSubscribed = false
                    if (tab == Tab.PEOPLE && !allDevices && page != Page.CHAT) loadBuddies()
                    coroutineScope {
                        launch { listen(link) }
                        if (!allDevices) launch {
                            optional {
                                remote.subscribe()
                                if (api === remote) listSubscribed = true
                            }
                        }
                        if (!allDevices && page == Page.TASKS && tab == Tab.TASKS) refreshList()
                        if (page == Page.CHAT) enterChat()
                        if (page == Page.CREATE) newTask()
                        launch { reconcileVisibleScreen() }
                        link.monitor()
                    }
                } catch (e: Exception) {
                    ensureActive()
                    loading = false
                    if (e is LoginRequired) {
                        if (force) {
                            logout()
                            loginError = e.message
                            break
                        }
                        force = true
                    }
                    issue = explain(e)
                    checkEnrollment(e)
                    if (e is LinkError && e.code in revokedCodes) revokeBoard(target.id)
                    if (e is LinkError && (e.code in revokedCodes || e.code == "VERSION_MISMATCH")) break
                } finally {
                    link.close()
                    agent?.close()
                    if (computer == target && (isActive || restoreOpen)) {
                        api = null
                        workspace = null
                        modelApi = null
                        sessionRpc = null
                        connected = false
                        cancelReads()
                    }
                }
                delay((1000L shl attempt.coerceAtMost(5)))
                attempt++
            }
        }
    }

    private suspend fun listen(link: DeviceLink) {
        for (event in link.events) {
            val batch = pushChanges(event).toMutableList()
            // Coalesce bursts. The wire is consumed off the renderer's frame clock.
            if (batch.any { it.text != null }) {
                delay(48)
                for (n in 0 until 128) {
                    val next = link.events.tryReceive().getOrNull() ?: break
                    batch += pushChanges(next)
                }
            }
            var refresh = false
            var terminal = false
            var buffer: StringBuilder? = null
            for (change in batch) {
                if (page == Page.CHAT && change.sessionId == selected?.id) {
                    val current = selected ?: continue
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
                    if (change.tokenRate != null || change.generation != null || change.generationReliable != null) {
                        selected?.takeIf { it.running }?.let { task ->
                            val reading = observe(keyFor(task.id), task) ?: return@let
                            reading.speed = reading.tracker.update(change)
                        }
                    }
                    change.text?.let { text ->
                        val stream = buffer ?: StringBuilder(live).also { buffer = it }
                        if (!change.append || change.messageId != null && liveId != change.messageId) stream.clear()
                        liveId = change.messageId ?: liveId
                        stream.append(text)
                    }
                    refresh = refresh || change.refresh
                } else if (page == Page.TASKS) {
                    change.running?.let { running ->
                        if (tasks.any { it.id == change.sessionId && it.running != running }) {
                            tasks = tasks.map { if (it.id == change.sessionId) it.copy(running = running,
                                estimatedStart = running && change.startedAt == null,
                                startedAt = if (running) change.startedAt ?: System.currentTimeMillis() else null) else it }
                        }
                    }
                    refresh = refresh || change.refresh
                }
            }
            buffer?.let { live = it.toString().takeLast(100_000) }
            if (!foreground && refresh) {
                resumeRead = true
                continue
            }
            if (page == Page.TASKS && tab != Tab.TASKS) continue
            if (terminal) pendingRefresh?.cancel()
            if (refresh && pendingRefresh?.isActive != true) pendingRefresh = viewModelScope.launch {
                delay(if (terminal) 300 else 1_500)
                if (page == Page.CHAT && !verifyingLink) refreshHistory(quiet = true)
                if (page == Page.TASKS && tab == Tab.TASKS) refreshList(true)
            }
        }
    }

    private fun pushChanges(push: Push): List<TaskChange> {
        val data = push.data as? org.json.JSONObject
        if (data != null && selected?.id == data.optString("sessionId")) {
            if (push.channel == "maker:input:projection") queueState?.pushed(data)
            when (push.channel) {
                "maker:interaction-dismissed" -> {
                    approvalNotified = false
                    questions?.invalidate(data.string("requestId"))
                }
                "maker:interaction-request" -> {
                    questions?.invalidate()
                    val kind = data.optJSONObject("request")?.string("kind")
                    if (!approvalNotified && kind != null && kind !in setOf("ask_user_question", "permission", "plan_review", "plugin_setup", "input_handoff")) {
                        approvalNotified = true
                        notices.trySend(tr(R.string.lite_approval_pending))
                    }
                }
                else -> if (data.optString("phase") == "needs-interaction") questions?.invalidate()
            }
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
            page == Page.CHAT -> { queueState?.refresh(); questions?.refresh(); refreshHistory() }
            else -> refreshList()
        }
    }

    private fun refreshList(quiet: Boolean = false) {
        if (allDevices) return
        val remote = api ?: return
        if (listJob?.isActive == true) return
        if (!foreground) { resumeRead = true; return }
        listWindow.started(android.os.SystemClock.elapsedRealtime())
        if (!quiet && page == Page.TASKS) loading = true
        listJob = viewModelScope.launch {
            try {
                val list = remote.list()
                ensureActive()
                if (api !== remote) return@launch
                val previous = tasks.associateBy { it.id }
                val fresh = list.map {
                    if (it.id != selected?.id) observe(keyFor(it.id), it)
                    previews.resolve(keyFor(it.id), it)
                }
                tasks = fresh.map { it.withCachedBuddy(previous[it.id]) }
                cacheCurrent()
                val space = workspace
                if (space != null) {
                    enrichment?.cancel()
                    enrichment = viewModelScope.launch {
                        optional {
                            val peers = space.buddies()
                            ensureActive()
                            if (workspace !== space) return@optional
                            buddies = peers
                            preloadBuddyAvatars(getApplication(), peers.map { it.avatar })
                            val updated = space.attribute(fresh, peers)
                            ensureActive()
                            if (workspace === space) {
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
                        val alerts = space.taskAlerts(fresh, buddies)
                        ensureActive()
                        if (workspace !== space) return@launch
                        attention = alerts.items
                        inboxError = if (alerts.incomplete) tr(R.string.lite_task_attention_partial) else null
                        tasks = (tasks + alerts.extraTasks).distinctBy { it.id }
                    } catch (e: Exception) {
                        ensureActive()
                        if (e is LoginRequired || e is LinkError && e.code in revokedCodes) throw e
                        attention = emptyList()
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
            }
        }
    }

    fun loadBuddies() {
        val space = workspace ?: return
        rosterJob?.cancel()
        buddyLoading = true
        buddyError = null
        rosterJob = viewModelScope.launch {
            try {
                buddies = space.buddies()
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
        clearQueue()
        visit = entry
        readingBuddy = buddy
        selected = task
        attachments = emptyList()
        historyDue = false
        approvalNotified = false
        val key = keyFor(task.id)
        observe(key, task)
        val snapshot = recent.get(key)
        messages = snapshot?.rows.orEmpty()
        live = ""
        liveId = null
        draft = drafts[key].orEmpty()
        historyCursor = snapshot?.cursor
        issue = null
        page = Page.CHAT
        enterChat()
    }

    private fun enterChat() {
        val remote = api ?: return
        val id = selected?.id ?: return
        if (verifyingLink) {
            resolveJob?.cancel()
            resolveJob = viewModelScope.launch {
                try {
                    val found = if (inTaskLink) remote.get(id)
                    else remote.searchTask(id, archived = selected?.archived == true)
                    ensureActive()
                    if (api !== remote || selected?.id != id) return@launch
                    selected = found
                    verifyingLink = false
                    enterChat()
                } catch (e: Exception) {
                    ensureActive()
                    loading = false
                    issue = tr(R.string.lite_link_missing)
                }
            }
            return
        }
        subscription?.cancel()
        sessionSubscribed = false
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
                    computer?.enabled == true && selected?.archived == false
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
        if (!older) historyWindow.started(android.os.SystemClock.elapsedRealtime())
        historyBusy = true
        if (!quiet) loading = true
        historyJob = viewModelScope.launch {
            try {
                val history = remote.history(id, before)
                val rows = history.messages
                ensureActive()
                if (selected?.id != id) return@launch
                if (older) {
                    val combined = (rows + messages).distinctBy { it.id }
                    historyCursor = history.before?.takeIf { it != before && (rows.isEmpty() || combined.size > messages.size) }
                    messages = combined
                } else {
                    val first = rows.firstOrNull()?.id
                    val overlap = messages.indexOfFirst { it.id == first }
                    if (overlap <= 0) historyCursor = history.before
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
                    optional {
                        val revision = activityRevision
                        val titleAtRead = titleRevision
                        val metadataAtRead = metadataRevision
                        val received = remote.get(id)
                        if (selected?.id == id) {
                            val latest = checkNotNull(selected)
                            val named = if (titleAtRead == titleRevision) received else received.copy(title = latest.title)
                            val current = if (metadataAtRead == metadataRevision) named else
                                named.copy(archived = latest.archived, pinnedAt = latest.pinnedAt)
                            val resolved = if (revision == activityRevision) current else current.copy(
                                running = latest.running, startedAt = latest.startedAt,
                                estimatedStart = latest.estimatedStart, needsInput = latest.needsInput)
                            syncTurn(latest, resolved)
                            selected = previews.resolve(keyFor(id), resolved.withCachedBuddy(latest), rows)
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
                recent.put(keyFor(id), messages, historyCursor)
                issue = null
            } catch (e: Exception) {
                ensureActive()
                if (e is LinkError && e.code in revokedCodes) {
                    computer?.let { revokeBoard(it.id) }
                    recent.clear()
                    previews.clear()
                    messages = emptyList()
                }
                issue = explain(e)
            } finally {
                if (isActive) {
                    loading = false
                    historyBusy = false
                    historyJob = null
                    if (historyDue && selected?.id == id) refreshHistory(quiet = true)
                }
            }
        }
    }

    fun addAttachment(file: TaskAttachment) {
        if (!encrypted || sending || page != Page.CHAT || readingBuddy) return
        when {
            attachments.size >= TaskAttachment.MAX_COUNT -> notices.trySend(tr(R.string.lite_too_many_files))
            attachments.sumOf { it.bytes.size } + file.bytes.size > TaskAttachment.MAX_BYTES ->
                notices.trySend(tr(R.string.lite_file_size_limit))
            else -> attachments = attachments + file
        }
    }

    fun removeAttachment(file: TaskAttachment) {
        if (!sending) attachments = attachments - file
    }

    fun usePlugin(task: Task, plugin: ComposerPlugin, roster: List<ComposerPlugin>) {
        if (selected?.id != task.id || sending || !connected || readingBuddy || verifyingLink) return
        plugins[keyFor(task.id)] = plugin
        draft = plugin.insert(draft, roster)
    }

    fun editDraft(text: String) {
        draft = text
        val key = selected?.let { keyFor(it.id) } ?: return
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

    internal suspend fun readTeamModels(id: String): List<TeamModel> {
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
        val rows = withBoardLink(target()) { readTeamModelsForDevice(it, id) }
        currentCoroutineContext().ensureActive()
        target()
        return rows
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
    }

    internal fun decidePermission(request: TaskPermission, allow: Boolean) {
        val state = questions ?: return
        if (sending || !connected || !foreground || state.permission !== request || state.submitting ||
            readingBuddy || selected?.archived != false || selected?.id != request.sessionId) return
        perform {
            val accepted = state.decide(request, allow)
            if (state === questions) {
                if (accepted) refreshHistory(quiet = true)
                else state.permissionError?.let { notices.trySend(it) }
            }
        }
    }

    internal fun reviewPlan(request: PlanReview, accept: Boolean, feedback: String) {
        val state = questions ?: return
        if (sending || !connected || !foreground || state.plan !== request || state.submitting ||
            readingBuddy || selected?.archived != false || selected?.id != request.sessionId) return
        perform {
            val accepted = state.review(request, accept, feedback)
            if (state === questions) {
                if (accepted) refreshHistory(quiet = true)
                else state.planError?.let { notices.trySend(it) }
            }
        }
    }

    internal fun actOnSetup(request: SetupInfo, action: SetupDecision) {
        val state = questions ?: return
        if (sending || !connected || !foreground || state.setup !== request || state.submitting ||
            verifyingLink || readingBuddy || selected?.archived != false || selected?.id != request.sessionId) return
        perform {
            val accepted = state.actOnSetup(request, action)
            if (questions === state && accepted) refreshHistory(quiet = true)
        }
    }

    internal fun answerQuestion(batch: QuestionBatch, answers: Map<String, QuestionAnswer>) {
        val state = questions ?: return
        if (sending || !connected || !foreground || state.pending !== batch || state.submitting) return
        perform {
            if (state.answer(batch, answers) && questions === state) refreshHistory(quiet = true)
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
        if (queueState === state) {
            state.apply(result.snapshot, at)
            if (result.text.isNotBlank()) {
                draft = listOf(draft, result.text).filter { it.isNotBlank() }.joinToString("\n")
                notices.trySend(tr(R.string.lite_withdrawn_draft))
            } else notices.trySend(tr(R.string.lite_withdrawn))
        }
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
        val text = draft.trim()
        val files = attachments
        if (text.isBlank() && files.isEmpty() || sending) return
        perform { sendNow(remote, item, text, files) }
    }

    private suspend fun sendNow(
        remote: TaskApi, item: Task, text: String, files: List<TaskAttachment>, receipt: String? = null
    ) {
        val client = UUID.randomUUID().toString()
        val display = (files.map { tr(R.string.lite_attachment_named, it.name) } + text).joinToString("\n").trim()
        val optimistic = Message("pending/$client", "user", display, System.currentTimeMillis(), client)
        if (files.isNotEmpty()) sentImages.put(keyFor(item.id), client, files)
        if (item.running || !queueState?.snapshot?.entries.isNullOrEmpty()) {
            sendingInput = QueuedInput(item.id, client, display, QueueStatus.SENDING, files.isNotEmpty(), false, false)
        }
        messages = messages + optimistic
        draft = ""
        val key = keyFor(item.id)
        drafts.remove(key)
        val plugin = plugins[key]
        try {
            val queue = queueState
            val at = queue?.epoch
            remote.send(item.id, text, client, files, plugin) { snapshot ->
                if (queue != null && at != null) queue.apply(snapshot, at)
            }
            currentCoroutineContext().ensureActive()
            if (keyFor(item.id) != key || api !== remote) return
            if (receipt != null) cardActions.accept(receipt)
            plugins.remove(key)
            if (selected?.id == item.id) {
                attachments = emptyList()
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
            sentImages.put(key, client, emptyList())
            if (selected?.id == item.id) {
                messages = messages.filterNot { it.id == optimistic.id }
                draft = listOf(text, draft).filter { it.isNotBlank() }.joinToString("\n")
            } else if (computer != null) drafts[key] = text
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
            recent.put(key, emptyList(), null)
            previews.remove(key)
            plugins.remove(key)
            rates.remove(key)
            selected = rewound
            publishTask(rewound)
            enterChat()
            if (draft.isNotEmpty() || attachments.isNotEmpty()) {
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
        if (value in setOf("", "auto", "bypassPermissions")) prefs.edit().putString(key, value).apply()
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

    internal fun create(rpc: TaskRpc, text: String, dir: String?, option: NewTaskOption, effort: String, permission: String) {
        val remote = api ?: return
        val key = permissionKey("last") ?: return
        if (sending || text.isBlank() || page != Page.CREATE || !connected || rpc !== sessionRpc) return
        perform {
            val created = remote.create(text, dir, option, effort, permission)
            currentCoroutineContext().ensureActive()
            if (api !== remote || page != Page.CREATE || key != permissionKey("last")) return@perform
            if (permission in setOf("auto", "bypassPermissions", "ask", "default", "acceptEdits")) {
                prefs.edit().putString(key, permission).apply()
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
            } finally { sending = false }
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

    /** Resolve links on the originating computer only. Never guess a host for a group message. */
    internal suspend fun listFolder(source: ChatVisit, pc: Computer, path: String): ComputerDirectory {
        val owner = auth.accountId ?: throw LoginRequired()
        val protocol = encrypted
        val origin = page
        fun current() = foreground && source === visit && page == origin && auth.accountId == owner &&
            protocol == encrypted && !verifyingLink && folderComputer()?.id == pc.id
        if (!current()) throw IOException(tr(R.string.lite_source_unavailable))
        val active = sessionRpc?.takeIf { connected && computer?.id == pc.id }
        val result = when {
            active != null -> ComputerFiles(active) { current() && connected && sessionRpc === active }.list(path)
            origin == Page.ROOM -> withBoardLink(pc) { ComputerFiles(it, ::current).list(path) }
            else -> throw IOException(tr(R.string.lite_not_connected))
        }
        currentCoroutineContext().ensureActive()
        if (!current()) throw IOException(tr(R.string.lite_link_switched))
        return result
    }

    fun jump(ref: TaskReference) {
        if (page !in listOf(Page.CHAT, Page.ROOM) || sending || conversations.sending || verifyingLink) return
        val origin = if (page == Page.CHAT) computer?.id else conversations.target?.actor?.homeDeviceId
        val match = boards.filter { board -> board.tasks.any { it.id == ref.sessionId } }.singleOrNull()
        val id = ref.deviceId ?: origin ?: match?.computer?.id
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
        enterTask(Task(ref.sessionId, tr(R.string.lite_linked_task), null, "", "", 0L, false, ""), false, ChatVisit())
        if (!connected) startLink()
    }

    private fun depart(destination: Computer?) {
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
                clearQueue()
                subscription?.cancel()
                historyJob?.cancel()
                historyBusy = false
                selected?.let { item ->
                    if (draft.isNotBlank()) drafts[keyFor(item.id)] = draft else drafts.remove(keyFor(item.id))
                    api?.let { remote -> viewModelScope.launch { optional { remote.unsubscribe(item.id) } } }
                }
                attachments = emptyList()
                val selectedAtExit = selected?.let { previews.resolve(keyFor(it.id), it, messages, live) }
                if (selectedAtExit != null && readingBuddy && selectedAtExit.preview.isNotBlank()) {
                    fun List<Buddy>.latest() = map {
                        if (it.sessionId == selectedAtExit.id) it.copy(preview = selectedAtExit.preview) else it
                    }
                    buddies = buddies.latest()
                    localRoster = localRoster.mapValues { (pc, rows) ->
                        if (pc.id == computer?.id) rows.latest() else rows
                    }
                }
                if (selectedAtExit != null && !readingBuddy && !allDevices) {
                    tasks = tasks.map { if (it.id == selectedAtExit.id) selectedAtExit else it }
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
                    if (updated != null && !readingBuddy) saveBoards()
                    disconnect(resetScope = false)
                    if (collectionInterrupted) collectAll()
                } else if (connected) { issue = null; refreshList(quiet = true) }
            }
            Page.TASKS -> tab = Tab.TASKS
            else -> Unit
        }
    }

    private fun cancelReads() {
        clearQueue()
        resolveJob?.cancel()
        enrichment?.cancel()
        lookup?.cancel()
        rosterJob?.cancel()
        buddyLoading = false
        subscription?.cancel()
        listJob?.cancel()
        historyJob?.cancel()
        historyBusy = false
        historyDue = false
        pendingRefresh?.cancel()
    }

    private fun disconnect(resetScope: Boolean = true) {
        collectionJob?.cancel()
        if (resetScope) {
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
        sessionRpc = null
        attachments = emptyList()
        workspace = null
        attention = emptyList()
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
