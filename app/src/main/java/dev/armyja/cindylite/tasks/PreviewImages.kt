package dev.armyja.cindylite.tasks

/** Process-local attachment bytes. Disk stores a separately encoded, reduced preview only. */
internal class PreviewImages(private val maxBytes: Int = 8 * 1024 * 1024) {
    private data class Key(val room: RecentHistory.Key, val id: String)
    private val images = LinkedHashMap<Key, List<TaskAttachment>>(16, .75f, true)
    // Dimensions are much cheaper than decoded media. Retain them across byte evictions
    // but apply exactly the same room/account and clearing boundaries.
    private val sizes = LinkedHashMap<Key, PictureSize>(32, .75f, true)
    private var size = 0

    fun bounds(room: RecentHistory.Key, id: String) = sizes[Key(room, id)]

    fun rememberBounds(room: RecentHistory.Key, id: String, bounds: PictureSize) {
        if (id.isBlank()) return
        sizes[Key(room, id)] = bounds
        if (sizes.size > 256) sizes.remove(sizes.keys.first())
    }

    operator fun get(room: RecentHistory.Key, id: String) =
        if (id.isBlank()) emptyList() else images[Key(room, id)].orEmpty()

    fun put(room: RecentHistory.Key, id: String, files: List<TaskAttachment>) {
        if (id.isBlank()) return
        val key = Key(room, id)
        evictBytes(key)
        val pictures = files.filter { it.mime.startsWith("image/") }
        val bytes = pictures.sumOf { it.bytes.size }
        if (bytes !in 1..maxBytes) return
        size += bytes
        images[key] = pictures
        while (size > maxBytes || images.size > 48) evictBytes(images.keys.first())
    }

    // A decoder can discover the dimensions after insertion. Keep only the geometry
    // on ordinary LRU eviction, never during room/account removal or explicit clear.
    private fun evictBytes(key: Key) {
        val files = images.remove(key) ?: return
        size -= files.sumOf { it.bytes.size }
        if (key.id.startsWith("sent/")) return
        val measured = files.singleOrNull()?.pictureSize ?: return
        val id = key.id.removePrefix("thumb/")
        if (bounds(key.room, id) == null) rememberBounds(key.room, id, measured)
    }

    fun remove(room: RecentHistory.Key) {
        sizes.keys.removeAll { it.room == room }
        for (key in images.keys.filter { it.room == room }) size -= images.remove(key).orEmpty().sumOf { it.bytes.size }
    }

    // Outgoing computer attachments have no retrievable preview ID. Keep those within
    // the normal byte cap when the app goes into the background.
    fun trimDownloads() {
        images.keys.filterNot { it.id.startsWith("sent/") }.forEach(::evictBytes)
    }

    fun clear() {
        sizes.clear()
        images.clear()
        size = 0
    }
}
