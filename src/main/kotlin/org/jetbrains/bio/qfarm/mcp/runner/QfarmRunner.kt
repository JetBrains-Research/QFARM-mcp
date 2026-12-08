package org.jetbrains.bio.qfarm.mcp.runner

import java.io.BufferedWriter
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import org.jetbrains.bio.qfarm.mcp.model.Config
import org.jetbrains.bio.qfarm.mcp.model.RangeSpec

/** Everything the runner learned by watching one engine invocation. */
data class RunOutcome(
    val exitCode: Int,
    val timedOut: Boolean,
    val runDir: Path?,
    val stdoutPath: Path,
    val stderrPath: Path,
    val wallTimeSec: Double,
    val peakMemoryMb: Double?,
    val markers: StdoutMarkers,
    val command: List<String>,
) {
    val succeeded: Boolean get() = exitCode == 0 && !timedOut

    /** The tail of stderr, for passing the engine's own diagnosis back to the caller. */
    fun stderrTail(maxChars: Int = 4000): String =
        if (stderrPath.exists()) stderrPath.readText().takeLast(maxChars).trim() else ""
}

/**
 * Runs `qfarm.jar` as an isolated subprocess.
 *
 * The engine has no `--out` flag: it always writes to `<cwd>/results/<safe-run-name>_<timestamp>/`.
 * Each job therefore gets its own working directory, and the runner discovers the directory the
 * engine actually created rather than assuming its name.
 */
class QfarmRunner(private val config: Config) {

    private val log = LoggerFactory.getLogger(QfarmRunner::class.java)

    fun searchCommand(csv: Path, args: List<String>): List<String> =
        baseCommand() + listOf("search", "--data", csv.toAbsolutePath().toString()) + args

    fun validateCommand(csv: Path, rules: Path, args: List<String>): List<String> =
        baseCommand() + listOf(
            "validate",
            "--data", csv.toAbsolutePath().toString(),
            "--rules", rules.toAbsolutePath().toString(),
        ) + args

    /**
     * `check --data <csv>`, optionally with the target column and range the caller is about to search.
     *
     * The RHS is optional: without it the engine only inspects the dataset, with it the target column
     * and the requested range are checked too.
     */
    fun checkCommand(csv: Path, rhs: String? = null, range: RangeSpec? = null): List<String> =
        baseCommand() + buildList {
            add("check")
            add("--data"); add(csv.toAbsolutePath().toString())
            rhs?.let { add("--rhs"); add(it) }
            range?.let { add(it.flag); add(it.value) }
        }

    /**
     * `java <opts> -jar qfarm.jar`, with the per-job ceilings applied last.
     *
     * `JOB_CPUS` / `JOB_MEMORY` override whatever `JAVA_OPTS` said about the same resource, and the
     * superseded flag is dropped rather than repeated — a command line carrying two conflicting
     * `-XX:ActiveProcessorCount` values is legal but tells an operator reading it the wrong story.
     */
    private fun baseCommand(): List<String> = buildList {
        add(config.javaBin)

        val cpuFlag = config.jobCpus?.let { "-XX:ActiveProcessorCount=$it" }
        val heapFlag = config.jobMemory?.let { "-Xmx${it.uppercase().removeSuffix("B")}" }
        config.javaOpts.forEach { opt ->
            val superseded = (cpuFlag != null && opt.startsWith("-XX:ActiveProcessorCount")) ||
                (heapFlag != null && (opt.startsWith("-Xmx") || opt.startsWith("-XX:MaxRAMPercentage")))
            if (!superseded) add(opt)
        }
        cpuFlag?.let { add(it) }
        heapFlag?.let { add(it) }

        add("-jar")
        add(config.qfarmJarPath.toAbsolutePath().toString())
    }

