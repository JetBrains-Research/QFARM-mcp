package org.jetbrains.bio.qfarm.mcp.model

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

enum class ParamType { STRING, INTEGER, NUMBER, ENUM }

/**
 * One tunable of the QFARM engine, tying the JSON tool parameter to its CLI flag.
 *
 * [default] is the value this server treats as the default for the parameter. It usually mirrors the
 * engine's own default (from the QFARM README and `HyperParameters`), but need not: where it diverges
 * (e.g. `roc_comp`, `max_children`, `max_first_children`), the server's default wins, because
 * `SearchTool.buildCliArgs` forwards a non-null [default] to the CLI explicitly when the caller omits
 * the parameter. A null [default] means "no server default" — the flag is sent only when supplied,
 * and the engine's built-in default applies.
 */
data class ParamSpec(
    val name: String,
    val cliFlag: String,
    val type: ParamType,
    val default: JsonElement?,
    val description: String,
    val allowed: List<String>? = null,
    val min: Double? = null,
    val max: Double? = null,
) {
    fun toSchemaJson(): JsonObject = buildJsonObject {
        when (type) {
            ParamType.STRING -> put("type", "string")
            ParamType.INTEGER -> put("type", "integer")
            ParamType.NUMBER -> put("type", "number")
            ParamType.ENUM -> {
                put("type", "string")
                put(
                    "enum",
                    buildJsonArray { allowed.orEmpty().forEach { add(JsonPrimitive(it)) } },
                )
            }
        }
        put("description", description)
        default?.let { put("default", it) }
        min?.let { if (type == ParamType.INTEGER) put("minimum", it.toLong()) else put("minimum", it) }
        max?.let { if (type == ParamType.INTEGER) put("maximum", it.toLong()) else put("maximum", it) }
    }

    fun toCatalogueJson(): JsonObject = buildJsonObject {
        put("name", name)
        put("cli_flag", cliFlag)
        put("type", type.name.lowercase())
        put("default", default ?: JsonPrimitive(null as String?))
        put("description", description)
        put("allowed", allowed?.let { a -> buildJsonArray { a.forEach { add(JsonPrimitive(it)) } } } ?: JsonPrimitive(null as String?))
        put("minimum", min?.let { JsonPrimitive(it) } ?: JsonPrimitive(null as String?))
        put("maximum", max?.let { JsonPrimitive(it) } ?: JsonPrimitive(null as String?))
    }
}

/**
 * The `search` parameter catalogue.
 *
 * Verified against `java -jar qfarm-0.1.23.jar search --help`. Note that `--excl-cols` exists in the
 * engine CLI although it is absent from the build spec's table, and that `--roc-comp` also accepts
 * the long spellings (`child`, `child-plus-parent`, `merge`) — the short forms below are canonical.
 *
 * `--seed` (in `search` and `validate` since 0.1.17) is not published as a tunable, so every run uses
 * the engine's default of 42. Since the evolutions run on several threads, 0.1.23 documents that two
 * runs with the same seed can still give slightly different trees: runs are close, not bit-identical.
 *
 * 0.1.23 added an early-stop criterion to every evolution (`--stop-window`, `--stop-std-*`); the
 * `--evo-*-gen` values are now caps rather than fixed generation counts.
 */
object SearchParams {
    val RHS = ParamSpec(
        "rhs", "--rhs", ParamType.STRING, null,
        "Target (right-hand-side) column name. Must be one of the dataset's numeric columns.",
    )
    val RHS_RANGE = ParamSpec(
        "rhs_range", "--rhs-range", ParamType.STRING, null,
        "Absolute target range as 'lo,hi' or 'lo..hi'. The tokens MIN and MAX stand for the column " +
            "extremes, e.g. '4.0,MAX'. Provide exactly one of rhs_range or rhs_range_percentile.",
    )
    val RHS_RANGE_PERCENTILE = ParamSpec(
        "rhs_range_percentile", "--rhs-range-percentile", ParamType.STRING, null,
        "Target range in percentiles of the target column, as 'pLo,pHi' or 'pLo..pHi' with both " +
            "WHOLE numbers in [0,100], e.g. '90,100'. For a fractional cut-off use rhs_range with the " +
            "absolute value read off the profile's quantiles. " +
            "Provide exactly one of rhs_range or rhs_range_percentile.",
    )

