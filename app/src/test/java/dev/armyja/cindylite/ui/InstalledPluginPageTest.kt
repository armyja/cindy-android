package dev.armyja.cindylite.ui

import dev.armyja.cindylite.tasks.InstalledPlugin
import dev.armyja.cindylite.tasks.PluginPage
import org.junit.Assert.*
import org.junit.Test

class InstalledPluginPageTest {
    private val plugin = InstalledPlugin("demo", "Demo", null, true, "1.0", null,
        null, false, true, "instance", "pc")
    private val page = PluginPage("1.0", null, emptyList(), emptyList(), emptyList(), true,
        listOf("settings", "panel", "open:unsafe", "mainView", "panel"), "instance", "pc", "revision")

    @Test fun onlyDeclaredSurfacesAppearOnceInTheExpectedOrder() {
        assertEquals(listOf(PluginSurface.PANEL, PluginSurface.MAIN, PluginSurface.SETTINGS),
            pluginSurfaces(plugin, page))
        assertEquals(listOf(PluginSurface.MAIN), pluginSurfaces(plugin, page.copy(surfaces = listOf("mainView"))))
        assertTrue(pluginSurfaces(plugin, page.copy(surfaces = listOf("open:panel", "consent", "post"))).isEmpty())
        assertTrue(pluginSurfaces(plugin, null).isEmpty())
    }

    @Test fun anUnapprovedOrMismatchedPluginHasNoLaunchButtons() {
        for (entry in listOf(plugin.copy(enabled = false), plugin.copy(approved = false),
            plugin.copy(pageRestricted = true), plugin.copy(version = "2.0"),
            plugin.copy(instanceKey = "other"), plugin.copy(computerId = "other"))) {
            assertTrue(pluginSurfaces(entry, page).isEmpty())
        }
    }

    @Test fun iconsAreBoundedLocalDataOnly() {
        assertArrayEquals(byteArrayOf(1, 2, 3), pluginIconBytes("data:image/png;base64,AQID"))
        for (data in listOf("https://example.org/icon.png", "content://local/image", "file:///icon.png",
            "data:image/svg+xml;base64,AQID", "data:image/jpeg;base64,~", "data:image/webp;base64,",
            "data:image/png;base64," + "a".repeat(140_000))) {
            assertNull(pluginIconBytes(data))
        }
    }

    @Test fun readmeUsesTheInertDocumentRendererEvenForCardFences() {
        val source = "# 插件\n\n```cindy-ui\n" +
            """{"version":1,"seq":1,"op":"create","id":"b","kind":"button","props":{"label":"run","send":"example"}}""" +
            "\n```\n"
        val parts = checkNotNull(pluginManualParts(source))
        assertTrue(parts.isNotEmpty())
        assertTrue(parts.all { it.card == null && it.fullText == source })
        assertNull(pluginManualParts("bad\u0000text"))
        assertNull(pluginManualParts("bad\u202Etext"))
    }
}
