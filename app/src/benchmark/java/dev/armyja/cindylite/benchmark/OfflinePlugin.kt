package dev.armyja.cindylite.benchmark

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.tasks.PluginAsset
import dev.armyja.cindylite.tasks.PluginBundle
import dev.armyja.cindylite.tasks.PluginPageSession
import dev.armyja.cindylite.ui.PluginDrafts
import dev.armyja.cindylite.ui.PluginSurfaceScreen
import java.util.Base64
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

/** Exercise the real embedded view and native consent UI with no account, network or plugin. */
@Composable
internal fun OfflinePlugin() {
    val page = remember { SamplePanel() }
    val drafts = remember { PluginDrafts() }
    var showing by remember { mutableStateOf(true) }
    Column(Modifier.fillMaxSize().padding(10.dp)) {
        Text("Demo · " + page.summary)
        if (showing) PluginSurfaceScreen(
            heading = "面板", source = "离线插件 · 模拟电脑", drafts = drafts,
            current = { showing }, exit = { showing = false },
            openTask = { if (it == "demo-session") page.summary = "已定位模拟任务" }
        ) { active, use ->
            if (active()) try { use(page) } finally { page.summary = "会话已关闭" }
        }
    }
}

private class SamplePanel : PluginPageSession {
    override val pageId = "f717a348-b44d-4525-87d7-673e45b5638a"
    override val pluginId = "offline"
    override val surface = "panel"
    override val channels = setOf("panel")
    override val unreadAt = 42L
    var summary by mutableStateOf("离线")
    private var sequence = 0L
    private var prompt: JSONObject? = null
    private val html = """
        <!doctype html><html><head><link rel="stylesheet" href="style.css"></head>
        <body><h2>离线插件</h2>
        <p id="initial">初始化</p>
        <p id="result">等待操作</p>
        <input id="draft" aria-label="草稿" placeholder="草稿">
        <button id="save">暂存</button><button id="read">读取</button>
        <p><button id="notify">请求确认</button><button id="more">子页面</button>
        <button id="task">模拟任务</button></p>
        <script src="app.js"></script></body></html>
    """.trimIndent()
    private val js = """
        const get = id => document.getElementById(id);
        const show = text => {get("result").textContent = text};
        const channel = new BroadcastChannel("panel");
        channel.onmessage = e => show(e.data);
        cindyMobile.onBack(() => {cindyMobile.setNavigation(false, "面板"); show("已返回")});
        cindyMobile.onUnread(v => cindyMobile.contentRendered(v));
        get("notify").onclick = () => {channel.postMessage("sample"); show("已提交模拟请求")};
        get("more").onclick = () => {cindyMobile.setNavigation(true,"子页面"); show("可返回")};
        get("task").onclick = () => cindyMobile.openTask("demo-session");
        get("save").onclick = async () => {await cindyMobile.writeDraft("a", get("draft").value); show("已暂存")};
        get("read").onclick = async () => show("草稿 " + await cindyMobile.readDraft("a"));
        Promise.all([fetch("/kv").then(r=>r.text()), fetch("data.json").then(r=>r.json()),
          fetch("https://example.invalid/denied").then(()=>"意外放行",()=>"已隔离")
        ]).then(([api,data,check])=>{get("initial").textContent=[api,data.status,check].join(" · ")})
          .catch(()=>{get("initial").textContent="读取失败"});
    """.trimIndent()
    private val css = """
        body {font:18px sans-serif; margin:16px}
        button,input {font:inherit; padding:10px; margin:4px; border-radius:12px}
        input {width:36%} h2 {color:#5283cf} #initial:after {content:' · CSS'}
    """.trimIndent()
    override val bundle = PluginBundle("sample/index.html", mapOf(
        "sample/index.html" to PluginAsset("text/html", html.toByteArray()),
        "sample/style.css" to PluginAsset("text/css", css.toByteArray()),
        "sample/app.js" to PluginAsset("text/javascript", js.toByteArray()),
        "sample/data.json" to PluginAsset("application/json", """{"status":"静态资源"}""".toByteArray())
    ))

    override suspend fun fetch(path: String, method: String, body: String?, offset: Long?, revision: String?): JSONObject {
        check(path == "/kv" && method == "GET" && offset == null && body == null)
        delay(80)
        return JSONObject().put("mime", "text/plain").put("status", 200)
            .put("base64", Base64.getEncoder().encodeToString("动态数据".toByteArray()))
    }

    override suspend fun post(channel: String, data: Any?) {
        check(channel in channels && data == "sample")
        sequence++
        prompt = JSONObject().put("pluginId", pluginId).put("id", "prompt-$sequence")
            .put("title", "更改模拟值").put("body", "仅影响本次离线演示。")
            .put("danger", false).put("expiresAt", System.currentTimeMillis() + 60_000L)
        summary = "收到模拟请求"
    }

    override suspend fun poll(after: Long): JSONObject {
        val events = JSONArray()
        val confirms = JSONArray()
        prompt?.also { confirms.put(it) }
        if (sequence > after && prompt == null) events.put(JSONObject()
            .put("sequence", sequence).put("channel", "panel").put("data", "事件已送达 " + sequence))
        return JSONObject().put("events", events).put("confirms", confirms)
            .put("notifications", JSONArray()).put("unreadAt", unreadAt)
    }

    override suspend fun answer(confirmId: String, confirmed: Boolean) {
        check(prompt?.getString("id") == confirmId)
        prompt = null
        summary = if (confirmed) "已允许模拟请求" else "已拒绝模拟请求"
    }

    override suspend fun seen(seenAt: Long) { check(seenAt == unreadAt) }
    override suspend fun acknowledgeTask(intentId: String) = error("No native intent")
}
