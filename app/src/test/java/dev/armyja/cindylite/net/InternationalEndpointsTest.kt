package dev.armyja.cindylite.net

import dev.armyja.cindylite.auth.AuthProtocol
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.CopyOnWriteArrayList

class InternationalEndpointsTest {
    @Test fun defaultRequestsStayOnCindyGlobal() = runBlocking {
        val urls = CopyOnWriteArrayList<String>()
        // End every call before routing, including the WebSocket upgrade. Disable DNS as a backstop.
        val client = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .dns(object : Dns {
                override fun lookup(hostname: String): Nothing =
                    throw UnknownHostException("Network disabled for endpoint tests")
            })
            .addInterceptor { chain ->
                val request = chain.request()
                urls += request.url.toString()
                val upgrade = request.header("Upgrade") == "websocket"
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .message("offline fixture")
                    .code(if (upgrade) 401 else 200)
                    .body("""{"devices":[]}""".toResponseBody())
                    .build()
            }.build()

        AuthProtocol(client).post("refresh", JSONObject())
        Directory(client, { "fixture" }).computers()
        val link = DeviceLink(client, "phone", "computer", "Test")
        assertTrue(runCatching { link.connect("fixture") }.exceptionOrNull() is LoginRequired)
        assertEquals(listOf(
            "https://auth.cindy.app/api/auth/refresh",
            "https://device-link.cindy.app/api/device-link/devices",
            "https://device-link.cindy.app/api/device-link/ws"
        ), urls)
    }
}
