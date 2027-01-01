package dev.armyja.cindylite.ui

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import dev.armyja.cindylite.tasks.MAX_DELIVERED_FILE_BYTES
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.io.OutputStream

class OutgoingProvider : FileProvider()

private const val SHARE_LIFETIME = 60L * 60 * 1000
private const val MAX_SHARES = 6
private val shareLock = Mutex()

internal fun outgoingName(name: String): Boolean = name.isNotBlank() && name != "." && name != ".." &&
    name.toByteArray().size <= 255 && name.none {
        it.isISOControl() || it.category == CharCategory.FORMAT || it in "/\\:" || it in '\u2028'..'\u202e'
    }

internal fun fileMime(name: String): String =
    MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
        ?: "application/octet-stream"

private fun shareDir(context: Context) = File(context.cacheDir, "outgoing-shares")

/** Never grant access to the camera or download directory. Files still being written have no URI. */
internal fun pruneShares(dir: File, now: Long, reserve: Long = 0): Long {
    var size = 0L
    var count = 0
    for (item in dir.listFiles()?.sortedByDescending { it.lastModified() }.orEmpty()) {
        val length = item.length()
        if (now - item.lastModified() !in 0L until SHARE_LIFETIME || length <= 0 ||
            count >= MAX_SHARES - (if (reserve > 0) 1 else 0) || length + size + reserve > MAX_DELIVERED_FILE_BYTES) {
            item.delete()
        } else {
            count++
            size += length
        }
    }
    return size
}

internal suspend fun shareCacheBytes(context: Context): Long = withContext(Dispatchers.IO) {
    shareLock.withLock { pruneShares(shareDir(context), System.currentTimeMillis()) }
}

internal suspend fun clearShares(context: Context) = withContext(Dispatchers.IO) {
    shareLock.withLock {
        val folder = shareDir(context)
        folder.listFiles()?.forEach { it.delete() }
        folder.delete()
    }
}

/** Stream directly to one bounded temporary file. The caller must recheck the visit before publishing. */
internal suspend fun stageShare(
    dir: File, name: String, expected: Long, receive: suspend (OutputStream) -> Unit,
    publish: (File) -> Unit
) {
    if (!outgoingName(name) || expected !in 1..MAX_DELIVERED_FILE_BYTES) throw IOException()
    val caller = currentCoroutineContext().minusKey(Job)
    withContext(Dispatchers.IO) {
        shareLock.withLock {
            if (!dir.isDirectory && !dir.mkdirs()) throw IOException()
            pruneShares(dir, System.currentTimeMillis(), expected)
            val extension = name.substringAfterLast('.', "").takeIf { it.matches(Regex("[A-Za-z0-9]{1,12}")) } ?: "bin"
            val file = File.createTempFile("out-", ".$extension", dir)
            var issued = false
            try {
                file.outputStream().use { sink ->
                    withContext(caller) { receive(sink) }
                    if (sink.channel.size() != expected) throw IOException()
                }
                withContext(caller) {
                    ensureActive()
                    publish(file)
                    issued = true
                }
            } finally {
                if (!issued) file.delete()
            }
        }
    }
}

internal suspend fun shareFile(
    context: Context, name: String, size: Long, mime: String,
    authorized: () -> Boolean, receive: suspend (OutputStream) -> Unit
) {
    if (!authorized()) throw IOException()
    stageShare(shareDir(context), name, size, receive) { file ->
        if (!authorized()) throw IOException()
        val uri = FileProvider.getUriForFile(context, context.packageName + ".outgoing", file, name)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri(name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, null))
    }
}
