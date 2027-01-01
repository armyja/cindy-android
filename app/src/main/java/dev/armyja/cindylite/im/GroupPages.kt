package dev.armyja.cindylite.im

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Only one open room owns these lists. Each sheet requests data when shown. */
internal class GroupPages(
    private val scope: CoroutineScope,
    private val api: ChatApi,
    private val currentRoom: () -> String?
) {
    var members by mutableStateOf(emptyList<ChatMember>())
        private set
    var manager by mutableStateOf(false)
        private set
    var membersLoading by mutableStateOf(false)
        private set
    var membersError by mutableStateOf<String?>(null)
        private set
    var threads by mutableStateOf(emptyList<ChatThread>())
        private set
    var threadsLoading by mutableStateOf(false)
        private set
    var threadsError by mutableStateOf<String?>(null)
        private set
    private var before by mutableStateOf<String?>(null)
    val hasOlderThreads get() = before != null
    private var memberRequest: Job? = null
    private var indexRequest: Job? = null

    fun loadMembers() {
        val room = currentRoom() ?: return
        if (membersLoading) return
        membersLoading = true
        membersError = null
        memberRequest = scope.launch {
            try {
                val rows = api.members(room)
                ensureActive()
                if (room != currentRoom()) return@launch
                manager = rows.any { it.mine && it.role in setOf("owner", "admin") }
                members = rows.filterNot { it.mine }
            } catch (e: Exception) {
                ensureActive()
                if (e.accessLost()) {
                    members = emptyList()
                    manager = false
                }
                membersError = e.displayMessage()
            } finally {
                if (isActive) membersLoading = false
            }
        }
    }

    fun loadThreads(older: Boolean) {
        val room = currentRoom() ?: return
        if (threadsLoading || older && before == null) return
        val cursor = before.takeIf { older }
        threadsLoading = true
        threadsError = null
        indexRequest = scope.launch {
            try {
                val page = api.threads(room, cursor)
                ensureActive()
                if (room != currentRoom()) return@launch
                val merged = if (older) threads + page.threads else page.threads
                val unique = merged.distinctBy { it.root.id }
                before = page.before?.takeIf { it != cursor && (!older || unique.size > threads.size) }
                threads = unique
            } catch (e: Exception) {
                ensureActive()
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

    fun remove(rootId: String) {
        threads = threads.filterNot { it.root.id == rootId }
    }

    fun stop() {
        memberRequest?.cancel()
        indexRequest?.cancel()
        membersLoading = false
        threadsLoading = false
    }

    fun clear() {
        stop()
        threads = emptyList()
        before = null
        members = emptyList()
        manager = false
        membersError = null
        threadsError = null
    }

    private fun Exception.accessLost() = this is ChatError && status in setOf(401, 403, 404, 410)
    private fun Exception.displayMessage() = (this as? ChatError)?.message ?: tr(R.string.lite_read_chat_failed)
}
