package org.jetbrains.bio.qfarm.mcp.tools

import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.copyToRecursively
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.uuid.Uuid
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import org.jetbrains.bio.qfarm.mcp.jobs.JobContext
import org.jetbrains.bio.qfarm.mcp.jobs.JobResult
import org.jetbrains.bio.qfarm.mcp.jobs.ProgressMonitor
import org.jetbrains.bio.qfarm.mcp.model.ErrorCode
import org.jetbrains.bio.qfarm.mcp.model.QfarmJsonPretty
import org.jetbrains.bio.qfarm.mcp.model.RangeSpec
import org.jetbrains.bio.qfarm.mcp.model.SearchParams
import org.jetbrains.bio.qfarm.mcp.model.SearchResult
import org.jetbrains.bio.qfarm.mcp.model.checkStopCriterion
import org.jetbrains.bio.qfarm.mcp.model.fail
import org.jetbrains.bio.qfarm.mcp.model.parseRangeSpec
import org.jetbrains.bio.qfarm.mcp.model.readParam
import org.jetbrains.bio.qfarm.mcp.model.requireString
import org.jetbrains.bio.qfarm.mcp.runner.CheckStatus
import org.jetbrains.bio.qfarm.mcp.runner.DatasetCheck
import org.jetbrains.bio.qfarm.mcp.runner.LogParser
import org.jetbrains.bio.qfarm.mcp.runner.RunOutcome
import org.jetbrains.bio.qfarm.mcp.store.JobRow
import org.jetbrains.bio.qfarm.mcp.store.Storage
import org.jetbrains.bio.qfarm.mcp.store.UploadRow
import org.jetbrains.bio.qfarm.mcp.runner.EnginePin

/**
 * Capability 2 — mine rules on an uploaded dataset.
 *
 * Argument validation happens on the calling thread so that a bad target column or range is rejected
 * immediately, before a worker slot and a JVM are spent on it. Everything after that runs as a job.
 */
class SearchTool(private val ctx: ToolContext) {

    private val log = LoggerFactory.getLogger(SearchTool::class.java)

    /** Validates [args], reserves a `search_uuid`, and queues the run. */
    suspend fun submit(args: JsonObject, ttlMs: Long?): Pair<JobRow, String> {
        val uploadUuid = ctx.requireUploadUuid(args)
        val upload = ctx.requireUpload(uploadUuid)
        val profile = ProfileTool(ctx).read(uploadUuid)

        if (!profile.loadable) {
            fail(
                ErrorCode.NO_NUMERIC_COLUMNS,
                "Upload '$uploadUuid' is not loadable by the QFARM engine" +
                    (profile.jarError?.let { ": $it" } ?: " (no usable numeric columns)."),
            )
        }

        val rhs = requireString(args, SearchParams.RHS.name)
        val numericNames = profile.numericColumns.map { it.name }
        if (rhs !in numericNames) {
            if (profile.nonNumericColumns.any { it.name == rhs }) {
                fail(
                    ErrorCode.RHS_NOT_NUMERIC,
                    "Target column '$rhs' exists but is not numeric; QFARM operates on numeric attributes only.",
                )
            }
            fail(
                ErrorCode.RHS_NOT_FOUND,
                "Target column '$rhs' is not in the dataset. Numeric columns are: $numericNames.",
            )
        }

        val range = parseRangeSpec(args)
        checkStopCriterion(args)
        checkTargetWithEngine(upload, rhs, range)
        val cliArgs = buildCliArgs(rhs, range, args)
        val paramsUsed = buildParamsUsed(uploadUuid, rhs, range, args)

        val searchUuid = Uuid.random().toString()
        val createdAt = Instant.now()
        ctx.db.insertSearchPlaceholder(searchUuid, uploadUuid, paramsUsed, createdAt, ctx.expiresAt(createdAt))

        val row = ctx.jobs.submit("search", paramsUsed, ttlMs) { job ->
            execute(job, searchUuid, upload, profile.numericColumns.map { it.name }, cliArgs, paramsUsed, createdAt)
        }
        log.info("Queued search {} as job {}", searchUuid, row.taskId)
        return row to searchUuid
    }

