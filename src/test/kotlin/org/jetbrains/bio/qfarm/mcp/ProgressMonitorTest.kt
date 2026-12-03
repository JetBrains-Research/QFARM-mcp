package org.jetbrains.bio.qfarm.mcp

import java.nio.file.Files
import kotlin.io.path.appendText
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.jetbrains.bio.qfarm.mcp.jobs.ProgressMonitor
import org.jetbrains.bio.qfarm.mcp.runner.StdoutMarkers

private const val METADATA =
    """{"type":"metadata","rhs":{"rhs":"y","low":2.2,"high":3.7},"hyperparameters":{},"timestamp":"2026-08-10T12:00:00Z"}"""

private fun ruleLine(attrs: List<String>) =
    """{"type":"rule","rule":[${attrs.joinToString(",") { "\"$it\"" }}],"depth":${attrs.size},""" +
        """"deltaArea":0.0,"totalArea":0.0,"deLong":null,"label":"x","createdAt":"2026-08-10T12:00:01Z"}"""

/** Console lines exactly as qfarm 0.1.17 prints them, ANSI colouring included. */
private const val ESC = ""
private val CHEAP = "$ESC[35m⚡ CHEAP RANGE SEARCH : SEARCHING FOR THE BEST RANGE OF [x0] ... $ESC[0m"
private val FULL_D1 = "$ESC[35m🏆 FULL SEARCH : SEARCHING FOR THE BEST RANGE OF [x0] ... $ESC[0m"
private val FULL_D2 = "$ESC[35m🏆 FULL SEARCH : SEARCHING FOR THE BEST RANGE OF [x0, x1] ... $ESC[0m"
private val FRONT = "$ESC[35m [🏁 Pareto front (all) has 54 solutions] $ESC[0m"
private val PRUNED = "$ESC[31m 🛑 FILTERED OUT x3  |  AUC=0.5887  |  raw p=0.04995  |  Bonferroni p=0.1998 $ESC[0m"
private val FILTERED = "$ESC[32m Filtered 2/4 $ESC[0m"

/**
 * One `QFARM PROGRESS` block as 0.1.17 prints it between units of work — the estimate the poll
 * cadence is built on. The `Cheap eval` / `Full eval` lines of the trailing "Last completed
 * expansion" section are included on purpose: they must not be read as whole-run totals.
 */
private val PROGRESS_BLOCK = listOf(
    "$ESC[32m════════════════════════════════════════════════════════════$ESC[0m",
    "QFARM PROGRESS",
    "",
    "Stage       : TREE_SEARCH",
    "Progress    : 50.3 %",
    "Elapsed     : 00:01:06",
    "Time left   : 00:01:05",
    "Est. total  : 00:02:11",
    "",
    "Expansions  : 5 done, 7 left, 12 total",
    "Cheap evos  : 30 done, 17 left, 47 total",
    "Full evos   : 3 done, 26 left, 29 total",
    "Threads     : 12",
    "",
    "Last completed expansion",
    "Prefix      : ROOT",
    "Cheap eval  : 47 / 47 done, 0 left",
    "Full eval   : 3 / 3 done, 0 left",
    "$ESC[32m════════════════════════════════════════════════════════════$ESC[0m",
)

class ProgressMonitorTest {

    private fun monitorFor(kind: ProgressMonitor.Kind, total: Long?, markers: StdoutMarkers) =
        Files.createTempDirectory("qfarm-job").let { jobDir ->
            jobDir to ProgressMonitor(jobDir, kind, total, markers)
        }

