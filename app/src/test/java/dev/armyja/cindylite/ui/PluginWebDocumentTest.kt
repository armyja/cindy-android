package dev.armyja.cindylite.ui

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginWebDocumentTest {
    private val csp = PLUGIN_PAGE_CSP
    private val bootstrap = "https://lite-test.invalid/__lite/plugin-page.js"
    private val requiredKeys = setOf(
        "pageId", "pluginId", "surface", "entry", "channels",
        "unreadAt", "assets", "theme", "colors"
    )

    private fun maliciousConfig() = PluginWebConfig(
        pageId = "page\"</script><script>alert(1)</script>",
        pluginId = "plugin\\\u2028\u2029<!--&-->",
        surface = "panel&\"'<>",
        entry = "panel/index.html",
        channels = listOf("events", "</script><script>bad()"),
        unreadAt = 1_700_000_000_000L,
        assets = listOf("panel/index.html", "boot.js", "</script>.json"),
        theme = "dark",
        colors = mapOf(
            "background" to "#112233",
            "x\"</script>" to "red</script>"
        )
    )

    private fun JSONObject.keySet(): Set<String> {
        val result = mutableSetOf<String>()
        val keys = keys()
        while (keys.hasNext()) result += keys.next()
        return result
    }

    @Test fun configJsonHasExactTopLevelKeysAndEscapesScriptContext() {
        val config = maliciousConfig()
        val json = pluginWebConfigJson(config)
        assertFalse(json.contains('<'))
        assertFalse(json.contains('>'))
        assertFalse(json.contains('&'))
        assertFalse(json.contains('\u2028'))
        assertFalse(json.contains('\u2029'))
        assertFalse(json.contains("</script", ignoreCase = true))

        val parsed = JSONObject(json)
        assertEquals(requiredKeys, parsed.keySet())
        assertEquals(config.pageId, parsed.getString("pageId"))
        assertEquals(config.pluginId, parsed.getString("pluginId"))
        assertEquals(config.surface, parsed.getString("surface"))
        assertEquals(config.entry, parsed.getString("entry"))
        assertEquals(1_700_000_000_000L, parsed.getLong("unreadAt"))
        assertEquals("dark", parsed.getString("theme"))
        assertEquals(listOf("events", "</script><script>bad()"),
            List(parsed.getJSONArray("channels").length()) { parsed.getJSONArray("channels").getString(it) })
        assertEquals(config.assets,
            List(parsed.getJSONArray("assets").length()) { parsed.getJSONArray("assets").getString(it) })
        val colors = parsed.getJSONObject("colors")
        assertEquals("#112233", colors.getString("background"))
        assertEquals("red</script>", colors.getString("x\"</script>"))
    }

    @Test fun nullUnreadAtAndUnknownThemeStayStructured() {
        val config = PluginWebConfig(
            pageId = "p", pluginId = "plugin", surface = "mainView", entry = "index.html",
            channels = emptyList(), unreadAt = null, assets = emptyList(),
            theme = "not-light-or-dark", colors = emptyMap()
        )
        val parsed = JSONObject(pluginWebConfigJson(config))
        assertTrue(parsed.isNull("unreadAt"))
        assertEquals("light", parsed.getString("theme"))
        assertEquals(0, parsed.getJSONArray("channels").length())
        assertEquals(0, parsed.getJSONArray("assets").length())
        assertEquals(0, parsed.getJSONObject("colors").length())
    }

    @Test fun injectedDocumentPlacesCspConfigAndBootstrapBeforePageScriptsWithoutBreakout() {
        val html = "<!doctype html>\n<html><head><title>Fixture</title>" +
            "<script>page()</script></head><body><p>ok</p></body></html>"
        val rendered = injectPluginDocument(html, pluginWebConfigJson(maliciousConfig()), bootstrap)
        assertTrue(rendered.startsWith("<!doctype html>"))
        assertTrue(rendered.endsWith(html.substringAfter("<!doctype html>")))
        val cspIndex = rendered.indexOf("http-equiv=\"Content-Security-Policy\"")
        val configIndex = rendered.indexOf("window.__litePage = ")
        val bootstrapIndex = rendered.indexOf("src=\"$bootstrap\"")
        val pageScriptIndex = rendered.indexOf("<script>page()</script>")
        assertTrue(cspIndex in 0 until configIndex)
        assertTrue(configIndex in 0 until bootstrapIndex)
        assertTrue(bootstrapIndex in 0 until pageScriptIndex)

        assertEquals(3, Regex("<script").findAll(rendered).count())
        assertEquals(3, Regex("</script>").findAll(rendered).count())
        assertFalse(rendered.contains("</script><script>alert"))
        assertFalse(rendered.contains("</script><script>bad"))
        assertFalse(rendered.contains("<!--"))
        assertFalse(rendered.contains("pointer-events:none"))
        assertFalse(rendered.contains("animation:none"))

        val marker = "window.__litePage = "
        val start = rendered.indexOf(marker) + marker.length
        val end = rendered.indexOf(";</script>", start)
        assertTrue(start > 0 && end > start)
        val embedded = JSONObject(rendered.substring(start, end))
        assertEquals(maliciousConfig().pageId, embedded.getString("pageId"))
        assertEquals(maliciousConfig().pluginId, embedded.getString("pluginId"))
        assertFalse(rendered.substring(start, end).contains('<'))
        assertFalse(rendered.substring(start, end).contains('>'))
    }

    @Test fun injectionAlsoWorksForFragmentsLeadingWhitespaceAndUppercaseDoctype() {
        val fragment = "<div id=\"root\"></div><script>bootPage()</script>"
        val fragmentOut = injectPluginDocument(fragment, "{}", bootstrap)
        assertTrue(fragmentOut.startsWith("<meta http-equiv=\"Content-Security-Policy\""))
        assertTrue(fragmentOut.indexOf("window.__litePage") < fragmentOut.indexOf("bootPage()"))
        assertTrue(fragmentOut.endsWith(fragment))
        assertFalse(fragmentOut.contains("pointer-events:none"))

        val doctype = "  <!DOCTYPE html>\n<html><head><script>page()</script></head></html>"
        val doctypeOut = injectPluginDocument(doctype, "{}", bootstrap)
        assertTrue(doctypeOut.startsWith("  <!DOCTYPE html>"))
        val cspIndex = doctypeOut.indexOf("Content-Security-Policy")
        val pageIndex = doctypeOut.indexOf("<script>page()</script>")
        assertTrue(cspIndex > doctypeOut.indexOf("<!DOCTYPE html>"))
        assertTrue(cspIndex < pageIndex)

        val bom = "\uFEFF" + fragment
        val bomOut = injectPluginDocument(bom, "{}", bootstrap)
        assertTrue(bomOut.startsWith("\uFEFF<meta http-equiv=\"Content-Security-Policy\""))
    }

    @Test fun credentialAndHtmlAttributesAreEscaped() {
        assertEquals(
            "a&amp;&quot;&lt;&gt;'b",
            escapeHtmlAttribute("a&\"<>'b")
        )
        val unsafeUrl = "https://lite-test.invalid/\"><script>bad()</script>"
        val out = injectPluginDocument("<p>x</p>", "{}", unsafeUrl)
        assertFalse(out.contains("src=\"$unsafeUrl\""))
        assertFalse(out.contains("\"><script>bad()"))
        assertTrue(out.contains("src=\"https://lite-test.invalid/&quot;&gt;&lt;script&gt;bad()&lt;/script&gt;\""))
    }

    @Test fun cspBlocksEvalNetworkFormsFramesObjectsAndWorkers() {
        assertTrue(csp.contains("default-src 'none'"))
        assertTrue(csp.contains("script-src 'self' 'unsafe-inline'"))
        assertTrue(csp.contains("connect-src 'self'"))
        assertTrue(csp.contains("form-action 'none'"))
        assertTrue(csp.contains("base-uri 'none'"))
        assertTrue(csp.contains("frame-src 'none'"))
        assertTrue(csp.contains("child-src 'none'"))
        assertTrue(csp.contains("object-src 'none'"))
        assertTrue(csp.contains("worker-src 'none'"))
        assertTrue(csp.contains("manifest-src 'none'"))
        assertFalse(csp.contains("unsafe-eval", ignoreCase = true))
        assertFalse(csp.contains("*"))
        assertFalse(csp.contains("http"))
        assertFalse(csp.contains("https"))

        val rendered = injectPluginDocument("<script>app()</script>", "{}", bootstrap)
        val meta = Regex("<meta http-equiv=\"Content-Security-Policy\" content=\"([^\"]*)\">")
            .find(rendered)?.groupValues?.get(1)
        assertNotNull(meta)
        assertEquals(csp, meta)
        assertTrue(rendered.indexOf("Content-Security-Policy") < rendered.indexOf("window.__litePage"))
        assertTrue(rendered.indexOf("Content-Security-Policy") < rendered.indexOf("<script>app()</script>"))
    }

    @Test fun responseHeadersAndRequestPolicyAreStrict() {
        val mainHeaders = pluginWebMainDocumentHeaders()
        assertEquals(PLUGIN_PAGE_CSP, mainHeaders["Content-Security-Policy"])
        assertEquals("nosniff", mainHeaders["X-Content-Type-Options"])
        assertEquals("no-store", mainHeaders["Cache-Control"])
        assertEquals("DENY", mainHeaders["X-Frame-Options"])
        assertNull(PLUGIN_WEB_RESPONSE_HEADERS["Content-Security-Policy"])

        assertTrue(isPluginWebGetMethod("GET"))
        assertTrue(isPluginWebGetMethod("get"))
        assertFalse(isPluginWebGetMethod("POST"))
        assertFalse(isPluginWebGetMethod("HEAD"))
        assertFalse(isPluginWebGetMethod(null))

        assertTrue(isPluginWebSubframeRequest(mapOf("Sec-Fetch-Dest" to "iframe")))
        assertTrue(isPluginWebSubframeRequest(mapOf("sec-fetch-dest" to "iframe")))
        assertTrue(isPluginWebSubframeRequest(mapOf("Sec-Fetch-Dest" to "frame")))
        assertTrue(isPluginWebSubframeRequest(mapOf("Sec-Fetch-Dest" to "embed")))
        assertTrue(isPluginWebSubframeRequest(mapOf("Sec-Fetch-Dest" to "object")))
        assertTrue(isPluginWebSubframeRequest(mapOf("Accept" to "text/html,application/xhtml+xml")))
        assertFalse(isPluginWebSubframeRequest(mapOf("Accept" to "*/*", "Sec-Fetch-Dest" to "script")))
        assertFalse(isPluginWebSubframeRequest(emptyMap()))
        assertFalse(isPluginWebSubframeRequest(null))
    }

    @Test fun mimeBaseOnlyAcceptsUtf8CharsetParameters() {
        assertEquals("text/css", pluginMimeBase("text/css"))
        assertEquals("text/css", pluginMimeBase("TEXT/CSS; charset=UTF-8"))
        assertEquals("application/json", pluginMimeBase("application/json;charset=utf-8"))
        assertNull(pluginMimeBase(""))
        assertNull(pluginMimeBase("text/css; charset=iso-8859-1"))
        assertNull(pluginMimeBase("text/css; foo=bar"))
        assertNull(pluginMimeBase("text/css; charset=utf-8; foo=bar"))
    }
    @Test fun injectedCspPrecedesBaseFormsAndFramesInOriginalMarkup() {
        val html = "<html><head><base href=\"https://evil.invalid/\">" +
            "<link rel=\"stylesheet\" href=\"theme.css\">" +
            "</head><body><form action=\"https://evil.invalid/\"><iframe src=\"https://evil.invalid/\"></iframe></form>" +
            "<script>page()</script></body></html>"
        val rendered = injectPluginDocument(html, "{}", bootstrap)
        val cspIndex = rendered.indexOf("Content-Security-Policy")
        assertTrue(cspIndex in 0 until rendered.indexOf("<base"))
        assertTrue(cspIndex < rendered.indexOf("<form"))
        assertTrue(cspIndex < rendered.indexOf("<iframe"))
        assertTrue(cspIndex < rendered.indexOf("<script>page()</script>"))
        assertTrue(rendered.indexOf("window.__litePage") < rendered.indexOf("<base"))
        assertTrue(rendered.indexOf("src=\"$bootstrap\"") < rendered.indexOf("<script>page()</script>"))
    }

}
