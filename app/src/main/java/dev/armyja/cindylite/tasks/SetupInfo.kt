package dev.armyja.cindylite.tasks

import androidx.annotation.StringRes
import dev.armyja.cindylite.R
import org.json.JSONArray
import org.json.JSONObject

internal enum class SetupAction(@StringRes val label: Int) {
    CONNECT(R.string.setup_info_connect),
    SETTINGS(R.string.setup_info_settings),
    ACCOUNT(R.string.setup_info_account),
    CLIENT(R.string.setup_info_client),
    FORM(R.string.setup_info_form),
    CHOICE(R.string.setup_info_choice),
    OTHER(R.string.setup_info_step)
}

internal enum class SetupPhase(@StringRes val label: Int) {
    DONE(R.string.setup_info_done),
    VERIFYING(R.string.setup_info_verifying),
    WORKING(R.string.setup_info_working),
    WAITING(R.string.setup_info_waiting),
    PENDING(R.string.setup_info_pending),
    FAILED(R.string.setup_info_failed),
    CANCELLED(R.string.setup_info_cancelled),
    READING(R.string.setup_info_reading),
    FINISHING(R.string.setup_info_finishing),
    UNKNOWN(R.string.setup_info_desktop)
}

internal data class SetupStep(val action: SetupAction, val phase: SetupPhase)

internal data class SetupInfo(
    val sessionId: String,
    val requestId: String,
    val kind: String,
    val name: String? = null,
    val steps: List<SetupStep> = emptyList(),
    val phase: SetupPhase? = null,
    val stepNumber: Int? = null,
    val decisions: List<SetupDecision> = emptyList(),
    val expiresAt: Long? = null,
    internal val origin: Any? = null
) {
    val completed get() = steps.count { it.phase == SetupPhase.DONE }
    override fun toString() = "SetupInfo(redacted)"
}

private val plainName = Regex("""[\p{L}][\p{L}\p{M}0-9 ()（）_\-]{0,47}""")
private val codePattern = Regex("""\b[A-Z0-9]{3,6}[- ][A-Z0-9]{3,6}\b""")
private val privateName = Regex(
    """(?i)https?|www|bearer|secret|password|authorization|api[ _-]?key|token|sk[-_]|gh[pousr]_|授权码|验证码|密钥|密码|\d{4}|[a-z\d_\-]{22}"""
)

internal fun setupName(value: String?): String? = value?.trim()?.takeIf {
    plainName.matches(it) && !privateName.containsMatchIn(it) && !codePattern.containsMatchIn(it) &&
        it.split(' ', '-', '_').none { part -> part.length >= 6 && part.all { c -> c in 'A'..'Z' || c.isDigit() } }
}

/** Project only current desktop state. This layer has no submission path or credential fields. */
internal fun setupInfos(sessionId: String, items: JSONArray): List<SetupInfo> {
    if (sessionId.isBlank()) return emptyList()
    val cards = linkedMapOf<String, SetupInfo>()
    val ids = hashSetOf<String>()
    for (i in 0 until items.length()) {
        val item = items.optJSONObject(i) ?: continue
        val request = item.optJSONObject("request") ?: continue
        val id = request.string("requestId")?.takeIf { it.length <= 512 } ?: continue
        if (!ids.add(id)) {
            cards.remove(id)
            continue
        }
        if (item.inactive(sessionId) || request.inactive(sessionId)) continue
        val kind = request.string("kind") ?: continue
        cards[id] = when (kind) {
            "plugin_setup" -> SetupInfo(sessionId, id, kind, setupName(request.optJSONObject("ghost")?.string("name")),
                setupSteps(request.optJSONArray("steps")))
            "input_handoff" -> {
                // In particular, never inspect controls, their values, purpose, origin, QR or deviceCode.
                val phase = when (request.opt("phase")) {
                    "reading" -> SetupPhase.READING
                    "ready" -> SetupPhase.PENDING
                    "working" -> SetupPhase.WORKING
                    "finishing" -> SetupPhase.FINISHING
                    else -> continue
                }
                val step = (request.opt("stepNumber") as? Number)?.let { n ->
                    n.toInt().takeIf { it in 1..999 && it.toDouble() == n.toDouble() }
                }
                SetupInfo(sessionId, id, kind, phase = phase, stepNumber = step)
            }
            else -> continue
        }
    }
    return cards.values.toList()
}

