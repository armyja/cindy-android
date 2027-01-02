package dev.armyja.cindylite

import androidx.compose.runtime.*
import dev.armyja.cindylite.im.*
import dev.armyja.cindylite.tasks.Message
import dev.armyja.cindylite.tasks.MirrorSessionMessage
import dev.armyja.cindylite.tasks.SessionOrigin
import dev.armyja.cindylite.tasks.trustedMirrorSessionMessage
import dev.armyja.cindylite.tasks.TaskChange
import dev.armyja.cindylite.tasks.BuddyReadCache
import dev.armyja.cindylite.tasks.RecentHistory
import dev.armyja.cindylite.tasks.RosterPartnerKey
import dev.armyja.cindylite.tasks.rosterPartnerKey
import dev.armyja.cindylite.tasks.PreviewImages
import dev.armyja.cindylite.tasks.PreviewDisk
import dev.armyja.cindylite.tasks.PictureSize
import dev.armyja.cindylite.tasks.TaskAttachment
import dev.armyja.cindylite.tasks.validateAttachments
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.IOException
import java.math.BigInteger
import java.util.TreeMap

private const val MAX_PARTNER_READ_AT = 8_640_000_000_000_000L
private const val MAX_DISPLAYED_ROOMS = 64
private const val MAX_DISPLAYED_LINES = 32

private fun Exception.retryableRoomRead() = when (this) {
    is dev.armyja.cindylite.net.LoginRequired -> false
    is ChatError -> status == 408 || status == 429 || status in 500..599 ||
        code == "NETWORK" || code == "INVALID_CHAT_RESPONSE"
    else -> this is IOException
}

data class ConversationTarget(val actor: CompanionActor? = null, val group: ChatGroup? = null) {
    init { require((actor == null) != (group == null)) }
    val name get() = actor?.name ?: requireNotNull(group).name
    val key get() = actor?.let { "buddy/" + it.id } ?: "group/" + requireNotNull(group).id
    val readOnly get() = group?.let { it.archived || it.topicMode && !it.canPostTopic } == true
}

private class RoomDraft(
    val text: String = "", val image: TaskAttachment? = null, val mentions: List<ChatMember> = emptyList(),
    val quote: ChatLine? = null, val topic: Boolean = false, val title: String = ""
)

private data class MainTimeline(
    val rows: RoomRows, val cursor: String?, val input: RoomDraft
)

private data class ReceiptKey(val owner: String, val room: String, val root: String?, val seq: BigInteger)

private data class DisplayedKey(
    val owner: String, val room: String, val actorId: String,
    val homeDeviceId: String, val externalId: String
)

private data class DisplayedProof(val seq: BigInteger, val replyAt: Long?)

