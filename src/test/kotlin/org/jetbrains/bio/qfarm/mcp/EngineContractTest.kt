package org.jetbrains.bio.qfarm.mcp

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.absolutePathString
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.jetbrains.bio.qfarm.mcp.model.Config
import org.jetbrains.bio.qfarm.mcp.model.SearchParams
import org.jetbrains.bio.qfarm.mcp.model.ValidateParams
import org.jetbrains.bio.qfarm.mcp.model.parseRangeSpec
import org.jetbrains.bio.qfarm.mcp.runner.CheckStatus
import org.jetbrains.bio.qfarm.mcp.runner.LogParser
import org.jetbrains.bio.qfarm.mcp.runner.QfarmRunner
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Pins the server to the behaviour of the engine jar it ships with, by running that jar.
 *
 * Everything else in the suite reads fixtures captured from one engine version; this is the test that
 * notices when a new version moves a flag or reformats a report. It runs whenever an engine jar is
 * present — `QFARM_JAR_PATH`, else `engine/qfarm.jar` as installed by `scripts/fetch-engine.sh` — and
 * is skipped otherwise, so a plain checkout still builds. In CI the jar is always delivered.
 */
class EngineContractTest {

    private val jar: Path? = (System.getenv("QFARM_JAR_PATH")?.let { Path(it) } ?: Path("engine/qfarm.jar"))
        .takeIf { it.exists() }

    private fun runner(): QfarmRunner {
        assumeTrue(jar != null, "no engine jar: set QFARM_JAR_PATH or run scripts/fetch-engine.sh")
        val javaBin = Path(System.getProperty("java.home"), "bin", "java").absolutePathString()
        return QfarmRunner(
            Config.fromEnv(
                mapOf(
                    "QFARM_JAR_PATH" to jar!!.absolutePathString(),
                    "JAVA_BIN" to javaBin,
                    "JAVA_OPTS" to "-Xmx1g",
                    "JOB_TIMEOUT_SEC" to "300",
                ),
            ),
        )
    }

    private fun help(runner: QfarmRunner, sub: String): String = runBlocking {
        val dir = Files.createTempDirectory("qfarm-help")
        // `<sub> --help` through the same command builder the jobs use, so the JVM flags match too.
        val command = runner.checkCommand(dir.resolve("unused.csv")).takeWhile { it != "check" } + listOf(sub, "--help")
        val outcome = runner.run(dir, command, timeoutSec = 120)
        outcome.stdoutPath.readText() + outcome.stderrPath.readText()
    }

    /** y depends on x0 and x1, so a short search reliably finds a small tree. */
    private fun dataset(seed: Int, rows: Int = 600): Path {
        val rnd = Random(seed)
        val csv = Files.createTempDirectory("qfarm-data").resolve("data.csv")
        Files.writeString(
            csv,
            buildString {
                appendLine("x0,x1,x2,x3,y")
                repeat(rows) {
                    val x = DoubleArray(4) { rnd.nextDouble() }
                    val y = 10 * x[0] + 5 * x[1] * x[1] + rnd.nextDouble()
                    appendLine((x.toList() + y).joinToString(","))
                }
            },
        )
        return csv
    }

    @Test
    fun `every flag the server forwards exists in the engine CLI`() {
        val runner = runner()
        val search = help(runner, "search")
        SearchParams.ALL.forEach { assertTrue("${it.cliFlag}=" in search, "search --help lacks ${it.cliFlag}") }
        val validate = help(runner, "validate")
        ValidateParams.TUNABLES.forEach { assertTrue("${it.cliFlag}=" in validate, "validate --help lacks ${it.cliFlag}") }
        assertTrue("--rules=" in validate, "validate --help lacks --rules")
    }

    @Test
    fun `check verdicts parse`() = runBlocking {
        val runner = runner()
        val csv = dataset(seed = 1, rows = 50)
        val range = parseRangeSpec(buildJsonObject { put("rhs_range_percentile", "80,100") })
        val check = runner.checkDataset(Files.createTempDirectory("qfarm-check"), csv, "y", range)
        assertTrue(check.status != CheckStatus.ERROR, "unexpected ERROR: ${check.errorText}")
        assertEquals(listOf("x0", "x1", "x2", "x3", "y"), check.numericColumns)
        assertEquals(50, check.totalLabels)
    }

    @Test
    fun `a search with the server's defaults runs, and its validation report parses node for node`() = runBlocking {
        val runner = runner()

        // The server's own defaults for every tunable, as SearchTool forwards them, with the expensive
        // ones cut down so the run takes seconds. A default the engine has stopped accepting fails here.
        val fast = mapOf(
            "evo_cheap_gen" to "20", "evo_full_pop" to "100", "evo_full_gen" to "30",
            "rand_auc_cols" to "50", "max_first_children" to "2", "max_children" to "1",
        )
        val args = buildList {
            add("--rhs"); add("y")
            add("--rhs-range-percentile"); add("80,100")
            SearchParams.TUNABLES.forEach { spec ->
                (fast[spec.name] ?: spec.default?.jsonPrimitive?.content)?.let { add(spec.cliFlag); add(it) }
            }
        }

        val search = runner.run(Files.createTempDirectory("qfarm-search"), runner.searchCommand(dataset(seed = 2), args))
        assertTrue(search.succeeded, "search failed: ${search.stderrTail()}")
        val runDir = search.runDir!!
        val log = LogParser.parseLog(runDir.resolve("log.jsonl"))
        assertEquals("y", log.rhsColumn)
        assertTrue(log.rules.isNotEmpty(), "expected at least one accepted rule")
        assertTrue(search.markers.rangeSearchesCompleted > 0, "stdout markers no longer recognised")
        assertTrue(search.markers.enginePercent != null, "QFARM PROGRESS block no longer recognised")

        val validate = runner.run(
            Files.createTempDirectory("qfarm-validate"),
            runner.validateCommand(dataset(seed = 3), runDir.resolve("log.jsonl"), emptyList()),
        )
        assertTrue(validate.succeeded, "validate failed: ${validate.stderrTail()}")
        val vDir = validate.runDir!!
        val table = LogParser.parseRuleTable(vDir.resolve("final_rules_table.csv"))
        val summary = LogParser.parseValidationSummary(vDir.resolve("validation_summary.txt"))

        assertEquals(table.map { it.nodeId }, summary.map { it.nodeId }, "validation_summary.txt rows vs table")
        assertEquals(table.map { it.parentId }, summary.map { it.parentId }, "parentage rebuilt from the tree")
        assertTrue(summary.first().isRoot)
        assertTrue(summary.drop(1).all { it.auc != null && it.rocPValue != null }, "numeric columns not parsed")
    }
}