    /** Tunables that are simply forwarded to the CLI when present. */
    val TUNABLES: List<ParamSpec> = listOf(
        ParamSpec(
            "name", "--name", ParamType.STRING, JsonPrimitive("test_run"),
            "Run name; becomes part of the results directory name inside the archive.",
        ),
        ParamSpec(
            "excl_cols", "--excl-cols", ParamType.STRING, null,
            "Comma-separated column names to exclude from the antecedent search.",
        ),
        ParamSpec(
            "min_support", "--min-support", ParamType.INTEGER, JsonPrimitive(1),
            "Minimum number of records a rule must cover.", min = 0.0,
        ),
        ParamSpec(
            "max_support", "--max-support", ParamType.INTEGER, JsonPrimitive(1_000_000),
            "Maximum number of records a rule may cover.", min = 1.0,
        ),
        ParamSpec(
            "max_width", "--max-width", ParamType.NUMBER, JsonPrimitive(1.0),
            "Maximum normalised width of a continuous attribute interval.", min = 0.0, max = 1.0,
        ),
        ParamSpec(
            "max_depth", "--max-depth", ParamType.INTEGER, JsonPrimitive(2),
            "Maximum antecedent length, i.e. rule-tree depth.", min = 1.0,
        ),
        ParamSpec(
            "max_children", "--max-children", ParamType.INTEGER, JsonPrimitive(3),
            "Maximum children per internal node of the rule tree.", min = 1.0,
        ),
        ParamSpec(
            "max_first_children", "--max-first-children", ParamType.INTEGER, JsonPrimitive(3),
            "Maximum children of the root node.", min = 1.0,
        ),
        ParamSpec(
            "evo_cheap_pop", "--evo-cheap-pop", ParamType.INTEGER, JsonPrimitive(200),
            "NSGA-II population size for the cheap (screening) evolution phase. At least 150: the " +
                "engine's early-stop rule is not safe for smaller populations. Use 150 for very wide " +
                "datasets (thousands of columns), where cheap evolutions dominate the run time.",
            min = 150.0,
        ),
        ParamSpec(
            "evo_cheap_gen", "--evo-cheap-gen", ParamType.INTEGER, JsonPrimitive(100),
            "Maximum generations for the cheap evolution phase; the stop criterion may end it earlier.",
            min = 1.0,
        ),
        ParamSpec(
            "evo_full_pop", "--evo-full-pop", ParamType.INTEGER, JsonPrimitive(500),
            "NSGA-II population size for the full evolution phase.", min = 2.0,
        ),
        ParamSpec(
            "evo_full_gen", "--evo-full-gen", ParamType.INTEGER, JsonPrimitive(500),
            "Maximum generations for the full evolution phase; the stop criterion may end it earlier.",
            min = 1.0,
        ),
        // The stop criterion (0.1.23). Each evolution ends once the standard deviation of d -- the
        // largest crowding distance on the first front -- over the last stop_window generations is at
        // most max(stop_std_limit, stop_std_per_pop / population), or at most stop_std_fixed.
        ParamSpec(
            "stop_window", "--stop-window", ParamType.INTEGER, JsonPrimitive(40),
            "Stop-criterion window: consecutive generations over which the largest crowding distance " +
                "on the first front must be stable. An evolution cannot stop before this generation.",
            min = 1.0,
        ),
        // The three std limits have no server default on purpose: the server forwards non-null
        // defaults, and sending --stop-std-limit / --stop-std-per-pop by default would make every
        // caller-supplied stop_std_fixed an engine error. Left out, the engine applies its own.
        ParamSpec(
            "stop_std_limit", "--stop-std-limit", ParamType.NUMBER, null,
            "Fixed part and lower bound of the stop limit: an evolution stops once the standard " +
                "deviation of the crowding distance over the window is at most " +
                "max(stop_std_limit, stop_std_per_pop / population). Engine default 0.02. " +
                "Cannot be combined with stop_std_fixed.",
            min = 0.0,
        ),
        ParamSpec(
            "stop_std_per_pop", "--stop-std-per-pop", ParamType.NUMBER, null,
            "Population-scaled part of the stop limit (see stop_std_limit). Engine default 7.0, which " +
                "gives a limit of 0.035 at population 200 and 0.02 from 350 up. " +
                "Cannot be combined with stop_std_fixed.",
            min = 0.0,
        ),
        ParamSpec(
            "stop_std_fixed", "--stop-std-fixed", ParamType.NUMBER, null,
            "One fixed stop limit for every population instead of the formula. " +
                "Cannot be combined with stop_std_limit or stop_std_per_pop.",
            min = 0.0,
        ),
        ParamSpec(
            "prob_mutation", "--prob-mutation", ParamType.NUMBER, JsonPrimitive(0.75),
            "Probability of mutating a gene during evolution.", min = 0.0, max = 1.0,
        ),
        ParamSpec(
            "std_mutation", "--std-mutation", ParamType.NUMBER, JsonPrimitive(0.02),
            "Standard deviation controlling mutation magnitude.", min = 0.0,
        ),
        ParamSpec(
            "alpha_threshold", "--alpha-threshold", ParamType.NUMBER, JsonPrimitive(0.05),
            "Significance threshold for the DeLong / empirical-AUC acceptance tests.",
            min = 0.0, max = 1.0,
        ),
        ParamSpec(
            "roc_comp", "--roc-comp", ParamType.ENUM, JsonPrimitive("m"),
            "ROC comparison mode: c = child front only, cp = child and parent fronts, m = Pareto " +
                "front of the merged child and parent solutions. The engine's own default is cp; " +
                "this server defaults to m.",
            allowed = listOf("c", "cp", "m"),
        ),
        ParamSpec(
            "rand_auc_cols", "--rand-auc-cols", ParamType.INTEGER, JsonPrimitive(1000),
            "Number of random columns used for the empirical AUC baseline that depth-1 nodes are " +
                "tested against, having no parent ROC curve to compare with. The smallest attainable " +
                "raw p-value is 1/(n+1), so small values make acceptance impossible.",
            min = 1.0,
        ),
    )

