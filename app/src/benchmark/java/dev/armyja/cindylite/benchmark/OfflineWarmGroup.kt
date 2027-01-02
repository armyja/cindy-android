package dev.armyja.cindylite.benchmark

import android.graphics.Bitmap
import android.util.Log
import androidx.compose.runtime.*
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import dev.armyja.cindylite.Conversations
import dev.armyja.cindylite.im.ChatApi
import dev.armyja.cindylite.im.PRESET_DASH
import dev.armyja.cindylite.tasks.PreviewDisk
import dev.armyja.cindylite.tasks.RecentHistory
import dev.armyja.cindylite.tasks.Task
import dev.armyja.cindylite.ui.ChatScreen
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import kotlin.math.roundToInt

private class WarmFixture {
    val sample = GroupSample(warm = true)
    var blocked: CompletableDeferred<Unit>? = null
    val api = ChatApi(OkHttpClient.Builder().addInterceptor(sample).build(), { "offline" }) {
        blocked?.await()
        "sample"
    }
}

private fun SemanticsNode.collectPositions(positions: MutableMap<String, Int>) {
    config.getOrNull(SemanticsProperties.Text)?.forEach { value ->
        for (marker in listOf("Anchor 82", "Quote 80", "Quoted row 83", "Tail 84")) {
            if (marker in value.text) positions[marker] = positionInRoot.y.roundToInt()
        }
    }
    for (child in children) child.collectPositions(positions)
}

/** Three real closes and opens. Hold both authenticated reads until the warm frame has drawn.
 * Sample only fixture coordinates. Neither network access nor user data is required. */
@Composable
internal fun OfflineWarmGroup() {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current.applicationContext
    val root = LocalView.current as? RootForTest
    val fixture = remember { WarmFixture() }
    val sample = fixture.sample
    val disk = remember { PreviewDisk(context, scope) }
    val state = remember { Conversations(scope, fixture.api, disk = disk) }
    val task = remember { Task(sample.room.key, sample.room.name, null, "", "", 0L, false, "") }
    var visit by remember { mutableIntStateOf(0) }
    DisposableEffect(state) { onDispose { state.clear() } }
    if (state.target != null) key(visit) {
        ChatScreen(task, state.messages, "", "", state.ready, false, state.loading, false,
            {}, {}, {}, {}, {}, {}, group = state, historyBusy = state.historyBusy)
    }
    LaunchedEffect(root) {
        val group = requireNotNull(sample.room.group)
        val ticket = requireNotNull(disk.ticket(RecentHistory.Key("offline", "cloud", sample.room.key),
            group.id + "/" + sample.mediaId))
        val bitmap = Bitmap.createBitmap(312, 112, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(0xff6285aa.toInt())
        ticket.save(bitmap)?.join()
        state.open(sample.room)
        val seeded = withTimeoutOrNull(3500L) {
            snapshotFlow { state.ready && state.members.isNotEmpty() }.first { it }
            while (state.cachedThumbnail(sample.mediaId) == null) delay(30)
            true
        } == true
        fun positions() = mutableMapOf<String, Int>().also {
            root?.semanticsOwner?.unmergedRootSemanticsNode?.collectPositions(it)
        }
        var ok = seeded
        val results = mutableListOf<String>()
        val offsets = mutableListOf<Int>()
        var compared = 0
        repeat(3) {
            state.close()
            val gate = CompletableDeferred<Unit>()
            fixture.blocked = gate
            state.open(sample.room.copy())
            visit++
            val row = state.line(sample.quotedId)
            val headers = row != null && row.quote?.excerpt == "Quote 80" && row.replyCount == 2 &&
                row.revision == 2L && state.senderAvatar(row) == PRESET_DASH &&
                state.cachedThumbnail(sample.mediaId) != null && state.previewSize(sample.mediaId)?.width == 312
            val held = state.groupLines
            withFrameNanos { }
            withFrameNanos { }
            val before = positions()
            val warm = !state.ready && !state.loading && !state.canMention
            var maxDelta = 0
            val start = withFrameNanos { it }
            do {
                val elapsed = withFrameNanos { it } - start
                if (elapsed > 200_000_000L && !gate.isCompleted) gate.complete(Unit)
                val current = positions()
                for ((marker, y) in before) maxDelta = maxOf(maxDelta, kotlin.math.abs((current[marker] ?: -1000) - y))
            } while (elapsed < 650_000_000L)
            compared += before.size
            offsets += maxDelta
            results += listOf(headers, warm, state.ready, held === state.groupLines).joinToString("") { if (it) "1" else "0" }
            ok = ok && headers && warm && state.ready && held === state.groupLines &&
                before.size == 4 && maxDelta == 0
        }
        Log.i("CindyLiteQA", "warmGroup=$ok seeded=$seeded checks=$results markers=$compared maxDeltaPx=$offsets")
    }
}
