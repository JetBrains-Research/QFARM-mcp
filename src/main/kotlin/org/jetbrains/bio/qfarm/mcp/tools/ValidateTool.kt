package org.jetbrains.bio.qfarm.mcp.tools

import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.copyToRecursively
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.uuid.Uuid
import kotlinx.serialization.json.JsonArray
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
import org.jetbrains.bio.qfarm.mcp.model.ValidateParams
import org.jetbrains.bio.qfarm.mcp.model.ValidationResult
import org.jetbrains.bio.qfarm.mcp.model.fail
import org.jetbrains.bio.qfarm.mcp.model.readParam
import org.jetbrains.bio.qfarm.mcp.model.requireString
import org.jetbrains.bio.qfarm.mcp.runner.LogParser
import org.jetbrains.bio.qfarm.mcp.runner.QfarmLog
import org.jetbrains.bio.qfarm.mcp.runner.RunOutcome
import org.jetbrains.bio.qfarm.mcp.store.JobRow
import org.jetbrains.bio.qfarm.mcp.store.Storage
import org.jetbrains.bio.qfarm.mcp.store.UploadRow
import org.jetbrains.bio.qfarm.mcp.runner.EnginePin

/**
 * Capability 3 — validate a previous search's rules on a second dataset.
 *
 * The engine validates whatever rules it is handed and marks anything it cannot resolve as `MISSING`.
 * The narrowing happens server-side instead, so the intersection of numeric
 * columns is computed here and out-of-scope rules are reported as `SKIPPED_MISSING_COLUMN` without
 * ever reaching the engine.
 */
class ValidateTool(private val ctx: ToolContext) {

    private val log = LoggerFactory.getLogger(ValidateTool::class.java)

    fun submit(args: JsonObject, ttlMs: Long?): Pair<JobRow, String> {
        val searchUuid = requireString(args, "search_uuid")
        val uploadUuid = ctx.requireUploadUuid(args)
        ctx.requireCompletedSearch(searchUuid)
        val upload = ctx.requireUpload(uploadUuid)
        val profile = ProfileTool(ctx).read(uploadUuid)

        if (!profile.loadable) {
            fail(
                ErrorCode.NO_NUMERIC_COLUMNS,
                "Validation dataset '$uploadUuid' is not loadable by the QFARM engine" +
                    (profile.jarError?.let { ": $it" } ?: " (no usable numeric columns)."),
            )
        }

        val cliArgs = buildList {
            ValidateParams.TUNABLES.forEach { spec ->
                readParam(args, spec)?.let { add(spec.cliFlag); add(it) }
            }
        }
        val paramsUsed = buildJsonObject {
            put("search_uuid", searchUuid)
            put("upload_uuid", uploadUuid)
            ValidateParams.TUNABLES.forEach { spec ->
                readParam(args, spec)?.let { put(spec.name, JsonPrimitive(it)) }
            }
        }

        val validationUuid = Uuid.random().toString()
        val createdAt = Instant.now()
        ctx.db.insertValidationPlaceholder(
            validationUuid, searchUuid, uploadUuid, paramsUsed, createdAt, ctx.expiresAt(createdAt),
        )

        val validationNumeric = profile.numericColumns.map { it.name }
        val row = ctx.jobs.submit("validate", paramsUsed, ttlMs) { job ->
            execute(job, validationUuid, searchUuid, upload, validationNumeric, cliArgs, paramsUsed, createdAt)
        }
        log.info("Queued validation {} of search {} as job {}", validationUuid, searchUuid, row.taskId)
        return row to validationUuid
    }

    // -- worker --------------------------------------------------------------