    val ALL: List<ParamSpec> = listOf(RHS, RHS_RANGE, RHS_RANGE_PERCENTILE) + TUNABLES

    fun byName(name: String): ParamSpec? = ALL.firstOrNull { it.name == name }
}

object ValidateParams {
    val TUNABLES: List<ParamSpec> = listOf(
        ParamSpec(
            "min_support", "--min-support", ParamType.INTEGER, null,
            "Override the minimum support used while re-optimising rules on the validation dataset.",
            min = 0.0,
        ),
        ParamSpec(
            "max_support", "--max-support", ParamType.INTEGER, null,
            "Override the maximum support used while re-optimising rules on the validation dataset.",
            min = 1.0,
        ),
        ParamSpec(
            "spearman_threshold", "--spearman-threshold", ParamType.NUMBER, null,
            "Smoothed-Spearman distance threshold for the distribution check (engine default 0.2).",
            min = 0.0,
        ),
    )

    fun byName(name: String): ParamSpec? = TUNABLES.firstOrNull { it.name == name }
}

// ---------------------------------------------------------------------------
// Argument coercion / validation
// ---------------------------------------------------------------------------

/** Reads [spec] out of [args], validating its type and bounds. Returns null when absent. */
fun readParam(args: JsonObject, spec: ParamSpec): String? {
    val raw = args[spec.name] ?: return null
    val prim = raw as? JsonPrimitive
        ?: fail(ErrorCode.INVALID_ARGUMENT, "Parameter '${spec.name}' must be a scalar value.")
    if (prim.content == "null" && !prim.isString) return null

    return when (spec.type) {
        ParamType.STRING -> prim.content.also {
            if (it.isBlank()) fail(ErrorCode.INVALID_ARGUMENT, "Parameter '${spec.name}' must not be blank.")
        }

        ParamType.ENUM -> prim.content.also {
            if (spec.allowed != null && it !in spec.allowed) {
                fail(
                    ErrorCode.INVALID_ARGUMENT,
                    "Parameter '${spec.name}' must be one of ${spec.allowed}, got '$it'.",
                )
            }
        }

        ParamType.INTEGER -> {
            val v = prim.longOrNull
                ?: fail(ErrorCode.INVALID_ARGUMENT, "Parameter '${spec.name}' must be an integer, got '${prim.content}'.")
            checkBounds(spec, v.toDouble())
            v.toString()
        }

        ParamType.NUMBER -> {
            val v = prim.doubleOrNull
                ?: fail(ErrorCode.INVALID_ARGUMENT, "Parameter '${spec.name}' must be a number, got '${prim.content}'.")
            checkBounds(spec, v)
            // Render without a locale so the CLI always sees '.' as the decimal separator.
            if (v == v.toLong().toDouble()) v.toLong().toString() else v.toString()
        }
    }
}

