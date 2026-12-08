package org.jetbrains.bio.qfarm.mcp.store

import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.ResultSet
import java.time.Instant
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.serializer
import org.sqlite.SQLiteConfig
import org.sqlite.SQLiteDataSource
import org.jetbrains.bio.qfarm.mcp.model.ErrorCode
import org.jetbrains.bio.qfarm.mcp.model.DatasetProfile
import org.jetbrains.bio.qfarm.mcp.model.ErrorBody
import org.jetbrains.bio.qfarm.mcp.model.JobProgress
import org.jetbrains.bio.qfarm.mcp.model.JobStatus
import org.jetbrains.bio.qfarm.mcp.model.QfarmJson
import org.jetbrains.bio.qfarm.mcp.model.SearchResult
import org.jetbrains.bio.qfarm.mcp.model.ValidationResult

/** A row of `uploads`, in the shape the tool/REST layers need. */
data class UploadRow(
    val uploadUuid: String,
    val filename: String?,
    val rowsTotal: Int,
    val columnsTotal: Int,
    val completeNumericRows: Int,
    val loadable: Boolean,
    val jarError: String?,
    val profilePath: String,
    val dataPath: String,
    val createdAt: Instant,
    val expiresAt: Instant,
)

data class RunRow(
    val uuid: String,
    val status: String,
    val result: JsonObject?,
    val archivePath: String?,
    val runDir: String?,
    val sha256: String?,
    val error: String?,
    val searchUuid: String?,
    val uploadUuid: String?,
    val createdAt: Instant,
    val expiresAt: Instant,
)

data class JobRow(
    val taskId: String,
    val kind: String,
    val status: JobStatus,
    val progress: JobProgress?,
    val request: JsonObject?,
    val resultUuid: String?,
    val error: ErrorBody?,
    val ttlMs: Long?,
    val createdAt: Instant,
    val updatedAt: Instant,
)

/**
 * Metadata access over an embedded SQLite file -- by default `metadata.db` on the files volume, next to
 * the artifacts it describes. Thin JDBC: the query set is small and fixed, so a mapping framework
 * would add more indirection than it removes.
 *
 * Each call opens its own connection (cheap for SQLite), so no connection is ever shared between
 * threads. The database runs in WAL mode: readers never block, and writers queue on the busy timeout.
 * Write transactions begin IMMEDIATE, taking the write lock up front, where waiting is possible,
 * rather than upgrading a read lock mid-transaction, where SQLite fails at once with SQLITE_BUSY.
 *
 * More than one process may open the file at once (the server and `--reap-once`). SQLite supports
 * that on a local filesystem, but not on a network one such as NFS or EFS.
 */
class MetadataDb(val path: Path) : AutoCloseable {

    private val ds = SQLiteDataSource(
        SQLiteConfig().apply {
            setBusyTimeout(BUSY_TIMEOUT_MS)
            setTransactionMode(SQLiteConfig.TransactionMode.IMMEDIATE)
        },
    ).apply { url = "jdbc:sqlite:$path" }

    /**
     * Held open for the lifetime of this object. It keeps the WAL index mapped between calls, so the
     * last short-lived connection to close does not checkpoint and delete the WAL every time.
     */
    private val keeper: Connection

    init {
        path.toAbsolutePath().parent?.let { Files.createDirectories(it) }
        keeper = ds.connection
        keeper.createStatement().use { st ->
            // journal_mode is stored in the file, so setting it once covers every later connection.
            st.execute("PRAGMA journal_mode=WAL")
            // A connection attaches to the WAL index on its first read, and holds it until closed.
            st.executeQuery("SELECT count(*) FROM sqlite_master").close()
        }
    }

    /** Applies `db/migrations/V1__init.sql`; the script is idempotent (`CREATE ... IF NOT EXISTS`). */
    fun migrate() {
        val sql = MetadataDb::class.java.getResourceAsStream("/db/migrations/V1__init.sql")
            ?.bufferedReader()?.readText()
            ?: error("Migration resource /db/migrations/V1__init.sql is missing from the jar")
        tx { conn ->
            conn.createStatement().use { st -> splitStatements(sql).forEach { st.executeUpdate(it) } }
        }
    }

    override fun close() = keeper.close()

    fun <T> tx(block: (Connection) -> T): T = ds.connection.use { conn ->
        conn.autoCommit = false
        try {
            val result = block(conn)
            conn.commit()
            result
        } catch (e: Exception) {
            runCatching { conn.rollback() }
            throw e
        }
    }

