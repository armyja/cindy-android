package dev.armyja.cindylite.agentnet

import dev.armyja.cindylite.LocalizedTest
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.util.Base64

class AgentIdentityTest : LocalizedTest() {
    private val root = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private val phone = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private val laptop = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private val selfKey = randomKey()
    private val laptopKey = randomKey()
    private val now = System.currentTimeMillis()
    private val owner = "member-1"
    private val network = "account:global/one"

    private fun randomKey() = agentBase64(ByteArray(32).also(SecureRandom()::nextBytes))
    private fun publicKey(pair: KeyPair) = agentBase64(pair.public.encoded.takeLast(32).toByteArray())
    private fun sign(pair: KeyPair, text: String): String = Signature.getInstance("Ed25519").run {
        initSign(pair.private)
        update(text.toByteArray())
        agentBase64(sign())
    }

    private fun verify(pair: KeyPair, text: String, signature: String): Boolean = Signature.getInstance("Ed25519").run {
        initVerify(pair.public)
        update(text.toByteArray())
        verify(Base64.getUrlDecoder().decode(signature))
    }

    // JVM Ed25519 is an independent oracle for the native command contract.
    private val proof = AgentProof("phone", owner) { command, obj ->
        when (command) {
            "identity" -> JSONObject().put("deviceId", "phone")
                .put("signingKey", publicKey(phone)).put("transportKey", selfKey)
            "sign" -> sign(phone, obj.getString("text"))
            "verify" -> obj.getString("key") == publicKey(root) &&
                verify(root, obj.getString("text"), obj.getString("signature"))
            "random" -> randomKey()
            else -> error("unexpected command")
        }
    }

    private fun cert(
        id: String,
        key: String,
        pair: KeyPair,
        issued: Long = now - 30_000,
        expires: Long = now + 2 * 86_400_000,
        subject: String = owner,
        net: String = network
    ): JSONObject {
        val publicKey = publicKey(pair)
        val text = """["cindy-agent-net/certificate/2",2,"$net","$subject","$id","$publicKey","$key","member",$issued,$expires,"s1"]"""
        return JSONObject().put("v", 2).put("networkId", net).put("subject", subject)
            .put("deviceId", id).put("signingKey", publicKey).put("transportKey", key)
            .put("role", "member").put("issuedAt", issued).put("expiresAt", expires)
            .put("serial", "s1").put("signature", sign(root, text))
    }

    private fun enrollment(cert: JSONObject = cert("phone", selfKey, phone)) =
        JSONObject().put("rootPublicKey", publicKey(root)).put("certificate", cert)

    private fun row(cert: JSONObject, platform: String = "darwin") =
        JSONObject().put("certificate", cert).put("name", "测试电脑").put("platform", platform)
            .put("online", true).put("remoteControlEnabled", true).put("busy", false)

    private fun roster(vararg others: JSONObject): JSONObject {
        val records = JSONArray().put(row(cert("phone", selfKey, phone), "android"))
        others.forEach { records.put(it) }
        return JSONObject().put("rootPublicKey", publicKey(root)).put("networkId", network)
            .put("devices", records)
    }

