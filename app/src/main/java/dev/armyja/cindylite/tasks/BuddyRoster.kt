package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.im.CompanionActor
import dev.armyja.cindylite.net.Computer

/** Identity of one partner on one computer. Never merge a migrated or unrelated host. */
internal data class RosterPartnerKey(val deviceId: String, val botId: String)

internal fun rosterPartnerKey(deviceId: String?, botId: String?): RosterPartnerKey? {
    if (deviceId.isNullOrBlank() || botId.isNullOrBlank()) return null
    return RosterPartnerKey(deviceId, botId)
}

/** A cloud private chat paired with its current computer when the host and bot match. */
internal data class CloudPartner(
    val actor: CompanionActor,
    val unread: Boolean,
    val preview: String = "",
    val confirmedMainReadAt: Long? = null,
    val optimisticMainReadAt: Long? = null,
    val messageAt: Long? = null,
    val clearedAt: Long = 0
)

internal data class RosterBuddy(
    val key: String,
    val title: String,
    val detail: String,
    val avatar: String?,
    val unread: Boolean,
    val actor: CompanionActor? = null,
    val computer: Computer? = null,
    val buddy: Buddy? = null,
    val messageAt: Long? = null
)

/**
 * Build the buddy roster presentation once from the current account's sources.
 * Cloud private chat and the matched computer's own main/topic unread state share
 * one indicator. Task/automation unread stays on the task page and never lights a
 * buddy row or the People tab. The confirmed cloud read only advances the local
 * main read high-water mark; topics and newer replies remain independent.
 */
@Suppress("UNUSED_PARAMETER")
internal fun buildBuddyRoster(
    cloud: List<CloudPartner>,
    local: Map<Computer, List<Buddy>>,
    boards: List<BoardSnapshot>,
    account: String? = null,
    cloudAccount: String? = null
): List<RosterBuddy> {
    val localRows = ArrayList<Pair<Computer, Buddy>>()
    val localIndex = HashMap<RosterPartnerKey, ArrayDeque<Int>>()
    for ((computer, buddies) in local) {
        for (buddy in buddies) {
            val index = localRows.size
            localRows.add(computer to buddy)
            rosterPartnerKey(computer.id, buddy.id)?.let { key ->
                localIndex.getOrPut(key) { ArrayDeque() }.add(index)
            }
        }
    }

    val consumed = BooleanArray(localRows.size)
    val rows = ArrayList<RosterBuddy>()
    val cloudVisible = !account.isNullOrBlank() && account == cloudAccount
    if (cloudVisible) {
        for (partner in cloud) {
            val actor = partner.actor
            val key = rosterPartnerKey(actor.homeDeviceId, actor.externalId)
            var matched = -1
            if (key != null) {
                val queue = localIndex[key]
                while (queue != null && queue.isNotEmpty()) {
                    val index = queue.removeFirst()
                    if (!consumed[index]) {
                        matched = index
                        break
                    }
                }
            }
            if (matched >= 0) consumed[matched] = true
            val pair = if (matched >= 0) localRows[matched] else null
            val buddy = pair?.second
            val localUnread = buddy?.let { row ->
                val readAt = listOfNotNull(partner.confirmedMainReadAt, partner.optimisticMainReadAt)
                    .filter { it > 0 }.maxOrNull()
                val state = readAt?.let { row.unread.readThrough(it) } ?: row.unread
                state.count > 0
            } == true
            // Never pair one source's text with another source's timestamp. A confirmed
            // clear also prevents an old desktop preview from filling an empty cloud chat.
            val localPreview = buddy?.takeIf { partner.clearedAt == 0L || (it.messageAt ?: 0L) > partner.clearedAt }
            val useCloud = partner.preview.isNotBlank()
            rows.add(RosterBuddy(
                key = "cloud/${actor.id}",
                title = actor.name.ifBlank { buddy?.name.orEmpty() },
                detail = if (useCloud) partner.preview else localPreview?.preview.orEmpty(),
                messageAt = if (useCloud) partner.messageAt else localPreview?.messageAt,
                avatar = actor.avatar ?: buddy?.avatar,
                unread = partner.unread || localUnread,
                actor = actor,
                computer = pair?.first,
                buddy = buddy
            ))
        }
    }
    for (index in localRows.indices) {
        if (consumed[index]) continue
        val (computer, buddy) = localRows[index]
        rows.add(RosterBuddy(
            key = "local/${computer.id}/${buddy.id}",
            title = buddy.name,
            detail = buddy.preview,
            messageAt = buddy.messageAt,
            avatar = buddy.avatar,
            unread = buddy.unread.count > 0,
            computer = computer,
            buddy = buddy
        ))
    }
    return rows
}
