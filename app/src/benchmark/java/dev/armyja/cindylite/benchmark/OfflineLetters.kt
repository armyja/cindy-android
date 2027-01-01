package dev.armyja.cindylite.benchmark

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.tasks.*
import dev.armyja.cindylite.ui.*
import org.json.JSONObject

/** --ez letters true. No account, transport or cloud requests. */
@Composable
internal fun OfflineLetters() {
    val rows = remember {
        fun received(id: String, origin: JSONObject, text: String) = requireNotNull(
            JSONObject().put("id", id).put("role", "user").put("content", text)
                .put("clientId", "client-$id").put("agentMeta", JSONObject()
                    .put("origin", origin.put("kind", "session"))).message()
        )
        val mirror = requireNotNull(trustedMirrorSessionMessage(
            "〔来自伙伴「飞鸟」〕\n没有可验证的会话 ID。", true, true, "human", true))
        listOf(
            Message("own", "user", "〔来自伙伴「飞鸟」〕\n我输入的示例文字", 1L),
            received("task", JSONObject().put("senderSessionTitle", "检查接口")
                .put("senderSessionId", "second::source").put("senderMessageClientId", "original"),
                "正在核对 **返回值** 和 `status`。\n第二行\n第三行\n第四行\n最后一行"),
            Message("mirrored", "session", mirror.text, 2L, sessionOrigin = mirror.origin),
            received("buddy", JSONObject().put("senderBotId", "writer").put("senderBotName", "青禾")
                .put("senderSessionId", "local"), "本次检查已完成。")
        )
    }
    var opened by remember { mutableStateOf<SessionRoute?>(null) }
    val actions: LetterActions = remember {
        { _, origin ->
            origin.resolveSource("first", false, { emptyMap() }, { emptyList() })?.let { route ->
                { opened = route }
            }
        }
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        val target = opened
        if (target == null) {
            Text("来信与用户输入", Modifier.padding(vertical = 10.dp))
            CompositionLocalProvider(LocalLetterActions provides actions) {
                Timeline(rows, "", false, false, false, true, {}, Modifier.fillMaxSize(), null,
                    null, null, false, false, null, null, null, stateKey = "offline-letters")
            }
        } else {
            BackHandler { opened = null }
            val ref = target.reference
            Text(listOfNotNull(if (target.buddy) "伙伴" else "任务", ref.deviceId, ref.sessionId,
                ref.messageId).joinToString(" · "))
            TextButton(onClick = { opened = null }) { Text("返回来信") }
        }
    }
}
