package dev.armyja.cindylite.benchmark

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.AdaptiveIconDrawable
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.TaskRpc
import dev.armyja.cindylite.tasks.readTaskImage
import dev.armyja.cindylite.tasks.readTaskImagePreview
import dev.armyja.cindylite.tasks.visibleMessages
import dev.armyja.cindylite.ui.CloudMedia
import dev.armyja.cindylite.ui.Part
import dev.armyja.cindylite.ui.historyParts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

/** Real Android adaptive mask and a generated-picture response from an in-memory peer. */
@Composable
internal fun OfflineArt() {
    val context = LocalContext.current
    val icons = remember(context) {
        val icon = context.getDrawable(R.mipmap.ic_launcher) as AdaptiveIconDrawable
        val canvas = Bitmap.createBitmap(384, 384, Bitmap.Config.ARGB_8888)
        icon.setBounds(0, 0, 384, 384)
        icon.draw(Canvas(canvas))
        val foreground = Bitmap.createBitmap(384, 384, Bitmap.Config.ARGB_8888)
        icon.foreground.setBounds(-96, -96, 480, 480)
        icon.foreground.draw(Canvas(foreground))
        canvas.asImageBitmap() to foreground.asImageBitmap()
    }
    val sample by produceState<Pair<Part, TaskRpc>?>(null) {
        value = withContext(Dispatchers.IO) {
            val bytes = context.resources.openRawResource(R.drawable.lite_portrait).use { it.readBytes() }
            localArt(bytes)
        }
    }
    Column(Modifier.fillMaxSize().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Image(icons.first, "launcher", Modifier.size(52.dp))
            Image(icons.first, "mask", Modifier.size(116.dp))
            Image(icons.second, "circle", Modifier.size(116.dp).clip(CircleShape))
        }
        Text("Cindy Lite")
        sample?.let { (part, rpc) ->
            CloudMedia(part.taskPictures, emptyMap(), true, false, taskGallery = true) { url, thumbnail, _ ->
                val visible = { id: String, ref: String -> id == "sample" && ref in part.taskPictures }
                if (thumbnail) rpc.readTaskImagePreview("sample", url, visible)
                else rpc.readTaskImage("sample", url, visible)
            }
        }
    }
}

private fun localArt(bytes: ByteArray): Pair<Part, TaskRpc> {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    val ref = "cindy-media://blobs/$digest.webp"
    val tool = JSONObject().put("id", "t").put("role", "tool_use").put("toolUseId", "sample")
        .put("content", JSONObject().put("toolName", "imagegen"))
    val result = JSONObject().put("id", "r").put("role", "tool_result").put("toolUseId", "sample")
        .put("content", JSONObject().put("xdt_image_url", ref).toString())
    val rows = visibleMessages(listOf(tool, result))
    val part = historyParts(rows, emptySet(), listOf(emptyList())).single { it.taskPictures.isNotEmpty() }
    val rpc = TaskRpc { _, args ->
        val body = args.getJSONObject(0)
        when (body.getString("action")) {
            "caps" -> JSONObject().put("version", 1).put("streamTransport", true)
            "stream-open" -> JSONObject().put("connection", UUID.randomUUID().toString())
            "open" -> JSONObject().put("ticket", UUID.randomUUID().toString())
                .put("size", bytes.size).put("mimeType", "image/webp")
            "stream-read" -> withContext(Dispatchers.Default) {
                val start = body.getInt("offset")
                val end = minOf(bytes.size, start + body.getInt("maxBytes"))
                Base64.getEncoder().encodeToString(bytes.copyOfRange(start, end))
            }
            "close" -> JSONObject()
            else -> error("Unexpected action")
        }
    }
    return part to rpc
}
