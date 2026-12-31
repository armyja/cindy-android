package dev.armyja.cindylite.auth

import org.json.JSONObject

/** Metadata displayed by the account picker. No token or raw server response reaches the UI. */
internal data class AccountChoice(val id: String, val label: String) {
    override fun toString() = "AccountChoice(redacted)"
}

/**
 * The outer vault seals this whole record in one atomic write using the existing installation key.
 * An older install initially contains just its refresh token. Migrate after a verified refresh.
 */
internal class AccountVault(private val sealed: SessionVault) : SessionVault {
    override val deviceId get() = sealed.deviceId
    private val prefix = "lite-accounts-v1\n"
    private class State(val active: String?, val entries: JSONObject, val legacy: String? = null)

    private fun load(): State {
        val raw = sealed.read() ?: return State(null, JSONObject())
        if (!raw.startsWith(prefix)) return State(null, JSONObject(), raw)
        val root = JSONObject(raw.removePrefix(prefix))
        val active = root.opt("active") as? String
        val entries = root.getJSONObject("accounts")
        if (active != null && !entries.has(active)) throw AuthException("STORAGE")
        return State(active, entries)
    }

    private fun store(active: String?, entries: JSONObject) {
        sealed.write(if (entries.length() == 0) null else prefix + JSONObject()
            .put("active", active ?: JSONObject.NULL).put("accounts", entries).toString())
    }

    override fun read(): String? = load().let { state ->
        state.legacy ?: state.active?.let { state.entries.getJSONObject(it).requiredText("refresh") }
    }

    override fun write(refreshToken: String?) {
        // New refresh tokens always arrive with a verified membership via save().
        require(refreshToken == null)
        val state = load()
        state.active?.let { state.entries.remove(it) }
        store(null, state.entries)
    }

    fun save(id: String, label: String, refresh: String) {
        val entries = load().entries
        entries.put(id, JSONObject().put("label", label).put("refresh", refresh))
        store(id, entries)
    }

    fun activeId(): String? = load().active
    fun accounts(): List<AccountChoice> {
        val entries = load().entries
        return entries.keys().asSequence().map { id ->
            AccountChoice(id, entries.getJSONObject(id).requiredText("label"))
        }.sortedBy { it.label }.toList()
    }

    fun pause() {
        val state = load()
        if (state.legacy != null) throw AuthException("STORAGE")
        store(null, state.entries)
    }

    fun inactiveToken(id: String): String {
        val state = load()
        if (state.active != null) throw AuthException("ACCOUNT_SELECTION")
        return state.entries.optJSONObject(id)?.requiredText("refresh") ?: throw AuthException("ACCOUNT_SELECTION")
    }

    fun forget(id: String) {
        val state = load()
        if (state.active == id || state.legacy != null) throw AuthException("ACCOUNT_SELECTION")
        state.entries.remove(id)
        store(state.active, state.entries)
    }
}
