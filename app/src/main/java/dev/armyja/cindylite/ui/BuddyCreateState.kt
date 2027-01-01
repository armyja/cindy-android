package dev.armyja.cindylite.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.armyja.cindylite.im.CompanionActor
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.tasks.Buddy
import dev.armyja.cindylite.tasks.BuddyAction
import dev.armyja.cindylite.tasks.BuddyField
import dev.armyja.cindylite.tasks.BuddyPage
import dev.armyja.cindylite.tasks.BuddyPageIssue
import dev.armyja.cindylite.tasks.BuddyPanel
import dev.armyja.cindylite.tasks.BuddyReceipt
import dev.armyja.cindylite.tasks.availableDesktops
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.util.Locale
import java.util.UUID

internal const val BUDDY_CREATE_NAME_MAX = 200
internal const val BUDDY_CREATE_AVATAR_MAX = 55_000
internal const val BUDDY_CREATE_MODEL_CHAIN_MAX = 4_000
private val buddyCreateRequestIdPattern = Regex("[A-Za-z0-9_-]{16,80}")
private val buddyCreateTargetPattern = Regex("[A-Za-z0-9_-]{1,128}")
private val buddyCreateFieldKinds = setOf("text", "multiline", "toggle", "select")

internal enum class BuddyCreateProblem {
    NO_HOST,
    LOAD_FAILED,
    UNSUPPORTED,
    OFFLINE,
    NAME_REQUIRED,
    NAME_TOO_LONG,
    NAME_TAKEN,
    AVATAR_REQUIRED,
    AVATAR_INVALID,
    MODEL_MISSING,
    FIELD_REQUIRED,
    INVALID_PARAMS,
    CHANGED,
    UNCONFIRMED
}

internal data class BuddyCreateFieldValues(
    val name: String = "",
    val avatar: String = "",
    val extraText: Map<String, String> = emptyMap(),
    val extraToggle: Map<String, Boolean> = emptyMap(),
    val followsDefault: Boolean = true,
    val modelChain: String = "[]"
)

internal data class BuddyCreateForm(
    val page: BuddyPage,
    val panel: BuddyPanel,
    val action: BuddyAction,
    val nameField: BuddyField,
    val avatarField: BuddyField,
    val extraFields: List<BuddyField>
)

internal data class PendingBuddyCreate(
    val requestId: String,
    val input: Map<String, Any>
)

internal data class BuddyCreateSuccess(
    val navigateId: String,
    val notice: String?
)

internal data class BuddyCreateState(
    val discovering: Boolean = false,
    val loading: Boolean = false,
    val compatibleHosts: List<Computer> = emptyList(),
    val selectedHost: Computer? = null,
    val page: BuddyPage? = null,
    val form: BuddyCreateForm? = null,
    val existingNames: Set<String> = emptySet(),
    val values: BuddyCreateFieldValues = BuddyCreateFieldValues(),
    val portraitChanged: Boolean = false,
    val busy: Boolean = false,
    val frozen: Boolean = false,
    val nameTaken: Boolean = false,
    val issue: BuddyCreateProblem? = null,
    val pending: PendingBuddyCreate? = null,
    val success: BuddyCreateSuccess? = null,
    val opening: Boolean = false,
    val openFailed: Boolean = false
)

internal data class BuddyCreateFailure(
    val problem: BuddyCreateProblem,
    val clearPending: Boolean,
    val freeze: Boolean,
    val nameTaken: Boolean = false
)

internal data class BuddyCreateLoaded(
    val page: BuddyPage,
    val existingNames: List<String>
)

internal interface BuddyCreateGateway {
    suspend fun discover(candidates: List<Computer>): List<Computer>
    suspend fun load(pc: Computer): BuddyCreateLoaded
    suspend fun apply(pc: Computer, page: BuddyPage, panel: BuddyPanel, input: Map<String, Any>): BuddyReceipt
}

internal sealed interface BuddyCreatedMatch {
    data class Cloud(val actor: CompanionActor) : BuddyCreatedMatch
    data class Local(val computer: Computer, val buddy: Buddy) : BuddyCreatedMatch
}

