package org.jetbrains.bio.qfarm.mcp.tools

import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import org.jetbrains.bio.qfarm.mcp.jobs.JobManager
import org.jetbrains.bio.qfarm.mcp.model.ArchiveRef
import org.jetbrains.bio.qfarm.mcp.model.Config
import org.jetbrains.bio.qfarm.mcp.model.ErrorCode
import org.jetbrains.bio.qfarm.mcp.model.QfarmJson
import org.jetbrains.bio.qfarm.mcp.model.fail
import org.jetbrains.bio.qfarm.mcp.runner.QfarmRunner
import org.jetbrains.bio.qfarm.mcp.store.MetadataDb
import org.jetbrains.bio.qfarm.mcp.store.RunRow
import org.jetbrains.bio.qfarm.mcp.store.Storage
import org.jetbrains.bio.qfarm.mcp.store.UploadRow

/** Everything the tool layer needs; constructed once and shared by the MCP and REST front doors. */
class ToolContext(
    val config: Config,
    val db: MetadataDb,
    val storage: Storage,
    val runner: QfarmRunner,
    val jobs: JobManager,
) {
    val retention: java.time.Duration = java.time.Duration.ofDays(config.retentionDays)

    /** Result of the start-up engine check; surfaced by `/v1/healthz`. */
    @Volatile
    var enginePreflight: org.jetbrains.bio.qfarm.mcp.runner.PreflightResult? = null

    fun expiresAt(from: Instant = Instant.now()): Instant = from.plus(retention)

    /**
     * Base URL used in `download_url`. Async jobs finish with no HTTP request in scope, so the
     * public address has to come from configuration; the loopback default keeps single-host
     * deployments working out of the box.
     */
    val baseUrl: String
        get() = config.publicBaseUrl ?: "http://localhost:${config.port}"

    // -- lookups: unknown -> 404, past retention -> 410 -----------------------

    /**
     * How to obtain an `upload_uuid`, attached to every error a caller can hit without one.
     *
     * Datasets enter over REST, not JSON-RPC, so an agent holding only this server's tools has no way
     * to infer the step from the schemas alone. Spelling it out — with this deployment's own address —
     * turns a dead end into something the agent can act on.
     */
    fun uploadInstructions(): JsonObject = buildJsonObject {
        put(
            "how_to_obtain_upload_uuid",
            "Datasets are uploaded over REST, not through MCP. POST the CSV to $baseUrl/v1/uploads as " +
                "multipart/form-data with the field name 'file'. The response is the dataset profile " +
                "and contains the upload_uuid. If you have no shell or HTTP tool available, ask the " +
                "user to run the command below and paste back the upload_uuid.",
        )
        put("curl", "curl -F \"file=@/path/to/dataset.csv\" $baseUrl/v1/uploads")
    }

    fun requireUpload(uuid: String): UploadRow {
        val row = db.findUpload(uuid.validUuid("upload_uuid"))
            ?: fail(ErrorCode.UPLOAD_NOT_FOUND, "No upload with uuid '$uuid'.", uploadInstructions())
        if (row.expiresAt.isBefore(Instant.now())) {
            fail(ErrorCode.UPLOAD_EXPIRED, "Upload '$uuid' expired at ${row.expiresAt}.")
        }
        return row
    }

    fun requireSearch(uuid: String): RunRow {
        val row = db.findSearch(uuid.validUuid("search_uuid"))
            ?: fail(ErrorCode.SEARCH_NOT_FOUND, "No search with uuid '$uuid'.")
        if (row.expiresAt.isBefore(Instant.now())) {
            fail(ErrorCode.SEARCH_EXPIRED, "Search '$uuid' expired at ${row.expiresAt}.")
        }
        return row
    }

    fun requireValidation(uuid: String): RunRow {
        val row = db.findValidation(uuid.validUuid("validation_uuid"))
            ?: fail(ErrorCode.VALIDATION_NOT_FOUND, "No validation with uuid '$uuid'.")
        if (row.expiresAt.isBefore(Instant.now())) {
            fail(ErrorCode.VALIDATION_EXPIRED, "Validation '$uuid' expired at ${row.expiresAt}.")
        }
        return row
    }

    fun requireCompletedSearch(uuid: String): RunRow {
        val row = requireSearch(uuid)
        if (row.status != "completed" || row.result == null) {
            fail(
                ErrorCode.SEARCH_NOT_FOUND,
                "Search '$uuid' is '${row.status}', not completed; no result is available yet.",
            )
        }
        return row
    }

    // -- artifact addressing -------------------------------------------------

    fun archiveRef(kind: ArtifactKind, uuid: String, contents: List<String>, sha256: String, size: Long) = ArchiveRef(
        resourceUri = "qfarm://${kind.segment}/$uuid/archive.zip",
        downloadUrl = "$baseUrl/v1/${kind.segment}/$uuid/archive.zip",
        sizeBytes = size,
        sha256 = sha256,
        contents = contents,
    )

    fun summaryUri(kind: ArtifactKind, uuid: String) = "qfarm://${kind.segment}/$uuid/summary.txt"

    /** The search's representative rules, reachable without downloading the archive. */
    fun representativeRulesUri(uuid: String) = "qfarm://results/$uuid/representative_rules.tsv"

    fun runDirOf(kind: ArtifactKind, uuid: String): Path = when (kind) {
        ArtifactKind.RESULTS -> storage.resultDir(uuid)
        ArtifactKind.VALIDATIONS -> storage.validationDir(uuid)
    }.resolve("run")

    fun archivePathOf(kind: ArtifactKind, uuid: String): Path = when (kind) {
        ArtifactKind.RESULTS -> storage.resultDir(uuid)
        ArtifactKind.VALIDATIONS -> storage.validationDir(uuid)
    }.resolve("archive.zip")
}

/**
 * Reads a required `upload_uuid`-style argument, failing with the upload instructions attached so a
 * caller that never uploaded anything learns what to do rather than just what it got wrong.
 */
fun ToolContext.requireUploadUuid(args: JsonObject, field: String = "upload_uuid"): String =
    (args[field] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
        ?: fail(ErrorCode.INVALID_ARGUMENT, "Missing required parameter '$field'.", uploadInstructions())

enum class ArtifactKind(val segment: String) { RESULTS("results"), VALIDATIONS("validations") }

/**
 * Rejects anything that is not a UUID, and returns it lower-cased: ids are stored as lower-case text,
 * so lookups stay case-insensitive the way a UUID type would make them.
 */
fun String.validUuid(field: String): String {
    if (!UUID_RE.matches(this)) fail(ErrorCode.INVALID_ARGUMENT, "Parameter '$field' must be a UUID, got '$this'.")
    return lowercase()
}

private val UUID_RE = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

inline fun <reified T> T.toJsonObject(): JsonObject = QfarmJson.encodeToJsonElement(this) as JsonObject

/** Reads a run artifact, returning empty text when the engine did not produce it. */
fun readIfPresent(path: Path): String = if (path.exists()) path.readText() else ""
