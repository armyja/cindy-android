package dev.armyja.cindylite.ui

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.*
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.*
import dev.armyja.cindylite.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WorkerModelSheet(vm: LiteModel, preview: WorkerPreview, dismiss: () -> Unit) {
    var access by remember { mutableStateOf<WorkerModels?>(null) }
    var options by remember { mutableStateOf(emptyList<ModelOption>()) }
    var error by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun issue(e: Exception) = when (e) {
        is WorkerIssue -> tr(e.reason)
        is ModelIssue -> e.message
        else -> null
    } ?: tr(R.string.chat_model_incompatible)

    LaunchedEffect(attempt) {
        error = null
        access = null
        options = emptyList()
        try {
            val verified = vm.workerModels(preview)
            val loaded = verified.options()
            currentCoroutineContext().ensureActive()
            if (loaded.isEmpty()) error = tr(R.string.chat_model_empty)
            else {
                access = verified
                options = loaded
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = issue(e)
        }
    }
    LiteModalBottomSheet(onDismissRequest = { if (!saving) dismiss() },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true, confirmValueChange = { !saving }),
        containerColor = MaterialTheme.colorScheme.surface) {
        val opened = access
        val active = preview.connected && !preview.suspended && preview.issue == null && vm.workerInputReady
        UnifiedModelPicker(options, opened?.task?.effort, saving || vm.workerInputBusy || !active,
            opened?.favorites, task = opened?.task, connected = active, error = error, info = workerDisplayName(preview.worker),
            retry = { attempt++ }, onConfirm = { option, effort ->
                if (opened != null && active && !saving) {
                    saving = true
                    scope.launch {
                        try {
                            val updated = opened.select(option, effort)
                            currentCoroutineContext().ensureActive()
                            if (updated.deferred) vm.notices.trySend(tr(R.string.lite_model_deferred))
                            vm.refreshWorker()
                            dismiss()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            error = issue(e)
                        } finally {
                            saving = false
                        }
                    }
                }
            })
    }
}