    /**
     * Runs [command] with [jobDir] as its working directory.
     *
     * stdout and stderr are drained by dedicated coroutines — never by letting the pipes fill — and
     * mirrored to `stdout.log` / `stderr.log` inside [jobDir]. Each stdout line is also offered to
     * [StdoutMarkers], which timestamps the phase transitions the engine prints but does not time.
     */
    suspend fun run(
        jobDir: Path,
        command: List<String>,
        timeoutSec: Long = config.jobTimeoutSec,
        markers: StdoutMarkers = StdoutMarkers(),
    ): RunOutcome = coroutineScope {
        jobDir.createDirectories()
        val stdoutPath = jobDir.resolve("stdout.log")
        val stderrPath = jobDir.resolve("stderr.log")
        val startedAt = System.nanoTime()

        log.info("Starting engine: {}", command.joinToString(" "))

        val process = ProcessBuilder(command)
            .directory(jobDir.toFile())
            .redirectErrorStream(false)
            .start()

        val pumps = listOf(
            launch(Dispatchers.IO) {
                pump(process.inputStream, stdoutPath) { line -> markers.offer(line, elapsedSec(startedAt)) }
            },
            launch(Dispatchers.IO) { pump(process.errorStream, stderrPath) { } },
        )
        val sampler = launch(Dispatchers.IO) { sampleMemory(process) }

        var timedOut = false
        try {
            val deadline = startedAt + timeoutSec * 1_000_000_000L
            while (process.isAlive) {
                if (System.nanoTime() > deadline) {
                    timedOut = true
                    log.warn("Engine exceeded {}s; terminating pid {}", timeoutSec, process.pid())
                    terminate(process)
                    break
                }
                delay(POLL_MS)
            }
        } catch (e: CancellationException) {
            // Cooperative cancel (tasks/cancel, cancel_job, or shutdown): kill the child before
            // unwinding, otherwise an orphaned JVM keeps burning the job's CPU budget.
            withContext(NonCancellable) { terminate(process) }
            pumps.forEach { it.cancel() }
            sampler.cancel()
            throw e
        }

        val exitCode = runInterruptible(Dispatchers.IO) {
            process.waitFor(TERMINATE_GRACE_SEC, TimeUnit.SECONDS)
            if (process.isAlive) process.destroyForcibly().waitFor()
            process.exitValue()
        }
        pumps.forEach { it.join() }
        sampler.cancel()

        val wall = elapsedSec(startedAt)
        val runDir = discoverRunDir(jobDir)
        log.info(
            "Engine finished: exit={} timedOut={} wall={}s runDir={}",
            exitCode, timedOut, "%.3f".format(wall), runDir?.name,
        )

        RunOutcome(
            exitCode = exitCode,
            timedOut = timedOut,
            runDir = runDir,
            stdoutPath = stdoutPath,
            stderrPath = stderrPath,
            wallTimeSec = wall,
            peakMemoryMb = peakRssMb.takeIf { it > 0 },
            markers = markers,
            command = command,
        )
    }

    /**
     * Asks the engine itself whether [csv] — and, when supplied, [rhs] and [range] — is usable.
     *
     * This is `qfarm.jar check`, the sub-command 0.1.17 added. It
     * parses and inspects the dataset and stops: no evolution, no random-AUC baseline, no output
     * directory. Everything the server used to infer from a deliberately failed search now comes
     * from the engine's own verdict, in the engine's own words.
     */
    suspend fun checkDataset(
        jobDir: Path,
        csv: Path,
        rhs: String? = null,
        range: RangeSpec? = null,
        timeoutSec: Long = CHECK_TIMEOUT_SEC,
    ): DatasetCheck {
        val outcome = run(jobDir, checkCommand(csv, rhs, range), timeoutSec)
        if (outcome.timedOut) {
            return DatasetCheck.failed("The dataset check did not finish within ${timeoutSec}s.")
        }
        val stdout = if (outcome.stdoutPath.exists()) outcome.stdoutPath.readText() else ""
        // No verdict on stdout means the engine died before reaching its own check; its stack trace
        // is then the only diagnosis there is.
        return DatasetCheck.parse(stdout) ?: DatasetCheck.failed(firstExceptionMessage(outcome.stderrTail()))
    }

