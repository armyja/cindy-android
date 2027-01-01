package dev.armyja.cindylite.benchmark

import android.graphics.Bitmap
import androidx.core.graphics.createBitmap
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.ImageCache
import dev.armyja.cindylite.ChatVisit
import dev.armyja.cindylite.tasks.*
import dev.armyja.cindylite.ui.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File

/** Two separate process launches with and without --ez seed true. No network permission. */
@Composable
internal fun OfflineCache(seed: Boolean) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val disk = remember { PreviewDisk(context, scope) }
    val cache = remember { ImageCache(context, disk, scope) {} }
    val url = remember { requireNotNull(buddyAvatarUrl("https://oss.cindy.app/cindy/public/avatar/demo/group.png")) }
    val room = remember { RecentHistory.Key("demo", "cloud", "group/fixture") }
    val stale = remember { requireNotNull(disk.ticket(room, "demo/item")) }
    var image by remember { mutableStateOf<TaskAttachment?>(null) }
    var result by remember { mutableStateOf("") }
    var original by remember { mutableStateOf<TaskAttachment?>(null) }
    val job = cache.clearing
    LaunchedEffect(job) {
        val fixture = withContext(Dispatchers.IO) {
            createBitmap(160, 90).apply { eraseColor(0xff3784c8.toInt()) }
        }
        val data = withContext(Dispatchers.IO) {
            ByteArrayOutputStream().apply { fixture.compress(Bitmap.CompressFormat.PNG, 100, this) }.toByteArray()
        }
        val icons = AvatarFiles(File(context.cacheDir, PUBLIC_AVATAR_FOLDER))
        if (job != null) {
            job.join()
            check(stale.save(fixture) == null)
        } else if (seed) {
            withContext(Dispatchers.IO) { icons.write(url, data, System.currentTimeMillis()) }
            stale.save(fixture)?.join()
        }
        val avatar = withContext(Dispatchers.IO) { icons.read(url, System.currentTimeMillis()) != null }
        val thumb = disk.ticket(room, "demo/item")?.read()
        check(disk.ticket(room.copy(owner = "other"), "demo/item")?.read() == null)
        original = TaskAttachment("sample.png", "image/png", data)
        image = thumb
        result = "group=$avatar preview=${thumb?.pictureSize?.width ?: 0} isolated"
    }
    if (result.isNotEmpty()) Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(result)
        RosterRow(0, 1, "群专属头像", "离线示例", true, false,
            avatar = url.toString().takeIf { image != null }, open = null)
        image?.let { file -> AttachmentPreview(file, original = { original }) }
        val visit = remember { ChatVisit() }
        val sample = remember { "Cindy Lite demo".toByteArray() }
        val item = remember { DeliveredFile("demo", "sample.txt", sample.size.toLong()) }
        val transfers = rememberFileTransfers({ visit }, { _, _, sink, report ->
            withContext(Dispatchers.IO) { sink.write(sample) }
            report(item.size, item.size)
        }, { opened, row, file -> opened === visit && row == "row" && file == item },
            { result = "notice=$it" })
        DeliveredFileCard("fixture", "row", item, transfers, true)
        ImageCacheSetting(cache)
    }
}
