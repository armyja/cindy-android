package dev.armyja.cindylite.update

import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CopyOnWriteArrayList

class ReleaseClientTest {
    @get:Rule val temporary = TemporaryFolder()
    private val sample = ByteArray(75_000) { (it % 19).toByte() }
    private val releaseUrl = "https://github.com/armyja/cindy-android/releases/download/v0.4.24/Cindy-Lite-0.4.24.apk"
    private val assetUrl = "https://release-assets.githubusercontent.com/example/demo"
    private val requests = CopyOnWriteArrayList<Request>()
    private val signingCert = "4790eb7ef4a839fd5761f32540011991088732ed6031f1975b40f25608ca0a9f"
    private var now = 0L

    private fun release() = JSONObject().put("tag_name", "v0.4.24").put("draft", false)
        .put("prerelease", false).put("assets", JSONArray().put(JSONObject()
            .put("name", "Cindy-Lite-0.4.24.apk").put("browser_download_url", releaseUrl)
            .put("state", "uploaded").put("digest", "sha256:" + sample.sha256Hex()).put("size", sample.size)))

    private fun client(reply: Response.Builder.(Request) -> Unit) = ReleaseClient(
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests.add(request)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200)
                .message("fixture").body(ByteArray(0).toResponseBody()).apply { reply(request) }.build()
        }.build()
    ) { now }

    @Test fun comparesStableVersionsNumericallyAndNeverDowngrades() {
        assertTrue(newerVersion("0.10.0", "0.9.99"))
        assertTrue(newerVersion("1.0.0", "0.40.7"))
        assertFalse(newerVersion("0.4.23", "0.4.24"))
        assertFalse(newerVersion("0.4.24", "0.4.24"))
        listOf("v1.0.0", "1.0.0-rc1", "0.05.0", "1.0", "1.2.3/4", "1000000000.0.0").forEach {
            assertFalse(newerVersion(it, "0.4.24"))
        }
    }

    @Test fun invalidMetadataCannotChooseAnArbitraryDownload() {
        val original = release()
        val bad = listOf(release().put("draft", true), release().put("prerelease", true),
            release().put("tag_name", "v1.2.3-rc"), release().put("tag_name", "0.4.24"),
            release().put("tag_name", "v0.4.25"), release().put("assets", JSONArray()),
            release().also { it.getJSONArray("assets").put(original.getJSONArray("assets").get(0)) })
        val changed = mapOf("digest" to "sha256:abc", "browser_download_url" to "https://elsewhere.invalid/app.apk",
            "state" to "uploading", "size" to 8_388_609, "name" to "../demo.apk")
        (bad + changed.map { (key, v) ->
            release().also { it.getJSONArray("assets").getJSONObject(0).put(key, v) }
        }).forEach { assertTrue(runCatching { AppRelease.parse(it) }.isFailure) }
    }

    @Test fun onlyGithubAssetHostsCanReceiveAnUnauthenticatedRedirect() {
        assertTrue(safeAssetRedirect(assetUrl.toHttpUrl()))
        listOf("http://release-assets.githubusercontent.com/file", "$assetUrl#other",
            "https://name@release-assets.githubusercontent.com/file",
            "https://release-assets.githubusercontent.com.example.invalid/file",
            "https://objects.githubusercontent.com:4443/test").forEach {
            assertFalse(safeAssetRedirect(it.toHttpUrl()))
        }
    }

    @Test fun emptyDirectoryAndMetadataAreCachedButUserCanRecheckAWithdrawal() = runBlocking {
        var published = false
        val updates = client {
            if (published) body(release().toString().toResponseBody()) else code(404)
        }
        assertNull(updates.check())
        published = true
        assertNull(updates.check())
        now += 3_600_000_000_000L
        assertEquals("0.4.24", updates.check()?.version)
        published = false
        assertNull(updates.check(force = true))
        assertEquals(3, requests.size)
        assertTrue(requests.all { it.url.toString() == "https://api.github.com/repos/armyja/cindy-android/releases/latest" })
    }

    @Test fun checkedDownloadFollowsOneRedirectAndReusesOnlyVerifiedBytes() = runBlocking {
        val updates = client {
            when (it.url.toString()) {
                releaseUrl -> code(302).header("Location", assetUrl)
                assetUrl -> body(sample.toResponseBody())
                else -> error("unexpected URL")
            }
        }
        val selected = AppRelease.parse(release())
        val events = mutableListOf<Int>()
        var validations = 0
        suspend fun fetch() = updates.download(selected, temporary.root, "0.4.23", { file, version ->
            validations++
            version == selected.version && file.readBytes().contentEquals(sample)
        }) { events += it }
        val first = fetch()
        assertArrayEquals(sample, first.readBytes())
        assertEquals(100, events.last())
        assertEquals(events.sorted().distinct(), events)
        assertEquals(first, fetch())
        assertEquals(2, requests.size)
        assertEquals(2, validations)
        first.writeBytes(ByteArray(sample.size))
        assertArrayEquals(sample, fetch().readBytes())
        assertEquals(4, requests.size)
        assertTrue(requests.all { it.header("Authorization") == null && it.header("Cookie") == null })
    }

    @Test fun unexpectedLengthDigestSignatureAndDowngradeLeaveNoInstallerFile() = runBlocking {
        val selected = AppRelease.parse(release())
        for (bytes in listOf(sample.copyOf(8), sample + 1.toByte(), ByteArray(sample.size), sample)) {
            val updates = client { body(bytes.toResponseBody()) }
            val error = runCatching {
                updates.download(selected, temporary.root, "0.4.23", { _, _ -> false }) {}
            }.exceptionOrNull()
            assertTrue(error is InvalidUpdate)
            assertTrue(temporary.root.walk().none { it.isFile })
        }
        val before = requests.size
        val error = runCatching {
            client { error("must not contact GitHub") }.download(selected, temporary.root, "0.4.25", { _, _ -> true }) {}
        }.exceptionOrNull()
        assertTrue(error is InvalidUpdate)
        assertEquals(before, requests.size)
    }

    @Test fun cancellationDuringTransferRemovesPartialFiles() = runBlocking {
        val updates = client { body(sample.toResponseBody()) }
        val request = launch {
            val job = currentCoroutineContext().job
            updates.download(AppRelease.parse(release()), temporary.root, "0.4.23", { _, _ -> true }) { job.cancel() }
        }
        request.join()
        assertTrue(request.isCancelled)
        assertTrue(temporary.root.walk().none { it.isFile })
    }

    @Test fun packageSignerAndVersionMustAllMatch() {
        fun accepts(app: String = "dev.armyja.cindylite", name: String? = "0.4.24", code: Long = 30,
                    installed: String = signingCert, downloaded: String? = signingCert) =
            acceptsArchive("0.4.24", app, name, code, 29, installed, downloaded)
        assertTrue(accepts())
        assertFalse(accepts(app = "dev.armyja.cindylite.preview"))
        assertFalse(accepts(name = null))
        assertFalse(accepts(name = "0.4.25"))
        assertFalse(accepts(code = 29))
        assertFalse(accepts(downloaded = null))
        assertFalse(accepts(downloaded = "different"))
        assertFalse(accepts(installed = "debug", downloaded = "debug"))
    }
}
