package dev.armyja.cindylite.ui

import androidx.compose.ui.text.style.TextAlign
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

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
        assertNull(readCardChart(JSONObject("""{"data":[{"label":"bad","value":"1"}]}""")))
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
