package org.jetbrains.bio.qfarm.mcp

import java.nio.file.Files
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jetbrains.bio.qfarm.mcp.model.DatasetProfile
import org.jetbrains.bio.qfarm.mcp.model.ErrorBody
import org.jetbrains.bio.qfarm.mcp.model.ErrorCode
import org.jetbrains.bio.qfarm.mcp.model.JobProgress
import org.jetbrains.bio.qfarm.mcp.model.JobStatus
import org.jetbrains.bio.qfarm.mcp.store.JobRow
import org.jetbrains.bio.qfarm.mcp.store.MetadataDb

class MetadataDbTest {

    private val dir = Files.createTempDirectory("qfarm-metadata")
    private val db = MetadataDb(dir.resolve("nested/metadata.db")).also { it.migrate() }

    /** Millisecond precision: what an INTEGER epoch-millis column round-trips. */
    private val now = Instant.now().truncatedTo(ChronoUnit.MILLIS)

    @AfterTest
    fun cleanUp() {
        db.close()
        dir.toFile().deleteRecursively()
    }

    private fun uuid() = Uuid.random().toString()

    private fun profile(uuid: String, expiresAt: Instant = now.plus(Duration.ofDays(30))) = DatasetProfile(
        uploadUuid = uuid,
        filename = "data.csv",
        numericColumns = emptyList(),
        nonNumericColumns = emptyList(),
        completeNumericRows = 90,
        loadable = true,
        jarError = null,
        rowsTotal = 100,
        columnsTotal = 5,
        delimiter = ",",
        createdAt = now.toString(),
        expiresAt = expiresAt.toString(),
    )

    private fun job(id: String = uuid(), createdAt: Instant = now) = JobRow(
        taskId = id,
        kind = "search",
        status = JobStatus.working,
        progress = null,
        request = buildJsonObject { put("upload_uuid", "u") },
        resultUuid = null,
        error = null,
        ttlMs = null,
        createdAt = createdAt,
        updatedAt = createdAt,
    )

    @Test
    fun `creates the file and migrates idempotently`() {
        assertTrue(dir.resolve("nested/metadata.db").exists())
        db.migrate()
        MetadataDb(dir.resolve("nested/metadata.db")).use { it.migrate() }
    }

    @Test
    fun `upload round-trips`() {
        val id = uuid()
        db.insertUpload(profile(id), "/data/uploads/$id/data.csv", "/data/uploads/$id/profile.json")

        val row = assertNotNull(db.findUpload(id))
        assertEquals("data.csv", row.filename)
        assertEquals(100, row.rowsTotal)
        assertEquals(90, row.completeNumericRows)
        assertTrue(row.loadable)
        assertNull(row.jarError)
        assertEquals("/data/uploads/$id/data.csv", row.dataPath)
        assertEquals(now, row.createdAt)
        assertEquals(now.plus(Duration.ofDays(30)), row.expiresAt)
        assertNull(db.findUpload(uuid()))
    }

    @Test
    fun `search and validation placeholders record lineage and failure`() {
        val upload = uuid()
        val search = uuid()
        val params = buildJsonObject { put("rhs", "y") }
        db.insertSearchPlaceholder(search, upload, params, now, now.plusSeconds(60))
        db.failSearch(search, "failed", "engine exited 1")

        val s = assertNotNull(db.findSearch(search))
        assertEquals("failed", s.status)
        assertEquals("engine exited 1", s.error)
        assertEquals(upload, s.uploadUuid)
        assertNull(s.result)
        assertNull(s.searchUuid)

        val validation = uuid()
        db.insertValidationPlaceholder(validation, search, upload, params, now, now.plusSeconds(60))
        val v = assertNotNull(db.findValidation(validation))
        assertEquals("working", v.status)
        assertEquals(search, v.searchUuid)
        assertEquals(upload, v.uploadUuid)
    }

