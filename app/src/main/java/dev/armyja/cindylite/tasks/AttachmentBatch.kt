package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.trCount
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException

internal class InvalidAttachment(val reason: String) : IOException(reason)

internal data class AttachmentBatch<T>(
    val accepted: List<T>,
    val error: String? = null
)

internal fun attachmentOversizeMessage(limit: Int): String {
    if (limit <= 0) return tr(R.string.wb_attachment_limit)
    val size = when {
        limit % 1048576 == 0 -> (limit / 1048576).toString() + " MiB"
        limit >= 1024 -> (limit / 1024).toString() + " KiB"
        else -> trCount(R.plurals.wb_bytes, limit)
    }
    return tr(R.string.wb_file_too_large, size)
}

internal fun attachmentPickCount(remainingSlots: Int): Int =
    remainingSlots.coerceIn(0, TaskAttachment.MAX_COUNT)

private class AttachmentBudget(
    val slots: Int,
    var bytes: Int,
    private val tooMany: String,
    private val oversize: (Int) -> String
) {
    val accepted = mutableListOf<TaskAttachment>()
    val errors = mutableListOf<String>()

    fun exhausted(): Boolean = when {
        slots <= 0 -> { errors.add(tooMany); true }
        bytes <= 0 -> { errors.add(oversize(0)); true }
        else -> false
    }

    fun tryAdd(file: TaskAttachment): Boolean {
        if (accepted.size >= slots) {
            errors.add(tooMany)
            return false
        }
        validateAttachmentFile(file)?.let {
            errors.add(it)
            return true
        }
        if (file.bytes.size > bytes) {
            errors.add(oversize(bytes))
            return true
        }
        accepted.add(file)
        bytes -= file.bytes.size
        return true
    }

    fun result(extraError: String? = null): AttachmentBatch<TaskAttachment> {
        extraError?.let { errors.addAll(it.split('\n')) }
        return AttachmentBatch(accepted, errors.filter(String::isNotBlank).distinct().joinToString("\n").ifEmpty { null })
    }
}

/**
 * Validates and fits incoming attachments against explicit slot and byte budgets in order.
 * Preserves valid smaller entries when another entry fails or exceeds the remaining quota.
 */
internal fun fitAttachmentBatch(
    incoming: List<TaskAttachment>,
    remainingSlots: Int,
    remainingBytes: Int,
    tooManyMessage: String = tr(R.string.lite_too_many_files),
    oversizeMessage: (Int) -> String = ::attachmentOversizeMessage,
    priorError: String? = null
): AttachmentBatch<TaskAttachment> {
    if (incoming.isEmpty()) return AttachmentBatch(emptyList(), priorError)
    val budget = AttachmentBudget(
        remainingSlots.coerceAtLeast(0),
        remainingBytes.coerceIn(0, TaskAttachment.MAX_BYTES),
        tooManyMessage,
        oversizeMessage
    )
    if (!budget.exhausted()) {
        for (file in incoming) if (!budget.tryAdd(file)) break
    }
    return budget.result(priorError)
}

internal fun fitAttachmentBatch(
    existing: List<TaskAttachment>,
    incoming: List<TaskAttachment>,
    tooManyMessage: String = tr(R.string.lite_too_many_files),
    oversizeMessage: (Int) -> String = ::attachmentOversizeMessage
): AttachmentBatch<TaskAttachment> = fitAttachmentBatch(
    incoming = incoming,
    remainingSlots = TaskAttachment.MAX_COUNT - existing.size,
    remainingBytes = (TaskAttachment.MAX_BYTES - existing.sumOf { it.bytes.size.toLong() })
        .coerceIn(0L, TaskAttachment.MAX_BYTES.toLong()).toInt(),
    tooManyMessage = tooManyMessage,
    oversizeMessage = oversizeMessage
)

/**
 * Deduplicates keys in selection order, enforces slot and cumulative byte budgets while reading,
 * keeps valid items on partial failures, and always rethrows coroutine cancellation.
 */
internal suspend fun <K> collectAttachmentBatch(
    keys: List<K>,
    remainingSlots: Int,
    remainingBytes: Int,
    tooManyMessage: String = tr(R.string.lite_too_many_files),
    oversizeMessage: (Int) -> String = ::attachmentOversizeMessage,
    readFailedMessage: String = tr(R.string.wb_file_read_failed),
    read: suspend (key: K, limit: Int) -> TaskAttachment
): AttachmentBatch<TaskAttachment> {
    val unique = keys.distinct()
    if (unique.isEmpty()) return AttachmentBatch(emptyList())
    val budget = AttachmentBudget(
        remainingSlots.coerceAtLeast(0),
        remainingBytes.coerceIn(0, TaskAttachment.MAX_BYTES),
        tooManyMessage,
        oversizeMessage
    )
    if (budget.exhausted()) return budget.result()
    val candidates = if (unique.size > budget.slots) {
        budget.errors.add(tooManyMessage)
        unique.take(budget.slots)
    } else unique
    for (key in candidates) {
        currentCoroutineContext().ensureActive()
        if (budget.bytes <= 0) {
            budget.errors.add(oversizeMessage(0))
            break
        }
        val file = try {
            read(key, budget.bytes)
        } catch (e: CancellationException) {
            throw e
        } catch (e: InvalidAttachment) {
            budget.errors.add(e.reason)
            continue
        } catch (_: Exception) {
            budget.errors.add(readFailedMessage)
            continue
        }
        if (!budget.tryAdd(file)) break
    }
    return budget.result()
}
