package dev.armyja.cindylite

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.armyja.cindylite.tasks.PreviewDisk
import dev.armyja.cindylite.ui.avatarDiskBytes
import dev.armyja.cindylite.ui.clearBuddyAvatarCache
import dev.armyja.cindylite.ui.clearShares
import dev.armyja.cindylite.ui.shareCacheBytes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch

/** Only generated thumbnails and temporary shares. Drafts, downloads and sign-in live elsewhere. */
internal class ImageCache(
    context: Context,
    private val disk: PreviewDisk,
    private val scope: CoroutineScope,
    private val clearMemory: () -> Unit
) {
    private val app = context.applicationContext
    var clearing by mutableStateOf<Job?>(null)
        private set

    init { scope.launch { shareCacheBytes(app) } }

    suspend fun bytes(): Long = disk.bytes() + avatarDiskBytes(app) + shareCacheBytes(app)

    fun clear() {
        if (clearing?.isActive == true) return
        clearMemory()
        val jobs = clearBuddyAvatarCache(app) + disk.remove()
        clearing = scope.launch {
            clearShares(app)
            jobs.joinAll()
        }
    }
}