    @Test
    fun `job lifecycle, listing and orphan recovery`() {
        val first = job(createdAt = now.minusSeconds(10))
        val second = job()
        db.insertJob(first)
        db.insertJob(second)

        db.updateJobProgress(first.taskId, JobProgress(progress = 3, total = 10, message = "evolving", elapsedSec = 1.5))
        val progressed = assertNotNull(db.findJob(first.taskId))
        assertEquals(3, progressed.progress?.progress)
        assertEquals(JsonPrimitive("u"), progressed.request?.get("upload_uuid"))

        val result = uuid()
        db.finishJob(first.taskId, JobStatus.completed, result, null)
        // Progress after the end is ignored: only `working` rows take updates.
        db.updateJobProgress(first.taskId, JobProgress(progress = 9, total = 10, message = "late", elapsedSec = 9.0))
        val done = assertNotNull(db.findJob(first.taskId))
        assertEquals(JobStatus.completed, done.status)
        assertEquals(result, done.resultUuid)
        assertEquals(3, done.progress?.progress)

        assertEquals(listOf(second.taskId, first.taskId), db.listJobs().map { it.taskId })

        assertEquals(1, db.failOrphanedJobs())
        val orphan = assertNotNull(db.findJob(second.taskId))
        assertEquals(JobStatus.failed, orphan.status)
        assertEquals(ErrorCode.JOB_FAILED.name, orphan.error?.code)
        assertEquals(JobStatus.completed, db.findJob(first.taskId)?.status)
    }

    @Test
    fun `finishJob stores an error body`() {
        val j = job()
        db.insertJob(j)
        db.finishJob(j.taskId, JobStatus.failed, null, ErrorBody(ErrorCode.JOB_TIMEOUT.name, "too slow"))
        val row = assertNotNull(db.findJob(j.taskId))
        assertEquals("too slow", row.error?.message)
        assertNull(row.resultUuid)
    }

    @Test
    fun `retention finds and deletes expired rows in batches`() {
        val expired = List(1_200) { uuid() }
        val live = uuid()
        expired.forEach { db.insertUpload(profile(it, expiresAt = now.minusSeconds(1)), "d", "p") }
        db.insertUpload(profile(live), "d", "p")

        val found = db.expiredIds("uploads", "upload_uuid", now)
        assertEquals(expired.toSet(), found.toSet())
        assertEquals(1_200, db.deleteRows("uploads", "upload_uuid", found))
        assertNull(db.findUpload(expired.first()))
        assertNotNull(db.findUpload(live))

        db.insertJob(job(createdAt = now.minus(Duration.ofDays(31))))
        db.insertJob(job())
        assertEquals(1, db.deleteJobsOlderThan(now.minus(Duration.ofDays(30))))

        assertFailsWith<IllegalArgumentException> { db.expiredIds("uploads", "search_uuid", now) }
        assertFailsWith<IllegalArgumentException> { db.deleteRows("jobs", "task_id", listOf(live)) }
    }

    @Test
    fun `concurrent writers from two handles do not fail with SQLITE_BUSY`() {
        // The second handle stands in for a `--reap-once` process sharing the file with the server.
        MetadataDb(dir.resolve("nested/metadata.db")).use { other ->
            val jobs = List(16) { job() }.onEach { db.insertJob(it) }
            val pool = Executors.newFixedThreadPool(8)
            val failures = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
            jobs.forEachIndexed { i, j ->
                pool.execute {
                    val handle = if (i % 2 == 0) db else other
                    runCatching {
                        repeat(50) { n ->
                            handle.updateJobProgress(j.taskId, JobProgress(progress = n.toLong(), total = 50, message = "m", elapsedSec = 0.0))
                            handle.findJob(j.taskId)
                        }
                        handle.finishJob(j.taskId, JobStatus.completed, null, null)
                    }.onFailure { failures.add(it) }
                }
            }
            pool.shutdown()
            assertTrue(pool.awaitTermination(60, TimeUnit.SECONDS))
            assertTrue(failures.isEmpty(), "failures: ${failures.map { it.message }}")
            assertTrue(db.listJobs().all { it.status == JobStatus.completed && it.progress?.progress == 49L })
        }
    }
}
