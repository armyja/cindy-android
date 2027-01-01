package dev.armyja.cindylite.tasks

import org.json.JSONArray
import java.util.concurrent.atomic.AtomicBoolean

/** A creation sheet can query the provider catalog, but it must never read or
 * mutate another teammate by passing that resource to the creation connection. */
internal fun allowedCreationResource(channel: String, args: JSONArray): Boolean {
    val key = when (channel) {
        "maker:remote-resources:get" -> "ref"
        "maker:remote-resources:invoke" -> "resourceRef"
        "maker:remote-resources:list" -> return args.length() == 1 &&
            args.optJSONObject(0)?.opt("collectionId") == "teammates"
        "maker:remote-resources:manifest", "maker:provider:list", "maker:list-available-agents",
        "maker:list-plugin-engines", "maker:model-favorites:get", "maker:model-favorites:apply" -> return true
        else -> return false
    }
    if (args.length() != 1) return false
    val request = args.optJSONObject(0) ?: return false
    if (key == "resourceRef" && request.opt("collectionId") == "bot-groups") return validGroupCreation(request)
    if (key == "resourceRef" && request.opt("collectionId") != "teammates") return false
    val ref = request.optJSONObject(key) ?: return false
    return ref.opt("collectionId") == "teammates" && ref.opt("kind") == "bot" && ref.opt("id") == "create"
}

/** Short-lived, room-scoped remote forms. The values are untrusted server data.
 * Neither caller drafts, portraits nor one-use action IDs are persisted. */
internal class BuddyPage(
    val id: String, val revision: String, val title: String, val panels: List<BuddyPanel>
)

internal class BuddyPanel(
    val id: String, val primitive: String, val title: String, val text: String,
    val action: BuddyAction? = null, val values: Map<String, Any> = emptyMap(),
    val entries: List<BuddyEntry> = emptyList(), val portraits: Map<String, String> = emptyMap(),
    val creationModelChain: String? = null, val query: String = "", val placeholder: String = ""
)

internal class BuddyEntry(val id: String, val title: String, val subtitle: String, val resourceId: String)

internal class BuddyAction(
    val id: String, val label: String, val fields: List<BuddyField>, val disabled: Boolean,
    val destructive: Boolean, val confirmation: BuddyConfirmation? = null
) {
    // A grant belongs to this response only. Multiple panels can reference the same action.
    private val consumed = AtomicBoolean()
    fun consume(): Boolean = consumed.compareAndSet(false, true)
}

internal class BuddyConfirmation(val title: String, val body: String, val confirmLabel: String)

internal class BuddyField(
    val id: String, val label: String, val kind: String, val required: Boolean,
    val options: Map<String, String> = emptyMap()
)

internal class BuddyReceipt(val navigateId: String? = null, val notice: String? = null)
