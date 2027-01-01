package dev.armyja.cindylite.ui

/** Each WebView gets a distinct channel. Disposing it invalidates all later replies. */
internal interface PluginPagePort {
    fun receive(message: String)
    fun close()
}

internal interface PluginPageClient {
    fun connect(send: (String) -> Unit): PluginPagePort
    fun loadFailed()
}

/** Only requests validated against the computer's poll response may become a confirmation. */
internal data class PluginConfirmation(
    val id: String,
    val title: String,
    val body: String,
    val confirmText: String?,
    val cancelText: String?,
    val danger: Boolean,
    val expiresAt: Long
) {
    override fun toString() = "PluginConfirmation(redacted)"
}

internal sealed interface PluginDestination {
    class External(val httpsUrl: String) : PluginDestination
    class Task(val sessionId: String, val intentId: String? = null) : PluginDestination
}
