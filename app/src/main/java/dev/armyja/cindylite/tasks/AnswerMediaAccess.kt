package dev.armyja.cindylite.tasks

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.lang.ref.WeakReference

internal const val ANSWER_WIDTH_KEY = "\$width"
internal val answerPictureKinds: Set<String> = setOf("image", "annotate")
internal val answerClipKinds: Set<String> = setOf("video", "audio")
private val workspaceImageExtensions = setOf("png", "jpg", "jpeg", "webp", "gif", "bmp", "heif", "heic", "avif")

/** Reuse the shared answerSource syntax gate and resolve only raster workspace images. */
internal fun resolveAnswerWorkspaceImage(workdir: String?, raw: String): AnswerWorkspaceFile? {
    val ref = AnswerWorkspaceFile.resolve(workdir, raw) ?: return null
    val ext = ref.name.substringAfterLast('.', "").lowercase()
    return ref.takeIf { ext in workspaceImageExtensions }
}

/**
 * Collect free-text `input` bindings and declared `select` option values so arbitrary user
 * typing can never be concatenated into a media `src` (while still permitting inputs inside
 * boolean conditions, filters, or searches, and declared choices/repeat items).
 */
private class CardInputPolicy(card: AnswerCard) {
    val freeInputs = mutableSetOf<String>()
    val selectOptions = mutableMapOf<String, Set<String>>()
    private val formulas = mutableMapOf<String, Any>()

    init {
        fun visit(node: AnswerNode) {
            val props = node.props
            when (node.kind) {
                "input" -> freeInputs.add(props.string("bind") ?: node.id)
                "select" -> {
                    val binding = props.string("bind") ?: node.id
                    val allowed = buildSet {
                        (props.opt("default") as? String)?.let(::add)
                        val options = props.optJSONArray("options")
                        if (options != null) {
                            for (i in 0 until options.length()) {
                                val opt = options.opt(i)
                                when (opt) {
                                    is String -> add(opt)
                                    is JSONObject -> (opt.opt("value") as? String)?.let(::add)
                                }
                            }
                        }
                    }
                    selectOptions[binding] = allowed
                }
                "stat", "text", "heading" -> {
                    val expr = if (props.isNull("value")) props.opt("text") else props.opt("value")
                    if (expr != null) formulas[node.id] = expr
                }
            }
            node.children.forEach(::visit)
        }
        card.roots.forEach(::visit)
    }

    fun allowsSourceExpression(raw: Any?, state: Map<String, Any>): Boolean {
        val visiting = hashSetOf<String>()
        fun check(expr: Any?, depth: Int): Boolean {
            if (depth > 16) return false
            if (expr is String || expr is Number || expr is Boolean || expr == null || expr === JSONObject.NULL) {
                return true
            }
            // Formula.read treats an array as inert data, never as executable expressions.
            // It enforces data length/depth before any repeat element is available.
            if (expr is JSONArray) return true
            if (expr !is JSONObject) return false
            if (expr.has("ref")) {
                val path = expr.opt("ref") as? String ?: return false
                val root = path.substringBefore('.')
                if (root in freeInputs) return false
                selectOptions[root]?.let { allowed ->
                    val resolved = state[root] as? String
                    if (resolved != null && resolved !in allowed) return false
                }
                formulas[root]?.let { formula ->
                    if (!visiting.add(root)) return false
                    return try { check(formula, depth + 1) } finally { visiting.remove(root) }
                }
                return true
            }
            val op = expr.opt("op") as? String ?: return false
            val args = expr.optJSONArray("args") ?: return false
            return when (op) {
                "if" -> args.length() == 3 &&
                    check(args.opt(1), depth + 1) && check(args.opt(2), depth + 1)
                "filter", "search", "sort" -> args.length() >= 1 && check(args.opt(0), depth + 1)
                else -> (0 until args.length()).all { check(args.opt(it), depth + 1) }
            }
        }
        return check(raw, 0)
    }
}

/**
 * Walk [card] using the live [state] (including container visibility, safe repeat bindings,
 * and free-input isolation) to verify that [nodeId] with kind in [allowedKinds] actually
 * resolves to [claimedSrc].
 */
