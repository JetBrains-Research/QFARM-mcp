package qfarm.mcp.runner

import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import qfarm.mcp.model.AucStats
import qfarm.mcp.model.DelongStats
import qfarm.mcp.model.Generations
import qfarm.mcp.model.MinMaxMean
import qfarm.mcp.model.PValueStats
import qfarm.mcp.model.QfarmJson
import qfarm.mcp.model.RuntimeStats
import qfarm.mcp.model.TreeStats
import qfarm.mcp.model.ValidationStats
import qfarm.mcp.util.parseDelimited
import qfarm.mcp.util.stripAnsi

/** One accepted node of the rule tree, as recorded in `log.jsonl`. */
data class RuleRecord(
    /** The verbatim source line, so a filtered rules file can be rebuilt without re-serialising. */
    val raw: String,
    val attributes: List<String>,
    val depth: Int,
    val deltaArea: Double?,
    val totalArea: Double?,
    val delongPOneSided: Double?,
    val delongAucChild: Double?,
)

/**
 * A parsed `log.jsonl`. The file is the engine's own record of a run and doubles as the input to
 * `validate --rules`, so both the metadata line and the rule lines are kept verbatim.
 */
data class QfarmLog(
    val metadataRaw: String?,
    val metadata: JsonObject?,
    val rules: List<RuleRecord>,
    val summary: JsonObject?,
) {
    val hyperparameters: JsonObject? get() = metadata?.get("hyperparameters")?.jsonObject
    val rhsColumn: String? get() = metadata?.get("rhs")?.jsonObject?.get("rhs")?.jsonPrimitive?.content
    val totalRuntimeSeconds: Double? get() = summary?.get("totalRuntimeSeconds")?.jsonPrimitive?.doubleOrNull

    fun hyperInt(name: String): Int? = hyperparameters?.get(name)?.jsonPrimitive?.intOrNull
    fun hyperDouble(name: String): Double? = hyperparameters?.get(name)?.jsonPrimitive?.doubleOrNull
}

/** A row of `final_rules_table.csv`. */
data class RuleTableRow(
    val nodeId: Int,
    val parentId: Int?,
    val rule: String,
    val pValue: Double?,
    val auc: Double?,
    val area: Double?,
) {
    /** Antecedent length, counted from the rule text (`x0 ∧ x1 -> y ∈ [...]`). */
    val depth: Int get() = if (rule == "START") 0 else rule.substringBefore("->").count { it == '∧' } + 1
}

/** A row of `validation_summary.txt`. */
data class ValidationRow(
    val nodeId: Int,
    val parentId: Int?,
    val rocPValue: Double?,
    val auc: Double?,
    val area: Double?,
    val distance: Double?,
    val status: String,
    val isRoot: Boolean,
)

object LogParser {

    val VALIDATION_STATUSES = listOf("OK", "MISSING", "ROC_FAIL", "PARENT_FAIL", "DIST_FAIL", "KS_FAIL")

    // -- log.jsonl ----------------------------------------------------------

    fun parseLog(path: Path): QfarmLog {
        if (!path.exists()) return QfarmLog(null, null, emptyList(), null)
        var metadataRaw: String? = null
        var metadata: JsonObject? = null
        var summary: JsonObject? = null
        val rules = mutableListOf<RuleRecord>()

        path.readText().lineSequence().forEach { line ->
            if (line.isBlank()) return@forEach
            val obj = runCatching { QfarmJson.parseToJsonElement(line).jsonObject }.getOrNull() ?: return@forEach
            when (obj["type"]?.jsonPrimitive?.content) {
                "metadata" -> { metadataRaw = line; metadata = obj }
                "summary" -> summary = obj
                "rule" -> rules += obj.toRuleRecord(line)
            }
        }
        return QfarmLog(metadataRaw, metadata, rules, summary)
    }

    private fun JsonObject.toRuleRecord(raw: String): RuleRecord {
        val attrs = this["rule"]?.jsonArray?.map { it.jsonPrimitive.content } ?: emptyList()
        val delong = this["deLong"]?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.jsonObject
        return RuleRecord(
            raw = raw,
            attributes = attrs,
            depth = this["depth"]?.jsonPrimitive?.intOrNull ?: attrs.size,
            deltaArea = this["deltaArea"]?.jsonPrimitive?.doubleOrNull,
            totalArea = this["totalArea"]?.jsonPrimitive?.doubleOrNull,
            delongPOneSided = delong?.get("pOneSided")?.jsonPrimitive?.doubleOrNull,
            delongAucChild = delong?.get("auc2")?.jsonPrimitive?.doubleOrNull,
        )
    }