    @Test
    fun `search progress counts completed NSGA-II range searches`() {
        val markers = StdoutMarkers()
        val (_, monitor) = monitorFor(ProgressMonitor.Kind.SEARCH, null, markers)

        assertEquals(0L, monitor.snapshot().progress)
        assertEquals("starting", monitor.snapshot().phase)

        markers.offer(CHEAP, 0.5)
        assertEquals("cheap-evo", monitor.snapshot().phase)

        markers.offer(FRONT, 1.0)
        markers.offer(FRONT, 1.5)
        val two = monitor.snapshot()
        assertEquals(2L, two.progress)
        assertEquals("nsga2_range_searches", two.unit)
        assertEquals(null, two.total)

        markers.offer(FULL_D2, 2.0)
        markers.offer(FRONT, 2.5)
        markers.offer(PRUNED, 3.0)
        markers.offer(FILTERED, 3.1)
        val snapshot = monitor.snapshot()
        assertEquals(3L, snapshot.progress)
        assertEquals("full-evo", snapshot.phase)
        assertEquals(2L, snapshot.nodesAccepted, "Filtered 2/4 means two candidates survived")
        assertEquals(1L, snapshot.nodesPruned)
        assertEquals(2, snapshot.maxDepth, "[x0, x1] is an antecedent of length two")
    }

    @Test
    fun `progress never decreases across repeated snapshots`() {
        val markers = StdoutMarkers()
        val (_, monitor) = monitorFor(ProgressMonitor.Kind.SEARCH, null, markers)
        markers.offer(FULL_D1, 0.1)

        val values = buildList {
            repeat(3) { add(monitor.snapshot().progress) }
            markers.offer(FRONT, 1.0)
            repeat(3) { add(monitor.snapshot().progress) }
            markers.offer(FRONT, 2.0)
            repeat(2) { add(monitor.snapshot().progress) }
        }
        assertEquals(listOf(0L, 0L, 0L, 1L, 1L, 1L, 2L, 2L), values)
    }

    @Test
    fun `validate progress counts re-evaluated rules against a known total`() {
        val markers = StdoutMarkers()
        val (_, monitor) = monitorFor(ProgressMonitor.Kind.VALIDATE, 4L, markers)

        markers.offer("$ESC[36m 🔬 Re-evaluating: x0 $ESC[0m", 0.5)
        markers.offer("$ESC[36m 🔬 Re-evaluating: x0 AND x1 $ESC[0m", 1.5)

        val snapshot = monitor.snapshot()
        assertEquals(2L, snapshot.progress)
        assertEquals(4L, snapshot.total)
        assertEquals("rules", snapshot.unit)
        assertEquals("validating", snapshot.phase)
        assertTrue("2/4 processed" in snapshot.message, snapshot.message)
    }

    @Test
    fun `node counts come from log_jsonl once the engine finally writes it`() {
        // The engine writes every rule record at the end of the run, so this is the state the monitor
        // sees only in its last snapshot — but it must still be picked up.
        val markers = StdoutMarkers()
        val (jobDir, monitor) = monitorFor(ProgressMonitor.Kind.SEARCH, null, markers)
        val log = jobDir.resolve("results").resolve("run_20260810_120000").createDirectories()
            .resolve("log.jsonl")

        assertEquals(0L, monitor.snapshot().nodesAccepted)

        log.writeText(METADATA + "\n" + ruleLine(listOf("x0")) + "\n")
        assertEquals(1L, monitor.snapshot().nodesAccepted)

        log.appendText(ruleLine(listOf("x0", "x1")) + "\n")
        val snapshot = monitor.snapshot()
        assertEquals(2L, snapshot.nodesAccepted)
        assertEquals(2, snapshot.maxDepth)
    }

    @Test
    fun `a half-written log record is not counted until its newline arrives`() {
        val markers = StdoutMarkers()
        val (jobDir, monitor) = monitorFor(ProgressMonitor.Kind.SEARCH, null, markers)
        val log = jobDir.resolve("results").resolve("run_1").createDirectories().resolve("log.jsonl")

        val line = ruleLine(listOf("x0"))
        log.writeText(line.substring(0, 20))
        assertEquals(0L, monitor.snapshot().nodesAccepted)

        log.appendText(line.substring(20) + "\n")
        assertEquals(1L, monitor.snapshot().nodesAccepted)
    }

    // -- the engine's completion estimate, and the cadence derived from it ----

