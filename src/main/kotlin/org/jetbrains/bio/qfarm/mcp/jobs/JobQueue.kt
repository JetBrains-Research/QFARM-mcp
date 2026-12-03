package org.jetbrains.bio.qfarm.mcp.jobs

import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import org.jetbrains.bio.qfarm.mcp.model.Config
import org.jetbrains.bio.qfarm.mcp.model.ErrorBody
import org.jetbrains.bio.qfarm.mcp.model.ErrorCode
import org.jetbrains.bio.qfarm.mcp.model.JobProgress
import org.jetbrains.bio.qfarm.mcp.model.JobStatus
import org.jetbrains.bio.qfarm.mcp.model.QfarmException
import org.jetbrains.bio.qfarm.mcp.store.JobRow
import org.jetbrains.bio.qfarm.mcp.store.MetadataDb
import org.jetbrains.bio.qfarm.mcp.store.Storage
import kotlinx.serialization.json.JsonObject

/** What a worker hands back when its unit of work finishes. */
data class JobResult(val resultUuid: String)

/** The handle a worker uses to publish progress and check for cancellation. */
class JobContext(
    val jobId: String,
    val jobDir: java.nio.file.Path,
    private val onProgress: (JobProgress) -> Unit,
) {
    /** Installed by the worker once the engine process starts, so the queue can poll it. */
    @Volatile
    var monitor: ProgressMonitor? = null

    fun report(progress: JobProgress) = onProgress(progress)
}

/** Notified whenever a job's progress or terminal state changes; used to push MCP notifications. */
fun interface JobListener {
    fun onJobUpdate(jobId: String, status: JobStatus, progress: JobProgress?, statusMessage: String?)
}

/**
 * Durable async job execution.
 *
 * Every submitted job is a row in `jobs` before it is queued, so a client that polls after a restart
 * gets a terminal answer instead of an eternal `working` (see [MetadataDb.failOrphanedJobs]).
 * Concurrency is capped by `MAX_CONCURRENT_JOBS`; jobs beyond the cap wait for a permit while already
 * being visible as `working` to the caller.
 */
class JobManager(
    private val config: Config,
    private val db: MetadataDb,
    private val storage: Storage,
) : AutoCloseable {

    private val log = LoggerFactory.getLogger(JobManager::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineName("qfarm-jobs"))
    private val permits = Semaphore(config.maxConcurrentJobs.coerceAtLeast(1))
    private val running = ConcurrentHashMap<String, Job>()
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<JobListener>()

    fun addListener(listener: JobListener) {
        listeners += listener
    }

    /**
     * Registers a job and starts it. Returns immediately with the job id, which doubles as the MCP
     * task id.
     */
    fun submit(
        kind: String,
        request: JsonObject,
        ttlMs: Long?,
        work: suspend (JobContext) -> JobResult,
    ): JobRow {
        val jobId = Uuid.random().toString()
        val now = Instant.now()
        val row = JobRow(
            taskId = jobId,
            kind = kind,
            status = JobStatus.working,
            progress = JobProgress(0, null, "queued", 0.0),
            request = request,
            resultUuid = null,
            error = null,
            ttlMs = ttlMs,
            createdAt = now,
            updatedAt = now,
        )
        db.insertJob(row)

        val job = scope.launch {
            permits.withPermit { execute(jobId, work) }
        }
        running[jobId] = job
        job.invokeOnCompletion { running.remove(jobId) }
        return row
    }

    private suspend fun execute(jobId: String, work: suspend (JobContext) -> JobResult) {
        val jobDir = storage.jobDir(jobId)
        var lastProgress: JobProgress? = null
        val ctx = JobContext(jobId, jobDir) { progress ->
            lastProgress = progress
            runCatching { db.updateJobProgress(jobId, progress) }
                .onFailure { log.warn("Could not persist progress for job {}: {}", jobId, it.message) }
            notify(jobId, JobStatus.working, progress, progress.message)
        }

        // Publishes the monitor's view on a fixed cadence, independently of the engine's own pace.
        val poller = scope.launch {
            while (isActive) {
                delay(PROGRESS_INTERVAL_MS)
                ctx.monitor?.let { ctx.report(it.snapshot()) }
            }
        }

        try {
            log.info("Job {} starting", jobId)
            val result = work(ctx)
            poller.cancelAndJoin()
            ctx.monitor?.let { lastProgress = it.snapshot() }
            lastProgress?.let { runCatching { db.updateJobProgress(jobId, it) } }
            db.finishJob(jobId, JobStatus.completed, result.resultUuid, null)
            notify(jobId, JobStatus.completed, lastProgress, "completed")
            log.info("Job {} completed -> {}", jobId, result.resultUuid)
        } catch (e: CancellationException) {
            poller.cancel()
            // The job row must reach a terminal state even though this coroutine is being cancelled.
            withContext(NonCancellable) {
                db.finishJob(
                    jobId,
                    JobStatus.cancelled,
                    null,
                    ErrorBody(ErrorCode.JOB_CANCELLED.name, "Job cancelled by request"),
                )
                notify(jobId, JobStatus.cancelled, lastProgress, "cancelled")
            }
            log.info("Job {} cancelled", jobId)
            throw e
        } catch (e: Throwable) {
            poller.cancel()
            val body = when (e) {
                is QfarmException -> ErrorBody(e.code.name, e.message, e.details)
                else -> ErrorBody(ErrorCode.JOB_FAILED.name, e.message ?: e::class.simpleName ?: "Job failed")
            }
            db.finishJob(jobId, JobStatus.failed, null, body)
            notify(jobId, JobStatus.failed, lastProgress, body.message)
            log.error("Job {} failed: {}", jobId, body.message, e)
        } finally {
            // The per-job scratch directory is large (front plots, dot/svg); everything worth keeping
            // has already been copied into the artifact store by the worker.
            runCatching { storage.deleteRecursively(jobDir) }
        }
    }

    private fun notify(jobId: String, status: JobStatus, progress: JobProgress?, message: String?) {
        listeners.forEach {
            runCatching { it.onJobUpdate(jobId, status, progress, message) }
                .onFailure { e -> log.debug("Job listener failed: {}", e.message) }
        }
    }

    fun find(jobId: String): JobRow? = db.findJob(jobId)

    fun list(limit: Int = 200): List<JobRow> = db.listJobs(limit)

    /**
     * Cooperative cancel. Returns false when the job is unknown or already terminal.
     * The running coroutine kills the engine subprocess as it unwinds.
     */
    fun cancel(jobId: String): Boolean {
        val row = db.findJob(jobId) ?: return false
        if (row.status != JobStatus.working) return false
        val job = running[jobId]
        if (job == null) {
            // Working row with no live coroutine: the process that owned it is gone.
            db.finishJob(
                jobId,
                JobStatus.cancelled,
                null,
                ErrorBody(ErrorCode.JOB_CANCELLED.name, "Job cancelled by request"),
            )
            notify(jobId, JobStatus.cancelled, row.progress, "cancelled")
            return true
        }
        job.cancel(CancellationException("Cancelled by client request"))
        return true
    }

    override fun close() {
        scope.cancel()
    }

    private companion object {
        const val PROGRESS_INTERVAL_MS = 1000L
    }
}