    /**
     * Puts the target column and its range to the engine's own `check` sub-command before a worker
     * slot and a JVM are committed to the search.
     *
     * The server used to re-derive this itself, counting the rows in range with a streaming pass of
     * its own. The engine's `check` (since 0.1.17) does the same work internally and reports it in
     * its own words, so the answer now comes from the thing that will actually run the search — and percentile ranges, which the
     * server could not safely re-derive, are covered too.
     *
     * The warnings promoted to errors are the two degenerate target ranges — one that selects no row
     * and one that selects every row. The engine does not fail on a one-class label set, it spins,
     * and the job is only stopped by `JOB_TIMEOUT_SEC` an hour later with a worker slot held the
     * whole time. Every other warning is the caller's business, not a refusal.
     */
    private suspend fun checkTargetWithEngine(upload: UploadRow, rhs: String, range: RangeSpec) {
        val csv = Path.of(upload.dataPath)
        // A dataset file that has vanished is reported by the job itself, with the upload's uuid.
        if (!csv.exists()) return

        val checkDir = ctx.storage.jobDir("check-${Uuid.random()}")
        val check = try {
            ctx.runner.checkDataset(checkDir, csv, rhs, range)
        } finally {
            ctx.storage.deleteRecursively(checkDir)
        }

        if (check.status == CheckStatus.ERROR) {
            fail(errorCodeFor(check), check.errorText ?: "The QFARM engine rejected the dataset.")
        }
        if (check.warnsAbout(DatasetCheck.NO_POSITIVE_ROWS)) {
            fail(
                ErrorCode.RANGE_SPEC_INVALID,
                "No row of '$rhs' falls in the requested range ${range.value}, so the search would " +
                    "have nothing to separate. Pick a range that contains data — the profile's " +
                    "quantiles show where the column's values actually are.",
            )
        }
        if (check.warnsAbout(DatasetCheck.EVERY_ROW)) {
            fail(
                ErrorCode.RANGE_SPEC_INVALID,
                "Every row of '$rhs' falls in the requested range ${range.value}, so the search " +
                    "would have no negative class to separate the target from. Narrow the range — " +
                    "the profile's quantiles show where to cut.",
            )
        }
        if (check.warnings.isNotEmpty()) {
            log.info("Engine check for upload {} passed with warnings: {}", upload.uploadUuid, check.warnings)
        }
    }

    /**
     * Maps the engine's complaint onto this server's error vocabulary. The obvious causes — an unknown
     * or non-numeric target — are already rejected above from the profile, so anything left is either
     * a dataset the engine cannot load at all or a malformed range.
     */
    private fun errorCodeFor(check: DatasetCheck): ErrorCode {
        val text = check.errorText.orEmpty()
        return when {
            text.contains("not found among the numeric columns") -> ErrorCode.RHS_NOT_FOUND
            text.contains("No numeric columns") || text.contains("could not be loaded") ->
                ErrorCode.NO_NUMERIC_COLUMNS
            else -> ErrorCode.RANGE_SPEC_INVALID
        }
    }

    private fun buildCliArgs(rhs: String, range: org.jetbrains.bio.qfarm.mcp.model.RangeSpec, args: JsonObject): List<String> =
        buildList {
            add("--rhs"); add(rhs)
            add(range.flag); add(range.value)
            // Emit a flag for every tunable that resolves to a value: the caller's value if supplied,
            // otherwise this server's own default. We forward the default explicitly rather than
            // leaving it out, because the engine's built-in defaults differ from ours for some
            // tunables (e.g. roc_comp, max_children, max_first_children) -- omitting the flag would
            // silently run the engine's value, not the one this server advertises and reports in
            // params_used. Tunables with a null default (e.g. excl_cols) are still only sent when
            // supplied. This keeps buildParamsUsed's "supplied ?: default" honest.
            SearchParams.TUNABLES.forEach { spec ->
                val value = readParam(args, spec) ?: spec.default?.jsonPrimitive?.content
                value?.let { add(spec.cliFlag); add(it) }
            }
        }

