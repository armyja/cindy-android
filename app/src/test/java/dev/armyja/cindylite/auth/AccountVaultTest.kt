package dev.armyja.cindylite.auth

import dev.armyja.cindylite.LocalizedTest
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AccountVaultTest : LocalizedTest() {
    private class Memory : SessionVault {
        override val deviceId = "install"
        var data: String? = "legacy"
        override fun read() = data
        override fun write(refreshToken: String?) { data = refreshToken }
    }
    private val store = Memory()
    private val vault = AccountVault(store)

    @Test fun migrationSwitchAndSignOutOnlyRemoveTheSelectedLogin() {
        assertEquals("legacy", vault.read())
        vault.save("a", "Same name", "a1")
        vault.pause()
        assertNull(vault.read())
        vault.save("b", "Same name", "b1")
        assertEquals("b1", AccountVault(store).read())
        assertEquals(2, vault.accounts().size)
        vault.pause()
        assertEquals("a1", vault.inactiveToken("a"))
        vault.save("a", "New name", "a2")
        assertEquals("a2", vault.read())
        assertTrue(runCatching { vault.forget("a") }.isFailure)
        vault.write(null)
        assertNull(vault.read())
        assertEquals("b1", vault.inactiveToken("b"))
        assertEquals("b", vault.accounts().single().id)
        vault.forget("b")
        assertNull(store.data)
    }

    @Test fun mismatchNeverActivatesAnotherMemberAndRotationIsDurable() = runBlocking {
        vault.save("a", "A", "a1")
        vault.pause()
        var member = "b"
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val result = JSONObject().put("accessToken", "owner-access").put("refreshToken", "rotated")
                .put("membership", JSONObject().put("id", member).put("displayName", "Account"))
            Response.Builder().protocol(Protocol.HTTP_1_1).request(chain.request()).code(200)
                .message("OK").body(result.toString().toResponseBody()).build()
        }.build()
        val auth = CindyAuth(vault, http, "Android")
        assertTrue(runCatching { auth.resumeAccount("a") }.isFailure)
        assertNull(auth.accountId)
        assertNull(vault.read())
        member = "a"
        auth.resumeAccount("a")
        assertEquals("a", auth.accountId)
        assertEquals("rotated", vault.read())
        auth.pauseAccount()
        assertNull(auth.accountId)
        assertNull(vault.read())
        assertEquals("rotated", vault.inactiveToken("a"))
    }
}
