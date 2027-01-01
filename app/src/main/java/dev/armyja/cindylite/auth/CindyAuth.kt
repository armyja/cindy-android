package dev.armyja.cindylite.auth

import dev.armyja.cindylite.uiLanguageTag
import android.content.Context
import android.os.Build
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong

/** One active session per installation. Keep an instance for the lifetime of the app. */
class CindyAuth internal constructor(
    private val vault: SessionVault,
    client: OkHttpClient,
    private val deviceName: String
) {
    constructor(context: Context, client: OkHttpClient) :
        this(AccountVault(AndroidVault(context.applicationContext)), client, "${Build.MODEL} · Cindy Lite")

    private class Session(val access: String, var portrait: AccountPortrait, val label: String) {
        val memberId = portrait.owner
        val expires = expirationMs(access)
        var portraitRead: CompletableDeferred<Unit>? = null
    }

    private val api = AuthProtocol(client)
    private val stateLock = Mutex()
    private val loginGeneration = AtomicLong()
    private val activePortrait = MutableStateFlow<AccountPortrait?>(null)
    internal val portrait = activePortrait.asStateFlow()
    @Volatile private var session: Session? = null
        set(value) {
            field = value
            activePortrait.value = value?.portrait
        }
    val account: String? get() = session?.label
    val accountId: String? get() = session?.memberId
    val deviceId: String get() = vault.deviceId

    internal var chooseMembership: (suspend (List<AccountChoice>) -> String)? = null

    /** A token response may omit the photo. Share one optional profile lookup per live session
     * without holding the token rotation lock over a network request. */
    internal suspend fun refreshPortrait() {
        val current = session ?: return
        currentCoroutineContext().ensureActive()
        var started = false
        val read = synchronized(current) {
            current.portraitRead ?: CompletableDeferred<Unit>().also {
                started = true
                current.portraitRead = it
            }
        }
        if (!started) return read.await()
        try {
            if (session !== current) return
            val url = api.portrait(current.access, current.memberId) ?: return
            stateLock.withLock {
                currentCoroutineContext().ensureActive()
                // A new login or rotation can have the same member ID but a different token.
                if (session !== current) return
                current.portrait = current.portrait.copy(url = url)
                activePortrait.value = current.portrait
            }
        } finally {
            synchronized(current) { current.portraitRead = null }
            read.complete(Unit)
        }
    }

    internal suspend fun savedAccounts() = withContext(Dispatchers.IO) {
        stateLock.withLock { storage { (vault as? AccountVault)?.accounts().orEmpty() } }
    }

    internal suspend fun forgetAccount(id: String) = withContext(Dispatchers.IO) {
        stateLock.withLock { storage { (vault as? AccountVault)?.forget(id) } }
    }

    internal suspend fun pauseAccount() {
        loginGeneration.incrementAndGet()
        withContext(Dispatchers.IO) {
            stateLock.withLock {
                storage { (vault as AccountVault).pause() }
                session = null
            }
        }
    }

    internal suspend fun resumeAccount(id: String) {
        val generation = loginGeneration.incrementAndGet()
        withContext(Dispatchers.IO) {
            stateLock.withLock {
                checkCurrent(generation)
                if (session != null) throw AuthException("ACCOUNT_SELECTION")
                val token = storage { (vault as AccountVault).inactiveToken(id) }
                val pair = try {
                    api.post("refresh", JSONObject().put("refreshToken", token).put("deviceId", deviceId))
                } catch (e: AuthException) {
                    if (e.invalidRefresh()) {
                        storage { (vault as AccountVault).forget(id) }
                        throw AuthException("SAVED_LOGIN_EXPIRED")
                    }
                    throw e
                }
                // A successful token rotation must be saved even if the activity was stopped.
                save(pair, id)
            }
        }
    }

    suspend fun loginGoogle(openBrowser: (url: String) -> Unit) {
        val generation = loginGeneration.incrementAndGet()
        val proof = Pkce()
        val id = withContext(Dispatchers.IO) { deviceId }
        val code = googleAuthorizationCode(id, proof.challenge, openBrowser)
        withContext(Dispatchers.IO) {
            checkCurrent(generation)
            val request = JSONObject().put("grantType", "authorization_code")
                .put("deviceId", id)
                .put("code", code)
                .put("codeVerifier", proof.secret)
            finishLogin(generation, api.post("token", request))
        }
    }

    suspend fun loginQr(url: String, onWaiting: () -> Unit = {}) {
        val generation = loginGeneration.incrementAndGet()
        val qr = readLoginQr(url)
        val proof = Pkce()
        val path = "qr-login/handoffs/${qr.id}"
        val claim = withContext(Dispatchers.IO) {
            api.post("$path/claim", JSONObject()
                .put("deviceId", deviceId)
                .put("clientType", "mobile")
                .put("platform", "android")
                .put("deviceName", deviceName.take(64))
                .put("scanToken", qr.token)
                .put("pollSecretHash", proof.challenge))
        }
        if (claim.opt("status") != "claimed") throw AuthException("INVALID_QR_LOGIN")
        checkCurrent(generation)
        onWaiting()

        val now = System.currentTimeMillis()
        val deadline = runCatching { Instant.parse(claim.optString("expiresAt")).toEpochMilli() }
            .getOrDefault(now + 120_000L).coerceAtMost(now + 180_000L)
        withContext(Dispatchers.IO) {
            val body = JSONObject().put("deviceId", deviceId).put("pollSecret", proof.secret)
            var waitMs = 2_000L
            while (System.currentTimeMillis() < deadline) {
                delay(waitMs.coerceAtMost((deadline - System.currentTimeMillis()).coerceAtLeast(0)))
                checkCurrent(generation)
                if (System.currentTimeMillis() >= deadline) break
                val response = try {
                    api.post("$path/poll", body)
                } catch (e: AuthException) {
                    if (e.code != "NETWORK" && e.status != 429 && e.status !in 500..599) throw e
                    waitMs = ((e.retrySeconds ?: 4L) * 1_000).coerceAtLeast(2_000)
                    continue
                }
                when (response.opt("status")) {
                    "approved" -> {
                        val outcome = response.optJSONObject("outcome") ?: throw AuthException("INVALID_RESPONSE")
                        finishLogin(generation, outcome)
                        return@withContext
                    }
                    "pending" -> waitMs = 2_000
                    "expired" -> break
                    "denied" -> throw AuthException("QR_LOGIN_DENIED")
                    else -> throw AuthException("INVALID_RESPONSE")
                }
            }
            throw AuthException("QR_LOGIN_EXPIRED")
        }
    }

    suspend fun requestEmailCode(email: String, captchaToken: String) {
        withContext(Dispatchers.IO) {
            if (captchaToken.isBlank() || captchaToken.length > 2048) throw AuthException("CAPTCHA_INVALID")
            val reply = api.post("email/request-code", emailBody(email).put("captchaToken", captchaToken))
            if (reply.opt("status") != "sent") throw AuthException("INVALID_RESPONSE")
        }
    }

    suspend fun loginEmail(email: String, code: String) {
        val generation = loginGeneration.incrementAndGet()
        withContext(Dispatchers.IO) {
            if (code.isBlank()) throw AuthException("INVALID_CODE")
            val body = emailBody(email)
                .put("code", code.trim())
                .put("clientType", "mobile")
                .put("deviceId", deviceId)
                .put("capabilities", JSONArray().put("signup_confirmation_v1"))
            finishLogin(generation, api.post("email/verify-code", body))
        }
    }

    private fun emailBody(email: String): JSONObject {
        val address = email.trim()
        if (address.length > 254 || !address.matches(Regex("""[^@\s]+@[^@\s]+\.[^@\s]+"""))) {
            throw AuthException("INVALID_EMAIL")
        }
        return JSONObject().put("email", address).put("locale", uiLanguageTag())
    }

    private suspend fun checkCurrent(generation: Long) {
        currentCoroutineContext().ensureActive()
        if (generation != loginGeneration.get()) throw AuthException("CANCELLED")
    }

    private suspend fun finishLogin(generation: Long, result: JSONObject) {
        checkCurrent(generation)
        var expected: String? = null
        val pair = if (result.opt("status") == "select_account") {
            val choices = result.optJSONArray("accounts") ?: throw AuthException("INVALID_RESPONSE")
            val members = (0 until choices.length()).mapNotNull(choices::optJSONObject)
            val selected = members.singleOrNull() ?: run {
                if (members.isEmpty()) throw AuthException("ACCOUNT_SELECTION")
                val options = members.map { row ->
                    val label = listOf("orgName", "displayName", "email").mapNotNull {
                        (row.opt(it) as? String)?.trim()?.takeIf(String::isNotEmpty)
                    }.distinct().joinToString(" · ")
                    AccountChoice(row.requiredText("id"), label.ifEmpty { row.optString("kind", "Cindy") })
                }
                val choice = chooseMembership?.invoke(options) ?: throw AuthException("ACCOUNT_SELECTION")
                checkCurrent(generation)
                members.singleOrNull { it.opt("id") == choice } ?: throw AuthException("ACCOUNT_SELECTION")
            }
            expected = selected.requiredText("id")
            api.post("select-account", JSONObject()
                .put("deviceId", deviceId)
                .put("loginTicket", result.requiredText("loginTicket"))
                .put("accountId", expected))
        } else result

        when (pair.opt("status")) {
            "ok" -> stateLock.withLock {
                checkCurrent(generation)
                save(pair, expected)
            }
            "signup_required" -> throw AuthException("SIGNUP")
            "binding_required", "sso_verification_required" -> throw AuthException("ADDITIONAL_VERIFICATION")
            else -> throw AuthException("INVALID_RESPONSE")
        }
    }

    /** Serialize refresh rotation including its durable write, even when callers are cancelled. */
    suspend fun accessToken(forceRefresh: Boolean = false): String? {
        val requested = session
        return withContext(Dispatchers.IO) {
            stateLock.withLock {
                val current = session
                if (current != null && (!forceRefresh || current !== requested) &&
                    (current.expires == null || current.expires > System.currentTimeMillis() + 30_000L)
                ) return@withLock current.access
                val refresh = storage { vault.read() } ?: return@withLock null
                try {
                    val pair = api.post("refresh", JSONObject()
                        .put("refreshToken", refresh)
                        .put("deviceId", deviceId))
                    save(pair, current?.memberId ?: storage { (vault as? AccountVault)?.activeId() })
                } catch (e: AuthException) {
                    if (!e.invalidRefresh()) throw e
                    clear()
                    null
                }
            }
        }
    }

    private fun AuthException.invalidRefresh() = status in setOf(401, 403) && code in setOf(
        "INVALID_REFRESH_TOKEN", "REFRESH_TOKEN_EXPIRED", "DEVICE_MISMATCH",
        "ACCOUNT_NOT_FOUND", "ACCOUNT_DISABLED", "ACCOUNT_UNAVAILABLE", "MEMBERSHIP_DISABLED"
    )

    private fun save(pair: JSONObject, expectedId: String? = null): String {
        val member = pair.optJSONObject("membership") ?: throw AuthException("INVALID_RESPONSE")
        val id = member.requiredText("id")
        if (expectedId != null && id != expectedId) throw AuthException("INVALID_RESPONSE")
        fun field(key: String) = (member.opt(key) as? String)?.trim()?.takeIf(String::isNotEmpty)
        val organization = field("orgName")
        val displayName = field("displayName")
        val email = field("email")
        val label = listOfNotNull(organization, displayName, email).distinct().joinToString(" · ").ifBlank { "Cindy" }
        val name = displayName ?: email ?: "Cindy"
        // Cindy's membership merge treats both absent and null as no new picture.
        // Keep a verified photo only during the same membership's active session.
        val url = if (member.isNull("avatarUrl")) session?.portrait?.takeIf { it.owner == id }?.url
            else accountAvatarUrl((member.opt("avatarUrl") as? String)?.trim())
        val fresh = Session(pair.requiredText("accessToken"), AccountPortrait(id, name, url, email, organization), label)
        val refresh = pair.requiredText("refreshToken")
        storage {
            if (vault is AccountVault) vault.save(id, label, refresh) else vault.write(refresh)
        }
        session = fresh
        return fresh.access
    }

    private fun clear() {
        session = null
        storage { vault.write(null) }
    }

    suspend fun logout() {
        loginGeneration.incrementAndGet()
        // A refresh already holding the lock can still rotate the saved token.
        // Always clear its result, even if the activity goes away while we wait.
        val oldAccess = withContext(NonCancellable) {
            withContext(Dispatchers.IO) {
                stateLock.withLock {
                    val old = session?.access
                    clear()
                    old
                }
            }
        } ?: return
        withContext(Dispatchers.IO) {
            try {
                api.post("logout", JSONObject(), oldAccess)
            } catch (_: AuthException) {
                // Local logout must still work while offline.
            }
        }
    }

    private inline fun <T> storage(action: () -> T): T = try {
        action()
    } catch (e: AuthException) {
        throw e
    } catch (_: Exception) {
        throw AuthException("STORAGE")
    }
}