internal fun normalizedBuddyName(value: String): String =
    Normalizer.normalize(value, Normalizer.Form.NFKC).trim().lowercase(Locale.ROOT)

internal fun buddyNameKeys(names: Iterable<String>): Set<String> =
    names.map(::normalizedBuddyName).filter { it.isNotEmpty() }.toSet()

internal fun buddyCreationCandidateHosts(
    computers: List<Computer>,
    preferredId: String? = null
): List<Computer> = computers.availableDesktops()
    .filter { !it.id.startsWith("share:") && !it.id.startsWith("[") }
    .distinctBy { it.id }
    .sortedByDescending { it.id == preferredId }

/** Return the protocol create panel only when it exposes the expected, enabled form. */
internal fun buddyCreateForm(page: BuddyPage): BuddyCreateForm? {
    val panel = page.panels.singleOrNull { it.id == "create" } ?: return null
    val action = panel.action ?: return null
    if (action.disabled || action.fields.isEmpty() || action.fields.any { it.kind !in buddyCreateFieldKinds }) return null
    val byId = action.fields.associateBy { it.id }
    if (byId.size != action.fields.size) return null
    val name = byId["name"] ?: return null
    if (name.kind !in setOf("text", "multiline")) return null
    val avatar = byId["avatarImageBase64"] ?: return null
    if (avatar.kind !in setOf("text", "multiline")) return null
    return BuddyCreateForm(
        page = page,
        panel = panel,
        action = action,
        nameField = name,
        avatarField = avatar,
        extraFields = action.fields.filter { it.id != "name" && it.id != "avatarImageBase64" }
    )
}

internal fun initialBuddyCreateValues(form: BuddyCreateForm): BuddyCreateFieldValues {
    val text = linkedMapOf<String, String>()
    val toggle = linkedMapOf<String, Boolean>()
    for (field in form.extraFields) {
        when (field.kind) {
            "toggle" -> toggle[field.id] = form.panel.values[field.id] as? Boolean ?: false
            else -> text[field.id] = form.panel.values[field.id] as? String ?: ""
        }
    }
    return BuddyCreateFieldValues(
        extraText = text,
        extraToggle = toggle,
        followsDefault = true,
        modelChain = form.panel.creationModelChain?.takeIf { it.isNotBlank() } ?: "[]"
    )
}

internal fun buddyCreateRequestIdValid(value: String): Boolean = buddyCreateRequestIdPattern.matches(value)

internal fun buddyCreateTargetIdValid(value: String?): Boolean =
    value != null && value != "create" && buddyCreateTargetPattern.matches(value)

internal fun buildBuddyCreateInput(
    form: BuddyCreateForm,
    values: BuddyCreateFieldValues,
    requestId: String
): Map<String, Any> {
    val input = linkedMapOf<String, Any>()
    for (field in form.action.fields) {
        when (field.id) {
            form.nameField.id -> input[field.id] = values.name.trim()
            form.avatarField.id -> input[field.id] = values.avatar
            else -> when (field.kind) {
                "toggle" -> input[field.id] = values.extraToggle[field.id]
                    ?: (form.panel.values[field.id] as? Boolean) ?: false
                "select" -> {
                    val value = values.extraText[field.id]
                        ?: (form.panel.values[field.id] as? String) ?: ""
                    if (value.isNotBlank() || field.required) input[field.id] = value
                }
                "text", "multiline" -> input[field.id] = values.extraText[field.id]
                    ?: (form.panel.values[field.id] as? String) ?: ""
            }
        }
    }
    if (form.panel.creationModelChain != null && !values.followsDefault) {
        input["modelChain"] = values.modelChain
    }
    input["requestId"] = requestId
    return input
}

