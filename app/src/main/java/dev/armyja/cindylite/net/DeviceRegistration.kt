package dev.armyja.cindylite.net

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.io.IOException

/**
 * Desktops admit official AgentNet peers using the Device Link membership list.
 * Caller holds the identity mutex and supplies the encrypted, owner/device-bound record.
 * Only a hello is permitted here. Never select a desktop, attest legacy mode or rejoin.
 */
internal class DeviceRegistration(
    private val http: OkHttpClient,
    private val base: String = DEVICE_LINK_BASE,
    private val now: () -> Long = System::nanoTime
) {
    private var deferredSlot: String? = null
    private var deferredAt = 0L
    enum class Status { NOT_CHECKED, SAVED, CHECKING, REGISTERING, CONFIRMED, DEFERRED, REMOVED, PENDING }
    @Volatile var status = Status.NOT_CHECKED
        private set

    suspend fun ensure(
        record: JSONObject, slot: String, self: String, name: String,
        access: suspend (Boolean) -> String?, guard: () -> Unit, save: (JSONObject) -> Unit
    ) {
        if (record.opt(LISTED) == true) {
            status = Status.SAVED
            return
        }
        val migrating = record.has("certificate")
        if (migrating && deferredSlot == slot && now() - deferredAt in 0L until 60_000_000_000L) return
        var checkingOldListing = migrating
        suspend fun token(force: Boolean): String {
            currentCoroutineContext().ensureActive()
            guard()
            val result = access(force) ?: throw LoginRequired()
            currentCoroutineContext().ensureActive()
            guard()
            return result
        }
        val directory = Directory(http, ::token, base)
        status = Status.CHECKING
        val verified = try {
            withTimeoutOrNull(12_000L) {
                if (migrating && directory.listsDevice(self)) return@withTimeoutOrNull true
                checkingOldListing = false
                status = Status.REGISTERING
                for (refresh in listOf(false, true)) {
                    val link = DeviceLink(http, self, peer = "", name, "$base/ws")
                    try {
                        val bearer = token(refresh)
                        try {
                            link.greet(bearer)
                        } catch (e: LoginRequired) {
                            if (!refresh) continue
                            throw e
                        }
                        if (directory.listsDevice(self)) return@withTimeoutOrNull true
                        // Allow one short replication lag, without sending another hello.
                        delay(400)
                        return@withTimeoutOrNull directory.listsDevice(self)
                    } finally {
                        link.close()
                    }
                }
                false
            } ?: throw IOException()
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            guard()
            if (e is CancellationException || e is LoginRequired) throw e
            if (e is LinkError && e.code in setOf("ACCESS_REVOKED", "DEVICE_REVOKED", "HTTP 403")) {
                status = Status.REMOVED
                throw RegistrationRemoved()
            }
            // A verified old AgentNet session can survive a temporarily unavailable
            // membership service. An explicit negative result never takes this path.
            if (checkingOldListing && e is IOException) {
                deferredSlot = slot
                deferredAt = now()
                status = Status.DEFERRED
                return
            }
            status = Status.PENDING
            throw RegistrationPending()
        }
        currentCoroutineContext().ensureActive()
        guard()
        if (!verified) {
            status = Status.PENDING
            throw RegistrationPending()
        }
        save(JSONObject(record.toString()).put(LISTED, true))
        record.put(LISTED, true)
        status = Status.CONFIRMED
        deferredSlot = null
    }

    private companion object {
        const val LISTED = "deviceLinkListed"
    }
}

internal class RegistrationPending : IOException(tr(R.string.lite_device_registration_pending))
internal class RegistrationRemoved : IOException(tr(R.string.lite_agent_removed))
