package dev.armyja.cindylite.benchmark

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import dev.armyja.cindylite.tasks.*
import dev.armyja.cindylite.ui.FilePill
import dev.armyja.cindylite.ui.TaskVideoDialog
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

/** Generated silent YUV frames only. No camera, storage permission or remote device. */
@Composable
internal fun OfflineVideo() {
    val directory = LocalContext.current.cacheDir
    val file = remember {
        val item = JSONObject().put("name", "clip.mp4").put("path", "/mock/cc-agent/images/demo/clip.mp4")
        val body = JSONObject().put("files", JSONArray().put(item))
        JSONObject().put("id", "row").put("sessionId", "demo").put("role", "user").put("content", body)
            .message()!!.attachments.single()
    }
    var open by rememberSaveable { mutableStateOf(false) }
    var portrait by rememberSaveable { mutableStateOf(false) }
    var fail by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize(), Arrangement.Center, Alignment.CenterHorizontally) {
        Text("Landscape")
        FilePill(file, true, false) { portrait = false; open = true }
        Text("Portrait")
        FilePill(file.copy(name = "portrait.mp4"), true, false) { portrait = true; open = true }
        Text("Retry")
        FilePill(file.copy(name = "retry.mp4"), true, false) { fail = true; open = true }
    }
    if (open) TaskVideoDialog(file.name, { open = false }) { sink, progress ->
        if (fail) {
            fail = false
            throw IOException()
        }
        withContext(Dispatchers.IO) {
            val sample = File.createTempFile("sample-", ".mp4", directory)
            try {
                encode(sample, if (portrait) 144 else 256, if (portrait) 256 else 144)
                sample.inputStream().use { it.copyTo(sink) }
                progress(sample.length(), sample.length())
            } finally {
                sample.delete()
            }
        }
    }
}

internal suspend fun encode(file: File, width: Int, height: Int) {
    val format = MediaFormat.createVideoFormat("video/avc", width, height).apply {
        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
        setInteger(MediaFormat.KEY_FRAME_RATE, 10)
        setInteger(MediaFormat.KEY_BIT_RATE, 150_000)
        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
    }
    val encoder = MediaCodec.createEncoderByType("video/avc")
    try {
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        encoder.start()
        val muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            val info = MediaCodec.BufferInfo()
            val frame = ByteArray(width * height * 3 / 2) { 128.toByte() }
            var track = -1
            var next = 0
            while (true) {
                currentCoroutineContext().ensureActive()
                val input = if (next <= 200) encoder.dequeueInputBuffer(1000) else -1
                if (input >= 0) {
                    val done = next == 200
                    if (!done) {
                        frame.fill((32 + next % 160).toByte(), 0, width * height)
                        encoder.getInputBuffer(input)!!.put(frame)
                    }
                    encoder.queueInputBuffer(input, 0, if (done) 0 else frame.size, next * 100_000L,
                        if (done) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                    next++
                }
                val index = encoder.dequeueOutputBuffer(info, 2000)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    track = muxer.addTrack(encoder.outputFormat)
                    muxer.start()
                } else if (index >= 0) {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        muxer.writeSampleData(track, encoder.getOutputBuffer(index)!!, info)
                    }
                    encoder.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
            muxer.stop()
        } finally {
            muxer.release()
        }
    } finally {
        encoder.release()
    }
}