/** Use local titles only. Unknown request payloads may contain a login URL or a secret. */
internal fun desktopRequestTitle(sessionId: String, items: JSONArray, excluded: Set<String>): Int? {
    for (item in items.objects()) {
        val request = item.optJSONObject("request") ?: continue
        val id = request.string("requestId") ?: continue
        if (id in excluded || item.inactive(sessionId) || request.inactive(sessionId)) continue
        return when (request.string("kind")) {
            null, "permission" -> continue
            "ask_user_question", "input_handoff" -> R.string.desktop_input
            "plugin_setup" -> R.string.setup_info_plugin
            "plan_review" -> R.string.plan_review_title
            "issue_confirm" -> R.string.desktop_issue
            "rename_sessions_confirm" -> R.string.desktop_rename
            "ghost_grant_confirm" -> R.string.desktop_grant
            "phone_diagnostics" -> R.string.desktop_diagnostics
            "plugin_publish_confirm" -> R.string.desktop_publish
            else -> R.string.desktop_pending
        }
    }
    return null
}

private fun JSONObject.inactive(sessionId: String): Boolean {
    if (has("sessionId") && opt("sessionId") != sessionId) return true
    if (listOf("terminal", "retainedDraft", "expired", "withdrawn", "resolved", "dismissed")
            .any { !isNull(it) && opt(it) != false }) return true
    val expires = millis("expiresAtMs") ?: millis("expiresAt")
    return string("withdrawalReason") != null || expires != null && expires <= System.currentTimeMillis()
}

private fun setupSteps(raw: JSONArray?): List<SetupStep> {
    if (raw == null || raw.length() !in 1..64) return emptyList()
    val groups = linkedMapOf<Any, MutableList<SetupStep>>()
    for (i in 0 until raw.length()) {
        val step = raw.optJSONObject(i) ?: return emptyList()
        val action = when (step.optJSONObject("action")?.opt("kind")) {
            "oauth_connect" -> SetupAction.CONNECT
            "open_plugin_settings" -> SetupAction.SETTINGS
            "manage_connection" -> SetupAction.ACCOUNT
            "open_client_settings" -> SetupAction.CLIENT
            "inline_form" -> SetupAction.FORM
            else -> SetupAction.OTHER
        }
        val phase = when (step.opt("phase")) {
            "pending" -> SetupPhase.PENDING
            "action_running" -> SetupPhase.WORKING
            "waiting_external" -> SetupPhase.WAITING
            "verifying" -> SetupPhase.VERIFYING
            "satisfied" -> SetupPhase.DONE
            "failed" -> SetupPhase.FAILED
            "cancelled" -> SetupPhase.CANCELLED
            else -> SetupPhase.UNKNOWN
        }
        val choice = step.string("groupId")?.takeIf { it.length <= 128 && step.opt("groupMode") == "any_of" }
        groups.getOrPut(choice ?: i) { mutableListOf() }.add(SetupStep(action, phase))
    }
    // Completing one alternative completes the group, even if the others are still pending.
    val priority = listOf(SetupPhase.DONE, SetupPhase.VERIFYING, SetupPhase.WORKING, SetupPhase.WAITING,
        SetupPhase.PENDING, SetupPhase.FAILED, SetupPhase.CANCELLED)
    return groups.values.map { choices ->
        choices.singleOrNull() ?: SetupStep(SetupAction.CHOICE,
            priority.firstOrNull { p -> choices.any { it.phase == p } } ?: SetupPhase.UNKNOWN)
    }
}