internal fun validateBuddyCreateValues(
    form: BuddyCreateForm,
    values: BuddyCreateFieldValues,
    existingNames: Set<String>,
    chainValidator: (String, Boolean) -> Boolean
): BuddyCreateProblem? {
    val name = values.name.trim()
    if (name.isEmpty()) return BuddyCreateProblem.NAME_REQUIRED
    if (name.length > BUDDY_CREATE_NAME_MAX) return BuddyCreateProblem.NAME_TOO_LONG
    if (normalizedBuddyName(name) in existingNames) return BuddyCreateProblem.NAME_TAKEN
    if (values.avatar.isBlank()) return BuddyCreateProblem.AVATAR_REQUIRED
    if (values.avatar.length > BUDDY_CREATE_AVATAR_MAX) return BuddyCreateProblem.AVATAR_INVALID
    for (field in form.extraFields) {
        when (field.kind) {
            "toggle" -> Unit
            "select" -> {
                val value = values.extraText[field.id]
                    ?: (form.panel.values[field.id] as? String) ?: ""
                if (field.required && value.isBlank()) return BuddyCreateProblem.FIELD_REQUIRED
                if (value.isNotBlank() && field.options.isNotEmpty() && value !in field.options)
                    return BuddyCreateProblem.INVALID_PARAMS
            }
            "text", "multiline" -> {
                val value = values.extraText[field.id]
                    ?: (form.panel.values[field.id] as? String) ?: ""
                if (field.required && value.trim().isEmpty()) return BuddyCreateProblem.FIELD_REQUIRED
                if (value.length > 65_536) return BuddyCreateProblem.INVALID_PARAMS
            }
        }
    }
    val defaultChain = form.panel.creationModelChain
    if (defaultChain != null) {
        val chain = if (values.followsDefault) defaultChain else values.modelChain
        if (chain.isBlank() || chain.length > BUDDY_CREATE_MODEL_CHAIN_MAX ||
            !chainValidator(chain, true)
        ) return BuddyCreateProblem.MODEL_MISSING
    }
    return null
}

internal fun classifyBuddyCreateSubmitCode(code: String?): BuddyCreateFailure {
    val normalized = code?.trim()?.uppercase(Locale.ROOT)
    return when (normalized) {
        "ALREADY_EXISTS" -> BuddyCreateFailure(
            BuddyCreateProblem.NAME_TAKEN, clearPending = true, freeze = false, nameTaken = true
        )
        "INVALID_PARAMS" -> BuddyCreateFailure(
            BuddyCreateProblem.INVALID_PARAMS, clearPending = true, freeze = false
        )
        "PRECONDITION_FAILED" -> BuddyCreateFailure(
            BuddyCreateProblem.CHANGED, clearPending = true, freeze = false
        )
        "UNSUPPORTED" -> BuddyCreateFailure(
            BuddyCreateProblem.UNSUPPORTED, clearPending = true, freeze = false
        )
        "OFFLINE" -> BuddyCreateFailure(
            BuddyCreateProblem.OFFLINE, clearPending = false, freeze = false
        )
        "UNCONFIRMED" -> BuddyCreateFailure(
            BuddyCreateProblem.UNCONFIRMED, clearPending = false, freeze = true
        )
        else -> BuddyCreateFailure(
            BuddyCreateProblem.UNCONFIRMED, clearPending = false, freeze = true
        )
    }
}

internal fun classifyBuddyCreateReadCode(code: String?): BuddyCreateProblem =
    when (code?.trim()?.uppercase(Locale.ROOT)) {
        "UNSUPPORTED", "CHANNEL_NOT_ALLOWED", "VERSION_MISMATCH",
        "ACTION_NOT_FOUND", "COLLECTION_NOT_FOUND" -> BuddyCreateProblem.UNSUPPORTED
        "OFFLINE", "DEVICE_OFFLINE", "NOT_CONNECTED", "LINK_NOT_OPEN", "TIMEOUT", "RELAY_UNAVAILABLE" ->
            BuddyCreateProblem.OFFLINE
        else -> BuddyCreateProblem.LOAD_FAILED
    }

internal fun classifyBuddyCreateSubmitError(error: Throwable): BuddyCreateFailure =
    classifyBuddyCreateSubmitCode((error as? BuddyPageIssue)?.code)

