package dev.armyja.cindylite.agentnet

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import android.content.Context
import android.os.Build
import dev.armyja.cindylite.auth.CindyAuth
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.net.DeviceRegistration
import dev.armyja.cindylite.net.RegistrationRemoved
import dev.armyja.cindylite.net.LoginRequired
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import kotlin.math.abs

class AgentAccount internal constructor(
    val deviceId: String,
    val engine: NativeEngine,
    directory: AgentDirectory,
    private val proof: AgentProof,
    private val local: AgentCertificate,
    private val guard: () -> Unit,
    private val clockOffset: Long
) : AutoCloseable {
    val peers: List<AgentPeer> = directory.peers
    val phones: List<Computer> = directory.phones
    private val instance = agentBase64(ByteArray(16).also(SecureRandom()::nextBytes))
    val expiresAt: Long get() = local.expiresAt
    internal val relayIdentity = RelayIdentity(local.subject, local.networkId, local.deviceId,
        local.root, local.signingKey, local.transportKey)

    internal fun requireCurrent() = guard()

    /** A proof may be used once. Generate a fresh request for every reconnect. */
    fun upgrade(): Request {
        guard()
        return proof.signedGet("$AGENT_PATH/ws", local, System.currentTimeMillis() + clockOffset, instance)
    }

    fun verifiedPeers(message: JSONObject): List<AgentPeer> {
        guard()
        return proof.peers(message, local, System.currentTimeMillis(), webSocket = true)
    }

    override fun close() = engine.close()
}

class AgentIdentity(context: Context, http: OkHttpClient, private val auth: CindyAuth) {
    private val app = context.applicationContext
    private val transport = http.newBuilder()
        .followRedirects(false)
        .retryOnConnectionFailure(false)
        .callTimeout(15, TimeUnit.SECONDS)
        .cache(null)
        .build()
    private val registration = DeviceRegistration(transport)
    internal val listingStatus get() = registration.status.name

    // Serialize all uses of the encrypted record, including across ViewModel recreation.
    private companion object {
        val identityLock = Mutex()
    }

    suspend fun open(): AgentAccount {
        var owned: NativeEngine? = null
        try {
            val result = withContext(Dispatchers.IO) {
                identityLock.withLock {
                    var token = auth.accessToken() ?: throw LoginRequired()
                    val owner = auth.accountId ?: throw LoginRequired()
                    val device = auth.deviceId
                    val slot = identitySlot(owner)
                    val vault = AgentSecretStore(app, slot, device)
                    val record = vault.read() ?: vault.create()
                    val engine = NativeEngine(record.getString("seed"), slot, device)
                    owned = engine
                    val proof = AgentProof(device, owner, engine::command)
                    val guard: () -> Unit = {
                        if (auth.accountId != owner || auth.deviceId != device) throw LoginRequired()
                    }
                    val name = "${Build.MODEL} · Cindy Lite"
                    suspend fun ensureListed() = registration.ensure(record, slot, device, name,
                        access = { force ->
                            if (force) token = auth.accessToken(forceRefresh = true) ?: throw LoginRequired()
                            token
                        }, guard = guard, save = vault::save)
                    val existing = record.has("certificate")
                    if (!existing) ensureListed()
                    val client = AgentEnrollment(transport, proof, guard)
                    val local = client.credentials(record, token, name,
                        refresh = { (auth.accessToken(forceRefresh = true) ?: throw LoginRequired()).also { token = it } },
                        persist = vault::save)
                    val directory = client.directory(local)
                    guard()
                    // For upgrades, let AgentNet reject revoked or mismatched credentials
                    // before attempting even a registration-only Device Link hello.
                    if (existing) ensureListed()
                    guard()
                    AgentAccount(device, engine, directory, proof, local, guard, client.clockOffset)
                }
            }
            owned = null
            return result
        } finally {
            // Handles I/O failure and cancellation during dispatcher handoff.
            owned?.close()
        }
    }

    /** Read an existing enrollment for a transport-mode statement. This never enrolls a device. */
    suspend fun legacySigner(): NativeEngine? {
        var owned: NativeEngine? = null
        try {
            val result = withContext(Dispatchers.IO) {
                identityLock.withLock {
                    val owner = auth.accountId ?: return@withLock null
                    val device = auth.deviceId
                    val slot = identitySlot(owner)
                    val record = AgentSecretStore(app, slot, device).read() ?: return@withLock null
                    if (!record.has("certificate")) return@withLock null
                    val engine = NativeEngine(record.getString("seed"), slot, device)
                    owned = engine
                    val proof = AgentProof(device, owner, engine::command)
                    proof.local(record, System.currentTimeMillis(), stored = true)
                    if (auth.accountId != owner || auth.deviceId != device) throw LoginRequired()
                    engine
                }
            }
            owned = null
            return result
        } finally {
            owned?.close()
        }
    }
}

