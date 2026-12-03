package org.jetbrains.bio.qfarm.mcp

import java.nio.file.Files
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.jetbrains.bio.qfarm.mcp.runner.LogParser
import org.jetbrains.bio.qfarm.mcp.runner.StdoutMarkers

/**
 * The fixtures below are verbatim engine output (0.1.17 unless a test says 0.1.23), including its ANSI
 * colouring and Unicode box characters — the parsers exist to read exactly this, so anything
 * paraphrased would test nothing.
 */
class LogParserTest {

    private fun tmp(name: String, content: String) =
        Files.createTempDirectory("qfarm-log").resolve(name).apply { writeText(content) }

    private val logJsonl = """
        {"type":"metadata","rhs":{"rhs":"y","low":2.2179909,"high":3.751148},"hyperparameters":{"popSizeCheap":50,"maxGenCheap":30,"popSizeFull":100,"maxGenFull":60,"probabilityMutation":0.75,"stdMutation":0.02,"maxDepth":2,"maxChildren":1,"maxFirstChildren":4,"minSupport":1,"maxSupport":1000000,"maxWidth":0.8,"alphaThreshold":0.05,"rocComparison":"CHILD_PLUS_PARENT","randomAucBaselineColumns":1000,"spearmanThreshold":0.2,"dataPath":"/tmp/initial.csv","excludedColumns":[],"runName":"test_run","rightAttribute":"y","lowRight":90.0,"upRight":100.0},"timestamp":"2026-08-10T12:16:08.002579Z"}
        {"type":"rule","rule":["x0"],"addition":"x0","depth":1,"deltaArea":0.0,"totalArea":0.0,"deLong":null,"label":"x0","frontUrl":"file:/x","createdAt":"2026-08-10T12:16:08.359393Z"}
        {"type":"rule","rule":["x0","x1"],"addition":"x1","depth":2,"deltaArea":0.0555,"totalArea":0.0555,"deLong":{"auc1":0.9063,"auc2":0.9627,"variance1":9.4e-05,"variance2":3.8e-05,"covariance":5.0e-05,"zScore":10.01,"pTwoSided":1.38e-23,"pOneSided":6.9e-24},"label":"x0/x1","frontUrl":"file:/y","createdAt":"2026-08-10T12:16:08.551299Z"}
        {"type":"rule","rule":["x1"],"addition":"x1","depth":1,"deltaArea":0.0,"totalArea":0.0,"deLong":null,"label":"x1","frontUrl":"file:/z","createdAt":"2026-08-10T12:16:08.578151Z"}
        {"type":"summary","runName":"test_run","totalRuntimeSeconds":1.023133292,"finishedAt":"2026-08-10T12:16:08.807923Z"}
    """.trimIndent()

    private val rulesTable = """
        nID,pnID,rule,p_value,auc,area,plots
        1,,"START",,,,"START"
        2,1,"x0 -> y ∈ [2.2180, 3.7511]",0.003996003996003996,0.9063348765432099,0.0,"x0:|..|"
        3,2,"x0 ∧ x1 -> y ∈ [2.2180, 3.7511]",6.907587086708912E-24,0.9626851851851852,0.055555549148513905,"x0 AND x1"
        4,1,"x1 -> y ∈ [2.2180, 3.7511]",0.003996003996003996,0.839795524691358,0.0,"x1:|..|"
    """.trimIndent()

    @Test
    fun `parses metadata, rules and summary out of log_jsonl`() {
        val log = LogParser.parseLog(tmp("log.jsonl", logJsonl))

        assertEquals("y", log.rhsColumn)
        assertEquals(3, log.rules.size)
        assertEquals(listOf("x0", "x1"), log.rules[1].attributes)
        assertEquals(2, log.rules[1].depth)
        assertEquals(6.9e-24, log.rules[1].delongPOneSided)
        assertNull(log.rules[0].delongPOneSided)
        assertEquals(1.023133292, log.totalRuntimeSeconds)
        assertEquals(60, log.hyperInt("maxGenFull"))
        assertEquals(0.05, log.hyperDouble("alphaThreshold"))
        assertTrue(log.metadataRaw!!.startsWith("{\"type\":\"metadata\""))
    }

