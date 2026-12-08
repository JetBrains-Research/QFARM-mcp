package org.jetbrains.bio.qfarm.mcp.retention

import java.time.Instant
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.coroutineScope
import org.slf4j.LoggerFactory
import org.jetbrains.bio.qfarm.mcp.model.Config
import org.jetbrains.bio.qfarm.mcp.store.MetadataDb
import org.jetbrains.bio.qfarm.mcp.store.Storage

/**
 * Retention sweep: every artifact lives for `RETENTION_DAYS`, then its files and its row go.
 *
 * Deletion order matters: files first, rows second. A crash between the two leaves an orphaned row
 * whose artifacts are gone — which the lookups already handle, answering 404/410 — whereas the
 * reverse order would leave files no one can ever find or delete.
 *
 * Artifacts hold no foreign keys to each other (a search keeps its own copy of `log.jsonl`), so
 * nothing cascades and each table can be swept independently.
 */
class Reaper(
    private val config: Config,
    private val db: MetadataDb,
    private val storage: Storage,
) {
    private val log = LoggerFactory.getLogger(Reaper::class.java)

    data class SweepReport(
        val uploads: Int,
        val searches: Int,
        val validations: Int,
        val jobs: Int,
    ) {
        val total: Int get() = uploads + searches + validations
    }

    fun sweep(now: Instant = Instant.now()): SweepReport {
        val uploads = reap("uploads", "upload_uuid", now) { storage.uploadDir(it) }
        val searches = reap("search_runs", "search_uuid", now) { storage.resultDir(it) }
        val validations = reap("validation_runs", "validation_uuid", now) { storage.validationDir(it) }
        // Job rows carry no files of their own; they follow the same window as the artifacts.
        val jobs = db.deleteJobsOlderThan(now.minus(java.time.Duration.ofDays(config.retentionDays)))

        val report = SweepReport(uploads, searches, validations, jobs)
        if (report.total > 0 || jobs > 0) {
            log.info(
                "Retention sweep removed {} uploads, {} searches, {} validations, {} job rows",
                uploads, searches, validations, jobs,
            )
        } else {
            log.debug("Retention sweep found nothing to remove")
        }
        return report
    }

    private fun reap(table: String, idColumn: String, now: Instant, dirOf: (String) -> java.nio.file.Path): Int {
        val ids = db.expiredIds(table, idColumn, now)
        if (ids.isEmpty()) return 0
        ids.forEach { id ->
            runCatching { storage.deleteRecursively(dirOf(id)) }
                .onFailure { log.warn("Could not delete artifacts of {} {}: {}", table, id, it.message) }
        }
        return db.deleteRows(table, idColumn, ids)
    }

    /** The in-process sweep loop the server runs: sweep, wait `REAPER_INTERVAL_SEC`, repeat. */
    suspend fun runForever() = coroutineScope {
        log.info(
            "Retention reaper started: TTL {} days, sweeping every {}s",
            config.retentionDays, config.reaperIntervalSec,
        )
        while (isActive) {
            runCatching { sweep() }
                .onFailure { log.error("Retention sweep failed; will retry next interval", it) }
            delay(config.reaperIntervalSec * 1000)
        }
    }
}