internal fun cardAuthorizesMediaSource(
    card: AnswerCard,
    nodeId: String,
    allowedKinds: Set<String>,
    claimedSrc: String,
    state: Map<String, Any>
): Boolean {
    if (card.incomplete || nodeId.isBlank() || allowedKinds.isEmpty()) return false
    if (!renderableCard(card.roots)) return false
    val normalizedClaim = answerSource(claimedSrc) ?: return false
    val policy = CardInputPolicy(card)

    fun visit(nodes: List<AnswerNode>, current: Map<String, Any>, depth: Int): Boolean {
        if (depth > 16) return false
        for (node in nodes) {
            if (card.resolve(node.props.opt("hidden"), current) == true) continue
            if (node.id == nodeId && node.kind in allowedKinds) {
                val rawSrc = node.props.opt("src")
                if (!policy.allowsSourceExpression(rawSrc, current)) continue
                val resolved = card.resolve(rawSrc, current)
                val normalized = answerSource(resolved) ?: continue
                if (normalized == normalizedClaim) return true
                continue
            }
            when (node.kind) {
                "details" -> {
                    val binding = node.props.string("bind") ?: node.id
                    val open = (current[binding] ?: card.defaults[binding]) == true
                    if (open && visit(node.children, current, depth + 1)) return true
                }
                "tabs" -> {
                    val binding = node.props.string("bind") ?: node.id
                    val tab = (current[binding] ?: card.defaults[binding]) as? String
                    val selected = node.children.find { it.id == tab } ?: node.children.firstOrNull()
                    if (selected != null && visit(listOf(selected), current, depth + 1)) return true
                }
                "repeat" -> {
                    val rawItems = node.props.opt("items")
                    if (!policy.allowsSourceExpression(rawItems, current)) continue
                    val rows = card.resolve(rawItems, current) as? JSONArray ?: continue
                    if (!renderableRepeat(node.children, rows.length())) continue
                    val alias = node.props.string("as") ?: "item"
                    for (index in 0 until rows.length()) {
                        val item = rows.opt(index) ?: JSONObject.NULL
                        val childState = current + (alias to item) + ("itemIndex" to index)
                        if (visit(node.children, childState, depth + 1)) return true
                    }
                }
                else -> if (node.children.isNotEmpty() && visit(node.children, current, depth + 1)) return true
            }
        }
        return false
    }

    return visit(card.roots, state, 1)
}

internal fun matchesWorkspaceImageHeader(bytes: ByteArray, ext: String): String? {
    fun startsWith(value: String, offset: Int = 0): Boolean =
        bytes.size >= offset + value.length && value.indices.all {
            (bytes[offset + it].toInt() and 255) == value[it].code
        }
    return when (ext.lowercase()) {
        "png" -> "image/png".takeIf { startsWith("\u0089PNG\r\n\u001a\n") }
        "jpg", "jpeg" -> "image/jpeg".takeIf { startsWith("\u00ff\u00d8\u00ff") }
        "webp" -> "image/webp".takeIf { bytes.size >= 12 && startsWith("RIFF") && startsWith("WEBP", 8) }
        "gif" -> "image/gif".takeIf { startsWith("GIF87a") || startsWith("GIF89a") }
        "bmp" -> "image/bmp".takeIf { startsWith("BM") }
        "heic", "heif" -> "image/heif".takeIf { bytes.size >= 12 && startsWith("ftyp", 4) }
        "avif" -> "image/avif".takeIf { bytes.size >= 12 && startsWith("ftyp", 4) }
        else -> null
    }
}

/**
 * Controlled original read for a vetted workspace image via the shared answerDownload handle
 * and readComputerFile. Enforces raster header verification and the 8 MiB hard ceiling.
 */