    /**
     * Boot-time check that the engine can actually run in this environment.
     *
     * Checking a three-row dataset drives the whole start-up path — CLI parsing, dataset loading and
     * the static initialisation of the GA library — so an environment problem is reported once at
     * start-up instead of surfacing as a confusing failure on a user's first upload. This is not
     * hypothetical: on a JRE image without the `jdk.random` module every search dies here.
     *
     * It also checks the jar against the pinned checksum, so the engine version the server reports
     * (from [EnginePin]) is known to describe the engine it actually runs.
     */
    suspend fun preflight(scratchRoot: Path): PreflightResult {
        val matchesPin = runCatching { EnginePin.matches(config.qfarmJarPath) }.getOrNull()
        val dir = scratchRoot.resolve("preflight")
        return try {
            dir.createDirectories()
            val csv = dir.resolve("preflight.csv")
            Files.writeString(csv, "x,y\n1,2\n3,4\n5,7\n")
            val check = checkDataset(dir.resolve("run"), csv, timeoutSec = 120)
            if (check.loadable) {
                PreflightResult(true, null, matchesPin)
            } else {
                PreflightResult(false, check.errorText, matchesPin)
            }
        } catch (e: Exception) {
            PreflightResult(false, e.message ?: e::class.simpleName, matchesPin)
        } finally {
            runCatching { dir.toFile().deleteRecursively() }
        }
    }

    // -- internals ----------------------------------------------------------

    @Volatile private var peakRssMb: Double = 0.0

    private fun elapsedSec(startNanos: Long) = (System.nanoTime() - startNanos) / 1e9

    private fun pump(stream: java.io.InputStream, target: Path, onLine: (String) -> Unit) {
        try {
            Files.newBufferedWriter(target).use { writer: BufferedWriter ->
                stream.bufferedReader().forEachLine { line ->
                    writer.write(line)
                    writer.newLine()
                    onLine(line)
                }
                writer.flush()
            }
        } catch (e: IOException) {
            log.debug("Output pump ended: {}", e.message)
        }
    }

    /**
     * Tracks the engine JVM's peak resident set. `/proc/<pid>/status` already reports a high-water
     * mark (`VmHWM`) inside the container; the `ps` path is a sampling fallback for development on
     * macOS, where no such counter is exposed.
     */
    private suspend fun CoroutineScope.sampleMemory(process: Process) {
        peakRssMb = 0.0
        val pid = process.pid()
        val statusFile = Path.of("/proc/$pid/status")
        while (isActive && process.isAlive) {
            val kb = if (statusFile.exists()) readVmHwmKb(statusFile) else readPsRssKb(pid)
            if (kb != null) {
                val mb = kb / 1024.0
                if (mb > peakRssMb) peakRssMb = mb
            }
            delay(MEMORY_SAMPLE_MS)
        }
    }

    private fun readVmHwmKb(statusFile: Path): Long? = try {
        statusFile.readText().lineSequence()
            .firstOrNull { it.startsWith("VmHWM:") }
            ?.filter { it.isDigit() }
            ?.toLongOrNull()
    } catch (_: IOException) {
        null
    }

    private fun readPsRssKb(pid: Long): Long? = try {
        val p = ProcessBuilder("ps", "-o", "rss=", "-p", pid.toString())
            .redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText().trim()
        p.waitFor(2, TimeUnit.SECONDS)
        out.toLongOrNull()
    } catch (_: Exception) {
        null
    }

    private fun terminate(process: Process) {
        if (!process.isAlive) return
        process.destroy()
        if (!process.waitFor(TERMINATE_GRACE_SEC, TimeUnit.SECONDS)) {
            process.destroyForcibly()
        }
    }

