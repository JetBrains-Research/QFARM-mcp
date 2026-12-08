package org.jetbrains.bio.qfarm.mcp.jobs

import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.bio.qfarm.mcp.model.JobProgress
import org.jetbrains.bio.qfarm.mcp.model.QfarmJson
import org.jetbrains.bio.qfarm.mcp.runner.StdoutMarkers

/**
 * Turns a running job into the progress snapshot served by `tasks/get` and `get_job_status`.
 *
 * Tailing `log.jsonl` would need the engine to flush it incrementally. qfarm does not (checked
 * on 0.1.17 and again on 0.1.23, whose new `tree.jsonl` is likewise written only at the end):
 * `RuleTreeJsonWriter.append` flushes on every call, but the collector only calls it once the run is
 * over, so the file holds nothing but the metadata record for the whole search. Verified directly —
 * a 12-second run left the file at 644 bytes until the final second, then wrote three rule records
 * back-dated to 3.5 s, 5.9 s and 8.9 s.
 *
 * So the primary signal is the console transcript ([StdoutMarkers]), which the engine does write
 * continuously and which names every unit of work. `log.jsonl` is still tailed, because once it is
 * written it carries the authoritative node count.
 *
 * - **search**: `progress` counts completed NSGA-II range searches, with `total` unknown. Node counts
 *   travel alongside it in the snapshot rather than as the progress number itself, since the engine
 *   only decides whether to keep a node after a whole level has been optimised.
 * - **validate**: `progress` counts rules re-evaluated, against a `total` known up front.
 *
 * Every counter is a running total of work already reported, so the value can only grow — the
 * monotonicity MCP progress requires holds even though `total` is unknown for a search.
 */