    // -- final_rules_table.csv ----------------------------------------------

    fun parseRuleTable(path: Path): List<RuleTableRow> {
        if (!path.exists()) return emptyList()
        val rows = parseDelimited(path.readText(), ',')
        if (rows.isEmpty()) return emptyList()
        val header = rows.first().map { it.trim() }
        val idx = header.withIndex().associate { (i, h) -> h to i }
        fun cell(r: List<String>, name: String) = idx[name]?.let { r.getOrNull(it) }?.trim().orEmpty()

        return rows.drop(1).mapNotNull { r ->
            val id = cell(r, "nID").toIntOrNull() ?: return@mapNotNull null
            RuleTableRow(
                nodeId = id,
                parentId = cell(r, "pnID").toIntOrNull(),
                rule = cell(r, "rule"),
                pValue = cell(r, "p_value").toDoubleOrNull(),
                auc = cell(r, "auc").toDoubleOrNull(),
                area = cell(r, "area").toDoubleOrNull(),
            )
        }
    }

    /** Data rows of `representative_rules_table.tsv`, excluding its header. */
    fun countRepresentativeRules(path: Path): Int {
        if (!path.exists()) return 0
        return (parseDelimited(path.readText(), '\t').size - 1).coerceAtLeast(0)
    }

    // -- statistics ---------------------------------------------------------

    fun buildTreeStats(
        log: QfarmLog,
        table: List<RuleTableRow>,
        representativeRules: Int,
        markers: StdoutMarkers,
        alphaThreshold: Double?,
    ): TreeStats {
        val accepted = log.rules
        val rejected = markers.filteredOut
        val nodesPerDepth = accepted.groupingBy { it.depth.toString() }.eachCount()

        val nonRoot = table.filter { it.rule != "START" }
        val parents = nonRoot.mapNotNull { it.parentId }
        val branching = if (parents.isEmpty()) 0.0 else parents.size.toDouble() / parents.distinct().size

        val aucByDepth = nonRoot.filter { it.auc != null }.groupBy { it.depth }
        val perDepthMean = aucByDepth.keys.sorted().map { d -> aucByDepth.getValue(d).mapNotNull { it.auc }.average() }

        val fronts = markers.paretoFrontSizes
        val alpha = alphaThreshold ?: log.hyperDouble("alphaThreshold") ?: 0.05
        val delongPerformed = accepted.count { it.delongPOneSided != null }
        val delongPassed = accepted.count { it.delongPOneSided != null && it.delongPOneSided <= alpha }

        return TreeStats(
            // nodes_total counts every candidate node the engine evaluated: those kept in the tree
            // plus those the significance filter discarded. The synthetic START root is not a candidate.
            nodesTotal = accepted.size + rejected,
            nodesAccepted = accepted.size,
            nodesRejected = rejected,
            maxDepthReached = accepted.maxOfOrNull { it.depth } ?: 0,
            nodesPerDepth = nodesPerDepth.toSortedMap().toMap(),
            avgBranchingFactor = branching,
            paretoFrontSize = MinMaxMean(
                min = fronts.minOrNull()?.toDouble(),
                max = fronts.maxOrNull()?.toDouble(),
                mean = fronts.takeIf { it.isNotEmpty() }?.average(),
            ),
            auc = AucStats(
                // The START node is the empty rule; the engine assigns it no AUC.
                root = null,
                bestNode = nonRoot.mapNotNull { it.auc }.maxOrNull(),
                perDepthMean = perDepthMean,
            ),
            delongTests = DelongStats(delongPerformed, delongPassed),
            rulesTotal = nonRoot.size,
            representativeRules = representativeRules,
        )
    }

