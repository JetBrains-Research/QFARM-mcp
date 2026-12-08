package org.jetbrains.bio.qfarm.mcp.profile

import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.GZIPInputStream
import kotlin.math.sqrt
import org.jetbrains.bio.qfarm.mcp.model.ErrorCode
import org.jetbrains.bio.qfarm.mcp.model.NonNumericColumn
import org.jetbrains.bio.qfarm.mcp.model.NumericColumn
import org.jetbrains.bio.qfarm.mcp.model.Quantiles
import org.jetbrains.bio.qfarm.mcp.model.fail

/**
 * The reason the QFARM engine gives for skipping a column, mirrored exactly so that a caller reading
 * `non_numeric_columns` sees the same wording the engine prints.
 */
enum class SkipReason(val text: String) {
    NON_NUMERIC("contains non-numeric values"),
    ALL_NAN("all values are NaN"),
}

data class ProfileStats(
    val rowsTotal: Int,
    val columnsTotal: Int,
    val numericColumns: List<NumericColumn>,
    val nonNumericColumns: List<NonNumericColumn>,
    val completeNumericRows: Int,
    val delimiter: Char,
)

/**
 * Profiles a dataset the way the QFARM engine reads it.
 *
 * The engine (`util/DatasetLoader.kt`) picks its delimiter from the file extension, drops any column
 * holding a non-blank value that will not parse as a double, drops columns that are entirely NaN, and
 * keeps everything else. This profiler reproduces those rules so that `numeric_columns` is exactly the
 * set of attributes a search can use, then adds the per-column statistics and quantiles a caller
 * needs to choose a target range.
 *
 * Two passes over the file: the first classifies columns and accumulates streaming statistics, the
 * second fills exactly-sized arrays for the quantiles. That keeps peak memory at eight bytes per
 * numeric cell instead of the two-to-three times that appending to growable arrays would cost.
 */
object CsvProfiler {

    /** Delimiter for a path, using the same extension rule as the engine. */
    fun delimiterFor(fileName: String): Char {
        val lower = fileName.lowercase().removeSuffix(".gz")
        return if (lower.endsWith(".tsv") || lower.endsWith(".tab")) '\t' else ','
    }

    fun profile(path: Path, fileName: String = path.fileName.toString()): ProfileStats {
        val delimiter = delimiterFor(fileName)
        val gzipped = fileName.lowercase().endsWith(".gz")

        // --- pass 1: header, per-column classification and streaming statistics ---
        var header: List<String> = emptyList()
        var rows = 0
        lateinit var acc: Array<ColumnAccumulator>

        readRows(path, gzipped, delimiter) { fields, isHeader ->
            if (isHeader) {
                header = fields
                acc = Array(fields.size) { ColumnAccumulator() }
            } else {
                rows++
                for (i in acc.indices) acc[i].offer(fields.getOrNull(i))
            }
        }

        if (header.isEmpty()) {
            fail(ErrorCode.INVALID_CSV, "The file has no header row; a CSV with column names is required.")
        }

        val numericIdx = acc.indices.filter { acc[it].isNumeric() }
        val nonNumeric = acc.indices.filter { !acc[it].isNumeric() }.map { i ->
            val reason = acc[i].skipReason()
            NonNumericColumn(
                name = header[i],
                dtype = if (reason == SkipReason.ALL_NAN) "empty" else "string",
                reason = "${reason.text}; QFARM operates on numeric attributes only",
            )
        }

        // --- pass 2: exact-size value arrays for quantiles, plus the complete-row count ---
        val values = numericIdx.associateWith { DoubleArray(acc[it].nonNa) }
        val fillPos = IntArray(acc.size)
        var completeRows = 0

        if (numericIdx.isNotEmpty()) {
            readRows(path, gzipped, delimiter) { fields, isHeader ->
                if (isHeader) return@readRows
                var complete = true
                for (i in numericIdx) {
                    val v = parseCell(fields.getOrNull(i))
                    if (v == null || v.isNaN()) {
                        complete = false
                    } else {
                        val arr = values.getValue(i)
                        if (fillPos[i] < arr.size) arr[fillPos[i]++] = v
                    }
                }
                if (complete) completeRows++
            }
        }

        val numericColumns = numericIdx.map { i ->
            val a = acc[i]
            val sorted = values.getValue(i).copyOf(fillPos[i]).also { it.sort() }
            NumericColumn(
                name = header[i],
                nonNa = a.nonNa,
                na = rows - a.nonNa,
                min = a.min,
                max = a.max,
                mean = a.mean(),
                std = a.std(),
                quantiles = quantilesOf(sorted),
            )
        }

        return ProfileStats(
            rowsTotal = rows,
            columnsTotal = header.size,
            numericColumns = numericColumns,
            nonNumericColumns = nonNumeric,
            completeNumericRows = if (numericIdx.isEmpty()) 0 else completeRows,
            delimiter = delimiter,
        )
    }

    /**
     * Drops any column the engine's own load pass did not keep. The profiler mirrors the engine's
     * rules, so the two normally agree; when a future engine version diverges, the engine wins,
     * because it is the thing that will actually run the search.
     */
    fun reconcileWithEngine(stats: ProfileStats, engineNumericColumns: List<String>?): ProfileStats {
        if (engineNumericColumns == null) return stats
        val engineSet = engineNumericColumns.toSet()
        val rejected = stats.numericColumns.filter { it.name !in engineSet }
        if (rejected.isEmpty()) return stats
        return stats.copy(
            numericColumns = stats.numericColumns.filter { it.name in engineSet },
            nonNumericColumns = stats.nonNumericColumns + rejected.map {
                NonNumericColumn(
                    name = it.name,
                    dtype = "string",
                    reason = "rejected by the QFARM dataset loader; QFARM operates on numeric attributes only",
                )
            },
        )
    }

