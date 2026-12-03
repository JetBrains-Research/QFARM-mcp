package org.jetbrains.bio.qfarm.mcp

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.jetbrains.bio.qfarm.mcp.profile.CsvProfiler

/**
 * The profiler has to agree with the QFARM engine's own loader, because `numeric_columns` is the set
 * of attributes a search can actually use. The expectations below were read off the engine's console
 * output for the same inputs (`Numeric columns kept` / `Ignored columns`).
 */
class CsvProfilerTest {

    private fun csv(name: String, content: String): Path =
        Files.createTempDirectory("qfarm-test").resolve(name).apply { writeText(content) }

    @Test
    fun `keeps numeric columns and reports the engine's skip reasons`() {
        val file = csv("data.csv", "x0,x1,cohort,empty\n1,2,A,\n3,4,B,\n5,6,C,\n")
        val p = CsvProfiler.profile(file)

        assertContentEquals(listOf("x0", "x1"), p.numericColumns.map { it.name })
        assertEquals(
            mapOf(
                "cohort" to "contains non-numeric values",
                "empty" to "all values are NaN",
            ),
            p.nonNumericColumns.associate { it.name to it.reason.substringBefore(";") },
        )
        assertEquals(3, p.rowsTotal)
        assertEquals(4, p.columnsTotal)
        assertEquals(3, p.completeNumericRows)
    }

    @Test
    fun `blank cells are missing values, not a reason to drop the column`() {
        // The engine keeps a column with blank cells (they become NaN) but drops one holding a
        // non-blank value it cannot parse.
        val file = csv("data.csv", "x,y\n1,2\n3,\n,5\n")
        val p = CsvProfiler.profile(file)

        assertContentEquals(listOf("x", "y"), p.numericColumns.map { it.name })
        assertEquals(2, p.numericColumns.single { it.name == "x" }.nonNa)
        assertEquals(1, p.numericColumns.single { it.name == "x" }.na)
        assertEquals(1, p.completeNumericRows)
    }

    @Test
    fun `a file with no usable numeric column yields no numeric columns`() {
        val file = csv("data.csv", "a,b\nfoo,bar\nbaz,qux\n")
        val p = CsvProfiler.profile(file)
        assertTrue(p.numericColumns.isEmpty())
        assertEquals(0, p.completeNumericRows)
    }

    @Test
    fun `quoted fields may contain the delimiter, quotes and newlines`() {
        val file = csv("data.csv", "\"a,b\",x,\"say \"\"hi\"\"\"\n1,2,3\n4,5,6\n")
        val p = CsvProfiler.profile(file)
        assertContentEquals(listOf("a,b", "x", "say \"hi\""), p.numericColumns.map { it.name })
        assertEquals(2, p.rowsTotal)
    }

    @Test
    fun `CRLF line endings and a trailing newline do not create phantom rows`() {
        val file = csv("data.csv", "x,y\r\n1,2\r\n3,4\r\n")
        val p = CsvProfiler.profile(file)
        assertEquals(2, p.rowsTotal)
        assertEquals(2, p.completeNumericRows)
    }

    @Test
    fun `delimiter follows the file extension, as the engine's loader does`() {
        assertEquals(',', CsvProfiler.delimiterFor("data.csv"))
        assertEquals('\t', CsvProfiler.delimiterFor("data.tsv"))
        assertEquals('\t', CsvProfiler.delimiterFor("data.tsv.gz"))
        assertEquals(',', CsvProfiler.delimiterFor("data.csv.gz"))

        val tsv = csv("data.tsv", "x\ty\n1\t2\n3\t4\n")
        assertContentEquals(listOf("x", "y"), CsvProfiler.profile(tsv).numericColumns.map { it.name })
    }

    @Test
    fun `quantiles interpolate linearly between order statistics`() {
        val q = CsvProfiler.quantilesOf(doubleArrayOf(1.0, 2.0, 3.0, 4.0))
        assertEquals(1.0, q.p0)
        assertEquals(2.5, q.p50)
        assertEquals(4.0, q.p100)
        assertEquals(3.25, q.p75)
    }

    @Test
    fun `statistics use the sample standard deviation`() {
        val file = csv("data.csv", "x\n2\n4\n4\n4\n5\n5\n7\n9\n")
        val col = CsvProfiler.profile(file).numericColumns.single()
        assertEquals(5.0, col.mean)
        assertEquals(2.0, col.min)
        assertEquals(9.0, col.max)
        assertEquals(2.138, col.std, 0.001)
    }

    @Test
    fun `columns the engine rejects are moved out of the numeric set`() {
        val file = csv("data.csv", "x0,x1\n1,2\n3,4\n")
        val p = CsvProfiler.profile(file)
        val reconciled = CsvProfiler.reconcileWithEngine(p, listOf("x0"))

        assertContentEquals(listOf("x0"), reconciled.numericColumns.map { it.name })
        assertContentEquals(listOf("x1"), reconciled.nonNumericColumns.map { it.name })
    }

    private fun assertEquals(expected: Double, actual: Double, tolerance: Double) {
        assertTrue(kotlin.math.abs(expected - actual) <= tolerance, "expected $expected, got $actual")
    }
}