internal fun Throwable.enrollmentRevoked(): Boolean = this is RegistrationRemoved || this is RelayFailure &&
    code in setOf("DEVICE_REVOKED", "DEVICE_REENROLLMENT_REQUIRES_APPROVAL")

private class RelayFailure(val status: Int, val code: String) : IOException(when (code) {
    "DEVICE_REVOKED", "DEVICE_REENROLLMENT_REQUIRES_APPROVAL" ->
        tr(R.string.lite_agent_expired)
    "DEVICE_LIMIT" -> tr(R.string.lite_agent_limit)
    "PROOF_INVALID" -> tr(R.string.lite_agent_proof)
    "CERTIFICATE_INVALID", "NETWORK_MISMATCH" -> tr(R.string.lite_agent_bad_certificate)
    else -> when (status) {
        401, 403 -> tr(R.string.lite_agent_denied)
        429 -> tr(R.string.lite_agent_rate)
        else -> tr(R.string.lite_agent_service, status)
    }
})

internal class AgentEnrollment(
    private val http: OkHttpClient,
    private val proof: AgentProof,
    private val guard: () -> Unit
) {
    var clockOffset = 0L
        private set

    suspend fun credentials(
        record: JSONObject,
        token: String,
        deviceName: String,
        refresh: suspend () -> String,
        persist: (JSONObject) -> Unit
    ): AgentCertificate {
        guard()
        val now = System.currentTimeMillis()
        val previous = if (record.has("certificate")) proof.local(record, now, stored = true) else null
        checkTrust(previous != null || !record.has("rootPublicKey"))
        if (previous != null && previous.expiresAt - now > 86_400_000L) return previous

        val body = proof.enrollment(deviceName).toString().toRequestBody("application/json".toMediaType())
        var access = token
        for (attempt in 0..1) {
            val request = Request.Builder().url("$AGENT_ORIGIN$AGENT_PATH/enroll")
                .header("Authorization", "Bearer $access").post(body).build()
            val reply = try {
                execute(request)
            } catch (error: RelayFailure) {
                if (error.status == 401 && attempt == 0 && error.code != "DEVICE_REVOKED") {
                    access = refresh()
                    continue
                }
                if (previous != null && previous.expiresAt > System.currentTimeMillis() &&
                    (error.status == 429 || error.status in 500..599)) return previous
                throw error
            }
            // Trust the root from the authenticated first enrollment only. Subsequent
            // renewals must match it and the same locally generated device keypair.
            val fresh = proof.local(reply, System.currentTimeMillis(), previous)
            guard()
            persist(record.put("rootPublicKey", fresh.root).put("certificate", JSONObject(fresh.json)))
            return fresh
        }
        throw LoginRequired()
    }

    suspend fun directory(local: AgentCertificate): AgentDirectory {
        for (attempt in 0..1) {
            val offset = clockOffset
            val req = proof.signedGet("$AGENT_PATH/directory", local, System.currentTimeMillis() + offset)
            val rows = try {
                execute(req)
            } catch (error: RelayFailure) {
                if (attempt == 0 && error.status == 401 && error.code == "PROOF_INVALID" && offset != clockOffset) continue
                throw error
            }
            return proof.directory(rows, local, System.currentTimeMillis(), webSocket = false)
        }
        throw IOException(tr(R.string.lite_agent_untrusted))
    }

    private suspend fun execute(request: Request): JSONObject {
        currentCoroutineContext().ensureActive()
        guard()
        val reply = try {
            http.newCall(request).execute().use { response ->
                guard()
                val date = response.headers.getDate("Date")?.time
                if (date != null && response.code !in 300..399) {
                    val drift = date - System.currentTimeMillis()
                    if (abs(drift) > 30_000) clockOffset = drift
                    else if (abs(drift) < 15_000) clockOffset = 0L
                }
                val source = response.body?.source()
                val value = try {
                    if (source == null || source.request(1_048_577)) null else JSONObject(source.readUtf8())
                } catch (_: JSONException) { null }
                if (!response.isSuccessful) {
                    throw RelayFailure(response.code, value?.optJSONObject("error")?.optString("code").orEmpty())
                }
                value ?: throw IOException(tr(R.string.lite_agent_invalid))
            }
        } catch (error: RelayFailure) {
            throw error
        } catch (error: LoginRequired) {
            throw error
        } catch (_: IOException) {
            throw IOException(tr(R.string.lite_agent_network))
        }
        guard()
        currentCoroutineContext().ensureActive()
        return reply
    }
}
