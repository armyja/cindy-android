package dev.armyja.cindylite.ui

import androidx.compose.runtime.*
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.Page
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr

/** Folder names and listings stay in this visit. No link resolves during rendering. */
@Composable
internal fun ConversationLinks(vm: LiteModel, content: @Composable () -> Unit) {
    val visit = vm.visit
    val source = vm.folderComputer()
    val supported = vm.page == Page.CHAT || vm.page == Page.ROOM && vm.conversations.target?.actor != null
    var path by remember(visit, source?.id, vm.page) { mutableStateOf<String?>(null) }
    val open: ((String) -> Unit)? = if (!supported) null else { requested ->
        if (source == null || vm.verifyingLink || vm.visit !== visit) {
            vm.notices.trySend(tr(R.string.lite_source_unavailable))
        } else path = requested
    }
    val letters = remember(vm, visit) {
        val actions: LetterActions = { id, origin -> vm.sessionLetterAction(visit, id, origin) }
        actions
    }
    CompositionLocalProvider(
        LocalTaskJump provides vm::jump, LocalLetterActions provides letters,
        LocalOpenFolder provides open, content = content
    )
    val directory = path
    if (source != null && directory != null) {
        key(visit, source.id, directory) {
            ComputerFolder(source.name, directory, { vm.openComputerPath(visit, source, it) }) { path = null }
        }
    }
}
