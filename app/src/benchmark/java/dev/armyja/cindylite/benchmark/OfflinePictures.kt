package dev.armyja.cindylite.benchmark

import android.graphics.Bitmap
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.tasks.PictureSize
import dev.armyja.cindylite.tasks.TaskAttachment
import dev.armyja.cindylite.ui.CloudMedia
import dev.armyja.cindylite.ui.readPictureBounds
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Toggle transport availability without changing the timeline. Compare the marker positions. */
@Composable
internal fun OfflinePictures() {
    var ready by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().padding(12.dp).verticalScroll(rememberScrollState())) {
        Button(onClick = { ready = !ready }) { Text("Toggle images") }
        for ((w, h) in listOf(480 to 180, 160 to 320, 300 to 180)) {
            val key = "$w×$h"
            Text(key)
            val dimensions = PictureSize.of(w, h).takeIf { w != 300 }
            CloudMedia(listOf(key), emptyMap(), ready, w == 160, taskGallery = w == 480,
                sizeOf = { dimensions }) { _, _ ->
                withContext(Dispatchers.Default) {
                    val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    bitmap.eraseColor(when (w) { 160 -> 0xff238a79.toInt(); 480 -> 0xff5474bf.toInt(); else -> 0xff865fbc.toInt() })
                    val data = ByteArrayOutputStream()
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, data)
                    bitmap.recycle()
                    val bytes = data.toByteArray()
                    check(readPictureBounds(bytes) == PictureSize.of(w, h))
                    TaskAttachment("$key.png", "image/png", bytes)
                }
            }
        }
        Text("End images")
    }
}
