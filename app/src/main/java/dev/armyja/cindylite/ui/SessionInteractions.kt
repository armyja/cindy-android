package dev.armyja.cindylite.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import dev.armyja.cindylite.QuestionState

/** The visible session owns both the card and its decision. Covered forms retain draft input. */
@Composable
internal fun SessionInteractions(
    state: QuestionState,
    sessionId: String,
    deviceName: String,
    enabled: Boolean,
    allowSetup: Boolean,
    visible: Boolean = true,
    submit: (suspend QuestionState.() -> Boolean) -> Unit
) {
    if (sessionId != state.sessionId) return
    key(state) {
        val approval = state.permission?.takeIf { it.sessionId == sessionId }
        val plan = state.plan?.takeIf { it.sessionId == sessionId }
        val question = state.pending?.takeIf { it.sessionId == sessionId }
        val confirmation = state.confirmation?.takeIf { it.sessionId == sessionId }
        val setup = state.setup?.takeIf { it.sessionId == sessionId }
        // Expiring the front card must uncover the next one even if no dismissal arrives.
        val front = when {
            approval != null -> approval.requestId to approval.expiresAt
            plan != null -> plan.requestId to plan.expiresAt
            question != null -> question.requestId to question.expiresAt
            confirmation != null -> confirmation.requestId to confirmation.expiresAt
            setup != null -> setup.requestId to setup.expiresAt
            else -> null
        }
        if (visible && front != null && !state.submitting) key(front) {
            ExpiryEffect(front.second) { state.invalidate(front.first) }
        }
        if (visible && approval != null) PermissionPrompt(
            approval, deviceName, enabled, state.submitting,
            { request, choice -> submit { decide(request, choice) } }, state.permissionError
        )
        if (plan != null) PlanReviewPrompt(
            plan, deviceName, enabled, state.submitting,
            { request, accept, note -> submit { review(request, accept, note) } },
            state.planError, visible = visible && approval == null
        )
        if (question != null) QuestionPrompt(
            question, enabled, state.submitting,
            { batch, answers -> submit { answer(batch, answers) } },
            state::begin, state.error, visible = visible && approval == null && plan == null
        )
        val showConfirmation = visible && approval == null && plan == null && question == null
        if (confirmation != null) ConfirmationPrompt(
            confirmation, deviceName, enabled, state.submitting,
            { request, decision -> submit { confirm(request, decision) } },
            state.confirmationError, visible = showConfirmation
        )
        if (showConfirmation && confirmation == null) {
            if (setup != null) SetupInfoCard(
                setup, deviceName, enabled && allowSetup, state.submitting,
                { request, decision -> submit { actOnSetup(request, decision) } }, state.setupError
            )
            else if (state.desktopOnly) PermissionDesktopHint(deviceName, state.desktopTitle)
        }
    }
}
