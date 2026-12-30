package com.github.aljge.tensorspeak

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Grades [SpeakableMath] against `rewrite_math` goldens from
 * `scripts/export_frontend_golden.py`.
 */
class SpeakableMathTest {

    private fun corpus(): JSONArray = JSONArray(
        checkNotNull(javaClass.classLoader?.getResourceAsStream("math_rewrite_golden.json")) {
            "missing math_rewrite_golden.json - run scripts/export_frontend_golden.py"
        }.bufferedReader().use { it.readText() }
    )

    @Test
    fun `matches the python rewrite_math golden corpus`() {
        val rows = corpus()
        for (index in 0 until rows.length()) {
            val row = rows.getJSONObject(index)
            val text = row.getString("text")
            val expected = row.getString("expected")
            assertEquals("row $index: $text", expected, SpeakableMath.rewrite(text))
        }
    }

    @Test
    fun `preserves money shaped dollars for the normalizer`() {
        assertEquals(
            "It costs $12.50 today.",
            SpeakableMath.rewrite("It costs $12.50 today."),
        )
    }
}