    fun buildRuntimeStats(log: QfarmLog, outcome: RunOutcome): RuntimeStats {
        val m = outcome.markers
        val cheapPop = log.hyperInt("popSizeCheap")
        val cheapGen = log.hyperInt("maxGenCheap")
        val fullPop = log.hyperInt("popSizeFull")
        val fullGen = log.hyperInt("maxGenFull")

        // The engine reports no evaluation counter, so this is population x generations x invocation
        // count — an upper bound that tracks the real cost closely enough to compare runs.
        val evaluations = if (cheapPop != null && cheapGen != null && fullPop != null && fullGen != null) {
            m.cheapInvocations.toLong() * cheapPop * cheapGen + m.fullInvocations.toLong() * fullPop * fullGen
        } else {
            null
        }

        return RuntimeStats(
            wallTimeSec = outcome.wallTimeSec,
            jarRuntimeSec = log.totalRuntimeSeconds ?: m.jarRuntimeSec,
            cheapPhaseSec = m.cheapPhaseSec(),
            fullPhaseSec = m.fullPhaseSec(),
            generations = Generations(cheapGen, fullGen),
            evaluations = evaluations,
            nsga2Invocations = m.nsga2Invocations(),
            peakMemoryMb = outcome.peakMemoryMb,
            jarExitCode = outcome.exitCode,
            seed = null,
        )
    }

    // -- validation_summary.txt ---------------------------------------------

    private val LEADING_COLUMNS = Regex("""^\s*(\d+)\s+(\d+|-)\s+(.*)$""")
    private val NUMBER = Regex("""[-+]?\d*\.?\d+(?:[eE][-+]?\d+)?""")

    /**
     * Reads the engine's validation report.
     *
     * The rightmost column holds sparkline plots full of spaces, so the row is split on the status
     * token instead of on whitespace: everything before it is the fixed numeric prefix
     * (`ROC p`, `AUC`, `area`, `dist`), everything after it is decoration.
     */
    fun parseValidationSummary(path: Path): List<ValidationRow> {
        if (!path.exists()) return emptyList()
        return path.readText().lines().mapNotNull { rawLine ->
            val line = stripAnsi(rawLine)
            val m = LEADING_COLUMNS.find(line) ?: return@mapNotNull null
            val rest = m.groupValues[3]
            val status = VALIDATION_STATUSES.firstOrNull { Regex("""\b$it\b""").containsMatchIn(rest) }
                ?: return@mapNotNull null
            val prefix = rest.substringBefore(status)
            val numbers = NUMBER.findAll(prefix).map { it.value.toDouble() }.toList()
            val isRoot = rest.substringAfter(status).contains("START")

            ValidationRow(
                nodeId = m.groupValues[1].toInt(),
                parentId = m.groupValues[2].toIntOrNull(),
                rocPValue = numbers.getOrNull(0).takeIf { numbers.size >= 4 },
                auc = numbers.getOrNull(1).takeIf { numbers.size >= 4 },
                area = numbers.getOrNull(2).takeIf { numbers.size >= 4 },
                distance = numbers.getOrNull(3).takeIf { numbers.size >= 4 },
                status = status,
                isRoot = isRoot,
            )
        }
    }

    fun buildValidationStats(rows: List<ValidationRow>, skippedMissingColumn: Int): ValidationStats {
        val evaluated = rows.filterNot { it.isRoot }
        val reasons = linkedMapOf<String, Int>()
        VALIDATION_STATUSES.filterNot { it == "OK" }.forEach { reasons[it] = 0 }
        evaluated.forEach { row ->
            if (row.status != "OK") reasons[row.status] = (reasons[row.status] ?: 0) + 1
        }
        reasons["SKIPPED_MISSING_COLUMN"] = skippedMissingColumn

        val passed = evaluated.count { it.status == "OK" }
        val considered = evaluated.size + skippedMissingColumn

        return ValidationStats(
            failureReasons = reasons,
            rocPvalue = statsOf(evaluated.mapNotNull { it.rocPValue }),
            distDistance = statsOf(evaluated.mapNotNull { it.distance }),
            passRate = if (considered == 0) null else passed.toDouble() / considered,
        )
    }

    private fun statsOf(values: List<Double>): PValueStats {
        if (values.isEmpty()) return PValueStats(null, null)
        val sorted = values.sorted()
        val median = if (sorted.size % 2 == 1) {
            sorted[sorted.size / 2]
        } else {
            (sorted[sorted.size / 2 - 1] + sorted[sorted.size / 2]) / 2
        }
        return PValueStats(sorted.first(), median)
    }

    // -- helpers ------------------------------------------------------------

    fun hyperparametersAsJson(log: QfarmLog): JsonObject = log.hyperparameters ?: JsonObject(emptyMap())
}
