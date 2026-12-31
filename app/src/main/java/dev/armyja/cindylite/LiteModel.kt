package dev.armyja.cindylite

import android.app.Application
import android.os.Build
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.armyja.cindylite.auth.CindyAuth
import dev.armyja.cindylite.agentnet.AgentIdentity
import dev.armyja.cindylite.agentnet.AgentAccount
import dev.armyja.cindylite.net.*
import dev.armyja.cindylite.tasks.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import okhttp3.OkHttpClient
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

enum class Page { START, LOGIN, COMPUTERS, TASKS, CHAT, CREATE }

enum class Tab { PEOPLE, TASKS, INBOX, DEVICES, PROFILE }

class LiteModel(app: Application) : AndroidViewModel(app) {
    private val http = OkHttpClient.Builder()
        .followRedirects(false).retryOnConnectionFailure(false)
        .pingInterval(18, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).build()
    private val auth = CindyAuth(app, http)
    private val directory = Directory(http, auth::accessToken)

    private val identity = AgentIdentity(app, http, auth)
    private val prefs = app.getSharedPreferences("settings", 0)
    var encrypted by mutableStateOf(prefs.getBoolean("agentnet", true))
        private set
    var tab by mutableStateOf(Tab.DEVICES)
    var dark by mutableStateOf(prefs.getBoolean("dark", true))
        private set
    var compact by mutableStateOf(prefs.getBoolean("compact", true))
        private set
    var animate by mutableStateOf(prefs.getBoolean("animate", true))
        private set

    fun theme(value: Boolean) { dark = value; prefs.edit().putBoolean("dark", value).apply() }
    fun density(value: Boolean) { compact = value; prefs.edit().putBoolean("compact", value).apply() }
    fun motion(value: Boolean) { animate = value; prefs.edit().putBoolean("animate", value).apply() }

    fun switchProtocol(useAgentNet: Boolean) {
        if (encrypted == useAgentNet || sending) return
        tab = Tab.DEVICES
        disconnect()
        page = Page.COMPUTERS
        computers = emptyList()
        phones = emptyList()
        encrypted = useAgentNet
        prefs.edit().putBoolean("agentnet", useAgentNet).apply()
        refreshComputers()
    }

