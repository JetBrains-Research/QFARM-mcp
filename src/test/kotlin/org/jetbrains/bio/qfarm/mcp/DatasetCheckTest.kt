package org.jetbrains.bio.qfarm.mcp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.jetbrains.bio.qfarm.mcp.runner.CheckStatus
import org.jetbrains.bio.qfarm.mcp.runner.DatasetCheck

/**
 * Fixtures are verbatim `java -jar qfarm-0.1.17.jar check` transcripts — the parser exists to read
 * exactly this, so anything paraphrased would test nothing. `$E` is the escape byte the engine
 * colours its sections with; raw strings do not process `\u` escapes, so it is interpolated in.
 */
class DatasetCheckTest {

    private val E = "\u001B"

    @Test
    fun `a ready dataset yields its columns, discrete values and no issues`() {
        val stdout = """
            $E[34m=== Dataset parsing ===$E[0m
            Columns present (4)

            Ignored columns:
              - cohort (contains non-numeric values)

            Numeric columns kept:
              - age_years (non-NA values: 13995)
              - sex (non-NA values: 13995)
              - death_within_10y (non-NA values: 13995)

            Final dataset shape: rows=13995, cols=3

            $E[34m=== Column quantiles ===$E[0m

                                          $E[33mq0.1    $E[0m  $E[33mq50   $E[0m  $E[33mq99.9    $E[0m
            $E[36m$E[1mage_years  $E[0m  18        46      85

            $E[34m=== Discrete columns ===$E[0m
              - sex: [1, 2]
              - death_within_10y: [0, 1]

            $E[34m=== QFARM check ===$E[0m
            STATUS: $E[32mREADY$E[0m
            Dataset is ready for QFARM.
        """.trimIndent()

        val check = DatasetCheck.parse(stdout)!!

        assertEquals(CheckStatus.READY, check.status)
        assertTrue(check.loadable)
        assertNull(check.errorText)
        assertEquals(listOf("age_years", "sex", "death_within_10y"), check.numericColumns)
        assertEquals(mapOf("cohort" to "contains non-numeric values"), check.ignoredColumns)
        assertEquals(mapOf("sex" to "[1, 2]", "death_within_10y" to "[0, 1]"), check.discreteColumns)
        assertEquals(13995, check.rowsKept)
        assertTrue(check.warnings.isEmpty())
    }

    @Test
    fun `the RHS block supplies the resolved label counts`() {
        val stdout = """
            $E[34m=== RHS check ===$E[0m
            RHS: death_within_10y
            Bounds: 0 to 1
            RANGE: 1 to 1
            Positive labels: 2043 / 13995

            $E[34m=== QFARM check ===$E[0m
            STATUS: $E[32mREADY$E[0m
            Dataset is ready for QFARM.
        """.trimIndent()

        val check = DatasetCheck.parse(stdout)!!
        assertEquals(2043, check.positiveLabels)
        assertEquals(13995, check.totalLabels)
    }

    @Test
    fun `warnings are collected and leave the dataset usable`() {
        val stdout = """
            $E[34m=== QFARM check ===$E[0m
            STATUS: $E[33mWARNING$E[0m

            Dataset is usable, but potential issues were detected.
              WARNING: const is constant: all usable values are 7.
              WARNING: withna contains 5 missing value(s) (10%).
        """.trimIndent()

        val check = DatasetCheck.parse(stdout)!!
        assertEquals(CheckStatus.WARNING, check.status)
        assertTrue(check.loadable, "a WARNING dataset still runs")
        assertEquals(2, check.warnings.size)
        assertTrue(check.warnings[0].startsWith("const is constant"))
        assertNull(check.errorText)
    }

    @Test
    fun `a degenerate target range is a warning the server has to treat as fatal`() {
        fun rangeWarning(text: String) = DatasetCheck.parse(
            """
            $E[34m=== QFARM check ===$E[0m
            STATUS: $E[33mWARNING$E[0m

            Dataset is usable, but potential issues were detected.
              WARNING: $text
            """.trimIndent(),
        )!!

        val empty = rangeWarning("The selected RHS range contains no positive rows.")
        assertTrue(empty.warnsAbout(DatasetCheck.NO_POSITIVE_ROWS))
        assertFalse(empty.warnsAbout(DatasetCheck.EVERY_ROW))

        val everything = rangeWarning("The selected RHS range contains every row.")
        assertTrue(everything.warnsAbout(DatasetCheck.EVERY_ROW))
        assertFalse(everything.warnsAbout(DatasetCheck.NO_POSITIVE_ROWS))
    }

    @Test
    fun `an error verdict carries the engine's own wording`() {
        val stdout = """
            $E[34m=== Dataset parsing ===$E[0m
            Columns present (2)

            Ignored columns:
              - a (contains non-numeric values)
              - b (contains non-numeric values)

            Numeric columns kept:

            $E[34m=== QFARM check ===$E[0m
            STATUS: $E[31mERROR$E[0m

            Dataset/configuration is not ready for QFARM.
              ERROR: No numeric columns left after filtering.
        """.trimIndent()

        val check = DatasetCheck.parse(stdout)!!
        assertEquals(CheckStatus.ERROR, check.status)
        assertFalse(check.loadable)
        assertEquals("No numeric columns left after filtering.", check.errorText)
        assertEquals(emptyList(), check.numericColumns, "the header was printed, the list was empty")
        assertEquals(listOf("a", "b"), check.ignoredColumns.keys.toList())
    }

    @Test
    fun `a transcript without a verdict is not a report`() {
        assertNull(DatasetCheck.parse(""))
        assertNull(DatasetCheck.parse("Exception in thread \"main\" java.lang.IllegalStateException: boom"))
    }

    @Test
    fun `a check that never ran reports why`() {
        val failed = DatasetCheck.failed("The dataset check did not finish within 600s.")
        assertEquals(CheckStatus.ERROR, failed.status)
        assertFalse(failed.loadable)
        assertEquals("The dataset check did not finish within 600s.", failed.errorText)
        assertNull(failed.numericColumns)
    }
}
