package org.jetbrains.bio.qfarm.mcp.runner

import org.jetbrains.bio.qfarm.mcp.util.stripAnsi

/** The engine's three-way verdict on a dataset, spelled as `qfarm.jar check` prints it. */
enum class CheckStatus { READY, WARNING, ERROR }

/**
 * The parsed report of `qfarm.jar check`.
 *
 * qfarm 0.1.17 added the sub-command §13 of the build spec asks for: it parses and inspects the
 * dataset — column classification, quantiles, discrete columns and, when an RHS is supplied, the
 * target range — without running rule search, evolution, random-AUC generation or validation. It
 * ends with its own verdict:
 *
 * ```
 * === QFARM check ===
 * STATUS: ERROR
 *
 * Dataset/configuration is not ready for QFARM.
 *   ERROR: Right-hand-side column 'weight' was not found among the numeric columns.
 * ```
 *
 * That replaces the sentinel-target probe earlier versions of this server had to use, and it is the
 * server's source of truth for `loadable`, `jar_error` and the pre-search range check: the engine
 * decides, and its own wording is passed on to the caller.
 */
data class DatasetCheck(
    val status: CheckStatus,
    val errors: List<String>,
    val warnings: List<String>,
    /** The engine's own "Numeric columns kept" list; null when it never got as far as printing one. */
    val numericColumns: List<String>?,
    /** Column name to the reason the engine dropped it, e.g. `contains non-numeric values`. */
    val ignoredColumns: Map<String, String>,
    /** Column name to the engine's rendering of its distinct values, e.g. `[1, 2]`. */
    val discreteColumns: Map<String, String>,
    val rowsKept: Int?,
    val positiveLabels: Int?,
    val totalLabels: Int?,
) {
    /** READY and WARNING both mean the engine will run; only ERROR means it will not. */
    val loadable: Boolean get() = status != CheckStatus.ERROR

    /** The engine's own explanation of an ERROR verdict, or null when it did not object. */
    val errorText: String? get() = errors.joinToString(" ").takeIf { it.isNotBlank() }

    fun warnsAbout(fragment: String): Boolean = warnings.any { it.contains(fragment, ignoreCase = true) }

    companion object {
        /**
         * The two warnings that matter most to this server. `check` reports a degenerate RHS range —
         * one that selects no row, or one that selects every row — as a warning, but a *search* on
         * either does not fail: with no negative class or no positive class to separate, the engine
         * spins in the random-AUC baseline until `JOB_TIMEOUT_SEC` kills it, holding a worker slot
         * the whole time. Verified against 0.1.17 — a 399-row search that takes two seconds with a
         * normal range was still in the baseline after 45. So the server treats these two as fatal.
         */
        const val NO_POSITIVE_ROWS = "contains no positive rows"
        const val EVERY_ROW = "contains every row"

        /** A verdict the engine never reached: it died, or was killed, before printing `STATUS:`. */
        fun failed(reason: String) = DatasetCheck(
            status = CheckStatus.ERROR,
            errors = listOf(reason),
            warnings = emptyList(),
            numericColumns = null,
            ignoredColumns = emptyMap(),
            discreteColumns = emptyMap(),
            rowsKept = null,
            positiveLabels = null,
            totalLabels = null,
        )

        /**
         * Reads a `check` transcript. Returns null when it carries no `STATUS:` line, which means the
         * engine failed before forming a verdict and the caller should fall back to its stderr.
         */
        fun parse(stdout: String): DatasetCheck? {
            var status: CheckStatus? = null
            val errors = mutableListOf<String>()
            val warnings = mutableListOf<String>()
            var numeric: MutableList<String>? = null
            val ignored = linkedMapOf<String, String>()
            val discrete = linkedMapOf<String, String>()
            var rowsKept: Int? = null
            var positiveLabels: Int? = null
            var totalLabels: Int? = null

            var block = Block.NONE
            stdout.lines().forEach { rawLine ->
                val line = stripAnsi(rawLine).trim()

                // Section headers. Every list in the report is introduced by one and ends at the first
                // line that is blank, another header, or simply not a list entry.
                when {
                    line == NUMERIC_KEPT_HEADER -> { block = Block.NUMERIC; numeric = mutableListOf() }
                    line == IGNORED_HEADER -> block = Block.IGNORED
                    line.startsWith(DISCRETE_HEADER) -> block = Block.DISCRETE
                    line.isEmpty() || line.startsWith("===") -> block = Block.NONE
                    else -> {
                        val consumed = when (block) {
                            Block.NUMERIC -> ENTRY.find(line)?.also { numeric?.add(it.groupValues[1].trim()) }
                            Block.IGNORED -> ENTRY.find(line)
                                ?.also { ignored[it.groupValues[1].trim()] = it.groupValues[2].trim() }
                            Block.DISCRETE -> DISCRETE_ENTRY.find(line)
                                ?.also { discrete[it.groupValues[1].trim()] = it.groupValues[2].trim() }
                            Block.NONE -> null
                        }
                        if (consumed == null) {
                            block = Block.NONE
                            STATUS.find(line)?.let { m ->
                                status = runCatching { CheckStatus.valueOf(m.groupValues[1]) }.getOrNull() ?: status
                            }
                            ISSUE.find(line)?.let { m ->
                                val text = m.groupValues[2].trim()
                                if (m.groupValues[1] == "ERROR") errors += text else warnings += text
                            }
                            SHAPE.find(line)?.let { rowsKept = it.groupValues[1].toIntOrNull() }
                            POSITIVE_LABELS.find(line)?.let { m ->
                                positiveLabels = m.groupValues[1].toIntOrNull()
                                totalLabels = m.groupValues[2].toIntOrNull()
                            }
                        }
                    }
                }
            }

            return DatasetCheck(
                status = status ?: return null,
                errors = errors,
                warnings = warnings,
                numericColumns = numeric,
                ignoredColumns = ignored,
                discreteColumns = discrete,
                rowsKept = rowsKept,
                positiveLabels = positiveLabels,
                totalLabels = totalLabels,
            )
        }

        private enum class Block { NONE, NUMERIC, IGNORED, DISCRETE }

        private const val NUMERIC_KEPT_HEADER = "Numeric columns kept:"
        private const val IGNORED_HEADER = "Ignored columns:"
        private const val DISCRETE_HEADER = "=== Discrete columns ==="

        /** `- age_years (non-NA values: 13995)` / `- cohort (contains non-numeric values)`. */
        private val ENTRY = Regex("""^-\s+(.+?)\s+\((.*)\)$""")

        /** `- sex: [1, 2]`. */
        private val DISCRETE_ENTRY = Regex("""^-\s+(.+?):\s*(\[.*])$""")

        private val STATUS = Regex("""^STATUS:\s*(\w+)""")
        private val ISSUE = Regex("""^(ERROR|WARNING):\s*(.+)$""")
        private val SHAPE = Regex("""^Final dataset shape:\s*rows=(\d+),\s*cols=(\d+)""")
        private val POSITIVE_LABELS = Regex("""^Positive labels:\s*(\d+)\s*/\s*(\d+)""")
    }
}