internal fun classifyBuddyCreateReadError(error: Throwable): BuddyCreateProblem =
    classifyBuddyCreateReadCode((error as? BuddyPageIssue)?.code)

/** Discovery runs on demand only. Preserve the user's preferred order even when
 * a later peer responds sooner, and never let one unreachable host cancel the rest. */
internal suspend fun probeBuddyHosts(
    candidates: List<Computer>, probe: suspend (Computer) -> Boolean
): List<Computer> = coroutineScope {
    val slots = Semaphore(3)
    candidates.map { pc ->
        async {
            slots.withPermit {
                try {
                    withTimeoutOrNull(8_000L) { if (probe(pc)) pc else null }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    null
                }
            }
        }
    }.awaitAll().filterNotNull()
}

internal fun supportsBuddyCreateManifest(raw: Any?): Boolean {
    val obj = raw as? JSONObject ?: return false
    if (obj.optInt("protocolVersion", 1) != 1) return false
    val collections = obj.optJSONArray("collections") ?: return false
    for (index in 0 until collections.length()) {
        val collection = collections.optJSONObject(index) ?: continue
        if ((collection.opt("id") as? String) != "teammates" ||
            (collection.opt("resourceKind") as? String) != "bot") continue
        val actions = collection.optJSONArray("actions") ?: continue
        for (actionIndex in 0 until actions.length()) {
            if ((actions.optJSONObject(actionIndex)?.opt("id") as? String) == "open-create") return true
        }
    }
    return false
}

internal fun buddyCreateManifestArgs(locale: String): JSONArray = JSONArray().put(
    JSONObject().put("client", JSONObject()
        .put("protocolVersion", 1)
        .put("locale", locale)
        .put("primitives", JSONArray(listOf("status", "session-link", "session-controls"))))
)

/** Exact host + externalId match first, then the matching local roster row on that host. */
internal fun findCreatedBuddyMatch(
    navigateId: String,
    hostDeviceId: String,
    actors: List<CompanionActor>,
    local: Map<Computer, List<Buddy>>
): BuddyCreatedMatch? {
    if (navigateId.isBlank() || hostDeviceId.isBlank()) return null
    val cloud = actors.filter { it.externalId == navigateId && it.homeDeviceId == hostDeviceId }
    if (cloud.size == 1) return BuddyCreatedMatch.Cloud(cloud.single())
    if (cloud.size > 1) return null
    val host = local.keys.singleOrNull { it.id == hostDeviceId } ?: return null
    val matches = local[host].orEmpty().filter {
        it.id == navigateId && !it.sessionId.isNullOrBlank()
    }
    val buddy = matches.singleOrNull() ?: return null
    return BuddyCreatedMatch.Local(host, buddy)
}

