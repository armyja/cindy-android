package dev.armyja.cindylite.benchmark

import android.util.Log
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import dev.armyja.cindylite.tasks.*
import dev.armyja.cindylite.ui.WorkerPreviewScreen
import kotlinx.coroutines.delay

/** Two runs separated by an actual process stop. Only the isolated benchmark app owns this key. */
@Composable
internal fun OfflineHistory(restart: Boolean, done: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val member = remember {
        WorkerMember("sample", "local", "developer", "测试成员", "idle", "sample", null,
            "本地缓存测试", null, null, null, WorkerTarget.Local("local"))
    }
    val sample = remember { Message("demo", "assistant", "已恢复上次的内容", 100) }
    var preview by remember { mutableStateOf(WorkerPreview(1L, "lead", member, member.target, "缓存测试")) }
    WorkerPreviewScreen(preview, listOf(member), done, {}, {})
    LaunchedEffect(Unit) {
        val cache = HistoryDisk.create(context, this)
        val task = RecentHistory.Key("test-account", "sample-host", "lead")
        val worker = checkNotNull(task.forWorker(member))
        val entry = checkNotNull(cache.ticket(worker, true))
        val parent = checkNotNull(cache.ticket(task, true))
        if (!restart) {
            entry.save(listOf(sample), 0L)?.join()
            parent.save(listOf(sample.copy(text = "上次任务")), 0L)?.join()
        }
        val rows = entry.restore(0L)
        val restored = rows == listOf(sample) && parent.restore(0L).singleOrNull()?.text == "上次任务"
        val isolated = cache.ticket(worker.copy(owner = "other"), true)?.restore(0L)?.isEmpty() == true &&
            cache.ticket(worker, false)?.restore(0L)?.isEmpty() == true && entry.restore(200L).isEmpty()
        preview = preview.copy(messages = rows)
        delay(650)
        val cleared = if (!restart) null else {
            cache.remove().join()
            cache.ticket(worker, true)?.restore(0L)?.isEmpty() == true && cache.size() == 0L && !entry.valid()
        }
        Log.i("CindyLiteQA", "history=${restored && isolated && cleared != false} restart=$restart " +
            "restored=$restored isolated=$isolated cleared=$cleared")
        done()
    }
}