private fun checkBounds(spec: ParamSpec, v: Double) {
    spec.min?.let {
        if (v < it) fail(ErrorCode.INVALID_ARGUMENT, "Parameter '${spec.name}' must be >= $it, got $v.")
    }
    spec.max?.let {
        if (v > it) fail(ErrorCode.INVALID_ARGUMENT, "Parameter '${spec.name}' must be <= $it, got $v.")
    }
}

fun requireString(args: JsonObject, name: String): String {
    val prim = args[name]?.jsonPrimitive
        ?: fail(ErrorCode.INVALID_ARGUMENT, "Missing required parameter '$name'.")
    val s = prim.content
    if (s.isBlank()) fail(ErrorCode.INVALID_ARGUMENT, "Parameter '$name' must not be blank.")
    return s
}

fun optionalBoolean(args: JsonObject, name: String, default: Boolean): Boolean =
    (args[name] as? JsonPrimitive)?.let { runCatching { it.boolean }.getOrNull() } ?: default

/**
 * A target range parsed from either the absolute or the percentile spelling.
 *
 * [lowerBound] / [upperBound] are the resolved numeric bounds of an absolute range, with null for the
 * `MIN` / `MAX` tokens. They are absent entirely for a percentile range, whose cut-offs the engine
 * derives from the data itself.
 */
data class RangeSpec(
    val flag: String,
    val value: String,
    val isPercentile: Boolean,
    val lowerBound: Double? = null,
    val upperBound: Double? = null,
)

private val RANGE_SEPARATOR = Regex("\\.\\.|,")

/**
 * `--stop-std-fixed` replaces the stop-limit formula, so the engine refuses it next to either of the
 * formula's two terms. Checked here so the caller hears about it before a worker slot is taken.
 */
fun checkStopCriterion(args: JsonObject) {
    if (readParam(args, SearchParams.byName("stop_std_fixed")!!) == null) return
    val clashing = listOf("stop_std_limit", "stop_std_per_pop")
        .filter { readParam(args, SearchParams.byName(it)!!) != null }
    if (clashing.isNotEmpty()) {
        fail(
            ErrorCode.INVALID_ARGUMENT,
            "Parameter 'stop_std_fixed' cannot be combined with ${clashing.joinToString(" or ") { "'$it'" }}: " +
                "it replaces the max(stop_std_limit, stop_std_per_pop / population) formula.",
        )
    }
}

/**
 * Enforces the "exactly one of rhs_range / rhs_range_percentile" rule that the MCP SDK's typed
 * [io.modelcontextprotocol.kotlin.sdk.types.ToolSchema] cannot express as a JSON-Schema `oneOf`,
 * and pre-validates the range so an obviously bad spec fails before a worker slot is taken.
 */