class ProgressMonitor(
    private val jobDir: Path,
    private val kind: Kind,
    private val total: Long?,
    private val markers: StdoutMarkers,
) {
    enum class Kind { SEARCH, VALIDATE }

    private var logFile: Path? = null
    private var offset: Long = 0
    private var carry: String = ""

    private var loggedNodes = 0L
    private var loggedMaxDepth = 0
    private var high = 0L
    private var highPercent = 0.0

    private val startNanos = System.nanoTime()

    /** Reads whatever the engine has appended since the last call and returns the current snapshot. */
    @Synchronized
    fun snapshot(): JobProgress {
        consumeNewRecords()
        val elapsed = (System.nanoTime() - startNanos) / 1e9

        val raw = when (kind) {
            Kind.SEARCH -> markers.rangeSearchesCompleted.toLong()
            Kind.VALIDATE -> markers.reEvaluated.toLong()
        }
        // Belt and braces: never let a snapshot report less than a previous one.
        if (raw > high) high = raw

        // The engine's estimate can move backwards when it revises its totals; a snapshot that
        // reports less than the one before it reads as work being undone, so keep the high mark.
        val percent = markers.enginePercent?.let { reported ->
            if (reported > highPercent) highPercent = reported
            highPercent
        }
        val eta = markers.engineTimeLeftSec

        return JobProgress(
            progress = high,
            // A validation knows its total up front. A search takes the engine's estimate, never
            // below the work already done — a revised-down estimate must not read as progress > total.
            total = total ?: markers.engineEvolutionsTotal?.coerceAtLeast(high),
            message = message(elapsed),
            elapsedSec = elapsed,
            percent = percent,
            etaSec = eta,
            pollIntervalSec = pollIntervalSec(elapsed, eta),
            phase = phase(),
            nodesAccepted = maxOf(loggedNodes, markers.acceptedNodes.toLong()),
            nodesPruned = markers.filteredOut.toLong(),
            maxDepth = maxOf(loggedMaxDepth, markers.maxDepthSeen),
            unit = if (kind == Kind.SEARCH) "nsga2_range_searches" else "rules",
        )
    }

    /**
     * How long the caller should wait before asking again: a quarter of the work left, clamped.
     *
     * Before the engine publishes an estimate the run's own age stands in for it, so a job that has
     * been going for two minutes is polled every thirty seconds rather than every two — the longer
     * something has run, the less likely it is to finish in the next breath. [MAX_POLL_SEC] keeps a
     * finished job from going unnoticed for long, and [MIN_POLL_SEC] keeps a client that follows this
     * advice from hammering the server.
     */
    private fun pollIntervalSec(elapsed: Double, etaSec: Long?): Long {
        val remaining = etaSec?.toDouble() ?: elapsed
        return (remaining / 4).toLong().coerceIn(MIN_POLL_SEC, MAX_POLL_SEC)
    }

    private fun consumeNewRecords() {
        val file = logFile ?: locateLog()?.also { logFile = it } ?: return
        if (!file.exists()) return

        RandomAccessFile(file.toFile(), "r").use { raf ->
            val length = raf.length()
            if (length <= offset) return
            raf.seek(offset)
            val bytes = ByteArray((length - offset).toInt())
            raf.readFully(bytes)
            offset = length
            val text = carry + String(bytes, StandardCharsets.UTF_8)
            // A record still being written has no trailing newline yet; hold it back until it does.
            val lastBreak = text.lastIndexOf('\n')
            if (lastBreak < 0) {
                carry = text
                return
            }
            carry = text.substring(lastBreak + 1)
            text.substring(0, lastBreak).lineSequence().forEach { if (it.isNotBlank()) consume(it) }
        }
    }

    private fun consume(line: String) {
        val obj = runCatching { QfarmJson.parseToJsonElement(line).jsonObject }.getOrNull() ?: return
        if (obj["type"]?.jsonPrimitive?.content != "rule") return
        loggedNodes++
        depthOf(obj)?.let { if (it > loggedMaxDepth) loggedMaxDepth = it }
    }

    private fun depthOf(obj: JsonObject): Int? =
        obj["depth"]?.jsonPrimitive?.intOrNull ?: obj["rule"]?.jsonArray?.size

    /** `<jobDir>/results/<run>_<timestamp>/log.jsonl` — the run directory name is not known up front. */
    private fun locateLog(): Path? {
        val results = jobDir.resolve("results")
        if (!results.isDirectory()) return null
        return results.listDirectoryEntries()
            .filter { it.isDirectory() }
            .map { it.resolve("log.jsonl") }
            .firstOrNull { it.exists() }
    }

    private fun message(elapsed: Double): String = when (kind) {
        Kind.SEARCH -> buildString {
            append(phase())
            append(" · ").append(high).append(" range searches")
            append(" · ").append(maxOf(loggedNodes, markers.acceptedNodes.toLong())).append(" nodes kept, ")
            append(markers.filteredOut).append(" pruned")
            // The depth being explored, which runs ahead of the depth that ends up accepted.
            append(" · exploring depth ").append(maxOf(loggedMaxDepth, markers.maxDepthSeen))
            append(" · elapsed ").append(formatDuration(elapsed))
            appendEstimate()
        }

        Kind.VALIDATE -> buildString {
            append("re-evaluating rules · ").append(high)
            if (total != null) append('/').append(total)
            append(" processed · elapsed ").append(formatDuration(elapsed))
            appendEstimate()
        }
    }

    /** The engine's own estimate, spelled out so a human reading the message sees it too. */
    private fun StringBuilder.appendEstimate() {
        if (highPercent > 0.0) append(" · ").append("%.0f".format(highPercent)).append("% done")
        markers.engineTimeLeftSec?.let { append(" · ~").append(formatDuration(it.toDouble())).append(" left") }
    }

    private fun phase(): String = when {
        kind == Kind.VALIDATE -> "validating"
        markers.fullPhaseStart != null -> "full-evo"
        markers.cheapPhaseStart != null -> "cheap-evo"
        else -> "starting"
    }

    companion object {
        /** Floor, so a client that honours the advice cannot hammer the server. */
        const val MIN_POLL_SEC = 2L

        /** Ceiling, so a job that finishes early is still noticed promptly. */
        const val MAX_POLL_SEC = 30L

        fun formatDuration(seconds: Double): String {
            val total = seconds.toLong()
            val h = total / 3600
            val m = (total % 3600) / 60
            val s = total % 60
            return when {
                h > 0 -> "${h}h${m}m${s}s"
                m > 0 -> "${m}m${s}s"
                else -> "${s}s"
            }
        }
    }
}