    fun navigate(destination: Tab) {
        tab = destination
        when (destination) {
            Tab.DEVICES -> refreshComputers()
            Tab.PEOPLE -> loadBuddies()
            Tab.INBOX, Tab.TASKS -> if (connected) refreshList(true)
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
    var tasks by mutableStateOf(emptyList<Task>())
    var selected by mutableStateOf<Task?>(null)
    var attention by mutableStateOf(emptyList<Attention>())
    var buddies by mutableStateOf(emptyList<Buddy>())
    var buddyError by mutableStateOf<String?>(null)
    var inboxError by mutableStateOf<String?>(null)
    var buddyLoading by mutableStateOf(false)
    var readingBuddy by mutableStateOf(false)
    private var workspace: WorkspaceApi? = null
    private var rosterJob: Job? = null
    private var lookup: Job? = null
    var projects by mutableStateOf(emptyList<String>())
    var messages by mutableStateOf(emptyList<Message>())
    var live by mutableStateOf("")
    var draft by mutableStateOf("")
    var hasOlder by mutableStateOf(false)
    var loading by mutableStateOf(false)
    var sending by mutableStateOf(false)
    var connected by mutableStateOf(false)
    var issue by mutableStateOf<String?>(null)
    val notices = Channel<String>(8)

    private val drafts = mutableMapOf<String,String>()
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
    private var liveId: String? = null
    private var historyDue = false
    private var interactionPending = false
    private var foreground = true
    private var restoreOpen = false

    init {
        loginJob = viewModelScope.launch {
            try {
                if (auth.accessToken() == null) page = Page.LOGIN else signedIn()
            } catch (e: Exception) {
                ensureActive()
                loginError = explain(e)
                page = Page.LOGIN
            }
        }
    }

    fun google(open: (String) -> Unit) = signIn("请在浏览器完成 Google 授权，然后返回这里。") {
        auth.loginGoogle(open)
    }
    fun qr(url: String) = signIn("正在验证登录码…") {
        auth.loginQr(url) { busy = "请在电脑上核对设备名称，然后点「允许」。" }
    }
    fun email(address: String, code: String) = signIn("正在登录…") { auth.loginEmail(address, code) }
    suspend fun code(address: String, captcha: suspend () -> String) {
        if (busy != null) return
        val request = currentCoroutineContext().job
        loginJob = request
        loginError = null
        busy = "正在请求验证码…"
        try {
            auth.requestEmailCode(address, captcha())
            sentTo = address.trim()
            notices.trySend("验证码已发送，请查看邮箱")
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
        if (signingOut) return
        loginJob?.cancel()
        loginJob = null
        busy = null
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
        account = auth.account ?: "Cindy"
        sentTo = null
        tab = Tab.DEVICES
        page = Page.COMPUTERS
        refreshComputers()
    }

    fun logout() {
        if (signingOut) return
        signingOut = true
        loginJob?.cancel()
        loginJob = null
        disconnect()
        devicesJob?.cancel()
        computers = emptyList()
        phones = emptyList()
        account = ""
        loginError = null
        page = Page.LOGIN
        busy = "正在退出…"
        viewModelScope.launch {
            try {
                auth.logout()
            } catch (e: Exception) {
                ensureActive()
                loginError = explain(e)
            } finally {
                busy = null
                signingOut = false
            }
        }
    }

    fun refreshComputers() {
        devicesJob?.cancel()
        loading = true
        issue = null
        devicesJob = viewModelScope.launch {
            try {
                computers = if (encrypted) identity.open().use { account ->
                    phones = account.phones
                    account.peers.map { it.computer }
                } else directory.computers()
            } catch (e: LoginRequired) {
                logout()
                loginError = e.message
            } catch (e: Exception) {
                ensureActive()
                issue = explain(e)
            } finally { if (isActive) loading = false }
        }
    }

    fun choose(item: Computer) {
        if (!item.online || !item.enabled) {
            notices.trySend(if (!item.online) "请先唤醒电脑并打开 Cindy" else "请在电脑开启「允许同账号设备控制本机」")
            return
        }
        devicesJob?.cancel()
        if (item.id == computer?.id && connected) { tab = Tab.TASKS; loading = false; return }
        if (item != computer) disconnect()
        tab = Tab.TASKS
        computer = item
        page = Page.TASKS
        loading = true
        startLink()
    }

    fun onForeground(active: Boolean) {
        foreground = active
        backgroundJob?.cancel()
        if (!active) {
            backgroundJob = viewModelScope.launch {
                delay(15_000)
                if (!foreground && computer != null) {
                    restoreOpen = true
                    linkJob?.cancel()
                }
            }
        } else if (restoreOpen && computer != null) startLink()
        else if (page == Page.COMPUTERS && devicesJob?.isActive != true) refreshComputers()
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
                    if (tab == Tab.PEOPLE) loadBuddies()
                    coroutineScope {
                        launch { listen(link) }
                        launch { optional { remote.subscribe() } }
                        refreshList()
                        if (page == Page.CHAT) enterChat()
                        launch {
                            while (isActive) {
                                delay(if (selected?.running == true) 5_000 else 25_000)
                                if (page == Page.TASKS) refreshList(true)
                                if (page == Page.CHAT) refreshHistory(quiet = true)
                            }
                        }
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
                    if (e is LinkError && e.code in listOf("ACCESS_REVOKED","REMOTE_DISABLED","VERSION_MISMATCH")) break
                } finally {
                    link.close()
                    agent?.close()
                    if (computer == target && (isActive || restoreOpen)) {
                        api = null
                        workspace = null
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
                    change.running?.let {
                        selected = selected?.copy(running = it)
                        if (!it) terminal = true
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
                            tasks = tasks.map { if (it.id == change.sessionId) it.copy(running = running) else it }
                        }
                    }
                    refresh = refresh || change.refresh
                }
            }
            buffer?.let { live = it.toString().takeLast(100_000) }
            if (terminal) pendingRefresh?.cancel()
            if (refresh && pendingRefresh?.isActive != true) pendingRefresh = viewModelScope.launch {
                delay(if (terminal) 300 else 1_500)
                if (page == Page.CHAT) refreshHistory(quiet = true)
                if (page == Page.TASKS) refreshList(true)
            }
        }
    }

    private fun pushChanges(push: Push): List<TaskChange> {
        val data = push.data as? org.json.JSONObject
        if (data != null && selected?.id == data.optString("sessionId")) {
            if (push.channel == "maker:interaction-dismissed") interactionPending = false
            if (!interactionPending && (push.channel == "maker:interaction-request" ||
                    data.optString("phase") == "needs-interaction")) {
                interactionPending = true
                notices.trySend("电脑正在等待确认，请在官方客户端处理")
            }
        }
        return TaskPush.parse(push.channel, push.data)
    }

    private suspend fun optional(block: suspend () -> Unit) {
        try { block() } catch (_: Exception) { currentCoroutineContext().ensureActive() }
    }

    fun refresh() {
        when {
            page == Page.COMPUTERS || page == Page.TASKS && tab == Tab.DEVICES -> refreshComputers()
            page == Page.TASKS && tab == Tab.PEOPLE && connected -> loadBuddies()
            !connected -> startLink()
            page == Page.CHAT -> refreshHistory()
            else -> refreshList()
        }
    }

    private fun refreshList(quiet: Boolean = false) {
        val remote = api ?: return
        if (listJob?.isActive == true) return
        if (!quiet && page == Page.TASKS) loading = true
        listJob = viewModelScope.launch {
            try {
                val list = remote.list()
                tasks = list
                val space = workspace
                if (space != null) {
                    try {
                        attention = space.pending()
                        inboxError = null
                        val waiting = attention.filter { it.kind == "needs-interaction" }.map { it.taskId }.toSet()
                        if (waiting.isNotEmpty()) tasks = tasks.map {
                            if (it.id in waiting) it.copy(needsInput = true) else it
                        }
                    } catch (e: Exception) {
                        ensureActive()
                        inboxError = explain(e)
                    }
                }
                if (page == Page.TASKS) issue = null
            } catch (e: Exception) {
                ensureActive()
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
            try { buddies = space.buddies() }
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

    fun open(task: Task) {
        readingBuddy = tab == Tab.PEOPLE
        selected = task
        historyDue = false
        interactionPending = false
        messages = emptyList()
        live = ""
        liveId = null
        draft = drafts[task.id].orEmpty()
        hasOlder = false
        issue = null
        page = Page.CHAT
        enterChat()
    }

    private fun enterChat() {
        val remote = api ?: return
        val id = selected?.id ?: return
        subscription?.cancel()
        subscription = viewModelScope.launch { optional { remote.subscribe(id) } }
        refreshHistory()
    }

    fun refreshHistory(older: Boolean = false, quiet: Boolean = false) {
        val remote = api ?: return
        val id = selected?.id ?: return
        if (historyJob?.isActive == true) {
            if (!older) historyDue = true
            return
        }
        historyDue = false
        val before = if (older) messages.firstOrNull()?.id else null
        if (!quiet) loading = true
        historyJob = viewModelScope.launch {
            try {
                val history = remote.history(id, before)
                val rows = history.messages
                ensureActive()
                if (selected?.id != id) return@launch
                if (older) {
                    val combined = (rows + messages).distinctBy { it.id }
                    hasOlder = history.hasOlder && combined.size > messages.size
                    messages = combined
                } else {
                    if (messages.none { !it.id.startsWith("pending/") }) hasOlder = history.hasOlder
                    val first = rows.firstOrNull()?.id
                    val overlap = messages.indexOfFirst { it.id == first }
                    val optimistic = messages.filter { old -> old.id.startsWith("pending/") &&
                        rows.none { it.clientId == old.clientId || (it.role == "user" && it.text == old.text &&
                            kotlin.math.abs(it.createdAt - old.createdAt) < 60_000) } }
                    messages = (messages.take(overlap.coerceAtLeast(0)).filterNot { it.id.startsWith("pending/") } +
                        rows + optimistic).distinctBy { it.id }
                    if (live.isNotBlank() && rows.any { it.role == "assistant" &&
                            (it.text == live || ((it.id == liveId || it.clientId == liveId) && it.text.length >= live.length)) }) {
                        live = ""
                        liveId = null
                    }
                    optional {
                        val current = remote.get(id)
                        if (selected?.id == id) {
                            selected = current
                            if (!current.running && !historyDue && rows.any {
                                    it.role == "assistant" && (it.id == liveId || it.clientId == liveId ||
                                        live.isNotBlank() && it.text.startsWith(live))
                                }) {
                                live = ""
                                liveId = null
                            }
                        }
                    }
                }
                issue = null
            } catch (e: Exception) {
                ensureActive()
                issue = explain(e)
            } finally {
                if (isActive) {
                    loading = false
                    historyJob = null
                    if (historyDue && selected?.id == id) refreshHistory(quiet = true)
                }
            }
        }
    }

    fun send() {
        if (readingBuddy) return
        val remote = api ?: return
        val item = selected ?: return
        val text = draft.trim()
        if (text.isBlank() || sending) return
        val client = UUID.randomUUID().toString()
        val optimistic = Message("pending/$client", "user", text, System.currentTimeMillis(), client)
        messages = messages + optimistic
        draft = ""
        drafts.remove(item.id)
        perform {
            try {
                remote.send(item.id, text, client)
                if (item.running) notices.trySend("已提交到电脑。排队中的消息可在官方客户端管理。")
                if (selected?.id == item.id) {
                    selected = selected?.copy(running = true)
                    refreshHistory(quiet = true)
                }
            } catch (e: Exception) {
                if (selected?.id == item.id) {
                    messages = messages.filterNot { it.id == optimistic.id }
                    draft = listOf(text, draft).filter { it.isNotBlank() }.joinToString("\n")
                } else if (computer != null) drafts[item.id] = text
                throw e
            }
        }
    }

    fun stop() {
        if (readingBuddy) return
        val remote = api ?: return
        val id = selected?.id ?: return
        perform {
            remote.stop(id)
            if (selected?.id == id) {
                selected = selected?.copy(running = false)
                refreshHistory(quiet = true)
            }
            notices.trySend("已请求停止任务")
        }
    }

    fun newTask() {
        val remote = api ?: return
        page = Page.CREATE
        loading = false
        projects = tasks.mapNotNull { it.workingDir }.distinct()
        subscription = viewModelScope.launch { optional { projects = (remote.projects() + projects).distinct() } }
    }

    fun create(text: String, dir: String?, agent: String) {
        val remote = api ?: return
        if (sending || text.isBlank()) return
        perform {
            val created = remote.create(text, dir, agent = agent)
            tasks = listOf(created) + tasks.filterNot { it.id == created.id }
            open(created)
        }
    }

    private fun perform(block: suspend () -> Unit) {
        if (sending) return
        sending = true
        sendingJob = viewModelScope.launch {
            try { block() } catch (e: Exception) {
                ensureActive()
                notices.trySend(explain(e) + "。请先刷新确认结果，避免重复提交。")
            } finally { sending = false }
        }
    }

    fun back() {
        if (sending) { notices.trySend("正在等待电脑确认"); return }
        when (page) {
            Page.CREATE, Page.CHAT -> {
                subscription?.cancel()
                historyJob?.cancel()
                selected?.let { item ->
                    if (draft.isNotBlank()) drafts[item.id] = draft else drafts.remove(item.id)
                    api?.let { remote -> viewModelScope.launch { optional { remote.unsubscribe(item.id) } } }
                }
                selected = null
                live = ""
                messages = emptyList()
                draft = ""
                loading = false
                page = Page.TASKS
                if (connected) { issue = null; refreshList(quiet = true) }
            }
            Page.TASKS -> {
                if (tab != Tab.TASKS) { tab = Tab.TASKS; return }
                disconnect()
                tab = Tab.DEVICES
                page = Page.COMPUTERS
                refreshComputers()
            }
            else -> Unit
        }
    }

    private fun cancelReads() {
        lookup?.cancel()
        rosterJob?.cancel()
        buddyLoading = false
        subscription?.cancel()
        listJob?.cancel()
        historyJob?.cancel()
        historyDue = false
        pendingRefresh?.cancel()
    }

    private fun disconnect() {
        restoreOpen = false
        computer = null
        linkJob?.cancel()
        cancelReads()
        sendingJob?.cancel()
        api = null
        connected = false
        issue = null
        loading = false
        sending = false
        selected = null
        workspace = null
        attention = emptyList()
        buddies = emptyList()
        readingBuddy = false
        buddyError = null
        inboxError = null
        tasks = emptyList()
        projects = emptyList()
        messages = emptyList()
        drafts.clear()
        draft = ""
        live = ""
        liveId = null
    }
}

internal fun explain(e: Exception) = when (e) {
    is java.net.UnknownHostException, is java.net.ConnectException -> "无法连接国际版服务，请检查网络"
    is java.net.SocketTimeoutException -> "网络请求超时，请重试"
    is IOException, is IllegalArgumentException -> e.message?.take(180) ?: "连接失败，请重试"
    else -> "操作失败，请稍后重试"
}
