package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.net.Computer

internal data class SessionRoute(val reference: TaskReference, val buddy: Boolean)

internal val SessionOrigin.fromBuddy: Boolean get() = mirrorBuddy || senderBotId != null || senderBotName != null

/**
 * Keep an explicit device binding. A title in a legacy cloud mirror is useful only when
 * there is exactly one matching local record and it belongs to the receiving computer.
 * An invalid explicit identifier must never fall through to a title lookup.
 */
internal fun SessionOrigin.resolveSource(
    home: String?,
    mirror: Boolean,
    rosters: () -> Map<Computer, List<Buddy>>,
    boards: () -> List<BoardSnapshot>
): SessionRoute? {
    if (senderSessionId != null) {
        val target = target() ?: return null
        val device = target.deviceId ?: home ?: return null
        return SessionRoute(TaskReference(target.sessionId, device, messageId = senderMessageClientId), fromBuddy)
    }
    if (home.isNullOrBlank()) return null
    if (senderBotId == null && !mirror) return null
    if (fromBuddy && senderBotId == null && senderBotName.isNullOrBlank()) return null
    // Desktop mirror labels are truncated to 80 units. A truncated prefix is never an ID.
    fun exact(candidate: String, name: String?) = !name.isNullOrBlank() && name.length < 80 &&
        !name.endsWith("…") && candidate == name
    val sessionId = if (fromBuddy) {
        val (device, buddy) = rosters().asSequence().flatMap { (device, rows) ->
            rows.asSequence().filter {
                if (senderBotId == null) exact(it.name, senderBotName)
                else device.id == home && it.id == senderBotId
            }.map { device to it }
        }.singleOrNull() ?: return null
        if (device.id != home) return null
        buddy.sessionId
    } else {
        val (device, task) = boards().asSequence().flatMap { board ->
            board.tasks.asSequence().filter { exact(it.title, senderSessionTitle) }.map { board.computer to it }
        }.singleOrNull() ?: return null
        if (device.id != home) return null
        task.id
    }
    val local = parseSessionOriginTarget(sessionId)?.takeIf { it.deviceId == null } ?: return null
    return SessionRoute(TaskReference(local.sessionId, home, messageId = senderMessageClientId), fromBuddy)
}
