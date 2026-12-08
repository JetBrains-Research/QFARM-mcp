package org.jetbrains.bio.qfarm.mcp.tools

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.jetbrains.bio.qfarm.mcp.model.ErrorCode
import org.jetbrains.bio.qfarm.mcp.model.JobStatusView
import org.jetbrains.bio.qfarm.mcp.model.QfarmJson
import org.jetbrains.bio.qfarm.mcp.model.SearchParams
import org.jetbrains.bio.qfarm.mcp.model.ValidateParams
import org.jetbrains.bio.qfarm.mcp.model.fail
import org.jetbrains.bio.qfarm.mcp.model.requireString
import org.jetbrains.bio.qfarm.mcp.runner.EnginePin

/** `get_result`, `list_parameters`, `get_job_status` and `cancel_job`. */
class SupportTools(private val ctx: ToolContext) {

    /** Re-fetches a completed run. Exactly one of `search_uuid` / `validation_uuid` is required. */
    fun getResult(args: JsonObject): Triple<JsonObject, ArtifactKind, String> {
        val searchUuid = args["search_uuid"]?.jsonPrimitive?.contentOrNull()
        val validationUuid = args["validation_uuid"]?.jsonPrimitive?.contentOrNull()

        if ((searchUuid == null) == (validationUuid == null)) {
            fail(
                ErrorCode.INVALID_ARGUMENT,
                "Provide exactly one of 'search_uuid' or 'validation_uuid'.",
            )
        }

        return if (searchUuid != null) {
            val row = ctx.requireCompletedSearch(searchUuid)
            Triple(row.result!!, ArtifactKind.RESULTS, searchUuid)
        } else {
            val row = ctx.requireValidation(validationUuid!!)
            if (row.status != "completed" || row.result == null) {
                fail(
                    ErrorCode.VALIDATION_NOT_FOUND,
                    "Validation '$validationUuid' is '${row.status}', not completed; no result is available yet.",
                )
            }
            Triple(row.result, ArtifactKind.VALIDATIONS, validationUuid)
        }
    }

    fun listParameters(): JsonObject = buildJsonObject {
        // The catalogue mirrors this engine's CLI, so say which engine it is.
        put("engine_version", EnginePin.version)
        put("search", buildJsonArray { SearchParams.ALL.forEach { add(it.toCatalogueJson()) } })
        put("validate", buildJsonArray { ValidateParams.TUNABLES.forEach { add(it.toCatalogueJson()) } })
        put(
            "constraints",
            buildJsonArray {
                add(
                    buildJsonObject {
                        put("rule", "exactly_one_of")
                        put(
                            "parameters",
                            buildJsonArray {
                                add(kotlinx.serialization.json.JsonPrimitive("rhs_range"))
                                add(kotlinx.serialization.json.JsonPrimitive("rhs_range_percentile"))
                            },
                        )
                        put("applies_to", "qfarm.search")
                        put("error_code", ErrorCode.RANGE_SPEC_INVALID.name)
                    },
                )
            },
        )
        put(
            "notes",
            "Parameters you omit are not passed to the engine at all, so it applies its own default. " +
                "The 'default' field reports that engine default. rand_auc_cols bounds the smallest " +
                "attainable p-value at 1/(rand_auc_cols+1) before Bonferroni correction, so lowering it " +
                "can make every candidate rule fail the significance test.",
        )
    }

    fun jobStatus(args: JsonObject): JsonObject {
        val jobUuid = requireString(args, "job_uuid").validUuid("job_uuid")
        val row = ctx.jobs.find(jobUuid)
            ?: fail(ErrorCode.JOB_NOT_FOUND, "No job with uuid '$jobUuid'.")

        val view = JobStatusView(
            jobUuid = row.taskId,
            kind = row.kind,
            status = row.status.name,
            progress = row.progress,
            resultUuid = row.resultUuid,
            error = row.error,
            createdAt = row.createdAt.toString(),
        )
        val base = QfarmJson.encodeToJsonElement(JobStatusView.serializer(), view) as JsonObject

        // Name the result id after what it identifies, so a caller can hand it straight to get_result.
        return buildJsonObject {
            base.forEach { (k, v) -> put(k, v) }
            row.resultUuid?.let {
                put(if (row.kind == "search") "search_uuid" else "validation_uuid", it)
            }
        }
    }

    fun cancelJob(args: JsonObject): JsonObject {
        val jobUuid = requireString(args, "job_uuid").validUuid("job_uuid")
        val existing = ctx.jobs.find(jobUuid)
            ?: fail(ErrorCode.JOB_NOT_FOUND, "No job with uuid '$jobUuid'.")
        val cancelled = ctx.jobs.cancel(jobUuid)
        return buildJsonObject {
            put("job_uuid", jobUuid)
            put("cancelled", cancelled)
            put("status", (ctx.jobs.find(jobUuid) ?: existing).status.name)
            if (!cancelled) {
                put("reason", "The job is already ${existing.status.name}; only working jobs can be cancelled.")
            }
        }
    }
}

private fun kotlinx.serialization.json.JsonPrimitive.contentOrNull(): String? =
    content.takeIf { it.isNotBlank() && !(it == "null" && !isString) }