/** Cloud rooms have a separate lifecycle. A group ID can never be sent to a desktop task RPC. */
class Conversations internal constructor(private val scope: CoroutineScope, private val api: ChatApi,
                    private val readCache: BuddyReadCache? = null,
                    private val disk: PreviewDisk? = null,
                    private val preload: (List<String?>) -> Unit = {}) {
    var actors by mutableStateOf(emptyList<CompanionActor>())
        private set
    var groups by mutableStateOf(emptyList<ChatGroup>())
        private set
    var rosterLoading by mutableStateOf(false)
        private set
    var rosterError by mutableStateOf<String?>(null)
        private set
    var target by mutableStateOf<ConversationTarget?>(null)
        private set
    var loading by mutableStateOf(false)
        private set
    var sending by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var sendError by mutableStateOf<String?>(null)
        private set
    private var timeline by mutableStateOf(RoomRows())
    val messages get() = timeline.messages
    internal val groupLines get() = if (target?.group != null) timeline.lines else emptyMap()
    internal val removedQuotes get() = timeline.removedQuotes
    private val recent = RoomHistory()
    private var restoredMembers by mutableStateOf(emptyMap<String, ChatMember>())
    private val pictures = PreviewImages()
    private val downloads = Semaphore(2)
    private var rosterOwner: String? = null
    private val snippets = mutableStateMapOf<String, ChatSnippet>()
    private val positions = mutableStateMapOf<String, ChatReads?>()
    private val partnerReads = mutableStateMapOf<RosterPartnerKey, Long>()
    private val receiptJobs = mutableSetOf<Job>()
    private val receiptInFlight = mutableSetOf<ReceiptKey>()
    private val optimisticMain = mutableStateMapOf<DisplayedKey, DisplayedProof>()
    private val displayedReplies = LinkedHashMap<DisplayedKey, TreeMap<BigInteger, Long>>()
    // Build indexes once per snapshot instead of scanning all rooms for each row.
    private val actorsById by derivedStateOf { actors.associateBy { it.id } }
    private val snippetsByActor by derivedStateOf { snippets.values.groupBy { it.actorId } }
    private val displayedByActor by derivedStateOf { optimisticMain.toMap().entries.groupBy { it.key.actorId } }
    private var previewReads: Job? = null
    private fun key(item: ConversationTarget) = key(item.key)
    private fun key(id: String) = RecentHistory.Key(rosterOwner.orEmpty(), "cloud", id)
    internal fun clearImages() {
        pictures.clear()
        recent.clearBounds()
    }

    private fun cacheMain(item: ConversationTarget) {
        if (item.group != null && panels.directoryRevoked) return
        val historyKey = key(item)
        recent.put(historyKey, timeline, cursor, newestSequence, sampleSize, boundary, directory, ::previewSize)
    }

    private fun removeImages(item: ConversationTarget) {
        pictures.remove(key(item))
        disk?.remove(key(item))
    }

    private fun evict(id: String, forgetImages: Boolean = true) {
        recent.remove(key(id))
        pictures.remove(key(id))
        if (forgetImages) disk?.remove(key(id))
    }

    internal fun snippet(group: ChatGroup): ChatSnippet? = if (api.belongsTo(rosterOwner)) {
        snippets[group.id]?.takeIf { it.actorId == null }
    } else null

    internal fun snippet(actor: CompanionActor): ChatSnippet? = if (api.belongsTo(rosterOwner)) {
        snippetsByActor[actor.id]?.maxByOrNull { it.createdAt }
    } else null

    fun preview(group: ChatGroup) = snippet(group)?.text.orEmpty()
    fun preview(actor: CompanionActor): String {
        if (!api.belongsTo(rosterOwner)) return ""
        if (target?.actor == actor && visitOwner == rosterOwner && thread == null && roomVisible) {
            val current = dev.armyja.cindylite.tasks.previewLine(live)
            if (current.isNotEmpty()) return current
        }
        return snippet(actor)?.text.orEmpty()
    }

    internal val currentOwner: String? get() = rosterOwner?.takeIf { api.belongsTo(it) }
    internal val currentActors: List<CompanionActor>
        get() = if (api.belongsTo(rosterOwner)) actors else emptyList()
    internal val currentGroups: List<ChatGroup>
        get() = if (api.belongsTo(rosterOwner)) groups else emptyList()

    /** Local main-conversation high-water mark confirmed by the cloud read endpoint. */
    internal fun confirmedMainReadAt(actor: CompanionActor): Long? {
        if (!api.belongsTo(rosterOwner)) return null
        val key = rosterPartnerKey(actor.homeDeviceId, actor.externalId) ?: return null
        if (!currentPartner(actor)) return null
        val synced = snippetsByActor[actor.id]?.mapNotNull { it.partnerReadAt }?.maxOrNull()
        return listOfNotNull(partnerReads[key], synced).maxOrNull()
    }

    private fun currentPartner(actor: CompanionActor): Boolean {
        if (actors.isEmpty()) return true
        val current = actorsById[actor.id] ?: return false
        return current.homeDeviceId == actor.homeDeviceId && current.externalId == actor.externalId
    }

    /** Local display-only cursor; never treated as server confirmation. */
    internal fun optimisticMainReadAt(actor: CompanionActor): Long? {
        val owner = rosterOwner ?: return null
        if (!api.belongsTo(owner)) return null
        if (!currentPartner(actor)) return null
        return displayedByActor[actor.id].orEmpty().asSequence()
            .filter {
                it.key.owner == owner && it.key.actorId == actor.id &&
                    it.key.homeDeviceId == actor.homeDeviceId && it.key.externalId == actor.externalId
            }
            .mapNotNull { it.value.replyAt }
            .maxOrNull()?.takeIf { it in 1..MAX_PARTNER_READ_AT }
    }

    private fun optimisticMainSeq(room: String, actorId: String): BigInteger? {
        val owner = rosterOwner ?: return null
        val actor = actorsById[actorId]
        if (actor != null) return optimisticMain[proofKey(owner, room, actor)]?.seq
        return displayedByActor[actorId].orEmpty().asSequence()
            .filter { it.key.owner == owner && it.key.room == room }
            .map { it.value.seq }
            .maxOrNull()
    }

    private val unreadActors by derivedStateOf {
        positions.entries.mapNotNullTo(hashSetOf()) { (room, state) ->
            val actorId = state?.actorId
            if (state != null && actorId != null && state.hasUnread(optimisticMainSeq(room, actorId))) actorId else null
        }
    }
    private val unreadGroups by derivedStateOf {
        positions.values.mapNotNullTo(hashSetOf()) { state ->
            state?.takeIf { it.actorId == null && it.hasUnread() }?.room
        }
    }
    internal val hasUnread: Boolean get() = api.belongsTo(rosterOwner) &&
        (actors.any { it.id in unreadActors } || groups.any { !it.archived && it.id in unreadGroups })
    internal val hasPendingReceipts: Boolean get() = receiptJobs.isNotEmpty()

    fun unread(actor: CompanionActor): Boolean = api.belongsTo(rosterOwner) && actor.id in unreadActors

    fun unread(group: ChatGroup): Boolean = !group.archived && api.belongsTo(rosterOwner) &&
        group.id in unreadGroups

    private fun sameAccount(owner: String) = rosterOwner == owner && api.belongsTo(owner)

    private fun proofKey(owner: String, room: String, partner: CompanionActor) =
        DisplayedKey(owner, room, partner.id, partner.homeDeviceId, partner.externalId)

    private fun recordDisplayed(
        owner: String, partner: CompanionActor, room: String, seq: BigInteger, knownLines: Collection<ChatLine>
    ) {
        if (seq <= BigInteger.ZERO) return
        val key = proofKey(owner, room, partner)
        val known = knownLines.asSequence()
            .filter {
                it.roomId == room && it.threadRootId == null && !it.mine &&
                    it.authorId == partner.id && chatCursor.matches(it.seq) &&
                    it.createdAt in 1..MAX_PARTNER_READ_AT
            }
            .mapNotNull { line ->
                val lineSeq = line.seq.toBigInteger()
                if (lineSeq <= seq) lineSeq to line.createdAt else null
            }
            .sortedBy { it.first }
            .toList()
        if (known.isNotEmpty()) {
            val replies = displayedReplies.getOrPut(key) { TreeMap() }
            for ((replySeq, at) in known) replies[replySeq] = at
            while (replies.size > MAX_DISPLAYED_LINES) replies.pollFirstEntry()
            while (displayedReplies.size > MAX_DISPLAYED_ROOMS) {
                displayedReplies.remove(displayedReplies.keys.first())
            }
        }
        val replyAt = displayedReplies[key]?.floorEntry(seq)?.value
        val old = optimisticMain[key]
        if (old == null || seq >= old.seq) {
            val mergedReplyAt = listOfNotNull(old?.replyAt, replyAt).maxOrNull()
            putDisplayed(key, DisplayedProof(seq, mergedReplyAt))
        }
    }

    private fun putDisplayed(key: DisplayedKey, proof: DisplayedProof) {
        if (key !in optimisticMain && optimisticMain.size >= BuddyReadCache.LIMIT) {
            optimisticMain.keys.firstOrNull { it !in displayedReplies }?.let { optimisticMain.remove(it) }
        }
        optimisticMain[key] = proof
    }

    private fun confirmPartnerRead(owner: String, partner: CompanionActor, room: String, seq: BigInteger,
                                   clearedAt: Long) {
        if (!sameAccount(owner)) return
        val key = rosterPartnerKey(partner.homeDeviceId, partner.externalId) ?: return
        if (!currentPartner(partner)) return
        val at = displayedReplies[proofKey(owner, room, partner)]?.floorEntry(seq)?.value
        readCache?.saveDirect(owner, partner, room, clearedAt, seq, at)
        if (at == null || at !in 1..MAX_PARTNER_READ_AT) return
        val previous = partnerReads[key] ?: 0L
        if (at > previous) partnerReads[key] = at
    }

    private fun rollbackOptimistic(owner: String, partner: CompanionActor, room: String, seq: BigInteger) {
        val key = proofKey(owner, room, partner)
        val proof = optimisticMain[key] ?: return
        if (proof.seq <= seq) optimisticMain.remove(key)
    }

    private fun forgetProofs(match: (DisplayedKey) -> Boolean) {
        optimisticMain.keys.filter(match).forEach { optimisticMain.remove(it) }
        displayedReplies.keys.filter(match).forEach { displayedReplies.remove(it) }
    }

    private fun launchReceipt(
        owner: String, current: ConversationTarget, room: String, actorId: String?, root: String?,
        line: ChatLine, clearBoundary: Long, visibleLines: List<ChatLine>
    ) {
        val key = ReceiptKey(owner, room, root, line.seq.toBigInteger())
        if (key in receiptInFlight || receiptJobs.size >= 8) return
        val partner = current.actor
        receiptInFlight += key
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val finishDisplay = if (partner != null && root == null && sameAccount(owner)) {
                val proof = optimisticMain[proofKey(owner, room, partner)]
                if (proof?.seq == key.seq) readCache?.beginDisplay(owner, partner, room, clearBoundary,
                    proof.seq, proof.replyAt) else null
            } else null
            try {
                var state = positions[room]
                if (state == null) {
                    val fetched = api.visitReads(owner, room, actorId, clearBoundary, actorsById)
                    currentCoroutineContext().ensureActive()
                    if (!sameAccount(owner)) {
                        if (partner != null && root == null)
                            rollbackOptimistic(owner, partner, room, line.seq.toBigInteger())
                        return@launch
                    }
                    if (actorId == null && fetched != null && target === current &&
                        roomId == room && root == null && thread == null && ready) {
                        snippets[room] = ChatSnippet(null, messages.lastOrNull()?.let { lines[it.id] },
                            faces = fetched.faces, memberPictures = fetched.pictures)
                    }
                    val merged = fetched?.reads?.preserving(positions[room]) ?: positions[room]
                    if (merged != null) {
                        val next = merged.timeline(root, visibleLines).preserving(merged)
                        positions[room] = next
                        state = next
                    } else {
                        if (room !in positions) positions[room] = null
                        state = positions[room]
                    }
                }
                if (!sameAccount(owner)) {
                    if (partner != null && root == null)
                        rollbackOptimistic(owner, partner, room, line.seq.toBigInteger())
                    return@launch
                }
                val observed = state
                if (observed == null) {
                    // Older chats may not publish read positions. Retain only what
                    // was visible here; never convert it to a network acknowledgement.
                    if (partner != null && root == null) {
                        val proof = optimisticMain[proofKey(owner, room, partner)]
                        if (proof?.seq == key.seq) readCache?.saveDirect(owner, partner, room, clearBoundary,
                            proof.seq, proof.replyAt)
                    }
                    return@launch
                }
                if (observed.actorId != actorId) {
                    if (partner != null && root == null)
                        rollbackOptimistic(owner, partner, room, line.seq.toBigInteger())
                    return@launch
                }
                if (!observed.canAdvance(line)) {
                    if (observed.covers(line) && partner != null && root == null)
                        confirmPartnerRead(owner, partner, room, line.seq.toBigInteger(), clearBoundary)
                    else if (partner != null && root == null)
                        rollbackOptimistic(owner, partner, room, line.seq.toBigInteger())
                    return@launch
                }
                val saved = api.markChatRead(owner, room, root, line.seq)
                currentCoroutineContext().ensureActive()
                if (!sameAccount(owner)) {
                    if (partner != null && root == null)
                        rollbackOptimistic(owner, partner, room, line.seq.toBigInteger())
                    return@launch
                }
                if (partner != null && actors.isNotEmpty() && actors.none {
                        it.id == partner.id && it.homeDeviceId == partner.homeDeviceId && it.externalId == partner.externalId
                    }) {
                    if (root == null) rollbackOptimistic(owner, partner, room, line.seq.toBigInteger())
                    return@launch
                }
                if (partner != null && root == null) {
                    confirmPartnerRead(owner, partner, room, saved, clearBoundary)
                }
                val latest = positions[room]?.takeIf { it.actorId == actorId } ?: observed
                positions[room] = latest.preserving(observed).confirmed(root, saved)
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                if (partner != null && root == null)
                    rollbackOptimistic(owner, partner, room, line.seq.toBigInteger())
                // A failed receipt is never confirmation. Keep the unread dot for a later reconciliation.
                val open = target
                val visible = roomVisible && ready && open === current && roomId == room &&
                    thread?.id == root && sameAccount(owner) && open?.group?.archived != true
                if (visible && failure is ChatError && failure.status in setOf(401, 403, 404, 410))
                    dropRoom(current.key)
            } finally {
                finishDisplay?.invoke()
                receiptInFlight -= key
                currentCoroutineContext()[Job]?.let { receiptJobs -= it }
            }
        }
        receiptJobs += job
        job.start()
    }

    /** The UI supplies a message ID only after the row has stayed visible. Never use the room head. */
    internal fun markVisible(messageId: String) {
        val current = target ?: return
        val owner = visitOwner ?: return
        val room = roomId ?: return
        val partner = current.actor
        val actor = partner?.id
        val root = thread?.id
        fun active() = roomVisible && ready && current.group?.archived != true && target === current &&
            roomId == room && thread?.id == root && rosterOwner == owner && api.belongsTo(owner)
        fun visible(line: ChatLine) = line.roomId == room && line.threadRootId == root &&
            line.createdAt > boundary && lines[line.id] == line
        val line = lines[messageId] ?: return
        if (!active() || !visible(line)) return
        val state = positions[room]
        if (root == null && partner != null && actor != null) {
            val latest = lines.values.filter { it.roomId == room && it.threadRootId == null }
                .maxByOrNull { it.seq.toBigInteger() }
            if (latest?.seq != line.seq) return
            if (!chatCursor.matches(line.seq) || (!line.mine && line.authorId != actor)) return
            if (state != null && state.actorId != actor) return
            recordDisplayed(owner, partner, room, line.seq.toBigInteger(), lines.values)
            if (state != null && !state.canAdvance(line)) {
                if (state.covers(line)) confirmPartnerRead(owner, partner, room, line.seq.toBigInteger(), boundary)
                else rollbackOptimistic(owner, partner, room, line.seq.toBigInteger())
                return
            }
        } else if (room in positions && state?.canAdvance(line) != true) {
            return
        }
        launchReceipt(owner, current, room, actor, root, line, boundary, lines.values.toList())
    }

    var image by mutableStateOf<TaskAttachment?>(null)
    var draft by mutableStateOf("")

    /** The picker/camera callback may arrive after the room, thread or edit state changed. */
    internal fun selectAttachment(roomKey: String, threadId: String?, file: TaskAttachment): Boolean {
        val current = target ?: return false
        if (current.key != roomKey || this.thread?.id != threadId || sending || !ready || editing != null || readOnly)
            return false
        if (runCatching { validateAttachments(listOf(file)) }.isFailure) return false
        image = file
        return true
    }
    var ready by mutableStateOf(false)
        private set
    internal var cursor by mutableStateOf<String?>(null)
        private set
    internal var historyBusy by mutableStateOf(false)
        private set
    val hasOlder get() = cursor != null
    private val drafts = mutableMapOf<String, String>()
    private var roomId: String? = null
    private var boundary = 0L
    private var roster: Job? = null
    private var reader: Job? = null
    private var sender: Job? = null
    private var updates: Job? = null
    private var roomVisible = false
    private var quietRead = false
    private var idleChecks = 0
    private var newestSequence: String? = null
    private var sampleSize = 0
    private var rosterActive = true
    private var rosterInterrupted = false
    private var visitOwner: String? = null
    internal var companionSource: (suspend (CompanionActor, (List<TaskChange>) -> Unit) -> Unit)? = null
    private var companionJob: Job? = null
    private val companion = CompanionStream()
    private var syncPending = false
    private var readFailures = 0
    internal var live by mutableStateOf("")
        private set
    internal var running by mutableStateOf(false)
        private set
    private val panels = GroupPages(scope, api, onDirectoryRevoked = { room ->
        restoredMembers = emptyMap()
        dropRoom("group/$room")
    }) {
        target?.group?.id?.takeIf { roomVisible && api.belongsTo(visitOwner) }
    }
    internal val members get() = panels.members
    // A cached name may label an existing mention. A new recipient, management
    // rights and new writes always require a live membership lookup.
    internal val directory get() = panels.directory ?: restoredMembers
    internal val directoryVerified get() = panels.directory != null
    internal fun ensureMembers() {
        if (panels.directory == null) loadMembers()
    }
    private fun memberPicture(id: String): String? {
        if (panels.directoryRevoked) return null
        return panels.directory?.get(id)?.avatar
            ?: target?.group?.let { snippets[it.id]?.memberPictures?.get(id) }
            ?: if (panels.directory == null) restoredMembers[id]?.avatar else null
    }
    internal fun groupAvatar(id: String): String? = memberPicture(id) ?: actorsById[id]?.avatar
    internal fun senderAvatar(line: ChatLine): String? =
        if (target?.group?.id == line.roomId && line.roomId != null)
            memberPicture(line.authorId) ?: line.authorAvatar ?: actorsById[line.authorId]?.avatar
        else null
    internal val membersLoading get() = panels.membersLoading
    internal val membersError get() = panels.membersError
    internal val threads get() = panels.threads
    internal val threadScope get() = panels.threadScope
    internal val threadQuery get() = panels.threadQuery
    internal val threadsLoading get() = panels.threadsLoading
    internal val threadsRefreshing get() = panels.threadsRefreshing
    internal val threadsError get() = panels.threadsError
    internal val hasOlderThreads get() = panels.hasOlderThreads
    internal fun loadMembers() = panels.loadMembers()
    internal fun loadThreads(older: Boolean = false) = panels.loadThreads(older)
    internal fun filterThreads(filter: ChatThreadScope, query: String) = panels.filterThreads(filter, query)
    internal fun refreshThreads() = panels.refreshThreads()
    internal fun threadsForeground(active: Boolean, groupId: String? = null) {
        if (groupId != null && target?.group?.id != groupId) return
        panels.threadsForeground(active)
    }
    internal fun dismissThreads(groupId: String) {
        if (target?.group?.id == groupId) panels.dismissThreads()
    }

    private val lines get() = timeline.lines
    private var main: MainTimeline? = null
    private var beforeEdit: RoomDraft? = null
    internal var thread by mutableStateOf<ChatLine?>(null)
        private set
    internal var replyingTo by mutableStateOf<ChatLine?>(null)
        private set
    internal var editing by mutableStateOf<ChatLine?>(null)
        private set
    internal var mentions by mutableStateOf(emptyList<ChatMember>())
        private set
    internal var composingTopic by mutableStateOf(false)
        private set
    internal var topicTitle by mutableStateOf("")
    internal val canPostTopic get() = target?.group?.let {
        !it.archived && (it.canPostTopic || panels.manager)
    } == true
    internal val readOnly get() = target?.group?.let {
        it.archived || thread?.locked == true || thread == null && it.topicMode && !canPostTopic
    } == true
    private val activeGroup get() = roomVisible && target?.group != null && api.belongsTo(visitOwner) && !sending
    internal val canMention get() = activeGroup && ready && !readOnly && editing == null

    internal fun line(id: String): ChatLine? = lines[id] ?: thread?.takeIf { it.id == id }

    private fun ChatLine.mirrorSession(): MirrorSessionMessage? {
        val currentRoom = this@Conversations.roomId ?: return null
        val current = target ?: return null
        if (current.actor == null || current.group != null || this.roomId != currentRoom) return null
        return trustedMirrorSessionMessage(
            text = text,
            imported = imported,
            mine = mine,
            kind = kind,
            direct = true
        )
    }

    private fun ChatLine.displaySessionOrigin(): SessionOrigin? =
        sessionOrigin ?: mirrorSession()?.origin

    internal fun canQuoteOwn(id: String) = roomVisible && ready && target?.actor != null &&
        !sending && editing == null && api.belongsTo(visitOwner) && roomId != null &&
        lines[id]?.let { it.mine && it.roomId == roomId && it.displaySessionOrigin() == null } == true

    internal fun canReact(row: ChatLine): Boolean {
        val group = target?.group ?: return false
        return roomVisible && ready && !group.archived && api.belongsTo(visitOwner) &&
            group.id == row.roomId && line(row.id) == row && !row.locked && thread?.locked != true &&
            (row.threadRootId == thread?.id || row.id == thread?.id)
    }

    internal val reactions = GroupReactions(scope, api, { id -> line(id)?.takeIf(::canReact) }) { id, emoji, present ->
        fun ChatLine.updated() = copy(reactions = reactions.withReaction(emoji, present))
        if (id == thread?.id) {
            thread = thread?.updated()
            main?.let { parent -> parent.rows.lines[id]?.let { row ->
                main = parent.copy(rows = parent.rows.copy(lines = parent.rows.lines + (id to row.updated())))
            } }
        } else lines[id]?.let { timeline = timeline.copy(lines = lines + (id to it.updated())) }
    }

    internal suspend fun reactors(row: ChatLine, emoji: String): List<Reactor> {
        val current = target ?: invalidRequest()
        val owner = visitOwner ?: invalidRequest()
        fun valid() = target === current && roomVisible && ready && current.group?.id == row.roomId &&
            row.roomId != null && line(row.id)?.roomId == row.roomId && api.belongsTo(owner)
        if (!valid()) invalidRequest()
        val list = api.reactors(owner, row, emoji, members)
        if (!valid()) invalidRequest()
        return list
    }

    internal fun canReply(row: ChatLine): Boolean {
        val group = target?.group ?: return false
        return activeGroup && ready && !group.archived && editing == null && !row.locked && thread?.locked != true &&
            row.roomId == group.id && line(row.id) == row
    }

    internal fun canEdit(row: ChatLine) = canReply(row) && !readOnly && row.mine && row.editable &&
        row.id != thread?.id && row.displaySessionOrigin() == null

    internal fun canDelete(row: ChatLine): Boolean {
        val group = target?.group ?: return false
        return activeGroup && ready && !group.archived && editing == null && row.canDelete &&
            row.roomId == group.id && line(row.id) == row && row.displaySessionOrigin() == null &&
            (row.threadRootId == thread?.id || row.id == thread?.id)
    }

    // The editor owns text ranges. Reconcile its surviving selections with the active
    // membership, without letting a stale picker introduce a new recipient while offline.
    internal fun editDraft(text: String, selected: List<ChatMember>) {
        if (target == null) return
        draft = text
        if (target?.group == null || editing != null) return
        val allowed = if (canMention) members else mentions
        mentions = selected.filter { !it.mine && it in allowed }.distinctBy { it.id }
    }

    internal fun mention(member: ChatMember) {
        if (canMention && member in members && !member.mine && mentions.none { it.id == member.id })
            mentions = mentions + member
    }

    internal fun removeMention(member: ChatMember) {
        if (!sending) mentions = mentions.filterNot { it.id == member.id }
    }

    private fun snapshotDraft() = RoomDraft(draft, image, mentions, replyingTo, composingTopic, topicTitle)

    private fun restore(input: RoomDraft) {
        draft = input.text
        image = input.image
        mentions = input.mentions
        replyingTo = input.quote?.takeUnless { panels.wasRemoved(it.id) }
        composingTopic = input.topic
        topicTitle = input.title
        editing = null
        beforeEdit = null
    }

    internal fun reply(line: ChatLine) {
        if (!canReply(line)) return
        if (target?.group?.topicMode == true && thread == null) openThread(line)
        else replyingTo = line
    }

    internal fun edit(line: ChatLine) {
        if (!canEdit(line)) return
        val saved = snapshotDraft()
        restore(RoomDraft(text = line.editText))
        beforeEdit = saved
        editing = line
    }

    internal fun startTopic() {
        if (!activeGroup || !canPostTopic || thread != null || editing != null) return
        replyingTo = null
        composingTopic = true
    }

    internal fun cancelAction() {
        if (sending) return
        beforeEdit?.let { restore(it); return }
        replyingTo = null
        composingTopic = false
        topicTitle = ""
    }

    private fun stopReading() {
        reactions.reset()
        updates?.cancel()
        reader?.cancel()
        idleChecks = 0
        newestSequence = null
        sampleSize = 0
        historyBusy = false
        loading = false
        error = null
        sendError = null
    }

    private fun draftKey(item: ConversationTarget, root: ChatLine?) =
        if (root == null) item.key else item.key + "/thread/" + root.id

    internal fun openThread(root: ChatLine) {
        val item = target ?: return
        if (!activeGroup || editing != null || thread != null || root.threadRootId != null ||
            root.roomId != item.group?.id || !chatUuid.matches(root.id) ||
            lines[root.id] != root && threads.none { it.root == root }) return
        stopReading()
        main = MainTimeline(timeline, cursor, snapshotDraft())
        thread = root
        restore(RoomDraft(text = drafts[draftKey(item, root)].orEmpty()))
        timeline = RoomRows()
        cursor = null
        ready = false
        refresh()
    }

    private fun restoreMain(parent: MainTimeline) {
        main = null
        thread = null
        restore(parent.input)
        timeline = parent.rows
        cursor = parent.cursor
    }

    private fun saveText(key: String, value: String) {
        if (value.isBlank()) drafts.remove(key) else drafts[key] = value
    }

    internal fun closeThread(): Boolean {
        val parent = main ?: return false
        if (sending) return true
        stopReading()
        target?.let { saveText(draftKey(it, thread), beforeEdit?.text ?: draft) }
        restoreMain(parent)
        ready = false
        refresh(quiet = true)
        return true
    }

    /** Called with the exact row the user confirmed. Never replay a deletion after refresh. */
    internal fun delete(line: ChatLine) {
        val current = target ?: return
        val room = current.group?.id ?: return
        val owner = visitOwner ?: return
        if (!canDelete(line)) return
        stopReading()
        sending = true
        sender = scope.launch {
            try {
                api.checkOwner(owner)
                api.deleteMessage(room, line)
                api.checkOwner(owner)
                forgetMessage(current, line.id, line.threadRootId)
            } catch (e: Exception) {
                ensureActive()
                if (!api.belongsTo(owner)) {
                    clear()
                    return@launch
                }
                sendError = (e as? ChatError)?.message ?: tr(R.string.lite_send_unknown)
            } finally {
                if (isActive) {
                    sending = false
                    // A failed response may have been lost after the server accepted the
                    // operation. Reconcile by reading, including for concurrent edits.
                    refresh(quiet = true)
                }
            }
        }
    }

    private fun forgetMessage(current: ConversationTarget, id: String, parent: String?) {
        val room = current.group?.id ?: return
        if (thread?.id == id) {
            saveText(draftKey(current, thread), beforeEdit?.text ?: draft)
            main?.let(::restoreMain)
        }
        panels.remove(id, parent)
        if (replyingTo?.id == id) replyingTo = null
        val remaining = lines - id
        timeline = RoomRows(messages.filterNot { it.id == id }, remaining,
            remaining.removedReferences(removedQuotes, setOf(id)))
        removeImages(current)
        if (parent != null) {
            val root = thread?.takeIf { it.id == parent } ?: return
            val updated = root.copy(replyCount = (root.replyCount - 1).coerceAtLeast(0))
            thread = updated
            main?.let { if (parent in it.rows.lines)
                main = it.copy(rows = it.rows.copy(lines = it.rows.lines + (parent to updated))) }
        } else {
            snippets[room] = ChatSnippet(null, messages.lastOrNull()?.let { lines[it.id] },
                faces = snippets[room]?.faces.orEmpty(), memberPictures = snippets[room]?.memberPictures.orEmpty())
            cacheMain(current)
        }
    }

    fun rosterForeground(active: Boolean, visible: Boolean) {
        rosterActive = active
        if (!active) {
            if (roster?.isActive == true || previewReads?.isActive == true) rosterInterrupted = true
            roster?.cancel()
            previewReads?.cancel()
            rosterLoading = false
        } else if (visible && rosterInterrupted) refreshRoster()
    }

    /** An in-flight read may have started before creation. Wait for a fresh
     * directory, never for every preview, and only open a joined group by ID. */
    internal suspend fun findCreatedGroup(id: String): ChatGroup? {
        val owner = api.owner()
        fun match() = currentGroups.singleOrNull { it.id == id && !it.archived }
        val previous = roster?.takeIf { it.isActive }
        previous?.join()
        api.checkOwner(owner)
        if (!rosterActive) return null
        match()?.let { return it }
        refreshRoster()
        roster?.join()
        api.checkOwner(owner)
        return if (rosterActive) match() else null
    }

    internal suspend fun refreshRosterAndWait() {
        refreshRoster()
        val read = roster ?: return
        read.join()
        // A large directory can have many cold room previews. Let these finish in
        // the background after a bounded wait, without cancelling the shared reads.
        if (roster === read && !read.isCancelled) {
            val previews = previewReads ?: return
            withTimeoutOrNull(8_000) { previews.join() }
        }
    }

    fun refreshRoster() {
        if (rosterOwner != null && !api.belongsTo(rosterOwner)) clear()
        if (!rosterActive) {
            rosterInterrupted = true
            return
        }
        if (roster?.isActive == true) return
        val owner = runCatching { api.owner() }.getOrNull() ?: return
        rosterInterrupted = false
        previewReads?.cancel()
        rosterOwner = owner
        rosterLoading = true
        rosterError = null
        roster = scope.launch {
            try {
                val unavailable = mutableListOf<String>()
                var directory: ChatDirectory? = null
                var knownActors: Set<String>? = null
                coroutineScope {
                    launch {
                        try {
                            val result = api.companions()
                            api.checkOwner(owner)
                            val remaining = result.mapTo(hashSetOf()) { it.id }
                            knownActors = remaining
                            val updated = result.associateBy { it.id }
                            actors.filter { actor ->
                                val next = updated[actor.id]
                                next == null || next.homeDeviceId != actor.homeDeviceId || next.externalId != actor.externalId
                            }.forEach { dropRoom("buddy/" + it.id) }
                            actors = result
                            val keys = result.mapNotNullTo(hashSetOf()) {
                                rosterPartnerKey(it.homeDeviceId, it.externalId)
                            }
                            partnerReads.keys.filter { it !in keys }.forEach { partnerReads.remove(it) }
                            preload(result.map { it.avatar })
                        } catch (e: Exception) {
                            ensureActive()
                            if (e is ChatError && e.status in setOf(401, 403)) {
                                actors.forEach { dropRoom("buddy/" + it.id) }
                                actors = emptyList()
                                partnerReads.clear()
                            }
                            unavailable.add(tr(R.string.lite_cloud_buddies))
                        }
                    }
                    launch {
                        try {
                            val result = api.directory()
                            api.checkOwner(owner)
                            directory = result
                            val visible = result.groups.filterNot { it.archived }
                            val remaining = visible.mapTo(hashSetOf()) { it.id }
                            groups.filterNot { it.id in remaining }.forEach { dropRoom("group/" + it.id) }
                            groups = visible
                        } catch (e: Exception) {
                            ensureActive()
                            if (e is ChatError && e.status in setOf(401, 403)) {
                                groups.forEach { dropRoom("group/" + it.id) }
                                groups = emptyList()
                            }
                            unavailable.add(tr(R.string.lite_groups))
                        }
                    }
                }
                ensureActive()
                if (!api.belongsTo(owner)) return@launch
                directory?.let { loadSnippets(it, knownActors.orEmpty()) }
                if (unavailable.isNotEmpty()) rosterError = tr(R.string.lite_roster_failure, unavailable.joinToString(tr(R.string.lite_separator)))
            } finally { if (isActive) rosterLoading = false }
        }
    }

    private fun dropRoom(id: String) {
        evict(id)
        if (id.startsWith("group/")) {
            val room = id.substringAfter('/')
            snippets.remove(room)
            positions.remove(room)
            forgetProofs { it.room == room }
        } else {
            val actor = id.substringAfter('/')
            snippets.filterValues { it.actorId == actor }.keys.forEach { snippets.remove(it) }
            positions.filterValues { it?.actorId == actor }.keys.forEach { positions.remove(it) }
            forgetProofs { it.actorId == actor }
        }
    }

    private fun loadSnippets(directory: ChatDirectory, actorIds: Set<String>) {
        previewReads?.cancel()
        val visible = directory.rooms.associateBy { it.id }
        for ((room, state) in positions.toMap()) {
            if (room !in visible || state != null && visible[room]?.direct != (state.actorId != null))
                positions.remove(room)
        }
        for ((room, old) in snippets.toMap()) {
            if (room !in visible || visible[room]?.direct == false && old.actorId != null) {
                snippets.remove(room)
                evict(old.actorId?.let { "buddy/$it" } ?: "group/$room")
            }
        }
        val pending = directory.rooms.filter { room ->
            (!room.direct || actorIds.isNotEmpty()) && snippets[room.id]?.reusable(room) != true
        }
        // Two readers only. Reuse unchanged room heads and publish recent rooms first.
        previewReads = scope.launch {
            for (lane in 0..1) launch {
                for (index in lane until pending.size step 2) {
                    val room = pending[index]
                    val old = snippets[room.id]
                    if (roomId == room.id) continue
                    try {
                        val fresh = api.readSnippet(directory, room, actorIds, actorsById)
                        api.checkOwner(directory.owner)
                        // A successful send or a room refresh wins over an older list request.
                        if (roomId == room.id || snippets[room.id] !== old) continue
                        // A stale snapshot must never restore messages cleared by a newer boundary.
                        if (old != null && fresh.clearedAt < old.clearedAt) continue
                        val cleared = old != null && fresh.clearedAt > old.clearedAt
                        if (old != null && (old.messageId != fresh.messageId || old.text != fresh.text ||
                                old.actorId != fresh.actorId || old.clearedAt < fresh.clearedAt)) {
                            evict(old.actorId?.let { "buddy/$it" } ?: "group/" + room.id,
                                forgetImages = cleared || old.actorId != fresh.actorId)
                        }
                        snippets[room.id] = fresh
                        if (cleared || old != null && fresh.actorId != old.actorId) forgetProofs { it.room == room.id }
                        if (fresh.actorId != null && readCache != null) {
                            // Only restore after this account's current direct-room membership was verified.
                            val partner = actorsById[fresh.actorId]
                            if (partner != null) {
                                val proof = proofKey(directory.owner, room.id, partner)
                                val saved = readCache.direct(directory.owner, partner, room.id, fresh.clearedAt)
                                if (saved != null && (optimisticMain[proof]?.seq ?: BigInteger.ZERO) < saved.sequence)
                                    putDisplayed(proof, DisplayedProof(saved.sequence, saved.replyAt.takeIf { it > 0 }))
                            }
                        }
                        val previousReads = positions[room.id]
                        when {
                            fresh.reads != null -> positions[room.id] = fresh.reads.preserving(previousReads,
                                preserveIncoming = !cleared)
                            cleared || previousReads == null -> positions[room.id] = null
                        }
                    } catch (e: Exception) {
                        ensureActive()
                        if (!api.belongsTo(directory.owner)) break
                        if (e is ChatError && e.status in setOf(401, 403, 404, 410) && snippets[room.id] === old) {
                            snippets.remove(room.id)
                            positions.remove(room.id)
                            evict(old?.actorId?.let { "buddy/$it" } ?: "group/" + room.id)
                        }
                        if (e is ChatError && e.status == 429) break
                    }
                }
            }
        }
    }

    /** Check actor identity and owner both before and after the remote directory request. */
    internal suspend fun roomActorNow(actor: CompanionActor): CompanionActor? {
        val owner = visitOwner ?: return null
        val room = target ?: return null
        if (room.actor != actor || !roomVisible || !api.belongsTo(owner)) return null
        val directory = api.companions()
        api.checkOwner(owner)
        if (target !== room || !roomVisible || visitOwner != owner) return null
        return directory.singleOrNull { it.id == actor.id && it.externalId == actor.externalId }
    }

    /** Keep plain input across a confirmed move. Drop the old desktop stream and caches,
     * then bind the same cloud actor to its freshly verified host. */
    internal fun adoptMovedActor(previous: CompanionActor, fresh: CompanionActor): Boolean {
        if (target?.actor != previous || !roomVisible || !api.belongsTo(visitOwner) || sending ||
            hasTransientDraft || previous.id != fresh.id || previous.externalId != fresh.externalId ||
            previous.homeDeviceId == fresh.homeDeviceId) return false
        roster?.cancel()
        previewReads?.cancel()
        roster = null
        rosterLoading = false
        close()
        dropRoom("buddy/" + previous.id)
        actors = actors.filterNot { it.id == fresh.id || it.externalId == fresh.externalId } + fresh
        open(ConversationTarget(actor = fresh))
        refreshRoster()
        return target?.actor == fresh
    }

    fun open(item: ConversationTarget) {
        close()
        val owner = runCatching { api.owner() }.getOrNull() ?: return
        if (rosterOwner != null && rosterOwner != owner) { clear(); return }
        rosterOwner = owner
        visitOwner = owner
        val historyKey = key(item)
        val saved = recent[historyKey]?.takeUnless { item.group?.archived == true }
        if (saved != null) {
            boundary = saved.clearedAt
            newestSequence = saved.newestSequence
            sampleSize = saved.sampleSize
            if (item.group != null) roomId = item.group.id
            saved.bounds.forEach { (id, size) -> pictures.rememberBounds(historyKey, id, size) }
            restoredMembers = saved.members
            cursor = saved.cursor
            timeline = saved.rows
        }
        draft = drafts[item.key].orEmpty()
        target = item
        foreground(true)
        if (item.group?.topicMode == true && !item.group.canPostTopic) loadMembers()
    }

    fun foreground(active: Boolean) {
        if (target == null || active == roomVisible) return
        roomVisible = active
        updates?.cancel()
        if (!active) {
            stopCompanion()
            panels.stop()
            // A send or an explicit page request may still finish. Stop all automatic reads.
            if (quietRead) {
                reader?.cancel()
                historyBusy = false
                loading = false
            }
        } else {
            if (!sending) refresh(quiet = ready || target?.group != null && messages.isNotEmpty())
            panels.resumeThreads()
        }
    }

    private fun publishCompanion() {
        live = companion.text
        running = companion.running
    }

    private fun stopCompanion() {
        companionJob?.cancel()
        companionJob = null
        syncPending = false
        companion.reset()
        publishCompanion()
    }

    private fun followCompanion() {
        val source = companionSource ?: return
        val visit = target ?: return
        val actor = visit.actor ?: return
        val owner = visitOwner ?: return
        fun visible() = roomVisible && ready && target === visit && api.belongsTo(owner) && currentPartner(actor)
        if (!visible() || companionJob?.isActive == true) return
        companionJob = scope.launch {
            var attempt = 0
            while (isActive && visible()) {
                var received = false
                try {
                    source(actor) { changes ->
                        if (isActive && visible()) {
                            received = true
                            val sync = companion.accept(changes, newestSequence)
                            if (sync) companion.reconcile(lines.values, actor.id, historyRead = false)
                            publishCompanion()
                            if (sync && !syncPending) {
                                syncPending = true
                                if (!historyBusy && !sending) scheduleUpdate()
                            }
                        }
                    }
                } catch (e: Exception) {
                    ensureActive()
                    // The cloud room remains usable when the desktop is unreachable.
                }
                if (!isActive || !visible()) break
                if (received) {
                    companion.disconnected()
                    publishCompanion()
                    if (!historyBusy && !sending) scheduleUpdate()
                }
                delay(1_500L shl attempt.coerceAtMost(5))
                attempt++
            }
        }
    }

    private fun scheduleUpdate() {
        updates?.cancel()
        val retry = readFailures > 0 && target?.actor != null
        if (!roomVisible || sending || !api.belongsTo(visitOwner) ||
            (!ready || error != null && target?.actor == null) && !retry) return
        val quick = syncPending || companion.nextCheckMillis != null
        val wait = when {
            retry -> 2_000L shl (readFailures - 1).coerceAtMost(4)
            syncPending -> 350L
            quick -> requireNotNull(companion.nextCheckMillis)
            idleChecks >= 5 -> 12_000L
            else -> 6_000L
        }
        updates = scope.launch {
            delay(wait)
            updates = null
            read(older = false, quiet = true, poll = ready && !quick && !retry)
        }
    }

    fun refresh(older: Boolean = false, quiet: Boolean = false) = read(older, quiet, poll = false)

    private fun read(older: Boolean, quiet: Boolean, poll: Boolean, justSentSeq: String? = null) {
        val current = target ?: return
        val owner = visitOwner ?: return
        if (!roomVisible || sending || reader?.isActive == true || older && cursor == null || !api.belongsTo(owner)) return
        val root = thread?.id
        val deepPoll = poll && idleChecks % 5 == 0
        if (!older) syncPending = false
        updates?.cancel()
        quietRead = quiet
        historyBusy = true
        if (!quiet) loading = true
        reader = scope.launch {
            var reloadMain = false
            try {
                val room = roomId ?: current.group?.id ?: api.resolveCompanion(requireNotNull(current.actor))
                ensureActive()
                roomId = room
                current.actor?.let { actor ->
                    val clear = api.clearBoundary(actor)
                    ensureActive()
                    if (clear > boundary) {
                        stopCompanion()
                        idleChecks = 0
                        newestSequence = null
                        sampleSize = 0
                        boundary = clear
                        timeline = RoomRows(messages.filter { it.createdAt > clear }, lines.filterValues { it.createdAt > clear })
                        positions[room]?.let { positions[room] = it.timeline(null, lines.values) }
                        if ((snippets[room]?.createdAt ?: 0L) <= clear) {
                            snippets[room] = ChatSnippet(actor.id, null, clearedAt = clear)
                        }
                        cacheMain(current)
                        removeImages(current)
                    }
                }
                // A sample can only prove the tip unchanged. Never merge a partial page or
                // advance a history cursor from it. Periodically re-read older edits too.
                if (poll && idleChecks % 5 != 0) {
                    val sample = api.probeHistory(room, root)
                    api.checkOwner(owner)
                    val tip = sample.messages.filter { boundary == 0L || it.createdAt > boundary }.map { it.message() }
                    if (sample.newestSequence == newestSequence && sample.sampleSize == sampleSize &&
                        tip == messages.takeLast(tip.size) &&
                        (current.group == null || sample.messages.all { lines[it.id] == it })) {
                        idleChecks++
                        return@launch
                    }
                }
                if (root != null && !older) {
                    val checked = api.threadRoot(room, root)
                    api.checkOwner(owner)
                    if (checked.id != root || checked.roomId != room) throw ChatError(0, "THREAD_UNAVAILABLE")
                    thread = checked
                }
                val page = api.history(room, if (older) cursor else null, root)
                api.checkOwner(owner)
                readFailures = 0
                // Once cloud history has taken over a companion reply, a lagging
                // replica must not remove it. The raw sequence includes tombstones.
                // Explicit clears reset the floor above. Older pages are independent.
                val floorSeq = justSentSeq ?: newestSequence.takeIf { current.actor != null && !older }
                if (floorSeq != null && (page.newestSequence == null ||
                        page.newestSequence.toBigInteger() < floorSeq.toBigInteger())) {
                    idleChecks = 0
                    return@launch
                }
                val previousNewest = newestSequence
                val previousSample = sampleSize
                val visible = page.messages.filter {
                    !panels.wasRemoved(it.id) && (boundary == 0L || it.createdAt > boundary)
                }
                val rows = visible.map { it.message() }
                val oldCursor = cursor
                if (older || messages.isEmpty()) {
                    cursor = page.before.takeIf { (current.group != null || visible.size == page.messages.size) &&
                        (!older || it != cursor) }
                }
                // Preserve only pages older than the refreshed window. A removed message
                // must not linger in the part of the conversation we just re-read.
                val merged = when {
                    older -> (rows + messages).distinctBy { it.id }
                    current.group != null -> {
                        // The oldest *visible* message may now be a tombstone. Use the raw
                        // page cursor as the boundary so that row cannot survive as history.
                        val floor = page.before?.toBigInteger()
                        val overlap = rows.firstOrNull()?.let { lines[it.id] }
                        val kept = if (floor != null && overlap != null) messages.takeWhile {
                            val seq = lines[it.id]?.seq
                            seq != null && seq.toBigInteger() < floor
                        } else emptyList()
                        if (kept.isEmpty()) cursor = page.before
                        kept + rows
                    }
                    rows.isEmpty() -> emptyList()
                    else -> {
                        val overlap = messages.indexOfFirst { it.id == rows.first().id }
                        val kept = if (overlap >= 0) messages.take(overlap) else emptyList()
                        if (overlap < 0) cursor = page.before.takeIf { visible.size == page.messages.size }
                        (kept + rows).distinctBy { it.id }
                    }
                }
                val byId = visible.associateBy { it.id }
                val nextLines = buildMap {
                    for (message in merged) {
                        val row = byId[message.id] ?: lines[message.id] ?: continue
                        put(message.id, row)
                    }
                }
                val removed = nextLines.removedReferences(removedQuotes, page.tombstones)
                val unchanged = messages == merged && oldCursor == cursor && lines == nextLines && removed == removedQuotes
                if (current.group != null && !older && !unchanged) {
                    val floor = page.before?.toBigInteger()
                    var invalidateImages = false
                    for ((id, old) in lines) {
                        if (id in byId || floor != null && old.seq.toBigInteger() < floor) continue
                        panels.remove(id, root)
                        if (replyingTo?.id == id) replyingTo = null
                        if (old.imageIds.isNotEmpty()) invalidateImages = true
                    }
                    if (invalidateImages) removeImages(current)
                }
                if (!unchanged) timeline = RoomRows(merged, nextLines, removed)
                if (!older) {
                    positions[room]?.takeIf { it.actorId == current.actor?.id }?.let {
                        positions[room] = it.timeline(root, lines.values)
                    }
                    idleChecks = if (poll && unchanged && newestSequence == page.newestSequence) idleChecks + 1 else 0
                    newestSequence = page.newestSequence
                    sampleSize = page.sampleSize
                    if (root == null && (!poll || !unchanged))
                        snippets[room] = ChatSnippet(current.actor?.id, visible.lastOrNull(), clearedAt = boundary,
                            faces = snippets[room]?.faces.orEmpty(), memberPictures = snippets[room]?.memberPictures.orEmpty())
                }
                if (root == null && (!unchanged || previousNewest != newestSequence ||
                        previousSample != sampleSize)) cacheMain(current)
                ready = true
                error = null
                if (!older && current.actor != null) {
                    companion.reconcile(visible, current.actor.id)
                    publishCompanion()
                    followCompanion()
                }
                val sequenceChanged = previousNewest != page.newestSequence || previousSample != page.sampleSize
                if (poll && root == null && current.group != null &&
                    (deepPoll || !unchanged || sequenceChanged)) {
                    panels.pollThreads(room)
                }
            } catch (e: Exception) {
                ensureActive()
                if (current.actor != null && !older && api.belongsTo(owner) && e.retryableRoomRead()) {
                    readFailures++
                    if (ready && quiet && readFailures < 3) return@launch
                } else if (e is ChatError && root != null && (e.code == "THREAD_UNAVAILABLE" || e.status in setOf(404, 410))) {
                    forgetMessage(current, root, null)
                    ready = false
                    reloadMain = true
                } else if (e is ChatError && (e.status in setOf(401, 403, 404, 410) || e.code == "OWNER_CHANGED") ||
                    e is dev.armyja.cindylite.net.LoginRequired || !api.belongsTo(owner)) {
                    stopCompanion()
                    readFailures = 0
                    main?.let(::restoreMain)
                    timeline = RoomRows()
                    restoredMembers = emptyMap()
                    panels.clear()
                    cursor = null
                    ready = false
                    dropRoom(current.key)
                }
                if (!reloadMain) error = (e as? ChatError)?.message ?: tr(R.string.lite_read_chat_failed)
            } finally {
                if (isActive) {
                    historyBusy = false
                    loading = false
                    if (reloadMain) {
                        reader = null
                        refresh(quiet = true)
                    } else scheduleUpdate()
                }
            }
        }
    }

    private fun ChatLine.message(): Message {
        val mirror = if (sessionOrigin == null) mirrorSession() else null
        val origin = sessionOrigin ?: mirror?.origin
        return Message(
            id,
            when {
                origin != null -> "session"
                mine -> "user"
                else -> "assistant"
            },
            mirror?.text ?: text,
            createdAt,
            author = if (origin != null) null
                else if (mine) null
                else author.ifBlank { target?.name ?: tr(R.string.lite_buddy) },
            imageIds = imageIds,
            mediaLabels = mediaLabels,
            pictureSizes = pictureSizes,
            sessionOrigin = origin
        )
    }

    internal fun previewSize(id: String) = target?.takeIf { api.belongsTo(visitOwner) }?.let {
        val room = key(it)
        pictures.bounds(room, id) ?: pictures[room, id].firstOrNull()?.pictureSize
            ?: pictures[room, "thumb/$id"].firstOrNull()?.pictureSize
    }

    // Called only by composed media items. During revalidation serve a prior local
    // thumbnail, never an original download, a network request or a stale link.
    internal fun cachedThumbnail(id: String): TaskAttachment? {
        val current = target ?: return null
        if (current.group == null || current.group.id != roomId || !api.belongsTo(visitOwner) ||
            !roomVisible || messages.none { id in it.imageIds }) return null
        val room = key(current)
        return pictures[room, "thumb/$id"].firstOrNull()
    }

    internal suspend fun preview(mediaId: String, thumbnail: Boolean, onSize: (PictureSize) -> Unit = {}): TaskAttachment? {
        val current = target ?: return null
        val root = thread?.id
        fun visible() = ready && target === current && api.belongsTo(visitOwner) && thread?.id == root &&
            (messages.any { mediaId in it.imageIds } || thread?.imageIds?.contains(mediaId) == true)
        if (!visible()) return null
        val scopeKey = key(current)
        val cacheId = if (thumbnail) "thumb/$mediaId" else mediaId
        fun cached() = pictures[scopeKey, mediaId].firstOrNull()
            ?: if (thumbnail) pictures[scopeKey, cacheId].firstOrNull() else null
        cached()?.let { return it }
        val room = roomId ?: return null
        return downloads.withPermit {
            if (room != roomId || !visible()) return@withPermit null
            cached()?.let { return@withPermit it }
            val ticket = if (thumbnail) disk?.ticket(scopeKey, "$room/$mediaId") else null
            val hit = ticket?.read()
            if (room != roomId || !visible()) return@withPermit null
            if (hit != null) {
                hit.pictureSize?.let { size ->
                    pictures.rememberBounds(scopeKey, mediaId, size)
                    onSize(size)
                }
                pictures.put(scopeKey, cacheId, listOf(hit))
                return@withPermit hit
            }
            val file = try {
                api.readChatMedia(room, mediaId, thumbnail) { size ->
                    if (room == roomId && visible()) {
                        pictures.rememberBounds(scopeKey, mediaId, size)
                        onSize(size)
                    }
                }
            }
            catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (!thumbnail || room != roomId || !visible()) return@withPermit null
                throw when (e) {
                    is ChatError, is ImageReadIssue -> e
                    else -> ImageReadIssue(tr(R.string.lite_image_read_error))
                }
            }
            currentCoroutineContext().ensureActive()
            if (room != roomId || !visible()) return@withPermit null
            if (file.mime.startsWith("image/") && file.bytes.isNotEmpty()) {
                file.previewTicket = ticket
                file.pictureSize?.let { pictures.rememberBounds(scopeKey, mediaId, it) }
                pictures.put(scopeKey, if (file.receivedOriginal) mediaId else cacheId, listOf(file))
            }
            file
        }
    }

    fun send() {
        val room = roomId ?: return
        val current = target ?: return
        val owner = visitOwner ?: return
        val value = draft.trim()
        val picture = image
        val edit = editing
        val reply = replyingTo
        val root = thread?.id
        val tagged = mentions
        if (sending || !ready || readOnly || !api.belongsTo(owner) || value.isBlank() && picture == null) return
        if (edit != null) {
            val live = lines[edit.id]
            if (live == null || !live.editable || !live.mine || live.revision != edit.revision ||
                live.editText != edit.editText || live.locked || picture != null) {
                sendError = tr(R.string.group_api_edit_conflict)
                return
            }
        }
        if (reply != null && line(reply.id)?.revision != reply.revision) {
            sendError = tr(R.string.group_api_quote_missing)
            return
        }
        if (tagged.any { selected -> members.none { it.id == selected.id && it.name == selected.name } }) {
            sendError = tr(R.string.lite_chat_input_invalid)
            return
        }
        val title = topicTitle.trim().takeIf { composingTopic && root == null && edit == null && it.isNotEmpty() }
        if (root == null && edit == null && current.group?.topicMode == true && !composingTopic) {
            startTopic()
            return
        }
        if (value.codePointCount(0, value.length) > 8_000) {
            sendError = tr(R.string.lite_message_length)
            return
        }
        updates?.cancel()
        reader?.cancel()
        historyBusy = false
        loading = false
        sending = true
        sendError = null
        sender = scope.launch {
            var confirmed = false
            var justSentSeq: String? = null
            try {
                val ids = tagged.map { it.id }
                val receipt = when {
                    edit != null -> api.edit(room, edit, value)
                    picture != null -> api.sendAttachment(room, picture, value, ids, reply?.id, root, title)
                    else -> api.send(room, value, mentions = ids, replyToId = reply?.id, threadRootId = root, title = title)
                }
                api.checkOwner(owner)
                if (receipt.roomId != room || receipt.threadRootId != root || !receipt.mine ||
                    edit != null && receipt.id != edit.id) throw ChatError(0, "MESSAGE_UNCONFIRMED")
                if (picture != null && picture.mime.startsWith("image/") && picture.bytes.isNotEmpty())
                    receipt.imageIds.singleOrNull()?.let { id ->
                        picture.previewTicket = disk?.ticket(key(current), "$room/$id")
                        pictures.put(key(current), id, listOf(picture))
                        picture.pictureSize?.let { pictures.rememberBounds(key(current), id, it) }
                    }
                val updated = if (edit != null) messages.map { if (it.id == edit.id) receipt.message() else it }
                    else (messages + receipt.message()).distinctBy { it.id }
                timeline = timeline.copy(messages = updated, lines = lines + (receipt.id to receipt))
                if (root == null) {
                    if (messages.lastOrNull()?.id == receipt.id)
                        snippets[room] = ChatSnippet(current.actor?.id, receipt, clearedAt = boundary,
                            faces = snippets[room]?.faces.orEmpty(), memberPictures = snippets[room]?.memberPictures.orEmpty())
                    cacheMain(current)
                }
                if (edit != null) restore(beforeEdit ?: RoomDraft())
                else {
                    if (draft.trim() == value) draft = ""
                    if (image === picture) image = null
                    replyingTo = null
                    mentions = emptyList()
                    composingTopic = false
                    topicTitle = ""
                }
                saveText(draftKey(current, thread), draft)
                if (edit == null) justSentSeq = receipt.seq
                confirmed = true
            } catch (e: Exception) {
                ensureActive()
                sendError = (e as? ChatError)?.message ?: tr(R.string.lite_send_unknown)
            } finally {
                if (isActive) {
                    sending = false
                    if (confirmed && roomVisible) {
                        read(older = false, quiet = true, poll = false, justSentSeq = justSentSeq)
                    } else scheduleUpdate()
                }
            }
        }
    }

    fun dismissSendError() { sendError = null }

    // close() retains plain drafts for both the active thread and its parent.
    // Do not silently discard richer input when another row is tapped beside it.
    internal val hasTransientDraft: Boolean
        get() = editing != null || snapshotDraft().requiresAttention || main?.input?.requiresAttention == true

    private val RoomDraft.requiresAttention: Boolean
        get() = image != null || mentions.isNotEmpty() || quote != null || topic || title.isNotBlank()

    fun close() {
        stopCompanion()
        readFailures = 0
        reactions.reset()
        target?.let { current ->
            // Capture dimensions, reactions and display members learned after the
            // last page, but never recreate an entry evicted on access loss.
            if (current.group != null && ready && thread == null && api.belongsTo(visitOwner) &&
                recent[key(current)] != null) cacheMain(current)
            saveText(draftKey(current, thread), beforeEdit?.text ?: draft)
            main?.let { saveText(current.key, it.input.text) }
        }
        restore(RoomDraft())
        panels.clear()
        timeline = RoomRows()
        restoredMembers = emptyMap()
        thread = null
        main = null
        visitOwner = null
        updates?.cancel()
        roomVisible = false
        quietRead = false
        idleChecks = 0
        newestSequence = null
        sampleSize = 0
        sender?.cancel()
        reader?.cancel()
        historyBusy = false
        ready = false
        sending = false
        loading = false
        roomId = null
        target = null
        cursor = null
        error = null
        sendError = null
        boundary = 0L
    }

    fun clear() {
        close()
        reactions.reset(account = true)
        receiptJobs.toList().forEach { it.cancel() }
        receiptJobs.clear()
        receiptInFlight.clear()
        optimisticMain.clear()
        displayedReplies.clear()
        recent.clear()
        pictures.clear()
        drafts.clear()
        roster?.cancel()
        previewReads?.cancel()
        snippets.clear()
        positions.clear()
        partnerReads.clear()
        rosterOwner = null
        rosterInterrupted = false
        rosterLoading = false
        rosterError = null
        actors = emptyList()
        groups = emptyList()
    }
}