    /**
     * Finds the `results/<name>_<timestamp>/` directory the engine just created. A fresh job
     * directory holds exactly one; the newest wins if a retry ever leaves more than one behind.
     */
    private fun discoverRunDir(jobDir: Path): Path? {
        val resultsRoot = jobDir.resolve("results")
        if (!resultsRoot.isDirectory()) return null
        return resultsRoot.listDirectoryEntries()
            .filter { it.isDirectory() }
            .maxByOrNull { it.getLastModifiedTime().toMillis() }
    }

    companion object {
        private const val POLL_MS = 200L
        private const val MEMORY_SAMPLE_MS = 500L
        private const val TERMINATE_GRACE_SEC = 10L

        /**
         * Ceiling for `check`. It is a parse-and-inspect pass rather than a search, but it still reads
         * the whole file and sorts every numeric column, so the largest accepted upload gets room.
         */
        const val CHECK_TIMEOUT_SEC = 600L

        /**
         * The human-readable part of a Java stack trace: the thrown exception plus every `Caused by`
         * beneath it, with the frames dropped.
         *
         * The chain matters — a wrapper like `ExceptionInInitializerError` carries no message of its
         * own, and the sentence that actually explains the failure is two levels down.
         */
        fun firstExceptionMessage(stderr: String): String {
            if (stderr.isBlank()) return "The QFARM engine failed without writing a diagnostic."

            val parts = stderr.lineSequence()
                .map { it.trimEnd() }
                .filter { it.startsWith("Exception in thread") || it.startsWith("Caused by:") }
                .map { line ->
                    line.removePrefix("Caused by:")
                        .substringAfter("Exception in thread \"main\" ")
                        .trim()
                }
                .map { it.substringAfter(": ", it).trim() }
                .filter { it.isNotBlank() }
                .distinct()
                .toList()

            if (parts.isEmpty()) {
                return stderr.lineSequence().firstOrNull { it.isNotBlank() }?.trim() ?: stderr.trim()
            }
            // Drop bare class names once a real message follows them.
            val meaningful = parts.filterNot { it.matches(CLASS_NAME_ONLY) }
            return (meaningful.ifEmpty { parts }).joinToString(": ")
        }

        private val CLASS_NAME_ONLY = Regex("""^(?:[a-z][\w.]*\.)?[A-Z]\w*(?:Exception|Error)$""")
    }
}

/**
 * Whether the QFARM engine is usable in this environment, and why not if it is not. [matchesPin]
 * says whether the jar is the build pinned in engine.properties; null if it could not be read.
 */
data class PreflightResult(val ok: Boolean, val error: String?, val matchesPin: Boolean? = null)

/**
 * Live state scraped from the engine's console output.
 *
 * This is the server's only real-time window into a run. qfarm (through 0.1.23) still buffers its `log.jsonl`
 * rule records and writes them all at completion — the `createdAt` field records when a node was
 * created, not when it reached the file — so tailing that file for progress yields
 * nothing until the run is over. stdout, by contrast, is written continuously and names every unit of
 * work: each NSGA-II range search, each pruned candidate, each accepted level.
 *
 * The engine prints no per-line timings, so each line is stamped with the elapsed time at the moment
 * it arrives; that is what turns `cheap_phase_sec` / `full_phase_sec` into real numbers.
 *
 * 0.1.17 added a repeated `QFARM PROGRESS` block that does carry a completion estimate (unchanged in
 * 0.1.23):
 *
 * ```
 * Stage       : TREE_SEARCH
 * Progress    : 50.3 %
 * Time left   : 00:00:01
 * Est. total  : 00:00:02
 *
 * Cheap evos  : 47 done, 0 left, 47 total
 * Full evos   : 3 done, 26 left, 29 total
 * ```
 *
 * The engine revises those totals as the tree grows, so they are an estimate rather than a
 * commitment — but they are the engine's own, and they are what lets a caller be told how long to
 * wait instead of being left to guess.
 */
