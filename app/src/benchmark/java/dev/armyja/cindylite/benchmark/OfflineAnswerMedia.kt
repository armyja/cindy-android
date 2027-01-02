package dev.armyja.cindylite.benchmark

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.AnswerMedia
import dev.armyja.cindylite.tasks.CardSegment
import dev.armyja.cindylite.tasks.TaskAttachment
import dev.armyja.cindylite.ui.InlineAnswer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

private val photo = "cindy-media://blobs/" + "c".repeat(64) + ".webp"
private const val second = "samples/dash.webp"

private val mediaCard = CardSegment("""
    {"version":1,"seq":1,"op":"create","id":"pair","kind":"grid","props":{"columns":2}}
    {"seq":2,"op":"create","id":"one","parent":"pair","kind":"image","props":{"src":"$photo","alt":"头像一","caption":"第一张图片"}}
    {"seq":3,"op":"create","id":"two","parent":"pair","kind":"image","props":{"src":{"op":"if","args":[true,"$second","$photo"]},"alt":"头像二","caption":"第二张图片"}}
    {"seq":4,"op":"create","id":"vector","kind":"svg","props":{"viewBox":[0,0,320,60],"label":"图形示例","shapes":[{"type":"rect","width":320,"height":60,"rx":10,"fill":"primary","opacity":0.08},{"type":"circle","cx":32,"cy":30,"r":15},{"type":"path","d":"M 56 30 L 120 30 M 114 24 L 120 30 L 114 36","fill":"none","stroke":"secondary","strokeWidth":2},{"type":"text","x":140,"y":36,"text":"Cindy Lite","fontSize":18,"fontWeight":600},{"type":"polygon","points":"264,16 294,30 264,44","fill":"tertiary"}]}}
    {"seq":5,"op":"create","id":"player","kind":"row","props":{"mobileColumns":2}}
    {"seq":6,"op":"create","id":"movie","parent":"player","kind":"video","props":{"src":"samples/motion.mp4","alt":"无声视频","caption":"视频样例"}}
    {"seq":7,"op":"create","id":"quiet","parent":"player","kind":"audio","props":{"src":"samples/quiet.wav","alt":"静音片段","caption":"音频样例"}}
    {"seq":8,"op":"create","id":"pair2","kind":"row","props":{}}
    {"seq":9,"op":"create","id":"annotated","parent":"pair2","kind":"annotate","props":{"src":"$photo","alt":"标注图片","bind":"marks","caption":"已标注的图片","default":[{"id":"A1","type":"box","x":0.22,"y":0.32,"w":0.54,"h":0.36}]}}
    {"seq":10,"op":"create","id":"retry","parent":"pair2","kind":"image","props":{"src":"$second","alt":"重试图片","caption":"加载重试"}}
""".trimIndent(), true)

/** Real card, player and photo viewer. Fixture data never leaves the test process. */
@Composable
internal fun OfflineAnswerMedia() {
    val context = LocalContext.current
    val reader = remember(context) {
        object : AnswerMedia {
            var failOnce = true
            override suspend fun picture(nodeId: String, src: String, thumbnail: Boolean): TaskAttachment? {
                if (nodeId == "retry" && failOnce) {
                    failOnce = false
                    throw IOException()
                }
                if (thumbnail) delay(320)
                val id = when (src) {
                    photo -> R.drawable.avatar_preset_cindy
                    second -> R.drawable.avatar_preset_dash
                    else -> return null
                }
                return withContext(Dispatchers.IO) {
                    TaskAttachment("sample.webp", "image/webp", context.resources.openRawResource(id).use {
                        it.readBytes()
                    }).also { it.receivedOriginal = !thumbnail }
                }
            }

            override suspend fun play(
                nodeId: String, kind: String, src: String, output: OutputStream,
                progress: (Long, Long) -> Unit
            ) {
                withContext(Dispatchers.IO) {
                    if (nodeId == "quiet" && kind == "audio" && src == "samples/quiet.wav") {
                        val bytes = 8000 * 2 * 5
                        val wave = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN)
                        wave.put("RIFF".toByteArray()).putInt(36 + bytes).put("WAVEfmt ".toByteArray())
                            .putInt(16).putShort(1).putShort(1).putInt(8000).putInt(16000)
                            .putShort(2).putShort(16).put("data".toByteArray()).putInt(bytes)
                        output.write(wave.array())
                    } else if (nodeId == "movie" && kind == "video" && src == "samples/motion.mp4") {
                        val temp = File.createTempFile("sample-", ".mp4", context.cacheDir)
                        try {
                            encode(temp, 256, 144)
                            temp.inputStream().use { it.copyTo(output) }
                        } finally {
                            temp.delete()
                        }
                    } else throw IOException()
                }
            }
        }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        InlineAnswer(mediaCard, false, null, mediaOverride = reader)
    }
}