    @Test
    fun `rule table depth is derived from the antecedent conjunction`() {
        val rows = LogParser.parseRuleTable(tmp("final_rules_table.csv", rulesTable))

        assertEquals(4, rows.size)
        assertEquals(0, rows[0].depth)
        assertEquals(1, rows[1].depth)
        assertEquals(2, rows[2].depth, "x0 ∧ x1 is an antecedent of length two")
        assertEquals(0.9626851851851852, rows[2].auc)
        assertEquals(2, rows[2].parentId)
    }

    @Test
    fun `tree statistics combine the log, the table and the console transcript`() {
        val log = LogParser.parseLog(tmp("log.jsonl", logJsonl))
        val table = LogParser.parseRuleTable(tmp("final_rules_table.csv", rulesTable))
        val markers = StdoutMarkers().apply {
            offer(" [🏁 Pareto front (all) has 15 solutions] ", 1.0)
            offer(" [🏁 Pareto front (all) has 25 solutions] ", 2.0)
            offer(" 🛑 FILTERED OUT x2  |  AUC=0.60  |  raw p=0.19  |  Bonferroni p=0.78 ", 3.0)
        }

        val stats = LogParser.buildTreeStats(log, table, representativeRules = 7, markers = markers, alphaThreshold = 0.05)

        assertEquals(3, stats.nodesAccepted)
        assertEquals(1, stats.nodesRejected)
        assertEquals(4, stats.nodesTotal, "every candidate evaluated: accepted plus pruned")
        assertEquals(2, stats.maxDepthReached)
        assertEquals(mapOf("1" to 2, "2" to 1), stats.nodesPerDepth)
        assertEquals(1.5, stats.avgBranchingFactor, "three children across two distinct parents")
        assertEquals(15.0, stats.paretoFrontSize.min)
        assertEquals(25.0, stats.paretoFrontSize.max)
        assertEquals(20.0, stats.paretoFrontSize.mean)
        assertEquals(1, stats.delongTests.performed)
        assertEquals(1, stats.delongTests.passed)
        assertEquals(3, stats.rulesTotal)
        assertEquals(7, stats.representativeRules)
        assertNull(stats.auc.root, "the START node is the empty rule and carries no AUC")
        assertEquals(0.9626851851851852, stats.auc.bestNode)
        assertEquals(2, stats.auc.perDepthMean.size)
    }

    @Test
    fun `validation summary survives ANSI colouring and spacing in the plots column`() {
        val summary = "dataset: validation.csv    |    prev run: test_run    |    RHS: y ∈ [90%, 100%]\n" +
            "-------------------------------------------------------------------\n" +
            "ID    Pn    ROC p       AUC       area      dist        status              plots\n" +
            "-------------------------------------------------------------------\n" +
            "[32m1     -                                     -           OK                  START[0m\n" +
            "[32m2     1     2.00e-03    0.9033    0.0000    0.0006      OK                  x0:|▁▁▂▃|[0m\n" +
            "[31m3     2     4.50e-01    0.5100    0.0000    0.0168      ROC_FAIL            x0 AND x1[0m\n" +
            "[31m4     1     1.00e-02    0.8205    0.0000    0.9000      DIST_FAIL           x1:|▇█|[0m\n"

        val rows = LogParser.parseValidationSummary(tmp("validation_summary.txt", summary))
        assertEquals(4, rows.size)
        assertTrue(rows[0].isRoot)
        assertEquals(listOf("OK", "OK", "ROC_FAIL", "DIST_FAIL"), rows.map { it.status })
        assertEquals(0.9033, rows[1].auc)
        assertEquals(2.00e-03, rows[1].rocPValue)
        assertEquals(0.0006, rows[1].distance)

        val stats = LogParser.buildValidationStats(rows, skippedMissingColumn = 2)
        assertEquals(1, stats.failureReasons["ROC_FAIL"])
        assertEquals(1, stats.failureReasons["DIST_FAIL"])
        assertEquals(0, stats.failureReasons["MISSING"])
        assertEquals(2, stats.failureReasons["SKIPPED_MISSING_COLUMN"])
        // One OK out of three evaluated rules plus two skipped.
        assertEquals(1.0 / 5.0, stats.passRate)
        assertEquals(2.00e-03, stats.rocPvalue.min)
    }