class StdoutMarkers {
    private val ansi = Regex("\\[[0-9;]*[A-Za-z]")
    private val paretoRe = Regex("""Pareto front \(all\) has (\d+) solutions""")
    private val totalRuntimeRe = Regex("""(?:TOTAL|VALIDATION) RUNTIME:\s*([0-9.]+)\s*s""")
    private val rangeOfRe = Regex("""SEARCHING FOR THE BEST RANGE OF \[([^\]]*)]""")
    private val filteredRe = Regex("""\bFiltered (\d+)/(\d+)\b""")
    private val targetRangeRe = Regex("""^RANGE:\s*([-\d.eE+]+)\s+to\s+([-\d.eE+]+)""")
    private val positiveLabelsRe = Regex("""^Positive labels:\s*(\d+)\s*/\s*(\d+)""")

    // -- the QFARM PROGRESS block -------------------------------------------
    // The decimal separator in the engine's formatted output is locale-dependent. Production pins
    // en-US (see Config.javaOpts), but accepting ',' too costs one character and means a
    // mis-configured JVM degrades to "no estimate" rather than to a wrong one.
    private val stageRe = Regex("""^Stage\s*:\s*(\S+)""")
    private val percentRe = Regex("""^Progress\s*:\s*(\d+(?:[.,]\d+)?)\s*%""")
    private val timeLeftRe = Regex("""^Time left\s*:\s*(\d+):(\d{2}):(\d{2})""")
    private val estTotalRe = Regex("""^Est\. total\s*:\s*(\d+):(\d{2}):(\d{2})""")
    // `Cheap evos` / `Full evos`, not the `Cheap eval` / `Full eval` lines of the "Last completed
    // expansion" block, which count one expansion rather than the whole run.
    private val evosRe = Regex("""^(Cheap|Full) evos\s*:\s*(\d+) done,\s*(\d+) left,\s*(\d+) total""")

    var cheapPhaseStart: Double? = null; private set
    var cheapPhaseEnd: Double? = null; private set
    var fullPhaseStart: Double? = null; private set
    var lastLineAt: Double = 0.0; private set
    var cheapInvocations: Int = 0; private set
    var fullInvocations: Int = 0; private set
    var filteredOut: Int = 0; private set
    var reEvaluated: Int = 0; private set
    var jarRuntimeSec: Double? = null; private set

    /** Candidates that survived the significance filter, summed over the `Filtered k/n` lines. */
    var acceptedNodes: Int = 0; private set

    /** Candidates that reached that filter at all, summed over the same lines. */
    var candidatesEvaluated: Int = 0; private set

    /** Deepest antecedent the engine has begun optimising, from the bracketed attribute list. */
    var maxDepthSeen: Int = 0; private set

    /** The absolute target range the engine resolved, echoed on stdout as `RANGE: lo to hi`. */
    var targetLow: Double? = null; private set
    var targetHigh: Double? = null; private set
    var positiveLabels: Int? = null; private set
    var totalLabels: Int? = null; private set

    val paretoFrontSizes: MutableList<Int> = mutableListOf()

    /** Completed NSGA-II evolutions: the unit of work that advances steadily during a search. */
    val rangeSearchesCompleted: Int get() = synchronized(this) { paretoFrontSizes.size }

    // -- the engine's own completion estimate --------------------------------

    /** The engine's current stage, e.g. `RANDOM_AUC`, `TREE_SEARCH`, `RULE_VALIDATION`, `FINISHED`. */
    var engineStage: String? = null; private set

    /** The engine's own percentage complete, 0..100. */
    var enginePercent: Double? = null; private set

    /** The engine's own estimate of the seconds remaining. */
    var engineTimeLeftSec: Long? = null; private set

    /** The engine's own estimate of the run's total duration in seconds. */
    var engineEstTotalSec: Long? = null; private set

    private var cheapEvosTotal: Int? = null
    private var fullEvosTotal: Int? = null

