package org.jetbrains.bio.qfarm.mcp.tools

import java.io.InputStream
import java.time.Instant
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.uuid.Uuid
import org.slf4j.LoggerFactory
import org.jetbrains.bio.qfarm.mcp.model.DatasetProfile
import org.jetbrains.bio.qfarm.mcp.model.ErrorCode
import org.jetbrains.bio.qfarm.mcp.model.QfarmJsonPretty
import org.jetbrains.bio.qfarm.mcp.model.fail
import org.jetbrains.bio.qfarm.mcp.profile.CsvProfiler
import org.jetbrains.bio.qfarm.mcp.store.PayloadTooLargeException

/**
 * Capability 1 — profile a dataset.
 *
 * Upload is synchronous: the file is stored, profiled with [CsvProfiler], and then handed to the
 * engine's own `check` sub-command through [org.jetbrains.bio.qfarm.mcp.runner.QfarmRunner.checkDataset], so that
 * `loadable`, `check_status`, `warnings` and `jar_error` report what QFARM itself thinks rather than
 * an approximation of it.
 */
class ProfileTool(private val ctx: ToolContext) {

    private val log = LoggerFactory.getLogger(ProfileTool::class.java)

    /** Stores an uploaded dataset and returns its profile. Used by `POST /v1/uploads`. */
    suspend fun ingest(filename: String?, content: InputStream): DatasetProfile {
        val uploadUuid = Uuid.random().toString()
        val safeName = filename?.substringAfterLast('/')?.substringAfterLast('\\')?.take(200)
        // The engine picks its delimiter from the file extension, so the stored copy has to keep the
        // extension the uploader used.
        val storedName = "data" + extensionOf(safeName)
        val dataPath = ctx.storage.uploadDir(uploadUuid).resolve(storedName)

        try {
            ctx.storage.writeStream(dataPath, content, ctx.config.maxUploadBytes)
        } catch (e: PayloadTooLargeException) {
            ctx.storage.deleteRecursively(ctx.storage.uploadDir(uploadUuid))
            fail(ErrorCode.PAYLOAD_TOO_LARGE, e.message ?: "Upload too large")
        }

        return try {
            profileStoredUpload(uploadUuid, safeName, dataPath)
        } catch (e: Throwable) {
            ctx.storage.deleteRecursively(ctx.storage.uploadDir(uploadUuid))
            throw e
        }
    }

    private suspend fun profileStoredUpload(
        uploadUuid: String,
        filename: String?,
        dataPath: java.nio.file.Path,
    ): DatasetProfile {
        val stats = try {
            CsvProfiler.profile(dataPath, filename ?: dataPath.fileName.toString())
        } catch (e: org.jetbrains.bio.qfarm.mcp.model.QfarmException) {
            throw e
        } catch (e: Exception) {
            fail(ErrorCode.INVALID_CSV, "The file could not be parsed as a delimited table: ${e.message}")
        }

        val checkDir = ctx.storage.jobDir("check-$uploadUuid")
        val check = try {
            ctx.runner.checkDataset(checkDir, dataPath)
        } finally {
            ctx.storage.deleteRecursively(checkDir)
        }

        val reconciled = CsvProfiler.reconcileWithEngine(stats, check.numericColumns)
        if (check.numericColumns != null &&
            check.numericColumns.size != stats.numericColumns.size
        ) {
            log.warn(
                "Profiler and engine disagree on numeric columns for {}: profiler={} engine={}",
                uploadUuid, stats.numericColumns.map { it.name }, check.numericColumns,
            )
        }

        val createdAt = Instant.now()
        val profile = DatasetProfile(
            uploadUuid = uploadUuid,
            filename = filename,
            numericColumns = reconciled.numericColumns,
            nonNumericColumns = reconciled.nonNumericColumns,
            completeNumericRows = reconciled.completeNumericRows,
            loadable = check.loadable && reconciled.numericColumns.isNotEmpty() && reconciled.completeNumericRows > 0,
            jarError = check.errorText,
            checkStatus = check.status.name,
            warnings = check.warnings,
            rowsTotal = reconciled.rowsTotal,
            columnsTotal = reconciled.columnsTotal,
            delimiter = if (reconciled.delimiter == '\t') "\\t" else reconciled.delimiter.toString(),
            createdAt = createdAt.toString(),
            expiresAt = ctx.expiresAt(createdAt).toString(),
        )

        val profilePath = ctx.storage.uploadProfile(uploadUuid)
        ctx.storage.writeText(profilePath, QfarmJsonPretty.encodeToString(DatasetProfile.serializer(), profile))
        ctx.db.insertUpload(profile, dataPath.toString(), profilePath.toString())

        log.info(
            "Profiled upload {} ({}): {} rows, {} numeric columns, loadable={}, check={} ({} warning(s))",
            uploadUuid, filename, profile.rowsTotal, profile.numericColumns.size, profile.loadable,
            profile.checkStatus, profile.warnings.size,
        )
        return profile
    }

    /** Re-reads a stored profile. Backs the `qfarm.profile_dataset` tool and the REST profile route. */
    fun read(uploadUuid: String): DatasetProfile {
        val row = ctx.requireUpload(uploadUuid)
        val path = java.nio.file.Path.of(row.profilePath)
        if (!path.exists()) {
            fail(ErrorCode.UPLOAD_NOT_FOUND, "Profile artifact for upload '$uploadUuid' is no longer on disk.")
        }
        return QfarmJsonPretty.decodeFromString(DatasetProfile.serializer(), path.readText())
    }

    private fun extensionOf(filename: String?): String {
        val lower = filename?.lowercase() ?: return ".csv"
        return when {
            lower.endsWith(".tsv.gz") -> ".tsv.gz"
            lower.endsWith(".csv.gz") -> ".csv.gz"
            lower.endsWith(".tsv") || lower.endsWith(".tab") -> ".tsv"
            lower.endsWith(".gz") -> ".csv.gz"
            else -> ".csv"
        }
    }
}