    // -- uploads ------------------------------------------------------------

    fun insertUpload(profile: DatasetProfile, dataPath: String, profilePath: String) = tx { conn ->
        conn.prepareStatement(
            """
            INSERT INTO uploads (upload_uuid, filename, rows_total, columns_total, complete_numeric_rows,
                                 loadable, jar_error, profile_path, data_path, created_at, expires_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
        ).use { st ->
            st.setString(1, profile.uploadUuid)
            st.setString(2, profile.filename)
            st.setInt(3, profile.rowsTotal)
            st.setInt(4, profile.columnsTotal)
            st.setInt(5, profile.completeNumericRows)
            st.setBoolean(6, profile.loadable)
            st.setString(7, profile.jarError)
            st.setString(8, profilePath)
            st.setString(9, dataPath)
            st.setLong(10, Instant.parse(profile.createdAt).toEpochMilli())
            st.setLong(11, Instant.parse(profile.expiresAt).toEpochMilli())
            st.executeUpdate()
        }
    }

    fun findUpload(uuid: String): UploadRow? = ds.connection.use { conn ->
        conn.prepareStatement("SELECT * FROM uploads WHERE upload_uuid = ?").use { st ->
            st.setString(1, uuid)
            st.executeQuery().use { rs -> if (rs.next()) rs.toUploadRow() else null }
        }
    }

    private fun ResultSet.toUploadRow() = UploadRow(
        uploadUuid = getString("upload_uuid"),
        filename = getString("filename"),
        rowsTotal = getInt("rows_total"),
        columnsTotal = getInt("columns_total"),
        completeNumericRows = getInt("complete_numeric_rows"),
        loadable = getBoolean("loadable"),
        jarError = getString("jar_error"),
        profilePath = getString("profile_path"),
        dataPath = getString("data_path"),
        createdAt = getInstant("created_at"),
        expiresAt = getInstant("expires_at"),
    )

    // -- search runs --------------------------------------------------------

    fun insertSearchPlaceholder(
        searchUuid: String,
        uploadUuid: String,
        params: JsonObject,
        createdAt: Instant,
        expiresAt: Instant,
    ) = tx { conn ->
        conn.prepareStatement(
            """
            INSERT INTO search_runs (search_uuid, upload_uuid, status, params, run_dir, created_at, expires_at)
            VALUES (?, ?, 'working', ?, NULL, ?, ?)
            """.trimIndent(),
        ).use { st ->
            st.setString(1, searchUuid)
            st.setString(2, uploadUuid)
            st.setString(3, json(params))
            st.setLong(4, createdAt.toEpochMilli())
            st.setLong(5, expiresAt.toEpochMilli())
            st.executeUpdate()
        }
    }

    fun completeSearch(result: SearchResult, runDir: String, archivePath: String) = tx { conn ->
        conn.prepareStatement(
            """
            UPDATE search_runs
               SET status = 'completed', tree_stats = ?, runtime_stats = ?,
                   result = ?, run_dir = ?, archive_path = ?, sha256 = ?, error = NULL
             WHERE search_uuid = ?
            """.trimIndent(),
        ).use { st ->
            st.setString(1, json(result.treeStats))
            st.setString(2, json(result.runtimeStats))
            st.setString(3, json(result))
            st.setString(4, runDir)
            st.setString(5, archivePath)
            st.setString(6, result.archive.sha256)
            st.setString(7, result.searchUuid)
            st.executeUpdate()
        }
    }

    fun failSearch(searchUuid: String, status: String, error: String) = tx { conn ->
        conn.prepareStatement("UPDATE search_runs SET status = ?, error = ? WHERE search_uuid = ?").use { st ->
            st.setString(1, status)
            st.setString(2, error)
            st.setString(3, searchUuid)
            st.executeUpdate()
        }
    }

    fun findSearch(uuid: String): RunRow? = ds.connection.use { conn ->
        conn.prepareStatement("SELECT * FROM search_runs WHERE search_uuid = ?").use { st ->
            st.setString(1, uuid)
            st.executeQuery().use { rs -> if (rs.next()) rs.toRunRow("search_uuid") else null }
        }
    }

    // -- validation runs ----------------------------------------------------

    fun insertValidationPlaceholder(
        validationUuid: String,
        searchUuid: String,
        uploadUuid: String,
        params: JsonObject,
        createdAt: Instant,
        expiresAt: Instant,
    ) = tx { conn ->
        conn.prepareStatement(
            """
            INSERT INTO validation_runs (validation_uuid, search_uuid, upload_uuid, status, params, created_at, expires_at)
            VALUES (?, ?, ?, 'working', ?, ?, ?)
            """.trimIndent(),
        ).use { st ->
            st.setString(1, validationUuid)
            st.setString(2, searchUuid)
            st.setString(3, uploadUuid)
            st.setString(4, json(params))
            st.setLong(5, createdAt.toEpochMilli())
            st.setLong(6, expiresAt.toEpochMilli())
            st.executeUpdate()
        }
    }

    fun completeValidation(result: ValidationResult, runDir: String, archivePath: String) = tx { conn ->
        conn.prepareStatement(
            """
            UPDATE validation_runs
               SET status = 'completed', stats = ?, result = ?,
                   run_dir = ?, archive_path = ?, sha256 = ?, error = NULL
             WHERE validation_uuid = ?
            """.trimIndent(),
        ).use { st ->
            st.setString(1, json(result.validationStats))
            st.setString(2, json(result))
            st.setString(3, runDir)
            st.setString(4, archivePath)
            st.setString(5, result.archive.sha256)
            st.setString(6, result.validationUuid)
            st.executeUpdate()
        }
    }

    fun failValidation(validationUuid: String, status: String, error: String) = tx { conn ->
        conn.prepareStatement(
            "UPDATE validation_runs SET status = ?, error = ? WHERE validation_uuid = ?",
        ).use { st ->
            st.setString(1, status)
            st.setString(2, error)
            st.setString(3, validationUuid)
            st.executeUpdate()
        }
    }

    fun findValidation(uuid: String): RunRow? = ds.connection.use { conn ->
        conn.prepareStatement("SELECT * FROM validation_runs WHERE validation_uuid = ?").use { st ->
            st.setString(1, uuid)
            st.executeQuery().use { rs -> if (rs.next()) rs.toRunRow("validation_uuid") else null }
        }
    }

    private fun ResultSet.toRunRow(idColumn: String) = RunRow(
        uuid = getString(idColumn),
        status = getString("status"),
        result = getString("result")?.let { QfarmJson.parseToJsonElement(it) as JsonObject },
        archivePath = getString("archive_path"),
        runDir = getString("run_dir"),
        sha256 = getString("sha256"),
        error = getString("error"),
        searchUuid = if (idColumn == "validation_uuid") getString("search_uuid") else null,
        uploadUuid = getString("upload_uuid"),
        createdAt = getInstant("created_at"),
        expiresAt = getInstant("expires_at"),
    )

    // -- jobs ---------------------------------------------------------------

    fun insertJob(row: JobRow) = tx { conn ->
        conn.prepareStatement(
            """
            INSERT INTO jobs (task_id, kind, status, progress, request, result_uuid, error, ttl_ms, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, NULL, NULL, ?, ?, ?)
            """.trimIndent(),
        ).use { st ->
            st.setString(1, row.taskId)
            st.setString(2, row.kind)
            st.setString(3, row.status.name)
            st.setString(4, json(row.progress))
            st.setString(5, json(row.request))
            if (row.ttlMs == null) st.setNull(6, java.sql.Types.BIGINT) else st.setLong(6, row.ttlMs)
            st.setLong(7, row.createdAt.toEpochMilli())
            st.setLong(8, row.updatedAt.toEpochMilli())
            st.executeUpdate()
        }
    }

    fun updateJobProgress(taskId: String, progress: JobProgress) = tx { conn ->
        conn.prepareStatement(
            "UPDATE jobs SET progress = ?, updated_at = ? WHERE task_id = ? AND status = 'working'",
        ).use { st ->
            st.setString(1, json(progress))
            st.setLong(2, Instant.now().toEpochMilli())
            st.setString(3, taskId)
            st.executeUpdate()
        }
    }

    fun finishJob(taskId: String, status: JobStatus, resultUuid: String?, error: ErrorBody?) = tx { conn ->
        conn.prepareStatement(
            """
            UPDATE jobs SET status = ?, result_uuid = ?, error = ?, updated_at = ?
             WHERE task_id = ?
            """.trimIndent(),
        ).use { st ->
            st.setString(1, status.name)
            st.setString(2, resultUuid)
            st.setString(3, json(error))
            st.setLong(4, Instant.now().toEpochMilli())
            st.setString(5, taskId)
            st.executeUpdate()
        }
    }

    fun findJob(taskId: String): JobRow? = ds.connection.use { conn ->
        conn.prepareStatement("SELECT * FROM jobs WHERE task_id = ?").use { st ->
            st.setString(1, taskId)
            st.executeQuery().use { rs -> if (rs.next()) rs.toJobRow() else null }
        }
    }

    fun listJobs(limit: Int = 200): List<JobRow> = ds.connection.use { conn ->
        conn.prepareStatement("SELECT * FROM jobs ORDER BY created_at DESC LIMIT ?").use { st ->
            st.setInt(1, limit)
            st.executeQuery().use { rs ->
                buildList { while (rs.next()) add(rs.toJobRow()) }
            }
        }
    }

    /**
     * Marks jobs left `working` by a previous process as failed. Called once at startup: a worker
     * that died with the JVM is never coming back, and a client polling its task deserves a terminal
     * answer rather than an eternal `working`.
     */
    fun failOrphanedJobs(): Int = tx { conn ->
        conn.prepareStatement("UPDATE jobs SET status = 'failed', updated_at = ?, error = ? WHERE status = 'working'").use { st ->
            st.setLong(1, Instant.now().toEpochMilli())
            st.setString(2, json(ErrorBody(ErrorCode.JOB_FAILED.name, "Server restarted while the job was running")))
            st.executeUpdate()
        }
    }

    private fun ResultSet.toJobRow() = JobRow(
        taskId = getString("task_id"),
        kind = getString("kind"),
        status = JobStatus.valueOf(getString("status")),
        progress = getString("progress")?.let { QfarmJson.decodeFromString<JobProgress>(it) },
        request = getString("request")?.let { QfarmJson.parseToJsonElement(it) as JsonObject },
        resultUuid = getString("result_uuid"),
        error = getString("error")?.let { QfarmJson.decodeFromString<ErrorBody>(it) },
        ttlMs = getLong("ttl_ms").takeIf { !wasNull() },
        createdAt = getInstant("created_at"),
        updatedAt = getInstant("updated_at"),
    )

    // -- retention ----------------------------------------------------------

    /** Ids whose `expires_at` is in the past, per table. */
    fun expiredIds(table: String, idColumn: String, now: Instant): List<String> = ds.connection.use { conn ->
        requireExpirable(table, idColumn)
        conn.prepareStatement("SELECT $idColumn FROM $table WHERE expires_at < ?").use { st ->
            st.setLong(1, now.toEpochMilli())
            st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
        }
    }

    fun deleteRows(table: String, idColumn: String, ids: List<String>): Int {
        if (ids.isEmpty()) return 0
        requireExpirable(table, idColumn)
        // Batched: SQLite caps the number of bound parameters per statement.
        return tx { conn ->
            ids.chunked(DELETE_BATCH).sumOf { batch ->
                val marks = batch.joinToString(",") { "?" }
                conn.prepareStatement("DELETE FROM $table WHERE $idColumn IN ($marks)").use { st ->
                    batch.forEachIndexed { i, id -> st.setString(i + 1, id) }
                    st.executeUpdate()
                }
            }
        }
    }

    /** Drops job rows older than the retention window; they carry no files of their own. */
    fun deleteJobsOlderThan(cutoff: Instant): Int = tx { conn ->
        conn.prepareStatement("DELETE FROM jobs WHERE created_at < ?").use { st ->
            st.setLong(1, cutoff.toEpochMilli())
            st.executeUpdate()
        }
    }

    private companion object {
        const val BUSY_TIMEOUT_MS = 10_000
        const val DELETE_BATCH = 500

        /** Table -> id column. Both are spliced into SQL, so only these pairs are accepted. */
        val EXPIRABLE_TABLES = mapOf(
            "uploads" to "upload_uuid",
            "search_runs" to "search_uuid",
            "validation_runs" to "validation_uuid",
        )

        fun requireExpirable(table: String, idColumn: String) =
            require(EXPIRABLE_TABLES[table] == idColumn) { "Unknown table/column $table.$idColumn" }

        /** Serialises a JSON column value; null stays SQL NULL. */
        inline fun <reified T : Any> json(value: T?): String? = value?.let { QfarmJson.encodeToString(serializer<T>(), it) }

        fun ResultSet.getInstant(column: String): Instant = Instant.ofEpochMilli(getLong(column))

        /** Statements of a SQL script: '--' comments dropped, then split on ';'. */
        fun splitStatements(sql: String): List<String> =
            sql.lineSequence().joinToString("\n") { it.substringBefore("--") }
                .split(';').map { it.trim() }.filter { it.isNotEmpty() }
    }
}