internal class BuddyCreateController(
    private val gateway: BuddyCreateGateway,
    private val chainValidator: (String, Boolean) -> Boolean,
    private val newRequestId: () -> String = { UUID.randomUUID().toString() }
) {
    var state by mutableStateOf(BuddyCreateState())
        private set

    private var loadGeneration = 0L

    fun isDirty(): Boolean {
        val current = state
        if (current.success != null || current.form == null) return false
        val initial = initialBuddyCreateValues(current.form)
        return current.values.name.trim().isNotEmpty() ||
            current.portraitChanged ||
            current.values.followsDefault != true ||
            current.values.extraText != initial.extraText ||
            current.values.extraToggle != initial.extraToggle
    }

    fun validationProblem(): BuddyCreateProblem? {
        val current = state
        if (current.busy || current.loading || current.discovering || current.success != null) return null
        if (current.nameTaken) return BuddyCreateProblem.NAME_TAKEN
        val form = current.form ?: return null
        return validateBuddyCreateValues(
            form, current.values, current.existingNames, chainValidator
        )
    }

    private suspend fun loadHost(pc: Computer, reset: Boolean) {
        val generation = ++loadGeneration
        val previous = state
        val base = if (reset) BuddyCreateState(
            compatibleHosts = previous.compatibleHosts,
            selectedHost = pc,
            loading = true
        ) else previous.copy(
            selectedHost = pc,
            loading = true,
            issue = null,
            nameTaken = false,
            openFailed = false
        )
        state = base
        try {
            val loaded = gateway.load(pc)
            if (generation != loadGeneration || state.selectedHost?.id != pc.id) return
            val form = buddyCreateForm(loaded.page)
            val names = buddyNameKeys(loaded.existingNames)
            if (form == null) {
                state = state.copy(
                    loading = false,
                    page = loaded.page,
                    form = null,
                    existingNames = names,
                    issue = BuddyCreateProblem.UNSUPPORTED
                )
                return
            }
            val values = when {
                reset || state.form == null -> initialBuddyCreateValues(form)
                state.values.followsDefault && form.panel.creationModelChain != null ->
                    state.values.copy(
                        modelChain = form.panel.creationModelChain.takeIf { it.isNotBlank() } ?: "[]"
                    )
                else -> state.values
            }
            state = state.copy(
                loading = false,
                page = loaded.page,
                form = form,
                existingNames = names,
                values = values,
                issue = null
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (generation != loadGeneration || state.selectedHost?.id != pc.id) return
            val problem = classifyBuddyCreateReadError(e)
            state = state.copy(
                loading = false,
                issue = problem,
                form = if (state.form == null) null else state.form
            )
        }
    }

    suspend fun start(candidates: List<Computer>) {
        if (state.discovering || state.busy) return
        val generation = ++loadGeneration
        state = BuddyCreateState(discovering = true)
        try {
            val hosts = gateway.discover(candidates)
            if (generation != loadGeneration) return
            if (hosts.isEmpty()) {
                state = state.copy(discovering = false, issue = BuddyCreateProblem.NO_HOST)
                return
            }
            state = state.copy(discovering = false, compatibleHosts = hosts)
            loadHost(hosts.first(), reset = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (generation != loadGeneration) return
            state = state.copy(discovering = false, issue = BuddyCreateProblem.LOAD_FAILED)
        }
    }

    suspend fun reload() {
        val pc = state.selectedHost ?: return
        if (state.busy) return
        loadHost(pc, reset = false)
    }

    suspend fun switchDevice(pc: Computer, discard: Boolean): Boolean {
        if (state.busy || state.discovering || state.loading || state.frozen || state.success != null) return false
        if (state.compatibleHosts.none { it.id == pc.id }) return false
        if (pc.id == state.selectedHost?.id) return true
        if (isDirty() && !discard) return false
        state = BuddyCreateState(compatibleHosts = state.compatibleHosts, selectedHost = pc)
        loadHost(pc, reset = true)
        return true
    }

    fun updateName(value: String) {
        edit { it.copy(name = value) }
    }

    fun updateAvatar(value: String) {
        val current = state
        if (current.busy || current.frozen || current.success != null) return
        if (current.values.avatar == value) return
        state = current.copy(
            values = current.values.copy(avatar = value),
            portraitChanged = true,
            pending = null,
            frozen = false,
            nameTaken = false,
            issue = null
        )
    }

    fun setInitialPortrait(hostId: String?, value: String) {
        val current = state
        if (hostId == null || current.selectedHost?.id != hostId || current.busy || current.frozen ||
            current.success != null || current.portraitChanged || current.values.avatar.isNotBlank() ||
            value.isBlank() || value.length > BUDDY_CREATE_AVATAR_MAX
        ) return
        state = current.copy(values = current.values.copy(avatar = value))
    }

    fun updateExtraText(id: String, value: String) {
        edit { it.copy(extraText = it.extraText + (id to value)) }
    }

    fun updateExtraToggle(id: String, value: Boolean) {
        edit { it.copy(extraToggle = it.extraToggle + (id to value)) }
    }

    fun updateModelChain(followsDefault: Boolean, modelChain: String) {
        edit { it.copy(followsDefault = followsDefault, modelChain = modelChain) }
    }

    private fun edit(transform: (BuddyCreateFieldValues) -> BuddyCreateFieldValues) {
        val current = state
        if (current.busy || current.frozen || current.success != null) return
        val next = transform(current.values)
        if (next == current.values) return
        // A changed request is a new immutable operation; never reuse an old idempotency key.
        state = current.copy(
            values = next,
            pending = null,
            frozen = false,
            nameTaken = false,
            issue = null
        )
    }

    suspend fun submit() {
        val current = state
        if (current.busy || current.discovering || current.loading || current.success != null) return
        val host = current.selectedHost ?: return
        if (current.frozen && current.pending == null) return
        val existingPending = current.pending
        if (existingPending == null) {
            val form = current.form ?: return
            val problem = validationProblem()
            if (problem != null) {
                state = current.copy(issue = problem)
                return
            }
            val rawId = newRequestId()
            val requestId = if (buddyCreateRequestIdValid(rawId)) rawId else UUID.randomUUID().toString()
            val input = buildBuddyCreateInput(form, current.values, requestId)
            state = current.copy(
                busy = true,
                issue = null,
                pending = PendingBuddyCreate(requestId, input),
                nameTaken = false,
                openFailed = false
            )
        } else {
            state = current.copy(busy = true, issue = null, openFailed = false)
        }
        val request = state.pending ?: return
        var applying = false
        try {
            val loaded = gateway.load(host)
            if (state.selectedHost?.id != host.id || state.success != null) return
            val freshForm = buddyCreateForm(loaded.page)
            val names = buddyNameKeys(loaded.existingNames)
            if (freshForm == null) {
                val retryPending = existingPending != null
                state = state.copy(
                    busy = false,
                    page = loaded.page,
                    form = null,
                    existingNames = names,
                    pending = if (retryPending) request else null,
                    frozen = state.frozen,
                    issue = BuddyCreateProblem.UNSUPPORTED
                )
                return
            }
            if (existingPending == null && normalizedBuddyName(request.input["name"] as? String ?: "") in names) {
                state = state.copy(
                    busy = false,
                    page = loaded.page,
                    form = freshForm,
                    existingNames = names,
                    pending = null,
                    frozen = false,
                    nameTaken = true,
                    issue = BuddyCreateProblem.NAME_TAKEN
                )
                return
            }
            state = state.copy(page = loaded.page, form = freshForm, existingNames = names)
            applying = true
            val receipt = gateway.apply(host, loaded.page, freshForm.panel, request.input)
            val navigateId = receipt.navigateId
            if (!buddyCreateTargetIdValid(navigateId)) {
                applying = false
                val failure = BuddyCreateFailure(
                    BuddyCreateProblem.UNCONFIRMED, clearPending = false, freeze = true
                )
                applySubmitFailure(failure)
                return
            }
            state = state.copy(
                busy = false,
                pending = null,
                frozen = false,
                issue = null,
                success = BuddyCreateSuccess(navigateId!!, receipt.notice?.takeIf { it.isNotBlank() }),
                opening = false,
                openFailed = false
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (applying) {
                applySubmitFailure(classifyBuddyCreateSubmitError(e))
            } else {
                val retryPending = existingPending != null
                state = state.copy(
                    busy = false,
                    pending = if (retryPending) request else null,
                    issue = classifyBuddyCreateReadError(e)
                )
            }
        }
    }

    private fun applySubmitFailure(failure: BuddyCreateFailure) {
        state = state.copy(
            busy = false,
            pending = if (failure.clearPending) null else state.pending,
            frozen = failure.freeze,
            nameTaken = failure.nameTaken,
            issue = failure.problem
        )
    }

    fun markOpening() {
        if (state.success != null) state = state.copy(opening = true, openFailed = false)
    }

    fun markOpenFailed() {
        if (state.success != null) state = state.copy(opening = false, openFailed = true)
    }

    fun clearOpenFailed() {
        if (state.success != null) state = state.copy(openFailed = false)
    }

    fun closeSuccess() {
        state = state.copy(success = null, opening = false, openFailed = false)
    }
}
