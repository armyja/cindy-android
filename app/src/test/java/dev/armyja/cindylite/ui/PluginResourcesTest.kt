package dev.armyja.cindylite.ui

import dev.armyja.cindylite.tasks.PluginAsset
import dev.armyja.cindylite.tasks.PluginBundle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginResourcesTest {
    private val style = PluginAsset("text/css; charset=utf-8", "body{margin:0}".toByteArray())
    private val script = PluginAsset("text/javascript", "window.x=1".toByteArray())
    private val json = PluginAsset("application/json", "{\"ok\":true}".toByteArray())

    private fun html(content: String) =
        PluginAsset("text/html; charset=utf-8", content.toByteArray())

    private fun bundle(
        content: String = "<!doctype html><html><head><script>app()</script></head><body><main>Panel</main></body></html>",
        entry: String = "panel/index.html",
        extra: Map<String, PluginAsset> = emptyMap()
    ): PluginBundle {
        val files = linkedMapOf(
            entry to html(content),
            "theme.css" to style,
            "other.css" to PluginAsset("text/html", byteArrayOf()),
            "bad-charset.css" to PluginAsset("text/css; charset=iso-8859-1", "x".toByteArray()),
            "boot.js" to script,
            "module.mjs" to PluginAsset("text/javascript; charset=utf-8", "export{}".toByteArray()),
            "wrong.js" to PluginAsset("application/javascript", "x".toByteArray()),
            "secret.json" to json,
            "notes.txt" to PluginAsset("text/plain; charset=utf-8", "note".toByteArray()),
            "image.png" to PluginAsset("image/png", byteArrayOf(1, 2, 3)),
            "font.woff2" to PluginAsset("font/woff2", byteArrayOf(4, 5)),
            "unknown.bin" to PluginAsset("application/octet-stream", byteArrayOf(1)),
            "other.html" to html("<p>other</p>"),
            "__lite/plugin-page.js" to script
        )
        files.putAll(extra)
        return PluginBundle(entry, files)
    }

    private fun local(
        content: String = "<!doctype html><html><body><main>Panel</main></body></html>",
        host: String = "lite-test.invalid"
    ) = PluginResources(bundle(content), host)

    @Test fun eachSessionGetsARandomUniqueVirtualHttpsOrigin() {
        val first = PluginResources(bundle())
        val second = PluginResources(bundle())
        val pattern = Regex("https://lite-[a-z0-9-]+\\.invalid")
        assertTrue(pattern.matches(first.origin))
        assertTrue(pattern.matches(second.origin))
        assertFalse(first.origin.endsWith("/"))
        assertTrue(first.origin != second.origin)
        assertEquals("${first.origin}/panel/index.html", first.base)
        assertNull(second.lookup("${first.origin}/theme.css"))
        assertTrue(runCatching { PluginResources(bundle(), "evil.invalid") }.isFailure)
        assertTrue(runCatching { PluginResources(bundle(), "https://lite-test.invalid") }.isFailure)
    }

    @Test fun onlyIndexedSameOriginAssetsWithExpectedMimeAreServed() {
        val resources = local()
        val origin = resources.origin
        assertSame(style, resources.lookup("$origin/theme.css?v=1"))
        assertSame(style, resources.lookup("$origin/panel/theme.css"))
        assertSame(script, resources.lookup("$origin/panel/boot.js"))
        assertSame(script, resources.lookup("$origin/boot.js"))
        assertSame(json, resources.lookup("$origin/secret.json"))
        assertNotNull(resources.lookup("$origin/module.mjs"))
        assertNotNull(resources.lookup("$origin/notes.txt"))
        assertNotNull(resources.lookup("$origin/image.png"))
        assertNotNull(resources.lookup("$origin/font.woff2"))

        assertNull(resources.lookup("$origin/other.css"))
        assertNull(resources.lookup("$origin/panel/other.css"))
        assertNull(resources.lookup("$origin/bad-charset.css"))
        assertNull(resources.lookup("$origin/wrong.js"))
        assertNull(resources.lookup("$origin/unknown.bin"))
        assertNull(resources.lookup("$origin/other.html"))
        assertNull(resources.lookup("$origin/missing.js"))
        assertNull(resources.lookup(resources.base))
        assertNull(resources.lookup("$origin/"))
        assertNull(resources.lookup("$origin/__lite/plugin-page.js"))
        assertNull(resources.lookup("$origin/__lite/evil.js"))

        assertNull(resources.lookup("https://example.org/theme.css"))
        assertNull(resources.lookup("https://lite-other.invalid/theme.css"))
        assertNull(resources.lookup("http://${origin.removePrefix("https://")}/theme.css"))
        assertNull(resources.lookup("file:///theme.css"))
        assertNull(resources.lookup("content://example/theme.css"))
        assertNull(resources.lookup("data:text/css,body{}"))
        assertNull(resources.lookup("$origin@evil.invalid/theme.css"))
        assertNull(resources.lookup("https://user@${origin.removePrefix("https://")}/theme.css"))
        assertNull(resources.lookup("https://${origin.removePrefix("https://")}:444/theme.css"))
        assertNull(resources.lookup("$origin/theme.css#fragment"))
        assertNull(resources.lookup("$origin"))
    }

    @Test fun traversalEncodedSeparatorsAndControlCharactersAreRejected() {
        val resources = local()
        val origin = resources.origin
        for (path in listOf(
            "/../theme.css",
            "/panel/../theme.css",
            "/%2e%2e/theme.css",
            "/panel/%2e%2e/theme.css",
            "/theme.css/..",
            "/panel/%2E%2E/theme.css",
            "/theme%2ecss",
            "/theme%2Fcss",
            "/theme%5ccss",
            "//theme.css",
            "/panel//../theme.css",
            "/theme.css%00",
            "/theme css",
            "/./theme.css",
            "/theme.css%",
            "/\\theme.css"
        )) {
            assertNull("expected rejection for $path", resources.lookup(origin + path))
        }
        assertNull(resources.lookup("$origin/" + "a".repeat(4100) + ".css"))
    }

    private fun PluginResources.render() = document(PluginWebConfig(
        pageId = "test", pluginId = "offline", surface = "panel", entry = entry, channels = emptyList(),
        unreadAt = null, assets = assets, theme = "dark", colors = emptyMap()
    ))

    @Test fun entryHtmlMustBeBoundedHtmlAndInteractiveScriptOnlyPagesAreAllowed() {
        val scriptOnly = local("<div id='root'></div><script>app()</script>")
        val page = scriptOnly.document(PluginWebConfig(
            pageId = "page-1",
            pluginId = "plugin-1",
            surface = "panel",
            entry = scriptOnly.entry,
            channels = emptyList(),
            unreadAt = null,
            assets = scriptOnly.assets,
            theme = "dark",
            colors = emptyMap()
        ))
        assertNotNull(page)
        assertTrue(page!!.contains("window.__litePage"))
        assertTrue(page.contains("Content-Security-Policy"))
        assertTrue(page.indexOf("Content-Security-Policy") < page.indexOf("<script>app()"))

        val emptyEntry = PluginResources(bundle(content = "", entry = "panel/index.html"), "lite-test.invalid")
        assertNull(emptyEntry.entryHtml())
        assertNull(emptyEntry.render())

        val missingEntry = PluginResources(PluginBundle("panel/missing.html", mapOf(
            "theme.css" to style
        )), "lite-test.invalid")
        assertNull(missingEntry.entryHtml())
        assertNull(missingEntry.render())

        val wrongMime = PluginBundle("panel/index.html", mapOf(
            "panel/index.html" to PluginAsset("plain/text", "<p>x</p>".toByteArray())
        ))
        assertNull(PluginResources(wrongMime, "lite-test.invalid").entryHtml())

        val badUtf8 = PluginBundle("panel/index.html", mapOf(
            "panel/index.html" to PluginAsset("text/html", byteArrayOf(0xC3.toByte(), 0x28))
        ))
        assertNull(PluginResources(badUtf8, "lite-test.invalid").entryHtml())

        val tooLarge = ByteArray(PLUGIN_ENTRY_MAX_BYTES + 1) { 'a'.code.toByte() }
        val oversized = PluginBundle("panel/index.html", mapOf(
            "panel/index.html" to PluginAsset("text/html", tooLarge)
        ))
        assertNull(PluginResources(oversized, "lite-test.invalid").entryHtml())

        val unsafeEntry = PluginResources(bundle(entry = "../evil.html"), "lite-test.invalid")
        assertNull(unsafeEntry.entryHtml())
        assertTrue(unsafeEntry.assets.isEmpty())
    }

    @Test fun assetsListOnlyContainsServableRelativePathsAndTrustedBootstrapIsReserved() {
        val resources = local()
        val assets = resources.assets
        assertTrue(assets.contains("panel/index.html"))
        assertTrue(assets.contains("theme.css"))
        assertTrue(assets.contains("boot.js"))
        assertTrue(assets.contains("module.mjs"))
        assertTrue(assets.contains("secret.json"))
        assertTrue(assets.contains("notes.txt"))
        assertFalse(assets.contains("other.css"))
        assertFalse(assets.contains("bad-charset.css"))
        assertFalse(assets.contains("wrong.js"))
        assertFalse(assets.contains("unknown.bin"))
        assertFalse(assets.contains("other.html"))
        assertFalse(assets.contains("__lite/plugin-page.js"))
        assertEquals(assets.sorted(), assets)

        assertEquals("${resources.origin}/__lite/plugin-page.js", resources.bootstrapUrl)
        assertTrue(resources.isBootstrapUrl(resources.bootstrapUrl))
        assertFalse(resources.isBootstrapUrl("${resources.bootstrapUrl}?v=1"))
        assertFalse(resources.isBootstrapUrl("${resources.bootstrapUrl}#x"))
        assertFalse(resources.isBootstrapUrl("${resources.origin}/__lite/other.js"))
        assertFalse(resources.isBootstrapUrl(resources.base))
        assertFalse(resources.isBootstrapUrl("https://lite-other.invalid/__lite/plugin-page.js"))
        assertNull(resources.lookup(resources.bootstrapUrl))
        assertTrue(resources.isEntryUrl(resources.base))
        assertFalse(resources.isEntryUrl("${resources.origin}/panel/../panel/index.html"))
        assertFalse(resources.isEntryUrl("${resources.base}?x=1"))
    }

    @Test fun oversizedAssetsAreRejected() {
        val big = PluginAsset("image/png", ByteArray(PLUGIN_ASSET_MAX_BYTES + 1))
        val resources = PluginResources(bundle(extra = mapOf("big.png" to big)), "lite-test.invalid")
        assertNull(resources.lookup("${resources.origin}/big.png"))
        assertFalse(resources.assets.contains("big.png"))
    }

    @Test fun policyAndBootstrapArePresentBeforeInteractiveContent() {
        val page = local("<p>Panel</p>").render()!!
        assertTrue(page.indexOf("default-src 'none'") in 0 until page.indexOf("<p>Panel"))
        assertTrue(page.contains("form-action 'none'"))
        assertTrue(page.contains("\"theme\":\"dark\""))
        assertFalse(page.contains("pointer-events:none"))
        assertFalse(page.contains("animation:none"))
    }

    @Test fun entryAndBootstrapUseTheExactSameAddressSpace() {
        val runtime = local("<body><script>start()</script></body>")
        assertTrue(runtime.isEntryUrl(runtime.base))
        assertFalse(runtime.isEntryUrl("about:blank"))
        assertFalse(runtime.isEntryUrl("data:text/html,unbound"))
        assertTrue(runtime.bootstrapUrl.startsWith(runtime.origin + "/"))
        val html = requireNotNull(runtime.render())
        assertTrue(html.indexOf(runtime.bootstrapUrl) in 0 until html.indexOf("start()"))
    }
}
