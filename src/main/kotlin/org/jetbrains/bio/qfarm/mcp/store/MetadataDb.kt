package org.jetbrains.bio.qfarm.mcp.store

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import java.net.URI
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.encodeToJsonElement
import org.postgresql.util.PGobject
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
 * PostgreSQL metadata access. Thin JDBC over a Hikari pool — the query set is small and fixed, so a
 * mapping framework would add more indirection than it removes.
 */
class MetadataDb(dsn: String, poolSize: Int = 8) : AutoCloseable {

    private val ds: HikariDataSource = HikariDataSource(
        HikariConfig().apply {
            val parsed = parseDsn(dsn)
            jdbcUrl = parsed.jdbcUrl
            parsed.user?.let { username = it }
            parsed.password?.let { password = it }
            maximumPoolSize = poolSize
            minimumIdle = 1
            poolName = "qfarm-metadata"
            connectionTimeout = 10_000
            validationTimeout = 5_000
        },
    )

    /** Applies `db/migrations/V1__init.sql`; the script is idempotent (`CREATE TABLE IF NOT EXISTS`). */
    fun migrate() {
        val sql = MetadataDb::class.java.getResourceAsStream("/db/migrations/V1__init.sql")
            ?.bufferedReader()?.readText()
            ?: error("Migration resource /db/migrations/V1__init.sql is missing from the jar")
        ds.connection.use { conn ->
            conn.autoCommit = false
            conn.createStatement().use { it.execute(sql) }
            conn.commit()
        }
    }

    /** Blocks until the database answers, or throws after [timeoutSec]. */
    fun awaitReady(timeoutSec: Long = 60) {
        val deadline = System.nanoTime() + timeoutSec * 1_000_000_000L
        var last: Exception? = null
        while (System.nanoTime() < deadline) {
            try {
                ds.connection.use { it.createStatement().use { st -> st.execute("SELECT 1") } }
                return
            } catch (e: Exception) {
                last = e
                Thread.sleep(1_000)
            }
        }
        throw IllegalStateException("PostgreSQL not reachable after ${timeoutSec}s", last)
    }

