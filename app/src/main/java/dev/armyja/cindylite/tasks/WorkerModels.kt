package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.R
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** An open model chooser targets the verified execution session, never its proxy or Lead. */
internal class WorkerModels private constructor(val task: Task, rpc: TaskRpc) {
    private val models = ModelOptions(rpc)
    val favorites = ModelFavorites { rpc.modelFavorites(it, includeFast = true) }
    suspend fun options() = models.list(task)
    suspend fun select(option: ModelOption, effort: String) = models.select(task, option, effort)

    companion object {
        suspend fun open(
            preview: WorkerPreview, leadDevice: String, lead: TaskRpc, target: TaskRpc,
            valid: () -> Boolean
        ): WorkerModels {
            val context = currentCoroutineContext().minusKey(Job)
            val id = preview.target.executionSessionId() ?: throw WorkerIssue(R.string.worker_changed)
            fun guard() {
                if (!valid() || id == preview.leadSessionId) throw WorkerIssue(R.string.worker_changed)
            }
            suspend fun verified(): Task {
                guard()
                val task = WorkerApi(lead).verify(preview.leadSessionId, leadDevice, preview.worker, target).task
                currentCoroutineContext().ensureActive()
                guard()
                if (task.id != id || task.archived) throw WorkerIssue(R.string.worker_changed)
                return task
            }
            val original = verified()
            val scoped = TaskRpc { channel, args ->
                withContext(context) {
                    guard()
                    val write = when (channel) {
                        "maker:get-capabilities", "maker:list-plugin-engines", "maker:provider:list",
                        "maker:model-favorites:get" -> false
                        "maker:model-favorites:apply" -> true
                        "local-db:sessions:get", "maker:get-session-agent-switch-intent",
                        "maker:set-effort", "maker:set-model", "maker:switch-session-agent" -> {
                            if (args.opt(0) != id) throw WorkerIssue(R.string.worker_changed)
                            channel.startsWith("maker:set-") || channel == "maker:switch-session-agent"
                        }
                        else -> throw WorkerIssue(R.string.worker_changed)
                    }
                    if (write) {
                        val current = verified()
                        if (current.model != original.model || current.agent != original.agent ||
                            current.providerId != original.providerId || current.effort != original.effort)
                            throw WorkerIssue(R.string.worker_changed)
                    }
                    currentCoroutineContext().ensureActive()
                    guard()
                    target.invoke(channel, args).also { guard() }
                }
            }
            return WorkerModels(original, scoped)
        }
    }
}
