package dev.armyja.cindylite.benchmark

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.QuestionState
import dev.armyja.cindylite.tasks.TaskRpc
import dev.armyja.cindylite.ui.SessionInteractions
import java.io.ByteArrayOutputStream
import java.util.Base64
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

// Synthetic desktop only. Never start a browser or hand a decision to the application transport.
@Composable
internal fun OfflineInteractions() {
    val scope = rememberCoroutineScope()
    var receipt by remember { mutableStateOf("Pending") }
    var opened by remember { mutableIntStateOf(0) }
    val rows = remember {
        val image = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888)
        image.eraseColor(0xff586cd8.toInt())
        val encoded = ByteArrayOutputStream().use { out ->
            check(image.compress(Bitmap.CompressFormat.JPEG, 90, out))
            Base64.getEncoder().encodeToString(out.toByteArray())
        }
        image.recycle()
        JSONArray("""[
            {"request":{"kind":"phone_diagnostics","requestId":"phone","revision":1,
                "computerName":"Offline","purpose":"Check a simulated connection"}},
            {"request":{"kind":"permission","requestId":"read","toolName":"Read","input":{"path":"sample.txt"},
                "suggestions":[{"type":"codexSessionApproval","destination":"session"}]}},
            {"request":{"kind":"permission","requestId":"avatar","toolName":"cindy.group.avatar",
                "description":"Sample group","input":{"groupId":"demo","preview":"data:image/jpeg;base64,$encoded"}}},
            {"request":{"kind":"permission","requestId":"invalid","toolName":"cindy.group.avatar",
                "description":"Invalid JPEG","input":{"groupId":"demo","preview":"data:image/jpeg;base64,/9j/2Q=="}}},
            {"request":{"kind":"permission","requestId":"url","toolName":"mcp_url",
                "input":{"url":"https://example.invalid/review","serverName":"Demo"}}},
            {"request":{"kind":"permission","requestId":"install","toolName":"cindy.plugin.install",
                "input":{"ghost_id":"sample","version":"1.2.3","operation":"install","origin":"market"}}},
            {"request":{"kind":"issue_confirm","requestId":"issue","remoteConfirmSupported":true,
                "draft":{"type":"bug","title":"Offline draft","body":"Example details"},
                "submissionIdentity":{"kind":"platform","login":"example"},"env":{"platform":"Android"}}},
            {"request":{"kind":"plugin_publish_confirm","requestId":"publish",
                "facts":{"orgSlug":"example","ghostId":"demo","name":"Example","version":"1.2.3","sizeBytes":1024},
                "audience":{"kind":"locked"}}},
            {"request":{"kind":"rename_sessions_confirm","requestId":"desktop"}}
        ]""")
    }
    val state = remember {
        val fake = TaskRpc { channel, args ->
            delay(75)
            when (channel) {
                "maker:get-pending-interactions" -> {
                    check(args.getString(0) == "demo")
                    JSONArray(rows.toString())
                }
                "maker:resolve-interaction" -> {
                    val id = args.getString(0)
                    val at = (0 until rows.length()).single {
                        rows.getJSONObject(it).getJSONObject("request").getString("requestId") == id
                    }
                    val result = args.getJSONObject(1)
                    val allowed = result.optString("behavior") == "allow"
                    if (id == "invalid") check(!allowed)
                    if (id == "avatar" && allowed) {
                        check(result.getJSONObject("updatedInput").getString("groupAvatarPreview") == id)
                        check(!result.toString().contains("base64"))
                    }
                    if (id == "phone") check(result.getString("action") == "declined")
                    receipt = id + if (result.has("permissionUpdates")) " session" else " resolved"
                    rows.remove(at)
                    JSONObject().put("accepted", true)
                }
                else -> error("Unexpected RPC")
            }
        }
        QuestionState(scope, "demo", fake, "pc") { true }
    }
    DisposableEffect(state) {
        state.refresh()
        onDispose { state.close() }
    }
    val browser = remember {
        object : UriHandler {
            override fun openUri(uri: String) {
                check(uri == "https://example.invalid/review")
                opened++
            }
        }
    }
    CompositionLocalProvider(LocalUriHandler provides browser) {
        Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.Bottom) {
            Text("Offline · $receipt · links $opened")
            Button(onClick = {
                val id = state.permission?.requestId ?: state.confirmation?.requestId ?: return@Button
                state.onInteractionEvent("maker:interaction-dismissed",
                    JSONObject().put("requestId", id).put("sessionId", "demo"))
            }) { Text("Simulate withdrawal") }
            SessionInteractions(state, "demo", "Offline", true, allowSetup = true) { action ->
                scope.launch { state.action() }
            }
        }
    }
}
