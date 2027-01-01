package dev.armyja.cindylite.ui

import dev.armyja.cindylite.tasks.PluginAsset
import dev.armyja.cindylite.tasks.PluginBundle
import org.junit.Assert.*
import org.junit.Test

class PluginResourcesTest {
    private val style = PluginAsset("text/css; charset=utf-8", "body{margin:0}".toByteArray())
    private fun local(content: String) = PluginResources(PluginBundle("panel/index.html", mapOf(
        "panel/index.html" to PluginAsset("text/html; charset=utf-8", content.toByteArray()),
        "theme.css" to style,
        "other.css" to PluginAsset("text/html", byteArrayOf()),
        "secret.json" to PluginAsset("application/json", byteArrayOf()),
        "boot.js" to PluginAsset("text/javascript", byteArrayOf())
    )))

    @Test fun sameBundleAssetsOnlyWithNoScriptAndNoAccountSharing() {
        val resources = local("<main>Panel</main>")
        val other = local("<main>Panel</main>")
        val origin = resources.base.substringBefore("/panel")
        assertSame(style, resources.lookup("$origin/theme.css?v=1"))
        assertNull(other.lookup("$origin/theme.css"))
        assertNull(resources.lookup("https://example.org/theme.css"))
        assertNull(resources.lookup("file:///theme.css"))
        assertNull(resources.lookup("content://example/theme.css"))
        assertNull(resources.lookup("$origin/other.css"))
        assertNull(resources.lookup("$origin/secret.json"))
        assertNull(resources.lookup("$origin/boot.js"))
        assertNull(resources.lookup(resources.base))
    }

    @Test fun pageHasLocalPolicyBeforeTheFirstContentAndSupportsDarkMode() {
        val page = local("<p>Panel</p>").document(true)!!
        assertTrue(page.indexOf("default-src 'none'") in 0 until page.indexOf("<p>Panel"))
        assertTrue(page.contains("form-action 'none'"))
        assertTrue(page.contains("color-scheme:dark"))
    }

    @Test fun scriptOnlyDocumentsAndBlankPlaceholdersHaveANativeFallback() {
        assertNull(local("<HEAD><title>Page</title></HEAD><div id='root'></div><script>app()</script>").document(false))
        assertNull(local("<!-- note --><style>.a {color:red}</style>").document(false))
        assertTrue(hasStaticBody("<body><img src='one.png'></body>"))
        assertTrue(hasStaticBody("<body><h1>页面</h1></body>"))
    }
}
