package dev.armyja.cindylite.benchmark

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.tasks.PluginAsset
import dev.armyja.cindylite.tasks.PluginBundle
import dev.armyja.cindylite.ui.PluginDocument

/** The offline variant has no internet permission or desktop connection. */
@Composable
internal fun OfflinePlugin() {
    val bundle = remember {
        val html = """
            <!doctype html><html><head><link rel="stylesheet" href="style.css"></head>
            <body><h2>离线插件</h2><p id="status">仅预览</p>
            <script>document.querySelector('#status').textContent = 'Unexpected script'</script>
            <a href="https://example.org">链接</a>
            <details><summary>说明</summary>本地内容</details>
            </body></html>
        """.trimIndent()
        val css = "body{font-family:sans-serif}h2{color:#3264b0}p:after{content:' · 已加载样式'}"
        PluginBundle("sample/index.html", mapOf(
            "sample/index.html" to PluginAsset("text/html", html.toByteArray()),
            "sample/style.css" to PluginAsset("text/css", css.toByteArray())
        ))
    }
    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Text("Cindy Lite")
        PluginDocument(bundle, Modifier.fillMaxWidth().weight(1f))
    }
}
