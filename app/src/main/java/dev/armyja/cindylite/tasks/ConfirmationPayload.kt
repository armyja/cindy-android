package dev.armyja.cindylite.tasks

import java.io.IOException

internal class ConfirmationIssue(message: String) : IOException(message)

internal enum class IssueType(val wire: String) {
    BUG("bug"),
    FEATURE("feature")
}

internal data class IssueIdentity(val kind: String, val login: String) {
    override fun toString() = "IssueIdentity(redacted)"
}

internal data class IssueConfirmation(
    val title: String,
    val body: String,
    val type: IssueType,
    val environment: Map<String, String>,
    val submissionIdentity: IssueIdentity,
    val githubUserIdentity: IssueIdentity?,
    val suggestedPublicName: String?
) {
    override fun toString() = "IssueConfirmation(redacted)"
}

internal data class PublishFacts(
    val orgSlug: String,
    val orgName: String?,
    val ghostId: String,
    val name: String,
    val version: String,
    val sizeBytes: Long
) {
    override fun toString() = "PublishFacts(redacted)"
}

internal sealed interface PublishVisibility {
    data object All : PublishVisibility {
        override fun toString() = "PublishVisibility(redacted)"
    }

    data class MatchAny(
        val departmentIds: List<String> = emptyList(),
        val membershipIds: List<String> = emptyList(),
        val emails: List<String> = emptyList(),
        val roles: List<String> = emptyList()
    ) : PublishVisibility {
        override fun toString() = "PublishVisibility(redacted)"
    }
}

internal data class PublishMember(
    val membershipId: String,
    val displayName: String?,
    val email: String?,
    val departmentId: String?,
    val departmentName: String?
) {
    override fun toString() = "PublishMember(redacted)"
}

internal data class PublishUnresolved(val kind: String, val text: String, val reason: String) {
    override fun toString() = "PublishUnresolved(redacted)"
}

internal data class PublishWrite(val expectedVisibilityRevision: String, val explicit: Boolean) {
    override fun toString() = "PublishWrite(redacted)"
}

internal enum class PublishLimit { TOO_MANY, PAYLOAD_TOO_LARGE }

internal sealed interface PublishAudience {
    val canConfirm: Boolean

    data class Locked(val reason: String? = null) : PublishAudience {
        override val canConfirm: Boolean get() = true
        override fun toString() = "PublishAudience(redacted)"
    }

    data class Blocked(val reason: String) : PublishAudience {
        override val canConfirm: Boolean get() = false
        override fun toString() = "PublishAudience(redacted)"
    }

    data class Denied(val reason: String) : PublishAudience {
        override val canConfirm: Boolean get() = false
        override fun toString() = "PublishAudience(redacted)"
    }

    data class Editable(
        val isNew: Boolean,
        val write: PublishWrite?,
        val current: PublishVisibility,
        val initial: PublishVisibility,
        val members: List<PublishMember>,
        val unresolved: List<PublishUnresolved>,
        val selection: PublishVisibility?,
        val limit: PublishLimit?
    ) : PublishAudience {
        override val canConfirm: Boolean
            get() = selection != null && unresolved.isEmpty() && limit == null
        override fun toString() = "PublishAudience(redacted)"
    }
}

internal data class PublishConfirmation(
    val facts: PublishFacts,
    val audience: PublishAudience
) {
    override fun toString() = "PublishConfirmation(redacted)"
}

internal data class PhoneDiagnosticsConfirmation(
    val purpose: String,
    val computerName: String,
    val revision: Long?
) {
    override fun toString() = "PhoneDiagnosticsConfirmation(redacted)"
}

internal data class PendingConfirmation(
    val sessionId: String,
    val requestId: String,
    val kind: String,
    val expiresAt: Long? = null,
    val issue: IssueConfirmation? = null,
    val publish: PublishConfirmation? = null,
    val diagnostics: PhoneDiagnosticsConfirmation? = null,
    internal val origin: Any = Any()
) {
    internal fun shapeValid(): Boolean = when (kind) {
        KIND_ISSUE -> issue != null && publish == null && diagnostics == null
        KIND_PUBLISH -> issue == null && publish != null && diagnostics == null
        KIND_DIAGNOSTICS -> issue == null && publish == null && diagnostics != null
        else -> false
    }

    override fun toString() = "PendingConfirmation(redacted)"

    internal companion object {
        const val KIND_ISSUE = "issue_confirm"
        const val KIND_PUBLISH = "plugin_publish_confirm"
        const val KIND_DIAGNOSTICS = "phone_diagnostics"
    }
}

internal sealed interface ConfirmationDecision {
    data object CancelIssue : ConfirmationDecision {
        override fun toString() = "ConfirmationDecision(redacted)"
    }

    data class ConfirmIssue(
        val title: String,
        val body: String,
        val type: IssueType,
        val identity: IssueIdentity,
        val publicName: String? = null,
        val uiLanguage: String? = null
    ) : ConfirmationDecision {
        override fun toString() = "ConfirmationDecision(redacted)"
    }

    data object CancelPluginPublish : ConfirmationDecision {
        override fun toString() = "ConfirmationDecision(redacted)"
    }

    data class ConfirmPluginPublish(
        val visibilityAudience: PublishVisibility? = null
    ) : ConfirmationDecision {
        override fun toString() = "ConfirmationDecision(redacted)"
    }

    data object DeclinePhoneDiagnostics : ConfirmationDecision {
        override fun toString() = "ConfirmationDecision(redacted)"
    }
}