    private suspend fun execute(
        job: JobContext,
        validationUuid: String,
        searchUuid: String,
        upload: UploadRow,
        validationNumeric: List<String>,
        cliArgs: List<String>,
        paramsUsed: JsonObject,
        createdAt: Instant,
    ): JobResult {
        val searchRun = ctx.runDirOf(ArtifactKind.RESULTS, searchUuid)
        val searchLogPath = searchRun.resolve("log.jsonl")
        if (!searchLogPath.exists()) {
            fail(ErrorCode.SEARCH_NOT_FOUND, "The rules file of search '$searchUuid' is no longer on disk.")
        }
        val searchLog = LogParser.parseLog(searchLogPath)
        if (searchLog.metadataRaw == null || searchLog.rules.isEmpty()) {
            fail(
                ErrorCode.SEARCH_NOT_FOUND,
                "Search '$searchUuid' produced no rules, so there is nothing to validate.",
            )
        }

        val intersection = intersect(searchLog, initialNumericColumns(searchUuid, searchLog), validationNumeric)

        val csv = Path.of(upload.dataPath)
        if (!csv.exists()) {
            fail(ErrorCode.UPLOAD_NOT_FOUND, "Dataset file for upload '${upload.uploadUuid}' is gone.")
        }

        job.jobDir.createDirectories()
        val filtered = job.jobDir.resolve("filtered.jsonl")
        // Written line-for-line from the original file so the engine sees byte-identical records.
        ctx.storage.writeText(
            filtered,
            (listOf(searchLog.metadataRaw) + intersection.keptRules.map { it.raw }).joinToString("\n", postfix = "\n"),
        )

        val markers = org.jetbrains.bio.qfarm.mcp.runner.StdoutMarkers()
        job.monitor = ProgressMonitor(
            job.jobDir,
            ProgressMonitor.Kind.VALIDATE,
            total = intersection.keptRules.size.toLong(),
            markers = markers,
        )

        val outcome = try {
            ctx.runner.run(job.jobDir, ctx.runner.validateCommand(csv, filtered, cliArgs), markers = markers)
        } catch (e: Throwable) {
            ctx.db.failValidation(validationUuid, statusFor(e), e.message ?: "validation failed")
            throw e
        }

        if (outcome.timedOut) {
            ctx.db.failValidation(validationUuid, "failed", "timed out after ${ctx.config.jobTimeoutSec}s")
            fail(
                ErrorCode.JOB_TIMEOUT,
                "The validation exceeded the ${ctx.config.jobTimeoutSec}s job limit and was terminated.",
            )
        }
        if (!outcome.succeeded) {
            val stderr = outcome.stderrTail()
            ctx.db.failValidation(validationUuid, "failed", stderr.take(2000))
            fail(
                ErrorCode.JAR_EXECUTION_ERROR,
                "The QFARM engine exited with code ${outcome.exitCode}.",
                buildJsonObject { put("jar_stderr", stderr) },
            )
        }
        val runDir = outcome.runDir ?: run {
            ctx.db.failValidation(validationUuid, "failed", "engine produced no results directory")
            fail(ErrorCode.JAR_EXECUTION_ERROR, "The QFARM engine exited cleanly but wrote no results directory.")
        }

        val result = persist(
            validationUuid, searchUuid, upload, runDir, outcome, intersection, paramsUsed, createdAt, filtered,
        )
        ctx.db.completeValidation(
            result,
            ctx.runDirOf(ArtifactKind.VALIDATIONS, validationUuid).toString(),
            ctx.archivePathOf(ArtifactKind.VALIDATIONS, validationUuid).toString(),
        )
        return JobResult(validationUuid)
    }

    private fun statusFor(e: Throwable) =
        if (e is kotlinx.coroutines.CancellationException) "cancelled" else "failed"