    @Test
    fun `the engine's progress block supplies percent, eta and a total`() {
        val markers = StdoutMarkers()
        val (_, monitor) = monitorFor(ProgressMonitor.Kind.SEARCH, null, markers)

        assertNull(monitor.snapshot().percent, "no estimate before the engine publishes one")
        assertNull(monitor.snapshot().etaSec)

        PROGRESS_BLOCK.forEach { markers.offer(it, 1.0) }

        val snapshot = monitor.snapshot()
        assertEquals(50.3, snapshot.percent)
        assertEquals(65L, snapshot.etaSec, "01:05 left")
        assertEquals(76L, snapshot.total, "47 cheap plus 29 full evolutions")
        assertEquals("TREE_SEARCH", markers.engineStage)
        assertTrue("50% done" in snapshot.message, snapshot.message)
        assertTrue("~1m5s left" in snapshot.message, snapshot.message)
    }

    @Test
    fun `a revised estimate never makes the snapshot go backwards`() {
        val markers = StdoutMarkers()
        val (_, monitor) = monitorFor(ProgressMonitor.Kind.SEARCH, null, markers)

        markers.offer("Progress    : 50.3 %", 1.0)
        assertEquals(50.3, monitor.snapshot().percent)

        // The engine revises its totals as the tree grows, so its percentage can drop.
        markers.offer("Progress    : 22.0 %", 2.0)
        assertEquals(50.3, monitor.snapshot().percent, "a snapshot must not report work being undone")

        markers.offer("Progress    : 88.0 %", 3.0)
        assertEquals(88.0, monitor.snapshot().percent)
    }

    @Test
    fun `a total revised below the work already done is not reported as progress overrun`() {
        val markers = StdoutMarkers()
        val (_, monitor) = monitorFor(ProgressMonitor.Kind.SEARCH, null, markers)
        markers.offer(FULL_D1, 0.1)
        repeat(40) { markers.offer(FRONT, 1.0) }
        markers.offer("Cheap evos  : 12 done, 0 left, 12 total", 1.0)

        val snapshot = monitor.snapshot()
        assertEquals(40L, snapshot.progress)
        assertEquals(40L, snapshot.total, "clamped up to the work already counted")
    }

    @Test
    fun `the poll interval tracks the work left and stays inside its bounds`() {
        val markers = StdoutMarkers()
        val (_, monitor) = monitorFor(ProgressMonitor.Kind.SEARCH, null, markers)

        // No estimate yet: the run's own age stands in, so a fresh job is polled at the floor.
        assertEquals(ProgressMonitor.MIN_POLL_SEC, monitor.snapshot().pollIntervalSec)

        markers.offer("Time left   : 00:00:04", 1.0)
        assertEquals(ProgressMonitor.MIN_POLL_SEC, monitor.snapshot().pollIntervalSec, "4s left -> floor")

        markers.offer("Time left   : 00:00:40", 1.0)
        assertEquals(10L, monitor.snapshot().pollIntervalSec, "40s left -> a quarter of it")

        markers.offer("Time left   : 00:40:00", 1.0)
        assertEquals(
            ProgressMonitor.MAX_POLL_SEC,
            monitor.snapshot().pollIntervalSec,
            "a 40-minute estimate is still capped, so an early finish is noticed",
        )
    }

    @Test
    fun `a decimal comma in the engine's output is read, not mistaken for a thousands separator`() {
        // Production pins en-US, but a JVM inheriting a comma locale must degrade gracefully.
        val markers = StdoutMarkers()
        markers.offer("Progress    : 8,6 %", 1.0)
        assertEquals(8.6, markers.enginePercent)
    }

    @Test
    fun `the per-expansion eval lines are not mistaken for whole-run totals`() {
        val markers = StdoutMarkers()
        // From the "Last completed expansion" block: these count one expansion, not the run.
        markers.offer("Cheap eval  : 47 / 47 done, 0 left", 1.0)
        markers.offer("Full eval   : 3 / 3 done, 0 left", 1.0)
        assertNull(markers.engineEvolutionsTotal)
    }
}