    /** Linear-interpolation quantiles (the "type 7" definition used by NumPy and R's default). */
    fun quantilesOf(sorted: DoubleArray): Quantiles {
        fun q(p: Double): Double {
            if (sorted.isEmpty()) return Double.NaN
            if (sorted.size == 1) return sorted[0]
            val pos = (sorted.size - 1) * p
            val lo = pos.toInt()
            val hi = minOf(lo + 1, sorted.size - 1)
            val frac = pos - lo
            return sorted[lo] + (sorted[hi] - sorted[lo]) * frac
        }
        return Quantiles(
            p0 = q(0.0), p1 = q(0.01), p5 = q(0.05), p10 = q(0.10), p25 = q(0.25),
            p50 = q(0.50), p75 = q(0.75), p90 = q(0.90), p95 = q(0.95), p99 = q(0.99),
            p100 = q(1.0),
        )
    }

    /**
     * Blank cells are missing values (the engine stores them as NaN and keeps the column); anything
     * else that fails to parse marks the whole column non-numeric.
     */
    private fun parseCell(raw: String?): Double? {
        val s = raw?.trim() ?: return null
        if (s.isEmpty() || s.equals("na", true) || s.equals("n/a", true) || s.equals("null", true)) return null
        return s.toDoubleOrNull()
    }

    private class ColumnAccumulator {
        var nonNa = 0
        var hasUnparseable = false
        var min = Double.POSITIVE_INFINITY
        var max = Double.NEGATIVE_INFINITY
        private var m = 0.0
        private var m2 = 0.0

        fun offer(raw: String?) {
            val s = raw?.trim()
            if (s.isNullOrEmpty() || s.equals("na", true) || s.equals("n/a", true) || s.equals("null", true)) return
            val v = s.toDoubleOrNull()
            if (v == null) {
                hasUnparseable = true
                return
            }
            if (v.isNaN()) return
            nonNa++
            if (v < min) min = v
            if (v > max) max = v
            // Welford's online update, so mean/std need no second pass and no catastrophic cancellation.
            val delta = v - m
            m += delta / nonNa
            m2 += delta * (v - m)
        }

        fun isNumeric() = !hasUnparseable && nonNa > 0
        fun skipReason() = if (hasUnparseable) SkipReason.NON_NUMERIC else SkipReason.ALL_NAN
        fun mean() = if (nonNa == 0) Double.NaN else m
        fun std() = if (nonNa < 2) 0.0 else sqrt(m2 / (nonNa - 1))
    }

    /**
     * Minimal RFC 4180 reader: quoted fields may contain the delimiter, newlines and doubled quotes.
     * [onRow] receives the header first (`isHeader = true`), then one call per data row. Wholly blank
     * lines are skipped, so a trailing newline does not produce a phantom row.
     *
     * The parser is an explicit state machine rather than a per-line split, so quoting and `\r\n`
     * behave identically no matter where the 64 KiB read boundary happens to land.
     */
    private fun readRows(
        path: Path,
        gzipped: Boolean,
        delimiter: Char,
        onRow: (fields: List<String>, isHeader: Boolean) -> Unit,
    ) {
        val raw = Files.newInputStream(path)
        val stream = if (gzipped) GZIPInputStream(raw) else raw
        BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8), 1 shl 16).use { reader ->
            val field = StringBuilder()
            var fields = ArrayList<String>()
            var first = true

            // Parser state.
            var inQuotes = false
            var quotePending = false // saw '"' inside a quoted field; the next char decides its meaning
            var rowStarted = false   // distinguishes a real empty first field from a blank line
            var skipLf = false       // swallow the '\n' of a "\r\n" pair

            fun endField() {
                fields.add(field.toString())
                field.setLength(0)
            }

            fun endRow() {
                endField()
                if (!(fields.size == 1 && fields[0].isEmpty() && !rowStarted)) {
                    onRow(fields, first)
                    first = false
                }
                fields = ArrayList()
                rowStarted = false
            }

            val buf = CharArray(1 shl 16)
            while (true) {
                val n = reader.read(buf)
                if (n < 0) break
                for (i in 0 until n) {
                    val c = buf[i]

                    if (quotePending) {
                        quotePending = false
                        if (c == '"') { // "" inside a quoted field is one literal quote
                            field.append('"')
                            continue
                        }
                        inQuotes = false // the closing quote ended the quoted section
                    }

                    if (inQuotes) {
                        if (c == '"') quotePending = true else field.append(c)
                        continue
                    }

                    if (skipLf) {
                        skipLf = false
                        if (c == '\n') continue
                    }

                    when (c) {
                        '"' -> { inQuotes = true; rowStarted = true }
                        delimiter -> { endField(); rowStarted = true }
                        '\n' -> endRow()
                        '\r' -> { endRow(); skipLf = true }
                        else -> { field.append(c); rowStarted = true }
                    }
                }
            }
            if (rowStarted || field.isNotEmpty() || fields.isNotEmpty()) endRow()
        }
    }
}