    /**
     * The engine's estimate of how many NSGA-II evolutions the whole run needs — the denominator for
     * [rangeSearchesCompleted], which counts the same unit. Null until the first progress block.
     *
     * Revised as the tree grows, so it can move in either direction; callers that need a monotonic
     * number should use [rangeSearchesCompleted] on its own.
     */
    val engineEvolutionsTotal: Long?
        get() = synchronized(this) {
            if (cheapEvosTotal == null && fullEvosTotal == null) {
                null
            } else {
                ((cheapEvosTotal ?: 0) + (fullEvosTotal ?: 0)).toLong()
            }
        }

    @Synchronized
    fun offer(rawLine: String, elapsedSec: Double) {
        val line = ansi.replace(rawLine, "").trim()
        if (line.isEmpty()) return
        lastLineAt = elapsedSec

        when {
            line.contains("CHEAP RANGE SEARCH") -> {
                if (cheapPhaseStart == null) cheapPhaseStart = elapsedSec
                cheapPhaseEnd = elapsedSec
                cheapInvocations++
            }

            line.contains("FULL SEARCH") -> {
                if (fullPhaseStart == null) fullPhaseStart = elapsedSec
                fullInvocations++
            }

            line.contains("FILTERED OUT") -> filteredOut++
            line.contains("Re-evaluating:") -> reEvaluated++
        }

        rangeOfRe.find(line)?.let { m ->
            val depth = m.groupValues[1].split(",").count { it.isNotBlank() }
            if (depth > maxDepthSeen) maxDepthSeen = depth
        }
        filteredRe.find(line)?.let { m ->
            acceptedNodes += m.groupValues[1].toInt()
            candidatesEvaluated += m.groupValues[2].toInt()
        }
        paretoRe.find(line)?.let { paretoFrontSizes += it.groupValues[1].toInt() }
        totalRuntimeRe.find(line)?.let { jarRuntimeSec = it.groupValues[1].toDoubleOrNull() }
        targetRangeRe.find(line)?.let {
            targetLow = it.groupValues[1].toDoubleOrNull()
            targetHigh = it.groupValues[2].toDoubleOrNull()
        }
        positiveLabelsRe.find(line)?.let {
            positiveLabels = it.groupValues[1].toIntOrNull()
            totalLabels = it.groupValues[2].toIntOrNull()
        }

        stageRe.find(line)?.let { engineStage = it.groupValues[1] }
        percentRe.find(line)?.let { m ->
            m.groupValues[1].replace(',', '.').toDoubleOrNull()?.let { enginePercent = it }
        }
        timeLeftRe.find(line)?.let { engineTimeLeftSec = secondsOf(it) }
        estTotalRe.find(line)?.let { engineEstTotalSec = secondsOf(it) }
        evosRe.find(line)?.let { m ->
            val total = m.groupValues[4].toIntOrNull()
            if (m.groupValues[1] == "Cheap") cheapEvosTotal = total else fullEvosTotal = total
        }
    }

    private fun secondsOf(m: MatchResult): Long? {
        val h = m.groupValues[1].toLongOrNull() ?: return null
        val min = m.groupValues[2].toLongOrNull() ?: return null
        val s = m.groupValues[3].toLongOrNull() ?: return null
        return h * 3600 + min * 60 + s
    }

    /** Seconds spent in the cheap screening phase, or null when the engine never entered it. */
    @Synchronized
    fun cheapPhaseSec(): Double? {
        val start = cheapPhaseStart ?: return null
        val end = fullPhaseStart ?: cheapPhaseEnd ?: return null
        return (end - start).coerceAtLeast(0.0)
    }

    /** Seconds from the first full-search invocation to the last line the engine printed. */
    @Synchronized
    fun fullPhaseSec(): Double? {
        val start = fullPhaseStart ?: return null
        return (lastLineAt - start).coerceAtLeast(0.0)
    }

    @Synchronized
    fun nsga2Invocations(): Int = cheapInvocations + fullInvocations
}