    override fun close() = ds.close()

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
            VALUES (?::uuid, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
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
            st.setTimestamp(10, Timestamp.from(Instant.parse(profile.createdAt)))
            st.setTimestamp(11, Timestamp.from(Instant.parse(profile.expiresAt)))
            st.executeUpdate()
        }
    }

    fun findUpload(uuid: String): UploadRow? = ds.connection.use { conn ->
        conn.prepareStatement("SELECT * FROM uploads WHERE upload_uuid = ?::uuid").use { st ->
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
        createdAt = getTimestamp("created_at").toInstant(),
        expiresAt = getTimestamp("expires_at").toInstant(),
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
            VALUES (?::uuid, ?::uuid, 'working', ?::jsonb, NULL, ?, ?)
            """.trimIndent(),
        ).use { st ->
            st.setString(1, searchUuid)
            st.setString(2, uploadUuid)
            st.setObject(3, jsonb(params))
            st.setTimestamp(4, Timestamp.from(createdAt))
            st.setTimestamp(5, Timestamp.from(expiresAt))
            st.executeUpdate()
        }
    }

    fun completeSearch(result: SearchResult, runDir: String, archivePath: String) = tx { conn ->
        conn.prepareStatement(
            """
            UPDATE search_runs
               SET status = 'completed', tree_stats = ?::jsonb, runtime_stats = ?::jsonb,
                   result = ?::jsonb, run_dir = ?, archive_path = ?, sha256 = ?, error = NULL
             WHERE search_uuid = ?::uuid
            """.trimIndent(),
        ).use { st ->
            st.setObject(1, jsonb(QfarmJson.encodeToJsonElement(result.treeStats) as JsonObject))
            st.setObject(2, jsonb(QfarmJson.encodeToJsonElement(result.runtimeStats) as JsonObject))
            st.setObject(3, jsonb(QfarmJson.encodeToJsonElement(result) as JsonObject))
            st.setString(4, runDir)
            st.setString(5, archivePath)
            st.setString(6, result.archive.sha256)
            st.setString(7, result.searchUuid)
            st.executeUpdate()
        }
    }

    fun failSearch(searchUuid: String, status: String, error: String) = tx { conn ->
        conn.prepareStatement("UPDATE search_runs SET status = ?, error = ? WHERE search_uuid = ?::uuid").use { st ->
            st.setString(1, status)
            st.setString(2, error)
            st.setString(3, searchUuid)
            st.executeUpdate()
        }
    }

    fun findSearch(uuid: String): RunRow? = ds.connection.use { conn ->
        conn.prepareStatement("SELECT * FROM search_runs WHERE search_uuid = ?::uuid").use { st ->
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
            VALUES (?::uuid, ?::uuid, ?::uuid, 'working', ?::jsonb, ?, ?)
            """.trimIndent(),
        ).use { st ->
            st.setString(1, validationUuid)
            st.setString(2, searchUuid)
            st.setString(3, uploadUuid)
            st.setObject(4, jsonb(params))
            st.setTimestamp(5, Timestamp.from(createdAt))
            st.setTimestamp(6, Timestamp.from(expiresAt))
            st.executeUpdate()
        }
    }

    fun completeValidation(result: ValidationResult, runDir: String, archivePath: String) = tx { conn ->
        conn.prepareStatement(
            """
            UPDATE validation_runs
               SET status = 'completed', stats = ?::jsonb, result = ?::jsonb,
                   run_dir = ?, archive_path = ?, sha256 = ?, error = NULL
             WHERE validation_uuid = ?::uuid
            """.trimIndent(),
        ).use { st ->
            st.setObject(1, jsonb(QfarmJson.encodeToJsonElement(result.validationStats) as JsonObject))
            st.setObject(2, jsonb(QfarmJson.encodeToJsonElement(result) as JsonObject))
            st.setString(3, runDir)
            st.setString(4, archivePath)
            st.setString(5, result.archive.sha256)
            st.setString(6, result.validationUuid)
            st.executeUpdate()
        }
    }

    fun failValidation(validationUuid: String, status: String, error: String) = tx { conn ->
        conn.prepareStatement(
            "UPDATE validation_runs SET status = ?, error = ? WHERE validation_uuid = ?::uuid",
        ).use { st ->
            st.setString(1, status)
            st.setString(2, error)
            st.setString(3, validationUuid)
            st.executeUpdate()
        }
    }

    fun findValidation(uuid: String): RunRow? = ds.connection.use { conn ->
        conn.prepareStatement("SELECT * FROM validation_runs WHERE validation_uuid = ?::uuid").use { st ->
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
        createdAt = getTimestamp("created_at").toInstant(),
        expiresAt = getTimestamp("expires_at").toInstant(),
    )

    // -- jobs ---------------------------------------------------------------

    fun insertJob(row: JobRow) = tx { conn ->
        conn.prepareStatement(
            """
            INSERT INTO jobs (task_id, kind, status, progress, request, result_uuid, error, ttl_ms, created_at, updated_at)
            VALUES (?::uuid, ?, ?, ?::jsonb, ?::jsonb, NULL, NULL, ?, ?, ?)
            """.trimIndent(),
        ).use { st ->
            st.setString(1, row.taskId)
            st.setString(2, row.kind)
            st.setString(3, row.status.name)
            st.setObject(4, row.progress?.let { jsonb(QfarmJson.encodeToJsonElement(it) as JsonObject) })
            st.setObject(5, row.request?.let { jsonb(it) })
            if (row.ttlMs == null) st.setNull(6, java.sql.Types.BIGINT) else st.setLong(6, row.ttlMs)
            st.setTimestamp(7, Timestamp.from(row.createdAt))
            st.setTimestamp(8, Timestamp.from(row.updatedAt))
            st.executeUpdate()
        }
    }

    fun updateJobProgress(taskId: String, progress: JobProgress) = tx { conn ->
        conn.prepareStatement(
            "UPDATE jobs SET progress = ?::jsonb, updated_at = ? WHERE task_id = ?::uuid AND status = 'working'",
        ).use { st ->
            st.setObject(1, jsonb(QfarmJson.encodeToJsonElement(progress) as JsonObject))
            st.setTimestamp(2, Timestamp.from(Instant.now()))
            st.setString(3, taskId)
            st.executeUpdate()
        }
    }

    fun finishJob(taskId: String, status: JobStatus, resultUuid: String?, error: ErrorBody?) = tx { conn ->
        conn.prepareStatement(
            """
            UPDATE jobs SET status = ?, result_uuid = ?::uuid, error = ?::jsonb, updated_at = ?
             WHERE task_id = ?::uuid
            """.trimIndent(),
        ).use { st ->
            st.setString(1, status.name)
            st.setString(2, resultUuid)
            st.setObject(3, error?.let { jsonb(QfarmJson.encodeToJsonElement(it) as JsonObject) })
            st.setTimestamp(4, Timestamp.from(Instant.now()))
            st.setString(5, taskId)
            st.executeUpdate()
        }
    }

    fun findJob(taskId: String): JobRow? = ds.connection.use { conn ->
        conn.prepareStatement("SELECT * FROM jobs WHERE task_id = ?::uuid").use { st ->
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
        conn.prepareStatement(
            """
            UPDATE jobs SET status = 'failed', updated_at = now(),
                   error = '{"code":"JOB_FAILED","message":"Server restarted while the job was running"}'::jsonb
             WHERE status = 'working'
            """.trimIndent(),
        ).use { it.executeUpdate() }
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
        createdAt = getTimestamp("created_at").toInstant(),
        updatedAt = getTimestamp("updated_at").toInstant(),
    )

    // -- retention ----------------------------------------------------------

    /** Ids whose `expires_at` is in the past, per table. */
    fun expiredIds(table: String, idColumn: String, now: Instant): List<String> = ds.connection.use { conn ->
        require(table in EXPIRABLE_TABLES) { "Unknown table $table" }
        conn.prepareStatement("SELECT $idColumn FROM $table WHERE expires_at < ?").use { st ->
            st.setTimestamp(1, Timestamp.from(now))
            st.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
        }
    }

    fun deleteRows(table: String, idColumn: String, ids: List<String>): Int {
        if (ids.isEmpty()) return 0
        require(table in EXPIRABLE_TABLES) { "Unknown table $table" }
        return tx { conn ->
            conn.prepareStatement("DELETE FROM $table WHERE $idColumn = ANY (?::uuid[])").use { st ->
                st.setArray(1, conn.createArrayOf("uuid", ids.toTypedArray()))
                st.executeUpdate()
            }
        }
    }

    /** Drops job rows older than the retention window; they carry no files of their own. */
    fun deleteJobsOlderThan(cutoff: Instant): Int = tx { conn ->
        conn.prepareStatement("DELETE FROM jobs WHERE created_at < ?").use { st ->
            st.setTimestamp(1, Timestamp.from(cutoff))
            st.executeUpdate()
        }
    }

    private companion object {
        val EXPIRABLE_TABLES = setOf("uploads", "search_runs", "validation_runs")

        fun jsonb(value: JsonObject?): PGobject? {
            if (value == null) return null
            return PGobject().apply {
                type = "jsonb"
                this.value = QfarmJson.encodeToString(JsonObject.serializer(), value)
            }
        }

        data class Dsn(val jdbcUrl: String, val user: String?, val password: String?)

        /**
         * Accepts both the `postgresql://user:pass@host:port/db` form used in the compose file and a
         * ready-made `jdbc:postgresql://...` URL.
         */
        fun parseDsn(dsn: String): Dsn {
            if (dsn.startsWith("jdbc:")) return Dsn(dsn, null, null)
            val uri = URI(dsn)
            val userInfo = uri.userInfo?.split(":", limit = 2)
            val hostPort = buildString {
                append(uri.host ?: "localhost")
                if (uri.port > 0) append(":").append(uri.port)
            }
            val query = uri.query?.let { "?$it" } ?: ""
            return Dsn(
                jdbcUrl = "jdbc:postgresql://$hostPort${uri.path}$query",
                user = userInfo?.getOrNull(0)?.let { java.net.URLDecoder.decode(it, "UTF-8") },
                password = userInfo?.getOrNull(1)?.let { java.net.URLDecoder.decode(it, "UTF-8") },
            )
        }
    }
}
