package dev.armyja.cindylite.ui

import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.tasks.BuddyBusyChoice
import dev.armyja.cindylite.tasks.BuddyDestination
import dev.armyja.cindylite.tasks.BuddyModelTarget
import dev.armyja.cindylite.tasks.BuddyMoveResult
import dev.armyja.cindylite.tasks.TaskRpc

/** Device operations shared by the buddy sheets. The real connection always
 * revalidates the signed-in account, host and current buddy before writing. */
internal interface BuddyDevices {
    val computers: List<Computer>
    suspend fun <T> withBuddyDevice(pc: Computer, target: BuddyModelTarget?, call: suspend (TaskRpc) -> T): T
    suspend fun buddyDestinations(pc: Computer, target: BuddyModelTarget): List<BuddyDestination>
    suspend fun switchBuddyHome(
        pc: Computer, target: BuddyModelTarget, destination: BuddyDestination,
        choice: BuddyBusyChoice?, verifyOnly: Boolean
    ): BuddyMoveResult
}

internal class LinkedBuddyDevices(private val model: LiteModel) : BuddyDevices {
    override val computers get() = model.computers
    override suspend fun <T> withBuddyDevice(
        pc: Computer, target: BuddyModelTarget?, call: suspend (TaskRpc) -> T
    ) = if (target == null) model.withBuddyCreationDevice(pc, call) else model.withBuddyDevice(pc, target, call)

    override suspend fun buddyDestinations(pc: Computer, target: BuddyModelTarget) =
        model.buddyDestinations(pc, target)

    override suspend fun switchBuddyHome(
        pc: Computer, target: BuddyModelTarget, destination: BuddyDestination,
        choice: BuddyBusyChoice?, verifyOnly: Boolean
    ) = model.switchBuddyHome(pc, target, destination, choice, verifyOnly)
}