    private fun http(callback: (Request) -> Pair<Int, JSONObject>): OkHttpClient =
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("https://agent-net.cindy.app", request.url.toString().substringBefore("/api/"))
            val (status, response) = callback(request)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("test")
                .body(response.toString().toResponseBody()).build()
        }.build()

    @Test fun signingIsBoundToTheGlobalMembershipAndExactPath() {
        assertEquals("6789c2f688757a5bf77e642c7816cc35aba15eaea378d331d63e95743faa9f5e", identitySlot(owner))
        val local = proof.local(enrollment(), now)
        val first = proof.signedGet("/api/agent-net/ws", local, now, "instance")
        assertEquals("instance", first.header("x-agent-net-instance"))
        val header = first.header("Authorization")!!
        assertTrue(header.startsWith("AgentNet "))
        val envelope = JSONObject(Base64.getUrlDecoder().decode(header.substringAfter(' ')).decodeToString())
        val auth = envelope.getJSONObject("proof")
        val nonce = auth.getString("nonce")
        val hash = agentBase64(MessageDigest.getInstance("SHA-256").digest(ByteArray(0)))
        assertEquals(24, nonce.length)
        val text = """["cindy-agent-net/request/2","GET","/api/agent-net/ws","$hash",$now,"$nonce"]"""
        assertTrue(verify(phone, text, auth.getString("signature")))
        assertNotEquals(header, proof.signedGet("/api/agent-net/ws", local, now, "instance").header("Authorization"))
    }

    @Test fun enrollsAndQueriesDirectoryThenReusesValidPinnedCertificate() = runBlocking {
        var stored: JSONObject? = null
        var enrollments = 0
        val client = AgentEnrollment(http { req ->
            when (req.url.encodedPath) {
                "/api/agent-net/enroll" -> {
                    enrollments++
                    assertEquals("Bearer local-test", req.header("Authorization"))
                    val json = JSONObject(Buffer().apply { req.body!!.writeTo(this) }.readUtf8())
                    assertTrue(json.getBoolean("reportRevocation"))
                    assertFalse(json.has("rejoin"))
                    assertFalse(json.has("seed"))
                    val expected = """["cindy-agent-net/enroll/2","phone","${publicKey(phone)}","$selfKey","手机/Android"]"""
                    assertTrue(verify(phone, expected, json.getString("signature")))
                    200 to enrollment()
                }
                "/api/agent-net/directory" -> {
                    assertTrue(req.header("Authorization")!!.startsWith("AgentNet "))
                    200 to roster(row(cert("desk", laptopKey, laptop)),
                        row(cert("other-phone", randomKey(), laptop), "ios").put("online", false))
                }
                else -> error("unexpected request")
            }
        }, proof) {}
        val local = client.credentials(JSONObject(), "local-test", "手机/Android", { error("refresh") }) { stored = it }
        val directory = client.directory(local)
        val peer = directory.peers.single()
        assertEquals("desk", peer.computer.id)
        assertEquals("测试电脑", peer.computer.name)
        assertEquals(laptopKey, peer.key)
        assertTrue(peer.computer.enabled && peer.computer.online)
        val mobile = directory.phones.single()
        assertEquals("other-phone", mobile.id)
        assertFalse(mobile.enabled)
        assertFalse(mobile.online)
        client.credentials(stored!!, "second", "手机/Android", { error("refresh") }) { error("renewed") }
        assertEquals(1, enrollments)
    }

    @Test fun rejectsRotatedRootExpiredSelfAndUnexpectedLocalKey() {
        val local = proof.local(enrollment(), now)
        assertThrows(IOException::class.java) {
            proof.local(enrollment().put("rootPublicKey", randomKey()), now, local)
        }
        assertThrows(IOException::class.java) {
            proof.local(enrollment(cert("phone", randomKey(), phone)), now, local)
        }
        val expired = enrollment(cert("phone", selfKey, phone, expires = now - 1))
        assertThrows(IOException::class.java) { proof.local(expired, now) }
        assertEquals(now - 1, proof.local(expired, now, stored = true).expiresAt)
    }

    @Test fun rejectsForeignOrAlteredCertificatesAndAmbiguousPeers() {
        val local = proof.local(enrollment(), now)
        val invalid = listOf(
            roster(row(cert("desk", laptopKey, laptop).put("transportKey", randomKey()))),
            roster(row(cert("desk", laptopKey, laptop, subject = "different"))),
            roster(row(cert("desk", laptopKey, laptop, net = "account:other"))),
            roster(row(cert("desk", laptopKey, laptop, expires = now + 15L * 86_400_000))),
            roster(row(cert("desk", laptopKey, laptop)), row(cert("other", laptopKey, laptop))),
            roster(row(cert("desk", selfKey, laptop))),
            roster().put("rootPublicKey", randomKey()),
            roster().put("devices", JSONArray())
        )
        for (message in invalid) {
            assertThrows(IOException::class.java) { proof.peers(message, local, now, webSocket = false) }
        }
    }

    @Test fun websocketUpdatesOnlyAuthorizeCurrentSameAccountComputers() {
        val local = proof.local(enrollment(), now)
        val hello = roster(
            row(cert("desk", laptopKey, laptop)),
            row(cert("expired", randomKey(), laptop, expires = now - 1)),
            row(cert("tablet", randomKey(), laptop), "android")
        ).put("deviceId", "phone").put("protocolVersion", 2).put("type", "hello")
        hello.remove("rootPublicKey")
        assertEquals("desk", proof.peers(hello, local, now, true).single().computer.id)
        assertThrows(IOException::class.java) { proof.peers(hello.put("deviceId", "different"), local, now, true) }
        assertTrue(proof.peers(roster().put("type", "directory"), local, now, true).isEmpty())
    }

    @Test fun verifiedPhonesAreDisplayOnlyEvenIfRemoteControlIsAdvertised() {
        val local = proof.local(enrollment(), now)
        val devices = roster(
            row(cert("desk", laptopKey, laptop)).put("app", "cindy"),
            row(cert("ios", randomKey(), laptop), "iOS").put("app", JSONObject.NULL).put("online", false),
            row(cert("android", randomKey(), laptop), " Android ").put("app", "cindy").put("name", "另一部手机"),
            row(cert("tablet", randomKey(), laptop), "harmonyos"),
            row(cert("expired", randomKey(), laptop, expires = now - 1), "ios"),
            row(cert("other-app-mobile", randomKey(), laptop), "android").put("app", "other"),
            row(cert("other-app-desktop", randomKey(), laptop)).put("app", "other")
        )
        val list = proof.directory(devices, local, now, webSocket = false)
        assertEquals(listOf("android", "tablet", "ios"), list.phones.map { it.id })
        assertTrue(list.phones.none { it.enabled })
        assertEquals("另一部手机", list.phones.first().name)
        assertEquals("android", list.phones.first().platform)
        assertEquals("desk", list.peers.single().computer.id)
        val update = devices.put("type", "directory")
        assertEquals(list.peers, proof.peers(update, local, now, webSocket = true))
    }

    @Test fun offlineMobileMustPassTheSameAccountVerification() {
        val local = proof.local(enrollment(), now)
        val other = row(cert("other", randomKey(), laptop, subject = "foreign"), "ios").put("online", false)
        assertThrows(IOException::class.java) {
            proof.directory(roster(other), local, now, webSocket = false)
        }
    }

    @Test fun revokedDevicesNeverReenrollAutomatically() = runBlocking {
        var attempts = 0
        val client = AgentEnrollment(http {
            attempts++
            403 to JSONObject("""{"error":{"code":"DEVICE_REVOKED"}}""")
        }, proof) {}
        val error = runCatching {
            client.credentials(JSONObject(), "test", "phone", { error("refresh") }) { error("persist") }
        }.exceptionOrNull()
        assertTrue(error is IOException)
        assertEquals(1, attempts)
    }
}
