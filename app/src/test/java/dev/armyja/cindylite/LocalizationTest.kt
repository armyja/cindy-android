package dev.armyja.cindylite

import dev.armyja.cindylite.ui.formatDuration
import org.junit.Assert.assertEquals
import org.junit.Test

class LocalizationTest : LocalizedTest() {
    @Test fun englishHasAllKeysAndTheSameArguments() {
        val original = resources("values")
        val english = resources("values-en")
        val expected = original.keys + original.keys.filter { it.endsWith("@other") }
            .map { it.removeSuffix("@other") + "@one" }
        assertEquals(expected - english.keys, english.keys - expected)
        val format = Regex("""%(\d+\$)?[-+,.0-9]*[dfs]""")
        fun parameters(text: String) = format.findAll(text.replace("%%", ""))
            .map { it.groupValues[1] + it.value.last() }.sorted().toList()
        original.forEach { (key, value) ->
            assertEquals(key, parameters(value), parameters(english.getValue(key)))
            if (key.endsWith("@other")) {
                assertEquals(key, parameters(value), parameters(english.getValue(key.removeSuffix("@other") + "@one")))
            }
        }
    }

    @Test fun countsUseTheRightPluralAndKeepTheArgumentsInDisplayOrder() {
        assertEquals("1 台电脑", trCount(R.plurals.wb_usage_computers, 1))
        assertEquals("1 / 3 步", trCount(R.plurals.setup_info_progress, 3, 1))
        try {
            catalogue = loadLanguage("en", "values-en")
            assertEquals("1 byte", trCount(R.plurals.wb_bytes, 1))
            assertEquals("2 bytes", trCount(R.plurals.wb_bytes, 2))
            assertEquals("1 / 3 steps", trCount(R.plurals.setup_info_progress, 3, 1))
            assertEquals("Use 2 to 8 characters.", trCount(R.plurals.question_length, 8, 2))
            assertEquals("A – B · 1 day reported", trCount(R.plurals.usage_history_span, 1, "A", "B"))
        } finally {
            catalogue = chinese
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