internal suspend fun TaskRpc.readWorkspaceOriginalImage(
    ref: AnswerWorkspaceFile,
    authorized: () -> Boolean
): TaskAttachment? {
    return try {
        val download = answerDownload(ref, TaskAttachment.MAX_BYTES.toLong(), authorized)
        val size = download.file.size.toInt()
        val buffer = object : ByteArrayOutputStream(minOf(size, 64 * 1024)) {
            override fun write(b: Int) {
                if (count >= TaskAttachment.MAX_BYTES) throw IOException()
                super.write(b)
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                if (len > TaskAttachment.MAX_BYTES - count) throw IOException()
                super.write(b, off, len)
            }
        }
        readComputerFile(download.url, download.file, video = false, buffer, authorized) { _, _ -> }
        currentCoroutineContext().ensureActive()
        if (!authorized()) return null
        val bytes = buffer.toByteArray()
        if (bytes.size.toLong() != download.file.size || bytes.size > TaskAttachment.MAX_BYTES) return null
        val mime = matchesWorkspaceImageHeader(bytes, ref.name.substringAfterLast('.', "")) ?: return null
        TaskAttachment(ref.name, mime, bytes).also { it.receivedOriginal = true }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        null
    }
}

/**
 * Bound AnswerMedia implementation scoped to one committed assistant card in one visit.
 * Verifies card provenance (`card.source == source`), uses a WeakReference for the last
 * checked history list so old message lists are never retained, and skips re-walking the
 * tree across chunks while history identity and fields remain unchanged.
 */
internal class ScopedAnswerMedia(
    private val address: AnswerAddress,
    private val source: String,
    private val card: AnswerCard,
    private val isSessionCurrent: () -> Boolean,
    private val history: () -> List<Message>,
    private val fields: () -> Map<String, Any>,
    private val workdir: String?,
    private val readManagedPicture: suspend (String, Boolean, (String, String) -> Boolean) -> TaskAttachment?,
    private val readWorkspacePicture: suspend (AnswerWorkspaceFile, Boolean, () -> Boolean) -> TaskAttachment?,
    private val readClip: suspend (String, String, String?, OutputStream, () -> Boolean, (Long, Long) -> Unit) -> Unit
) : AnswerMedia {
    private var verifiedHistory: WeakReference<List<Message>>? = null
    private var verifiedFields: Map<String, Any>? = null
    private var verifiedClaim: Triple<String, Set<String>, String>? = null

    private fun cardMatchesSource(): Boolean =
        !card.incomplete && source.isNotEmpty() && card.source == source

    @Synchronized
    private fun authorized(nodeId: String, allowedKinds: Set<String>, claimedSrc: String): Boolean {
        if (!isSessionCurrent() || !cardMatchesSource()) return false
        val currentHistory = history()
        if (verifiedHistory?.get() !== currentHistory) {
            if (!address.matches(currentHistory, source)) return false
            verifiedHistory = WeakReference(currentHistory)
            verifiedClaim = null
        }
        val normalized = answerSource(claimedSrc) ?: return false
        val currentFields = fields()
        val claim = Triple(nodeId, allowedKinds, normalized)
        if (verifiedClaim != claim || verifiedFields != currentFields) {
            if (!cardAuthorizesMediaSource(card, nodeId, allowedKinds, normalized, currentFields)) {
                return false
            }
            verifiedClaim = claim
            verifiedFields = currentFields
        }
        return true
    }

    override suspend fun picture(nodeId: String, src: String, thumbnail: Boolean): TaskAttachment? {
        val normalized = answerSource(src) ?: return null
        if (!authorized(nodeId, answerPictureKinds, normalized)) return null
        return when {
            isManagedImageUrl(normalized) -> readManagedPicture(normalized, thumbnail) { id, url ->
                id == address.task.id && url == normalized && authorized(nodeId, answerPictureKinds, normalized)
            }
            else -> {
                val ref = resolveAnswerWorkspaceImage(workdir, normalized) ?: return null
                readWorkspacePicture(ref, thumbnail) {
                    authorized(nodeId, answerPictureKinds, normalized)
                }
            }
        }
    }

    override suspend fun play(
        nodeId: String,
        kind: String,
        src: String,
        output: OutputStream,
        progress: (Long, Long) -> Unit
    ) {
        if (kind !in answerClipKinds) throw IOException()
        val normalized = answerSource(src) ?: throw IOException()
        val exactKind = setOf(kind)
        if (!authorized(nodeId, exactKind, normalized)) throw IOException()
        readClip(kind, normalized, workdir, output, {
            authorized(nodeId, exactKind, normalized)
        }, progress)
    }
}
