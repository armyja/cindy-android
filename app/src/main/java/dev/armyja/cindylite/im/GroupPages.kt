package dev.armyja.cindylite.im

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Only one open room owns these lists. Each sheet requests data when shown. */
internal class GroupPages(
    private val scope: CoroutineScope,
    private val api: ChatApi,
    private val onDirectoryRevoked: (String) -> Unit = {},
    private val currentRoom: () -> String?
) {
    var members by mutableStateOf(emptyList<ChatMember>())
        private set
    var directory by mutableStateOf<Map<String, ChatMember>?>(null)
        private set
    var directoryRevoked by mutableStateOf(false)
        private set
    var manager by mutableStateOf(false)
        private set
    var membersLoading by mutableStateOf(false)
        private set
    var membersError by mutableStateOf<String?>(null)
        private set
    var threads by mutableStateOf(emptyList<ChatThread>())
        private set
    var threadScope by mutableStateOf(ChatThreadScope.MINE)
        private set
    var threadQuery by mutableStateOf("")
        private set
    var threadsLoading by mutableStateOf(false)
        private set
    var threadsRefreshing by mutableStateOf(false)
        private set
    var threadsError by mutableStateOf<String?>(null)
        private set
    private var before by mutableStateOf<String?>(null)
    val hasOlderThreads get() = before != null
    private var memberRequest: Job? = null
    private var indexRequest: Job? = null
    private var refreshRequest: Job? = null
    private var threadsWanted = false
    private var threadsVisible = false
    private val removed = mutableSetOf<String>()

    fun wasRemoved(id: String) = id in removed

    fun loadMembers() {
        val room = currentRoom() ?: return
        if (membersLoading) return
        membersLoading = true
        membersError = null
        memberRequest = scope.launch {
            try {
                val rows = membersWithRetry(room)
                ensureActive()
                if (room != currentRoom()) return@launch
                manager = rows.any { it.mine && it.role in setOf("owner", "admin") }
                directoryRevoked = false
                directory = rows.associateBy { it.id }
                members = rows.filterNot { it.mine }
            } catch (e: Exception) {
                ensureActive()
                if (room != currentRoom()) return@launch
                if (e.accessLost()) {
                    directoryRevoked = true
                    directory = null
                    members = emptyList()
                    manager = false
                    onDirectoryRevoked(room)
                }
                membersError = e.displayMessage()
            } finally {
                if (isActive) membersLoading = false
            }
        }
    }

    private suspend fun membersWithRetry(room: String): List<ChatMember> {
        var attempt = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            if (room != currentRoom()) return emptyList()
            try {
                return api.members(room)
            } catch (error: ChatError) {
                val transient = (error.status == 0 && error.code == "NETWORK") ||
                    error.status == 408 || error.status in 500..599
                if (!transient || attempt >= 2) throw error
                delay(if (attempt++ == 0) 800L else 2_400L)
            }
        }
    }

    fun filterThreads(filter: ChatThreadScope, query: String) {
        if (currentRoom() == null || !validThreadQuery(query)) return
        val term = query.trim()
        val scopeChanged = filter != threadScope
        val changed = scopeChanged || term != threadQuery.trim()
        threadQuery = query
        if (!changed) return
        stopIndex()
        threadScope = filter
        threads = emptyList()
        before = null
        loadThreads(older = false, debounce = !scopeChanged && term.isNotEmpty())
    }

    fun loadThreads(older: Boolean, debounce: Boolean = false) {
        val room = currentRoom() ?: return
        if (threadsLoading || older && before == null) return
        threadsWanted = true
        threadsVisible = true
        stopRefresh()
        val filter = threadScope
        val term = threadQuery.trim()
        val cursor = before.takeIf { older }
        threadsLoading = true
        threadsError = null
        indexRequest = scope.launch {
            try {
                if (debounce) delay(280)
                if (room != currentRoom() || filter != threadScope || term != threadQuery.trim() || !threadsVisible)
                    return@launch
                val page = api.threads(room, cursor, filter, term)
                ensureActive()
                if (room != currentRoom() || filter != threadScope || term != threadQuery.trim() || !threadsVisible)
                    return@launch
                val merged = if (older) threads + page.threads else page.threads
                val unique = merged.distinctBy { it.root.id }.filterNot { it.root.id in removed }.map {
                    if (it.latestReply?.id in removed) it.copy(latestReply = null) else it
                }
                // A page may only contain tombstones. The API validates cursor progress,
                // so a manual request can still continue past an unchanged visible tail.
                before = page.before
                threads = unique
            } catch (e: Exception) {
                ensureActive()
                if (room != currentRoom() || filter != threadScope || term != threadQuery.trim() || !threadsVisible)
                    return@launch
                if (e.accessLost()) {
                    threads = emptyList()
                    before = null
                }
                threadsError = e.displayMessage()
            } finally {
                if (isActive) threadsLoading = false
            }
        }
    }

    /** Entering or resuming the topic sheet refreshes silently without dropping loaded pages. */
    fun threadsForeground(active: Boolean) {
        if (!active) {
            threadsVisible = false
            stopIndex()
            return
        }
        threadsWanted = true
        if (threadsVisible || currentRoom() == null) return
        threadsVisible = true
        if (threadsError != null || threadsLoading) return
        if (threads.isEmpty()) loadThreads(older = false) else refreshThreads()
    }

    /** Resume an already attached topic sheet after the foreground connection is restored. */
    fun resumeThreads() {
        if (!threadsWanted || threadsVisible) return
        threadsForeground(true)
    }

    /** Merge the newest topic page into the open list, preserving older pages and the cursor. */
    fun refreshThreads() {
        val room = currentRoom() ?: return
        if (!threadsVisible || threadsLoading || refreshRequest?.isActive == true) return
        val filter = threadScope
        val term = threadQuery.trim()
        threadsError = null
        threadsRefreshing = true
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val page = api.threads(room, null, filter, term)
                ensureActive()
                if (room != currentRoom() || !threadsVisible || filter != threadScope ||
                    term != threadQuery.trim()) return@launch
                val fresh = page.threads.filterNot { it.root.id in removed }.map {
                    if (it.latestReply?.id in removed) it.copy(latestReply = null) else it
                }
                val freshIds = fresh.mapTo(hashSetOf()) { it.root.id }
                val complete = page.before == null
                val disjointMore = before == null && !complete && threads.isNotEmpty() &&
                    threads.none { it.root.id in freshIds }
                val kept = if (complete || disjointMore) emptyList() else threads.asSequence().filter { thread ->
                    thread.root.id !in freshIds && thread.root.id !in removed
                }.map {
                    if (it.latestReply?.id in removed) it.copy(latestReply = null) else it
                }.toList()
                val merged = fresh + kept
                val cursor = when {
                    complete -> null
                    disjointMore -> page.before
                    else -> if (threads.isEmpty() && before == null) page.before else before
                }
                if (merged != threads) threads = merged
                if (cursor != before) before = cursor
                if (threadsError != null) threadsError = null
            } catch (e: Exception) {
                ensureActive()
                if (room != currentRoom() || !threadsVisible || filter != threadScope ||
                    term != threadQuery.trim()) return@launch
                if (e.accessLost()) {
                    threads = emptyList()
                    before = null
                }
                threadsError = e.displayMessage()
            } finally {
                if (refreshRequest === currentCoroutineContext()[Job]) {
                    refreshRequest = null
                    threadsRefreshing = false
                }
            }
        }
        refreshRequest = job
        job.start()
    }

    /** Called only from the existing foreground conversation poll, never a separate timer. */
    fun pollThreads(room: String) {
        if (currentRoom() != room || !threadsWanted || !threadsVisible) return
        if (threadsLoading || threadsError != null || refreshRequest?.isActive == true) return
        refreshThreads()
    }

    private fun stopRefresh() {
        refreshRequest?.cancel()
        refreshRequest = null
        threadsRefreshing = false
    }

    private fun stopIndex() {
        indexRequest?.cancel()
        indexRequest = null
        stopRefresh()
        threadsLoading = false
    }

    /** Reopen on the personal index. Only its unfiltered rows can survive a dismissal. */
    fun dismissThreads() {
        threadsWanted = false
        threadsVisible = false
        stopIndex()
        if (threadScope != ChatThreadScope.MINE || threadQuery.isNotBlank()) {
            threads = emptyList()
            before = null
        }
        threadQuery = ""
        threadScope = ChatThreadScope.MINE
        threadsError = null
    }

    fun remove(id: String, parent: String? = null) {
        if (!removed.add(id)) return
        // A response captured before the confirmed removal must not restore the old preview.
        stopIndex()
        threads = threads.mapNotNull {
            when (it.root.id) {
                id -> null
                parent -> {
                    val count = (it.replyCount - 1).coerceAtLeast(0)
                    it.copy(root = it.root.copy(replyCount = count), replyCount = count,
                        latestReply = it.latestReply?.takeUnless { reply -> reply.id == id })
                }
                else -> it
            }
        }
    }

    fun stop() {
        memberRequest?.cancel()
        membersLoading = false
        threadsVisible = false
        stopIndex()
    }

    fun clear() {
        threadsWanted = false
        threadsVisible = false
        stop()
        removed.clear()
        threads = emptyList()
        threadQuery = ""
        threadScope = ChatThreadScope.MINE
        before = null
        directory = null
        directoryRevoked = false
        members = emptyList()
        manager = false
        membersError = null
        threadsError = null
    }

    private fun Exception.accessLost() = this is ChatError && status in setOf(401, 403, 404, 410)
    private fun Exception.displayMessage() = (this as? ChatError)?.message ?: tr(R.string.lite_read_chat_failed)
}