    @Test
    fun `validation summary in the 0_1_23 tree layout`() {
        // Verbatim, under the server's en-US locale. The failing node's dist is wrapped in its own
        // colour codes, and it is followed by a "PREVIOUS RUN FRONT" decoration row with no status.
        val summary = "dataset: d2.csv    |    prev run: test_run    |    RHS: y ∈ [82%, 100%], i.e. [23.1760, 49.7376]\n" +
            "------------------------------------------------------------------------------------------------------------------------------------------\n" +
            "Tree        ROC p           AUC       dist            status                  plots\n" +
            "------------------------------------------------------------------------------------------------------------------------------------------\n" +
            "\u001b[32mSTART                                 -               OK                      START\u001b[0m\n" +
            "\u001b[32m└──         1.98e-02        0.6255    0.0008          OK                      X3:|     ▁▁▁▁▂▂▂▂▂▂▃▃▃▄█|\u001b[0m\n" +
            "\u001b[32m    ├──     1.32e-08        0.6653    0.0130          OK                      X3:|    ▁▂▂▃▃▃▃▃▃▃▄▄▄▄▅█|  AND  X1:|    ▂▂▃▄▆▇██████▇▆▅▃|\u001b[0m\n" +
            "\u001b[31m    └──     3.78e-03        0.6438    \u001b[41m\u001b[37m\u001b[1m0.0546      \u001b[0m\u001b[31m    DIST_FAIL               X3:|    ▁▁▂▂▃▃▃▃▃▄▄▄▄▄▅█|  AND  X0:|  ▁▃▆████████▇▇▆▅▅▄▃|\u001b[0m\n" +
            "     └── PREVIOUS RUN FRONT:                                                  X3:|    ▁▂▂▂▂▂▃▃▃▃▃▄▄▄▄█|  AND  X0:|  ▁▃▅▇████▇▇▇▇██▇▆▄▂|\n"

        val rows = LogParser.parseValidationSummary(tmp("validation_summary.txt", summary))
        assertEquals(4, rows.size, "START plus three nodes; the decoration row is not a node")
        assertTrue(rows[0].isRoot)
        assertEquals(listOf("OK", "OK", "OK", "DIST_FAIL"), rows.map { it.status })
        // The ids the engine writes to final_rules_table.csv for this run: 1, 2<-1, 3<-2, 4<-2.
        assertEquals(listOf(1, 2, 3, 4), rows.map { it.nodeId })
        assertEquals(listOf(null, 1, 2, 2), rows.map { it.parentId })
        assertEquals(1.32e-08, rows[2].rocPValue)
        assertEquals(0.6653, rows[2].auc)
        assertEquals(0.0130, rows[2].distance)
        assertNull(rows[2].area, "0.1.23 dropped the area column")
        assertEquals(0.0546, rows[3].distance)

        val stats = LogParser.buildValidationStats(rows, skippedMissingColumn = 0)
        assertEquals(1, stats.failureReasons["DIST_FAIL"])
        assertEquals(2.0 / 3.0, stats.passRate)
    }

    @Test
    fun `tree layout parentage follows the rails across branches`() {
        // 0.1.23 output with the decimal commas of a de-DE run turned back into the en-US points.
        val summary = "Tree        ROC p           AUC       dist            status                  plots\n" +
            "\u001b[32mSTART                                 -               OK                      START\u001b[0m\n" +
            "\u001b[32m├──         3.96e-02        0.6261    0.0030          OK                      X3:|    ▁▁▁▂▂▂▂▂▃▃▃▃▄▄▅█|\u001b[0m\n" +
            "\u001b[32m│   └──     7.03e-08        0.6670    0.0098          OK                      X3:|    ▂▂▃▄▄▄▄▅▅▅▅▅▆▆▇█|  AND  X1:|    ▁▂▃▄▆▇▇▇▇▇██▇▆▅▃|\u001b[0m\n" +
            "\u001b[32m└──         1.98e-02        0.6535    0.1379          OK                      X1:|    ▂▃▃▃▃▄▅▅▄▄▄▅▅█▇▄|\u001b[0m\n" +
            "\u001b[32m    └──     3.33e-05        0.7007    0.1611          OK                      X1:|    ▂▃▃▄▄▅▅▅▅▅▅▆▆█▆▄|  AND  X0:|   ▁▂▄▄▄▅▆▇▇██▆▃▂▁▁▁|\u001b[0m\n"

        val rows = LogParser.parseValidationSummary(tmp("validation_summary.txt", summary))
        assertEquals(listOf(1, 2, 3, 4, 5), rows.map { it.nodeId })
        assertEquals(listOf(null, 1, 2, 1, 4), rows.map { it.parentId })
        assertEquals(0.1611, rows[4].distance)
    }