    private fun buildParamsUsed(
        uploadUuid: String,
        rhs: String,
        range: org.jetbrains.bio.qfarm.mcp.model.RangeSpec,
        args: JsonObject,
    ): JsonObject = buildJsonObject {
        put("upload_uuid", uploadUuid)
        put("rhs", rhs)
        if (range.isPercentile) put("rhs_range_percentile", range.value) else put("rhs_range", range.value)
        SearchParams.TUNABLES.forEach { spec ->
            val supplied = readParam(args, spec)
            // Report the effective value: what the caller asked for, else the engine's own default.
            when {
                supplied != null -> put(spec.name, JsonPrimitive(supplied))
                spec.default != null -> put(spec.name, spec.default)
            }
        }
    }

    // -- worker --------------------------------------------------------------

    private suspend fun execute(
        job: JobContext,
        searchUuid: String,
        upload: UploadRow,
        initialNumericColumns: List<String>,
        cliArgs: List<String>,
        paramsUsed: JsonObject,
        createdAt: Instant,
    ): JobResult {
        val csv = Path.of(upload.dataPath)
        if (!csv.exists()) {
            fail(ErrorCode.UPLOAD_NOT_FOUND, "Dataset file for upload '${upload.uploadUuid}' is gone.")
        }

        // One marker object drives both the live progress snapshot and the final runtime statistics.
        val markers = org.jetbrains.bio.qfarm.mcp.runner.StdoutMarkers()
        job.monitor = ProgressMonitor(job.jobDir, ProgressMonitor.Kind.SEARCH, total = null, markers = markers)

        val outcome = try {
            ctx.runner.run(job.jobDir, ctx.runner.searchCommand(csv, cliArgs), markers = markers)
        } catch (e: Throwable) {
            ctx.db.failSearch(searchUuid, statusFor(e), e.message ?: "search failed")
            throw e
        }

        if (outcome.timedOut) {
            ctx.db.failSearch(searchUuid, "failed", "timed out after ${ctx.config.jobTimeoutSec}s")
            fail(
                ErrorCode.JOB_TIMEOUT,
                "The search exceeded the ${ctx.config.jobTimeoutSec}s job limit and was terminated.",
            )
        }
        if (!outcome.succeeded) {
            val stderr = outcome.stderrTail()
            ctx.db.failSearch(searchUuid, "failed", stderr.take(2000))
            fail(
                ErrorCode.JAR_EXECUTION_ERROR,
                "The QFARM engine exited with code ${outcome.exitCode}.",
                buildJsonObject { put("jar_stderr", stderr) },
            )
        }
        val runDir = outcome.runDir ?: run {
            ctx.db.failSearch(searchUuid, "failed", "engine produced no results directory")
            fail(ErrorCode.JAR_EXECUTION_ERROR, "The QFARM engine exited cleanly but wrote no results directory.")
        }

        val result = persist(searchUuid, upload, runDir, outcome, paramsUsed, initialNumericColumns, createdAt)
        ctx.db.completeSearch(
            result,
            ctx.runDirOf(ArtifactKind.RESULTS, searchUuid).toString(),
            ctx.archivePathOf(ArtifactKind.RESULTS, searchUuid).toString(),
        )
        return JobResult(searchUuid)
    }

