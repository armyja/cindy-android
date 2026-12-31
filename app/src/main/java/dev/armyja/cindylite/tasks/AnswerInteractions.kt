package dev.armyja.cindylite.tasks

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.armyja.cindylite.auth.SessionVault
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.util.Base64

/** A message can contain multiple independent cards. Never share state across hosts or accounts. */
internal data class AnswerAddress(val task: RecentHistory.Key, val message: String, val ordinal: Int) {
    override fun toString() = "AnswerAddress(redacted)"

    fun matches(history: List<Message>, body: String): Boolean {
        val row = history.singleOrNull { it.id == message && it.role == "assistant" } ?: return false
        val segment = cardSegments(row.text).filter { it.card }.getOrNull(ordinal) ?: return false
        return !segment.open && segment.text == body
    }

    fun token(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        for (s in listOf(task.owner, task.source, task.id, message, ordinal.toString(), text.trim())) {
            digest.update((s.length.toString() + "/").toByteArray())
            digest.update(s.toByteArray())
        }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest.digest())
    }
}

internal class AnswerFields {
    private val writes = mutableStateMapOf<String, Any>()
    val values get() = writes.toMap()

    fun update(field: String, value: Any) {
        if (field.length !in 1..256 || field == "\$width" || (field !in writes && writes.size >= 100)) return
        if (value !is String && value !is Number && value !is Boolean) return
        if (value is String && (value.length > 16000 || value.length + writes.entries.sumOf {
                if (it.key == field) 0 else (it.value as? String)?.length ?: 0
            } > 64000)) return
        writes[field] = value
    }

    fun clear() = writes.clear()
}

/** Input stays in RAM. Only a bounded set of sealed digests of accepted sends survives a restart. */
internal class AnswerInteractions(
    private val scope: CoroutineScope, private val vault: SessionVault,
    private val disk: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)
) {
    private val drafts = LinkedHashMap<AnswerAddress, AnswerFields>(16, .75f, true)
    private var receipts by mutableStateOf(emptySet<String>())
    var ready by mutableStateOf(false)
        private set
    private var generation = 0L

    init {
        scope.launch {
            val epoch = generation
            val tokens = withContext(disk) {
                try { vault.read().orEmpty().lineSequence().filter { it.length == 43 }.take(512).toSet() }
                catch (_: Exception) { emptySet() }
            }
            if (epoch == generation) receipts = tokens
            ready = true
        }
    }

    fun fields(key: AnswerAddress): AnswerFields {
        val fields = drafts.getOrPut(key) { AnswerFields() }
        if (drafts.size > 32) drafts.remove(drafts.keys.first())
        return fields
    }

    fun submitted(token: String) = token in receipts

    fun accept(token: String) {
        if (!ready || token in receipts || token.length != 43) return
        receipts = (receipts + token).toList().takeLast(512).toSet()
        persist(receipts.joinToString("\n"))
    }

    fun clearInputs() {
        drafts.values.forEach { it.clear() }
        drafts.clear()
    }

    fun clear() {
        clearInputs()
        generation++
        receipts = emptySet()
        persist(null)
    }

    private fun persist(value: String?) {
        scope.launch(disk) {
            try { vault.write(value) } catch (_: Exception) { /* Keep the session copy only. */ }
        }
    }
}

/** Bound the number of Compose views instantiated inside one lazy-list item. */
internal fun renderableCard(roots: List<AnswerNode>): Boolean {
    var remaining = 480
    fun visit(nodes: List<AnswerNode>, depth: Int): Boolean {
        if (depth > 16) return false
        for (node in nodes) {
            remaining -= when (node.kind) {
                "select" -> 1 + (node.props.optJSONArray("options")?.length() ?: 0)
                "steps" -> 1 + (node.props.optJSONArray("items")?.length() ?: 100)
                "table", "chart" -> 48
                "repeat" -> 96
                else -> 1
            }
            if (remaining < 0 || node.children.isNotEmpty() && !visit(node.children, depth + 1)) return false
        }
        return true
    }
    return visit(roots, 1)
}

internal fun renderableRepeat(children: List<AnswerNode>, count: Int): Boolean {
    if (count !in 0..48) return false
    var remaining = 96
    fun visit(nodes: List<AnswerNode>): Boolean {
        for (node in nodes) {
            if (node.kind in setOf("repeat", "steps", "table", "chart", "select")) return false
            remaining -= count
            if (remaining < 0 || !visit(node.children)) return false
        }
        return true
    }
    return visit(children)
}
