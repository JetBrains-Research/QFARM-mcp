package org.jetbrains.bio.qfarm.mcp.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** JSON codec used for everything this server emits: stable field order, no nulls omitted by accident. */
val QfarmJson: Json = Json {
    prettyPrint = false
    encodeDefaults = true
    explicitNulls = true
    ignoreUnknownKeys = true
}

/** Same codec, formatted — used for the on-disk `profile.json` / `run_meta.json` artifacts. */
val QfarmJsonPretty: Json = Json(QfarmJson) { prettyPrint = true }

// ---------------------------------------------------------------------------
// Dataset profile (Capability 1)
// ---------------------------------------------------------------------------

@Serializable
data class Quantiles(
    val p0: Double,
    val p1: Double,
    val p5: Double,
    val p10: Double,
    val p25: Double,
    val p50: Double,
    val p75: Double,
    val p90: Double,
    val p95: Double,
    val p99: Double,
    val p100: Double,
)

@Serializable
data class NumericColumn(
    val name: String,
    @SerialName("non_na") val nonNa: Int,
    val na: Int,
    val min: Double,
    val max: Double,
    val mean: Double,
    val std: Double,
    val quantiles: Quantiles,
)

@Serializable
data class NonNumericColumn(
    val name: String,
    val dtype: String,
    val reason: String,
)

@Serializable
data class DatasetProfile(
    @SerialName("upload_uuid") val uploadUuid: String,
    val filename: String?,
    @SerialName("numeric_columns") val numericColumns: List<NumericColumn>,
    @SerialName("non_numeric_columns") val nonNumericColumns: List<NonNumericColumn>,
    @SerialName("complete_numeric_rows") val completeNumericRows: Int,
    val loadable: Boolean,
    @SerialName("jar_error") val jarError: String?,
    /**
     * The engine's own verdict from `qfarm.jar check`: READY, WARNING or ERROR. Defaulted so that
     * profiles stored before the engine had a `check` sub-command still decode.
     */
    @SerialName("check_status") val checkStatus: String = "READY",
    /**
     * Non-fatal issues `check` reported — constant columns, missing values, an RHS range that selects
     * everything. A search will still run; these are what the caller may want to fix first.
     */
    val warnings: List<String> = emptyList(),
    @SerialName("rows_total") val rowsTotal: Int,
    @SerialName("columns_total") val columnsTotal: Int,
    val delimiter: String,
    @SerialName("created_at") val createdAt: String,
    @SerialName("expires_at") val expiresAt: String,
)

// ---------------------------------------------------------------------------
// Shared artifact reference
// ---------------------------------------------------------------------------

@Serializable
data class ArchiveRef(
    @SerialName("resource_uri") val resourceUri: String,
    @SerialName("download_url") val downloadUrl: String,
    @SerialName("size_bytes") val sizeBytes: Long,
    val sha256: String,
    val contents: List<String>,
)

// ---------------------------------------------------------------------------
// Search result (Capability 2)
// ---------------------------------------------------------------------------

@Serializable
data class MinMaxMean(val min: Double?, val max: Double?, val mean: Double?)

@Serializable
data class AucStats(
    val root: Double?,
    @SerialName("best_node") val bestNode: Double?,
    @SerialName("per_depth_mean") val perDepthMean: List<Double>,
)

@Serializable
data class DelongStats(val performed: Int, val passed: Int)

@Serializable
data class TreeStats(
    @SerialName("nodes_total") val nodesTotal: Int,
    @SerialName("nodes_accepted") val nodesAccepted: Int,
    @SerialName("nodes_rejected") val nodesRejected: Int,
    @SerialName("max_depth_reached") val maxDepthReached: Int,
    @SerialName("nodes_per_depth") val nodesPerDepth: Map<String, Int>,
    @SerialName("avg_branching_factor") val avgBranchingFactor: Double,
    @SerialName("pareto_front_size") val paretoFrontSize: MinMaxMean,
    val auc: AucStats,
    @SerialName("delong_tests") val delongTests: DelongStats,
    @SerialName("rules_total") val rulesTotal: Int,
    @SerialName("representative_rules") val representativeRules: Int,
)

@Serializable
data class Generations(val cheap: Int?, val full: Int?)

@Serializable
data class RuntimeStats(
    @SerialName("wall_time_sec") val wallTimeSec: Double,
    @SerialName("jar_runtime_sec") val jarRuntimeSec: Double?,
    @SerialName("cheap_phase_sec") val cheapPhaseSec: Double?,
    @SerialName("full_phase_sec") val fullPhaseSec: Double?,
    val generations: Generations,
    /** Estimated as population x generations x NSGA-II invocations; the JAR reports no exact count. */
    val evaluations: Long?,
    @SerialName("nsga2_invocations") val nsga2Invocations: Int,
    @SerialName("peak_memory_mb") val peakMemoryMb: Double?,
    @SerialName("jar_exit_code") val jarExitCode: Int,
    /**
     * Always null: qfarm has a `--seed` flag (since 0.1.17), but the server never passes it, so every
     * run uses the engine's own default and there is no per-run seed to report. Even at a fixed seed
     * the multi-threaded evolutions can give slightly different trees (documented since 0.1.23).
     */
    val seed: Int?,
)

