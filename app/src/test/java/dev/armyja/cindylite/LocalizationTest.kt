package dev.armyja.cindylite

import dev.armyja.cindylite.ui.formatDuration
import org.junit.Assert.assertEquals
import org.junit.Test

class LocalizationTest : LocalizedTest() {
    @Test fun englishHasAllKeysAndTheSameArguments() {
        val original = resources("values")
        val english = resources("values-en")
        assertEquals(original.keys - english.keys, english.keys - original.keys)
        val format = Regex("""%(\d+\$)?[-+,.0-9]*[dfs]""")
        fun parameters(text: String) = format.findAll(text.replace("%%", ""))
            .map { it.groupValues[1] + it.value.last() }.sorted().toList()
        original.forEach { (key, value) ->
            assertEquals(key, parameters(value), parameters(english.getValue(key)))
        }
    }

    @Test fun languageSwitchDoesNotTranslateMessageText() {
        assertEquals("语言", tr(R.string.lang_title))
        try {
            catalogue = loadLanguage("en", "values-en")
            assertEquals("en", uiLanguageTag())
            assertEquals("Language", tr(R.string.lang_title))
            assertEquals("New task", tr(R.string.wb_new_task))
            assertEquals("1m 04s", formatDuration(64_000))
            assertEquals("Run command", tr(R.string.tool_command))
            assertEquals("Queued message 2, 测试 100%", tr(R.string.lite_queue_summary,
                tr(R.string.lite_queue_position, 2), "测试 100%"))
        } finally {
            catalogue = chinese
        }
        assertEquals("zh-CN", uiLanguageTag())
        assertEquals("新建任务", tr(R.string.wb_new_task))
    }
}
