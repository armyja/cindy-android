package dev.armyja.cindylite.ui

import androidx.compose.ui.text.style.TextAlign
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Locale

class CardVisualsTest {
    private fun plot(vararg values: Double) =
        JSONObject().put("data", JSONArray(values.map { JSONObject().put("value", it) }))

    @Test fun displayRangeClipsDrawingButNeverMutatesValues() {
        val chart = requireNotNull(readCardChart(plot(-5.0, 0.0, .5, 6.0)
            .put("variant", "line").put("yMin", -1).put("yMax", 1)
            .put("decimals", 3).put("showLabels", false).put("showValues", true)))
        assertTrue(chart.line)
        assertEquals(3, chart.digits)
        assertEquals(true, chart.values)
        assertFalse(chart.labels)
        assertEquals(listOf(1f, .5f, .25f, 0f), chart.points.map { chart.position(it.value) })
        assertEquals(-5.0, chart.points.first().value, 0.0)
    }

    @Test fun constantAndNegativeDataHaveANonEmptyRange() {
        for (value in listOf(0.0, 1.5, -20.0)) {
            val chart = requireNotNull(readCardChart(plot(value)))
            assertTrue(chart.low < chart.high)
            assertTrue(chart.position(value).isFinite())
            assertTrue(0.0 in chart.low..chart.high)
        }
    }

    @Test fun malformedOrExcessiveChartsFailWithoutPartialData() {
        assertNull(readCardChart(plot()))
        assertNull(readCardChart(plot(*DoubleArray(101))))
        assertNull(readCardChart(plot(10.0).put("variant", "unknown")))
        assertNull(readCardChart(plot(10.0).put("yMin", 10).put("yMax", 10)))
        assertNull(readCardChart(plot(10.0).put("yMin", "not a number")))
        assertNull(readCardChart(plot(10.0).put("yMax", true)))
        assertNull(readCardChart(plot(-Double.MAX_VALUE, Double.MAX_VALUE)))
        assertNull(readCardChart(JSONObject("""{"data":[{"label":"bad","value":"1"}]}""")))
    }

    @Test fun smallPlotsUseAllAvailablePixelsAndScrollOnlyWhenNeeded() {
        for (count in 1..10) for (viewport in listOf(0, 300, 649, 700, 1043)) {
            val widths = plotSlotWidths(count, viewport, 65)
            assertEquals(count, widths.size)
            assertEquals(maxOf(viewport, 65 * count), widths.sum())
            assertTrue(widths.min() >= 65)
            assertTrue(widths.max() - widths.min() <= 1)
        }
    }

    @Test fun roundedValueLabelsDoNotCollapseTheAxisOnSmallRanges() {
        val chart = requireNotNull(readCardChart(plot(.1, .4).put("variant", "line")
            .put("yMin", .1).put("yMax", .4).put("decimals", 0)))
        val formatted = PlotNumbers(Locale.US, chart)
        assertEquals(listOf("0", "0"), formatted.labels)
        assertEquals(listOf("0.4", "0.3", "0.2", "0.1"), formatted.ticks)
    }

    @Test fun tinyAndLargeNumbersHaveReadableLabelsAndFullDetail() {
        val tiny = PlotNumbers(Locale.US, requireNotNull(readCardChart(plot(1e-14))))
        assertEquals(1e-14, tiny.labels.single().toDouble(), 0.0)
        assertEquals(4, tiny.ticks.distinct().size)
        val large = PlotNumbers(Locale.US, requireNotNull(readCardChart(plot(1.2e50))))
        assertEquals(1.2e50, large.labels.single().toDouble(), 0.0)
        assertTrue(large.ticks.first().contains('E'))
    }

    @Test fun longPlotsHandleTheLastPointAtTheSupportedLimit() {
        val chart = requireNotNull(readCardChart(plot(*DoubleArray(100) { it.toDouble() }).put("variant", "line")))
        assertTrue(chart.line)
        assertEquals("99", PlotNumbers(Locale.US, chart).labels.last())
        assertTrue(chart.points.zipWithNext().all { (a, b) -> chart.position(a.value) > chart.position(b.value) })
    }

    @Test fun tableFollowsColumnOrderAndPreservesPlainText() {
        val table = requireNotNull(readCardTable(JSONObject("""{
            "columns":[{"key":"price","label":"Price"},{"key":"name"},{"key":"flag"}],
            "rows":[{"name":"**literal**","price":2.5,"flag":false},{"price":null,"name":"[link](file://fake)"}]
        }""")))
        assertEquals(listOf("Price", "name", "flag"), table.headers)
        assertEquals(listOf("2.5", "**literal**", "false"), table.rows.first())
        assertEquals(listOf("", "[link](file://fake)", ""), table.rows.last())
        assertEquals(listOf(TextAlign.End, TextAlign.Start, TextAlign.Start), table.alignments)
    }

    @Test fun editingBindingsUnsupportedValuesAndOversizedTablesAreRejected() {
        fun table() = JSONObject("""{"columns":[{"key":"cell"}],"rows":[{"cell":1}]}""")
        assertNull(readCardTable(table().put("bind", "editor")))
        assertNull(readCardTable(table().apply { getJSONArray("columns").getJSONObject(0).put("input", "text") }))
        assertNull(readCardTable(table().apply { getJSONArray("columns").getJSONObject(0).put("key", "__proto__") }))
        assertNull(readCardTable(table().apply { getJSONArray("rows").getJSONObject(0).put("cell", JSONObject()) }))
        assertNull(readCardTable(table().put("rows", JSONArray(List(201) { JSONObject() }))))
    }
}
