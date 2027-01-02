package dev.armyja.cindylite.ui

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class AnswerSvgTest {
    @Test fun boxAcceptsBothFormsAndRejectsInvalidNumbers() {
        val expected = listOf(-2f, 4f, 100f, 50f)
        assertEquals(expected, vectorBox("-2,4 100 50"))
        assertEquals(expected, vectorBox(JSONArray("[-2,4,100,50]")))
        for (bad in listOf(null, "1 2 0 0", "0 0 1 1 1", "0 0 NaN 80", "0 0 Infinity 120",
            "0 0 2e12 8", JSONArray("[1,1,1,-1]"), JSONArray("[0,0,20,\"9\"]"))) {
            assertEquals(vectorBox(null), vectorBox(bad))
        }
    }

    @Test fun geometryHasLimitsAndRejectsScriptOrMarkup() {
        assertEquals(listOf(.5f, 4f, -3f, 2f), vectorNumbers("0.5,  4,-3   2", 4))
        assertNull(vectorNumbers("1 2 3", 2))
        assertNull(vectorNumbers("NaN 2", 2))
        assertTrue(safeVectorPath("M10 20h-3.5L50,30 Q22.3 25 12 42Z"))
        assertTrue(safeVectorPath("m0 0 l1e-2 10"))
        for (s in listOf("", "L1 1", "M1 1 <image/>", "M2 3 url(x)", "M0 0; alert()",
            "M0 0L1e999 -2", "M0 0 NaN", "M0 0" + "L1 1".repeat(810))) assertFalse(safeVectorPath(s))
    }
}