/** The target side of the mined rules, as the engine resolved it for this dataset. */
@Serializable
data class TargetInfo(
    val column: String,
    /** Absolute lower bound the engine used, even when the caller asked in percentiles. */
    @SerialName("range_low") val rangeLow: Double?,
    @SerialName("range_high") val rangeHigh: Double?,
    /** Rows inside the target range, i.e. the positive class the AUCs are computed against. */
    @SerialName("positive_labels") val positiveLabels: Int?,
    @SerialName("total_labels") val totalLabels: Int?,
)

@Serializable
data class SearchResult(
    @SerialName("search_uuid") val searchUuid: String,
    @SerialName("upload_uuid") val uploadUuid: String,
    /**
     * `final_rules_summary.txt`, verbatim. Since 0.1.17 the engine draws the rule tree with box
     * characters — `Tree | DeLong p-val | AUC | plots`, one row per node, indentation showing
     * parentage — instead of the flat `ID | Pn | p-value | AUC | area` table it used to print. Node
     * ids, parent ids and the per-node area are in `final_rules_table.csv` inside the archive.
     *
     * The plot after each attribute is the fraction of that node's Pareto front covering each
     * percentile range of the attribute.
     */
    @SerialName("summary_text") val summaryText: String,
    val target: TargetInfo,
    val archive: ArchiveRef,
    @SerialName("summary_uri") val summaryUri: String,
    @SerialName("tree_stats") val treeStats: TreeStats,
    @SerialName("runtime_stats") val runtimeStats: RuntimeStats,
    @SerialName("params_used") val paramsUsed: JsonObject,
    /** The QFARM engine that produced this result, from engine.properties. */
    @SerialName("engine_version") val engineVersion: String,
    @SerialName("created_at") val createdAt: String,
    @SerialName("expires_at") val expiresAt: String,
)

// ---------------------------------------------------------------------------
// Validation result (Capability 3)
// ---------------------------------------------------------------------------

@Serializable
data class PValueStats(val min: Double?, val median: Double?)

@Serializable
data class ValidationStats(
    @SerialName("failure_reasons") val failureReasons: Map<String, Int>,
    @SerialName("roc_pvalue") val rocPvalue: PValueStats,
    @SerialName("dist_distance") val distDistance: PValueStats,
    @SerialName("pass_rate") val passRate: Double?,
)

@Serializable
data class ValidationResult(
    @SerialName("validation_uuid") val validationUuid: String,
    @SerialName("search_uuid") val searchUuid: String,
    @SerialName("upload_uuid") val uploadUuid: String,
    @SerialName("summary_text") val summaryText: String,
    val archive: ArchiveRef,
    @SerialName("summary_uri") val summaryUri: String,
    @SerialName("common_columns") val commonColumns: List<String>,
    @SerialName("initial_only_columns") val initialOnlyColumns: List<String>,
    @SerialName("validation_only_columns") val validationOnlyColumns: List<String>,
    @SerialName("rules_validated") val rulesValidated: Int,
    @SerialName("rules_skipped") val rulesSkipped: Int,
    @SerialName("skipped_rules") val skippedRules: List<String>,
    @SerialName("validation_stats") val validationStats: ValidationStats,
    @SerialName("params_used") val paramsUsed: JsonObject,
    /** The QFARM engine that produced this result, from engine.properties. */
    @SerialName("engine_version") val engineVersion: String,
    @SerialName("created_at") val createdAt: String,
    @SerialName("expires_at") val expiresAt: String,
)

// ---------------------------------------------------------------------------
// Jobs
// ---------------------------------------------------------------------------

enum class JobStatus { working, completed, failed, cancelled }

@Serializable
data class JobProgress(
    /**
     * Monotonically increasing units of work completed. For a search these are NSGA-II range
     * searches, for a validation they are rules re-evaluated; see [unit].
     */
    val progress: Long,
    /**
     * Total units of work. Known up front for a validation; for a search it is the engine's own
     * estimate, which it revises as the tree grows, and null until it publishes one.
     */
    val total: Long?,
    val message: String,
    @SerialName("elapsed_sec") val elapsedSec: Double,
    /** The engine's own percentage complete, 0..100; null before it publishes an estimate. */
    val percent: Double? = null,
    /** The engine's own estimate of the seconds remaining; null before it publishes one. */
    @SerialName("eta_sec") val etaSec: Long? = null,
    /**
     * Seconds a caller should wait before polling again — scaled to the work left, so a long run is
     * not asked every two seconds and a nearly-finished one is not missed for thirty.
     *
     * Every poll costs a client a round trip, and an LLM agent a whole turn, so this is advice worth
     * following rather than a formality. The Tasks extension carries the same number as
     * `pollInterval` on `tasks/get`.
     */
    @SerialName("poll_interval_sec") val pollIntervalSec: Long = 2,
    /** `starting`, `cheap-evo`, `full-evo` or `validating`. */
    val phase: String = "starting",
    @SerialName("nodes_accepted") val nodesAccepted: Long = 0,
    @SerialName("nodes_pruned") val nodesPruned: Long = 0,
    /**
     * Deepest antecedent currently being optimised. Runs ahead of the final
     * `tree_stats.max_depth_reached`, which counts only depths that produced an accepted node.
     */
    @SerialName("max_depth") val maxDepth: Int = 0,
    /** What [progress] counts: `nsga2_range_searches` or `rules`. */
    val unit: String = "nsga2_range_searches",
)

@Serializable
data class JobStatusView(
    @SerialName("job_uuid") val jobUuid: String,
    val kind: String,
    val status: String,
    val progress: JobProgress?,
    @SerialName("result_uuid") val resultUuid: String?,
    val error: ErrorBody?,
    @SerialName("created_at") val createdAt: String,
)