    private fun statusFor(e: Throwable) =
        if (e is kotlinx.coroutines.CancellationException) "cancelled" else "failed"

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    private fun persist(
        searchUuid: String,
        upload: UploadRow,
        engineRunDir: Path,
        outcome: RunOutcome,
        paramsUsed: JsonObject,
        initialNumericColumns: List<String>,
        createdAt: Instant,
    ): SearchResult {
        val target = ctx.runDirOf(ArtifactKind.RESULTS, searchUuid)
        target.parent.createDirectories()
        ctx.storage.deleteRecursively(target)
        engineRunDir.copyToRecursively(target, followLinks = false, overwrite = true)
        // The console transcript is not an engine artifact, but it is the only record of the pruned
        // nodes and the phase boundaries, so it travels with the run.
        ctx.storage.copyInto(outcome.stdoutPath, target.resolve("engine_stdout.log"))
        if (outcome.stderrTail().isNotEmpty()) {
            ctx.storage.copyInto(outcome.stderrPath, target.resolve("engine_stderr.log"))
        }

        val logJsonl = LogParser.parseLog(target.resolve("log.jsonl"))
        val table = LogParser.parseRuleTable(target.resolve("final_rules_table.csv"))
        val representative = LogParser.countRepresentativeRules(target.resolve("representative_rules_table.tsv"))
        val treeStats = LogParser.buildTreeStats(
            logJsonl, table, representative, outcome.markers, logJsonl.hyperDouble("alphaThreshold"),
        )
        val runtimeStats = LogParser.buildRuntimeStats(logJsonl, outcome)

        // run_meta.json would ideally come from the engine. The engine does not write one, so
        // the server writes it: the archive then carries the resolved parameters and the initial
        // dataset's numeric columns, which is what a later validate needs after the upload expires.
        val runMeta = buildJsonObject {
            put("search_uuid", searchUuid)
            put("upload_uuid", upload.uploadUuid)
            put("created_at", createdAt.toString())
            put("engine_version", EnginePin.version)
            put("params_used", paramsUsed)
            put("engine_hyperparameters", LogParser.hyperparametersAsJson(logJsonl))
            put("initial_numeric_columns", buildJsonArray { initialNumericColumns.forEach { add(JsonPrimitive(it)) } })
            put("rhs_column", JsonPrimitive(logJsonl.rhsColumn))
            put("tree_stats", treeStats.toJsonObject())
            put("runtime_stats", runtimeStats.toJsonObject())
            put("command", buildJsonArray { outcome.command.forEach { add(JsonPrimitive(it)) } })
        }
        ctx.storage.writeText(
            target.resolve("run_meta.json"),
            QfarmJsonPretty.encodeToString(JsonObject.serializer(), runMeta),
        )
        ctx.storage.writeText(
            ctx.storage.resultDir(searchUuid).resolve("run_meta.json"),
            QfarmJsonPretty.encodeToString(JsonObject.serializer(), runMeta),
        )

        val archivePath = ctx.archivePathOf(ArtifactKind.RESULTS, searchUuid)
        val entries = Storage.zipDirectory(target, archivePath)

        return SearchResult(
            searchUuid = searchUuid,
            uploadUuid = upload.uploadUuid,
            summaryText = readIfPresent(target.resolve("final_rules_summary.txt")),
            target = org.jetbrains.bio.qfarm.mcp.model.TargetInfo(
                column = logJsonl.rhsColumn ?: paramsUsed["rhs"]?.jsonPrimitive?.content.orEmpty(),
                rangeLow = outcome.markers.targetLow,
                rangeHigh = outcome.markers.targetHigh,
                positiveLabels = outcome.markers.positiveLabels,
                totalLabels = outcome.markers.totalLabels,
            ),
            archive = ctx.archiveRef(
                ArtifactKind.RESULTS,
                searchUuid,
                Storage.topLevelListing(entries),
                Storage.sha256(archivePath),
                Storage.sizeOf(archivePath),
            ),
            summaryUri = ctx.summaryUri(ArtifactKind.RESULTS, searchUuid),
            treeStats = treeStats,
            runtimeStats = runtimeStats,
            paramsUsed = paramsUsed,
            engineVersion = EnginePin.version,
            createdAt = createdAt.toString(),
            expiresAt = ctx.expiresAt(createdAt).toString(),
        )
    }
}