    /**
     * The numeric columns of the dataset the search ran on.
     *
     * Read from the search's own `run_meta.json` first, because uploads expire independently of the
     * results they produced; the upload row is only a fallback for runs written before that file
     * existed, and the rules themselves are the last resort.
     */
    private fun initialNumericColumns(searchUuid: String, searchLog: QfarmLog): List<String> {
        val meta = ctx.storage.resultDir(searchUuid).resolve("run_meta.json")
        if (meta.exists()) {
            runCatching {
                val obj = QfarmJsonPretty.parseToJsonElement(meta.readText()) as JsonObject
                (obj["initial_numeric_columns"] as? JsonArray)?.map { it.jsonPrimitive.content }
            }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { return it }
        }

        ctx.db.findSearch(searchUuid)?.uploadUuid
            ?.let { ctx.db.findUpload(it) }
            ?.let { row ->
                runCatching {
                    QfarmJsonPretty.decodeFromString(
                        org.jetbrains.bio.qfarm.mcp.model.DatasetProfile.serializer(),
                        Path.of(row.profilePath).readText(),
                    ).numericColumns.map { it.name }
                }.getOrNull()?.let { return it }
            }

        return (searchLog.rules.flatMap { it.attributes } + listOfNotNull(searchLog.rhsColumn)).distinct()
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    private fun persist(
        validationUuid: String,
        searchUuid: String,
        upload: UploadRow,
        engineRunDir: Path,
        outcome: RunOutcome,
        intersection: Intersection,
        paramsUsed: JsonObject,
        createdAt: Instant,
        filteredRules: Path,
    ): ValidationResult {
        val target = ctx.runDirOf(ArtifactKind.VALIDATIONS, validationUuid)
        target.parent.createDirectories()
        ctx.storage.deleteRecursively(target)
        engineRunDir.copyToRecursively(target, followLinks = false, overwrite = true)
        ctx.storage.copyInto(outcome.stdoutPath, target.resolve("engine_stdout.log"))
        ctx.storage.copyInto(filteredRules, target.resolve("validated_rules.jsonl"))

        val rows = LogParser.parseValidationSummary(target.resolve("validation_summary.txt"))
        val stats = LogParser.buildValidationStats(rows, intersection.skippedRules.size)

        val runMeta = buildJsonObject {
            put("validation_uuid", validationUuid)
            put("search_uuid", searchUuid)
            put("upload_uuid", upload.uploadUuid)
            put("created_at", createdAt.toString())
            put("engine_version", EnginePin.version)
            put("params_used", paramsUsed)
            put("common_columns", buildJsonArray { intersection.common.forEach { add(JsonPrimitive(it)) } })
            put("initial_only_columns", buildJsonArray { intersection.initialOnly.forEach { add(JsonPrimitive(it)) } })
            put(
                "validation_only_columns",
                buildJsonArray { intersection.validationOnly.forEach { add(JsonPrimitive(it)) } },
            )
            put("rules_validated", JsonPrimitive(intersection.keptRules.size))
            put("rules_skipped", JsonPrimitive(intersection.skippedRules.size))
            put("validation_stats", stats.toJsonObject())
            put("command", buildJsonArray { outcome.command.forEach { add(JsonPrimitive(it)) } })
        }
        ctx.storage.writeText(
            target.resolve("run_meta.json"),
            QfarmJsonPretty.encodeToString(JsonObject.serializer(), runMeta),
        )
        ctx.storage.writeText(
            ctx.storage.validationDir(validationUuid).resolve("run_meta.json"),
            QfarmJsonPretty.encodeToString(JsonObject.serializer(), runMeta),
        )

        val archivePath = ctx.archivePathOf(ArtifactKind.VALIDATIONS, validationUuid)
        val entries = Storage.zipDirectory(target, archivePath)

        return ValidationResult(
            validationUuid = validationUuid,
            searchUuid = searchUuid,
            uploadUuid = upload.uploadUuid,
            summaryText = readIfPresent(target.resolve("validation_summary.txt")),
            archive = ctx.archiveRef(
                ArtifactKind.VALIDATIONS,
                validationUuid,
                Storage.topLevelListing(entries),
                Storage.sha256(archivePath),
                Storage.sizeOf(archivePath),
            ),
            summaryUri = ctx.summaryUri(ArtifactKind.VALIDATIONS, validationUuid),
            commonColumns = intersection.common,
            initialOnlyColumns = intersection.initialOnly,
            validationOnlyColumns = intersection.validationOnly,
            rulesValidated = intersection.keptRules.size,
            rulesSkipped = intersection.skippedRules.size,
            skippedRules = intersection.skippedRules,
            validationStats = stats,
            paramsUsed = paramsUsed,
            engineVersion = EnginePin.version,
            createdAt = createdAt.toString(),
            expiresAt = ctx.expiresAt(createdAt).toString(),
        )
    }


    companion object {
        /** The outcome of narrowing a search's rule set to the columns both datasets share. */
        data class Intersection(
            val common: List<String>,
            val initialOnly: List<String>,
            val validationOnly: List<String>,
            val keptRules: List<org.jetbrains.bio.qfarm.mcp.runner.RuleRecord>,
            val skippedRules: List<String>,
        )

        /**
         * Computes the column intersection and partitions the search's rules by it.
         *
         * Pure: it takes the two column lists and the parsed search log, so the rule that decides what
         * the engine is allowed to see can be reasoned about — and tested — on its own.
         */
        fun intersect(
            searchLog: QfarmLog,
            initialNumeric: List<String>,
            validationNumeric: List<String>,
        ): Intersection {
            val initialSet = initialNumeric.toSet()
            val validationSet = validationNumeric.toSet()
            val common = initialNumeric.filter { it in validationSet }
            val rhs = searchLog.rhsColumn

            if (rhs != null && rhs !in validationSet) {
                fail(
                    ErrorCode.NO_COMMON_COLUMNS,
                    "The validation dataset has no numeric column '$rhs' (the search's target), " +
                        "so none of the rules can be evaluated.",
                )
            }
            if (common.isEmpty()) {
                fail(ErrorCode.NO_COMMON_COLUMNS, "The two datasets share no numeric columns.")
            }

            val commonSet = common.toSet()
            val kept = mutableListOf<org.jetbrains.bio.qfarm.mcp.runner.RuleRecord>()
            val skipped = mutableListOf<String>()
            searchLog.rules.forEach { rule ->
                // Keeping a rule only when *every* attribute is common also keeps its ancestors, because
                // an ancestor's attribute set is a subset of its descendant's. The engine can therefore
                // still reconstruct the tree and evaluate PARENT_FAIL correctly.
                if (rule.attributes.all { it in commonSet }) {
                    kept += rule
                } else {
                    skipped += rule.attributes.joinToString(" \u2227 ")
                }
            }

            if (kept.isEmpty()) {
                fail(
                    ErrorCode.NO_COMMON_COLUMNS,
                    "No rule from search survives the column intersection: every rule uses at least one " +
                        "attribute the validation dataset does not provide.",
                )
            }

            return Intersection(
                common = common,
                initialOnly = initialNumeric.filterNot { it in validationSet },
                validationOnly = validationNumeric.filterNot { it in initialSet },
                keptRules = kept,
                skippedRules = skipped,
            )
        }
    }
}