fun parseRangeSpec(args: JsonObject): RangeSpec {
    val absolute = readParam(args, SearchParams.RHS_RANGE)
    val percentile = readParam(args, SearchParams.RHS_RANGE_PERCENTILE)

    if (absolute != null && percentile != null) {
        fail(
            ErrorCode.RANGE_SPEC_INVALID,
            "Provide exactly one of 'rhs_range' or 'rhs_range_percentile', not both.",
        )
    }
    if (absolute == null && percentile == null) {
        fail(
            ErrorCode.RANGE_SPEC_INVALID,
            "One of 'rhs_range' or 'rhs_range_percentile' must be provided.",
        )
    }

    val paramName = if (absolute != null) "rhs_range" else "rhs_range_percentile"
    val raw = (absolute ?: percentile)!!.trim().removePrefix("[").removeSuffix("]")
    val parts = raw.split(RANGE_SEPARATOR).map { it.trim() }
    if (parts.size != 2 || parts.any { it.isEmpty() }) {
        fail(
            ErrorCode.RANGE_SPEC_INVALID,
            "Parameter '$paramName' must be 'lo,hi' or 'lo..hi', got '$raw'.",
        )
    }

    if (percentile != null) {
        // The engine truncates a fractional percentile bound to the integer below it: 0.1.17 resolves
        // "50.9,100" to exactly the same cut-off as "50,100", without saying so. Rejecting it here
        // keeps the requested range honest rather than quietly answering a different question.
        val lo = parts[0].toIntOrNull()
        val hi = parts[1].toIntOrNull()
        if (lo == null || hi == null) {
            fail(
                ErrorCode.RANGE_SPEC_INVALID,
                "Percentile bounds must be whole numbers, got '$raw'. " +
                    "Use rhs_range with the absolute value from the profile's quantiles for finer control.",
            )
        }
        if (lo < 0 || lo > 100 || hi < 0 || hi > 100) {
            fail(ErrorCode.RANGE_SPEC_INVALID, "Percentiles must be in [0,100], got '$raw'.")
        }
        if (lo > hi) {
            fail(ErrorCode.RANGE_SPEC_INVALID, "Lower percentile must be <= upper, got '$raw'.")
        }
        return RangeSpec(SearchParams.RHS_RANGE_PERCENTILE.cliFlag, "$lo,$hi", isPercentile = true)
    }

    // Bounds are passed through verbatim once validated, so a value the caller wrote as "1e9" or
    // "4.00" reaches the engine unchanged instead of being re-rendered by Kotlin.
    val loRaw = parts[0]
    val hiRaw = parts[1]
    val lo = if (loRaw.equals("MIN", true)) null else loRaw.toDoubleOrNull()
        ?: fail(
            ErrorCode.RANGE_SPEC_INVALID,
            "Parameter 'rhs_range' bounds must be numbers or the tokens MIN/MAX, got '$raw'.",
        )
    val hi = if (hiRaw.equals("MAX", true)) null else hiRaw.toDoubleOrNull()
        ?: fail(
            ErrorCode.RANGE_SPEC_INVALID,
            "Parameter 'rhs_range' bounds must be numbers or the tokens MIN/MAX, got '$raw'.",
        )
    if (lo != null && hi != null && lo > hi) {
        fail(ErrorCode.RANGE_SPEC_INVALID, "Lower bound must be <= upper bound, got '$raw'.")
    }
    val loToken = if (loRaw.equals("MIN", true)) "MIN" else loRaw
    val hiToken = if (hiRaw.equals("MAX", true)) "MAX" else hiRaw
    return RangeSpec(
        flag = SearchParams.RHS_RANGE.cliFlag,
        value = "$loToken,$hiToken",
        isPercentile = false,
        lowerBound = lo,
        upperBound = hi,
    )
}
