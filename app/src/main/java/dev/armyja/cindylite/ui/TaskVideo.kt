package dev.armyja.cindylite.ui

import android.media.AudioAttributes
import android.media.MediaPlayer
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.MAX_VIDEO_BYTES
import dev.armyja.cindylite.tasks.VideoFormat
import dev.armyja.cindylite.tasks.VideoLimit
import dev.armyja.cindylite.tr
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.OutputStream

internal typealias VideoDownload = suspend (OutputStream, (Long, Long) -> Unit) -> Unit

/** Unlink before the first byte arrives. Only open descriptors can see the video, even if
 * Android kills this process mid-download. Both the peer and player belong to the dialog. */
internal suspend fun stageVideo(
    directory: File, load: VideoDownload, progress: (Long, Long) -> Unit,
    prepared: (FileInputStream) -> Unit
) {
    val caller = currentCoroutineContext().minusKey(Job)
    withContext(Dispatchers.IO) {
        val temp = File.createTempFile("clip-", ".tmp", directory)
        try {
            temp.outputStream().use { sink ->
                temp.inputStream().use { source ->
                    if (!temp.delete()) throw IOException()
                    withContext(caller) {
                        withTimeoutOrNull(180_000L) { load(sink, progress) } ?: throw IOException()
                        ensureActive()
                        prepared(source)
                    }
                }
            }
        } finally {
            temp.delete()
        }
    }
}

@Composable
internal fun TaskVideoDialog(name: String, dismiss: () -> Unit, download: VideoDownload) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var retry by remember { mutableIntStateOf(0) }
    var position by rememberSaveable { mutableIntStateOf(0) }
    var play by rememberSaveable { mutableStateOf(true) }
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        key(retry) {
            val player = remember { MediaPlayer() }
            var percent by remember { mutableIntStateOf(0) }
            var failure by remember { mutableStateOf<Int?>(null) }
            var duration by remember { mutableIntStateOf(0) }
            var ratio by remember { mutableFloatStateOf(1f) }
            var visible by remember { mutableStateOf(false) }
            var surface by remember { mutableStateOf(false) }
            val playing = visible && surface && play && duration > 0 && failure == null
            DisposableEffect(player, lifecycle) {
                val observer = LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_RESUME) visible = true
                    if (event == Lifecycle.Event.ON_PAUSE) {
                        visible = false
                        if (duration > 0 && failure == null) {
                            player.pause()
                            position = player.currentPosition
                        }
                    }
                }
                lifecycle.addObserver(observer)
                player.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
                player.setOnErrorListener { _, _, _ ->
                    failure = R.string.video_unsupported
                    true
                }
                player.setOnCompletionListener {
                    play = false
                    position = 0
                }
                player.setOnPreparedListener {
                    if (it.videoWidth <= 0 || it.videoHeight <= 0 || it.duration <= 0) {
                        failure = R.string.video_unsupported
                    } else {
                        ratio = it.videoWidth.toFloat() / it.videoHeight
                        duration = it.duration
                        if (position > 0) it.seekTo(position.coerceAtMost(duration).toLong(), MediaPlayer.SEEK_CLOSEST)
                    }
                }
                onDispose {
                    lifecycle.removeObserver(observer)
                    player.release()
                }
            }
            LaunchedEffect(player) {
                try {
                    stageVideo(context.cacheDir, download, { done, total ->
                        percent = (done * 100 / total).toInt()
                    }) { source ->
                        player.setDataSource(source.fd)
                        player.prepareAsync()
                    }
                    if (withTimeoutOrNull(15_000L) {
                        snapshotFlow { duration > 0 || failure != null }.first { it }
                    } == null) failure = R.string.video_failed
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    failure = when (e) {
                        is VideoFormat -> R.string.video_unsupported
                        is VideoLimit -> R.string.video_limit
                        else -> R.string.video_failed
                    }
                }
            }
            var dragging by remember { mutableStateOf(false) }
            LaunchedEffect(playing) {
                if (duration <= 0 || failure != null) return@LaunchedEffect
                if (!playing) {
                    if (player.isPlaying) player.pause()
                    return@LaunchedEffect
                }
                player.start()
                while (isActive && failure == null && play && visible) {
                    delay(250)
                    if (!dragging && failure == null && play && visible) position = player.currentPosition
                }
            }
            Column(Modifier.fillMaxSize().background(Color.Black).safeDrawingPadding()) {
                Row(Modifier.fillMaxWidth().padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(name, Modifier.weight(1f), color = Color.White, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                    IconButton(onClick = dismiss) { Icon(Icons.Rounded.Close, tr(R.string.lite_close), tint = Color.White) }
                }
                Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    val problem = failure
                    if (problem != null) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(if (problem == R.string.video_limit) tr(problem, MAX_VIDEO_BYTES / 1048576)
                                else tr(problem), color = Color.White)
                            if (problem != R.string.video_limit) OutlinedButton(onClick = {
                                position = 0
                                play = true
                                retry++
                            }) { Text(tr(R.string.chat_retry), color = Color.White) }
                        }
                    } else if (duration == 0) {
                        Text(tr(R.string.video_receiving, percent), color = Color.White)
                    } else {
                        AndroidView(factory = { ctx ->
                            SurfaceView(ctx).apply {
                                holder.addCallback(object : SurfaceHolder.Callback {
                                    override fun surfaceCreated(holder: SurfaceHolder) {
                                        player.setDisplay(holder)
                                        surface = true
                                    }
                                    override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) = Unit
                                    override fun surfaceDestroyed(holder: SurfaceHolder) {
                                        surface = false
                                    }
                                })
                            }
                        }, modifier = Modifier.aspectRatio(ratio))
                    }
                }
                if (duration > 0 && failure == null) {
                    Row(Modifier.fillMaxWidth().padding(end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { play = !play }) {
                            Icon(if (play) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                tr(if (play) R.string.video_pause else R.string.video_play), tint = Color.White)
                        }
                        Slider(position.toFloat(), {
                            dragging = true
                            position = it.toInt()
                        }, Modifier.weight(1f), valueRange = 0f..duration.toFloat(), onValueChangeFinished = {
                            player.seekTo(position.toLong(), MediaPlayer.SEEK_CLOSEST)
                            dragging = false
                        })
                        Text(videoTime(position) + " / " + videoTime(duration), color = Color.White,
                            style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
    }
}

private fun videoTime(ms: Int) = (ms / 60000).toString() + ":" + (ms / 1000 % 60).toString().padStart(2, '0')