    @Test
    fun `console markers track phases, work units and the resolved target`() {
        val m = StdoutMarkers()
        m.offer("RANGE: 1.7811026 to 3.751148", 0.1)
        m.offer("Positive labels: 240 / 1200", 0.2)
        m.offer("[35m⚡ CHEAP RANGE SEARCH : SEARCHING FOR THE BEST RANGE OF [x0] ... [0m", 1.0)
        m.offer("[35m [🏁 Pareto front (all) has 54 solutions] [0m", 2.0)
        m.offer("[35m🏆 FULL SEARCH : SEARCHING FOR THE BEST RANGE OF [x0, x1] ... [0m", 5.0)
        m.offer("[35m [🏁 Pareto front (all) has 258 solutions] [0m", 8.0)
        m.offer("[32m Filtered 2/4 [0m", 9.0)
        m.offer("TOTAL RUNTIME: 12.5 s", 12.4)

        assertEquals(1.7811026, m.targetLow)
        assertEquals(3.751148, m.targetHigh)
        assertEquals(240, m.positiveLabels)
        assertEquals(1200, m.totalLabels)
        assertEquals(2, m.rangeSearchesCompleted)
        assertEquals(1, m.cheapInvocations)
        assertEquals(1, m.fullInvocations)
        assertEquals(2, m.maxDepthSeen)
        assertEquals(2, m.acceptedNodes)
        assertEquals(4, m.candidatesEvaluated)
        assertEquals(12.5, m.jarRuntimeSec)
        assertEquals(4.0, m.cheapPhaseSec(), "cheap starts at 1.0s, full starts at 5.0s")
        assertEquals(7.4, m.fullPhaseSec()!!, 1e-9)
    }

    @Test
    fun `the first exception message is extracted from a stack trace`() {
        val stderr = """
            Exception in thread "main" java.lang.IllegalArgumentException: No numeric columns left after filtering.
            	at org.jetbrains.bio.qfarm.util.DatasetLoaderKt.loadNumericDataset(DatasetLoader.kt:134)
            	at org.jetbrains.bio.qfarm.MainKt.main(Main.kt:11)
        """.trimIndent()
        assertEquals(
            "No numeric columns left after filtering.",
            org.jetbrains.bio.qfarm.mcp.runner.QfarmRunner.firstExceptionMessage(stderr),
        )
    }

    @Test
    fun `a wrapper exception without a message keeps digging into the cause chain`() {
        // ExceptionInInitializerError carries no message of its own; reporting just its class name
        // would tell an operator nothing about the missing jdk.random module.
        val stderr = """
            Exception in thread "main" java.lang.ExceptionInInitializerError
            	at org.jetbrains.bio.qfarm.InitEnvironmentKt.<clinit>(InitEnvironment.kt:22)
            	at org.jetbrains.bio.qfarm.MainKt.main(Main.kt:11)
            Caused by: java.lang.IllegalArgumentException: No implementation of the random number generator algorithm "L64X256MixRandom" is available
            	at java.base/java.util.random.RandomGeneratorFactory.findProvider(Unknown Source)
            	at io.jenetics.util.RandomRegistry.<clinit>(RandomRegistry.java:174)
        """.trimIndent()
        assertEquals(
            "No implementation of the random number generator algorithm \"L64X256MixRandom\" is available",
            org.jetbrains.bio.qfarm.mcp.runner.QfarmRunner.firstExceptionMessage(stderr),
        )
    }

    @Test
    fun `an empty stderr still yields a usable diagnostic`() {
        assertTrue(org.jetbrains.bio.qfarm.mcp.runner.QfarmRunner.firstExceptionMessage("").isNotBlank())
    }

    private fun assertEquals(expected: Double, actual: Double, tolerance: Double) {
        assertTrue(kotlin.math.abs(expected - actual) <= tolerance, "expected $expected, got $actual")
    }
}
