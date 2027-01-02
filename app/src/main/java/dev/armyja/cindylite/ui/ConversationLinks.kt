package dev.armyja.cindylite.ui

import androidx.compose.runtime.*
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.Page
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.tasks.ComputerFiles
import java.io.IOException

/** Folder names, verdicts and listings stay in this visit. No file data loads before a tap. */
@Composable
internal fun ConversationLinks(vm: LiteModel, content: @Composable () -> Unit) {
    val visit = vm.visit
    val source = vm.folderComputer()
    val task = vm.selected
    val room = vm.page == Page.ROOM && vm.conversations.target?.actor != null
    val paths = if (vm.page == Page.CHAT) {
        val enabled = vm.connected && source != null && !vm.signingOut && !vm.verifyingLink && vm.workerPreview == null
        remember(visit, vm.account, vm.encrypted, source?.id, task?.id, task?.clearedAt, task?.workingDir, vm.sessionRpc, enabled) {
            TaskPaths(task?.workingDir, if (enabled) vm.taskFiles() else null)
        }
    } else null
    val supported = paths?.files != null || room && source != null && !vm.signingOut && !vm.verifyingLink
    var path by remember(visit, source?.id, vm.page, paths, vm.account, vm.encrypted) { mutableStateOf<String?>(null) }
    val open: ((String) -> Unit)? = if (!supported) null else { requested ->
        if (source == null || vm.verifyingLink || vm.visit !== visit || paths?.files?.active() == false) {
            vm.notices.trySend(tr(R.string.lite_source_unavailable))
        } else path = requested
    }
    val letters = remember(vm, visit) {
        val actions: LetterActions = { id, origin -> vm.sessionLetterAction(visit, id, origin) }
        actions
    }
    CompositionLocalProvider(
        LocalTaskJump provides vm::jump, LocalLetterActions provides letters,
        LocalTaskPaths provides paths, LocalOpenFolder provides open, content = content
    )
    val directory = path
    if (source != null && directory != null) {
        key(visit, paths, source.id, directory) {
            suspend fun <T> access(block: suspend (ComputerFiles) -> T): T {
                if (room) return vm.withRoomFiles(visit, source, block)
                return block(paths?.files ?: throw IOException())
            }
            ComputerFolder(source.name, directory, { requested -> access { it.open(requested) } },
                transfer = { file, video -> { sink, progress ->
                    access { it.transfer(file, video, sink, progress) }
                } },
                current = {
                    vm.visit === visit && vm.folderComputer()?.id == source.id &&
                        !vm.signingOut && !vm.verifyingLink && (if (room) vm.page == Page.ROOM else paths?.files?.active() == true)
                }
            ) { path = null }
        }
    }
}
