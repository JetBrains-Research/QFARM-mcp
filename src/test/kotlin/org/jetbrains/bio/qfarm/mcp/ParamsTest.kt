package org.jetbrains.bio.qfarm.mcp

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.jetbrains.bio.qfarm.mcp.model.ErrorCode
import org.jetbrains.bio.qfarm.mcp.model.QfarmException
import org.jetbrains.bio.qfarm.mcp.model.SearchParams
import org.jetbrains.bio.qfarm.mcp.model.checkStopCriterion
import org.jetbrains.bio.qfarm.mcp.model.parseRangeSpec
import org.jetbrains.bio.qfarm.mcp.model.readParam

class ParamsTest {

    private fun args(build: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): JsonObject =
        buildJsonObject(build)

    private fun rangeError(build: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): QfarmException =
        assertFailsWith<QfarmException> { parseRangeSpec(args(build)) }

    // -- the oneOf rule the SDK's typed ToolSchema cannot express ------------

    @Test
    fun `exactly one of the two range spellings is required`() {
        assertEquals(
            ErrorCode.RANGE_SPEC_INVALID,
            rangeError { put("rhs_range", "1,2"); put("rhs_range_percentile", "90,100") }.code,
        )
        assertEquals(ErrorCode.RANGE_SPEC_INVALID, rangeError { }.code)
    }

    @Test
    fun `percentile bounds must be whole numbers because the engine parses them as ints`() {
        // qfarm 0.1.17 silently truncates these — "90.9,100" resolves to the same cut-off as
        // "90,100" — so the server refuses them instead of answering a different question.
        val e = rangeError { put("rhs_range_percentile", "90.0,100.0") }
        assertEquals(ErrorCode.RANGE_SPEC_INVALID, e.code)
        assertTrue("whole numbers" in e.message, e.message)

        assertEquals(ErrorCode.RANGE_SPEC_INVALID, rangeError { put("rhs_range_percentile", "200,300") }.code)
        assertEquals(ErrorCode.RANGE_SPEC_INVALID, rangeError { put("rhs_range_percentile", "100,90") }.code)
    }

    @Test
    fun `percentile ranges accept both separators and bracket decoration`() {
        assertEquals("90,100", parseRangeSpec(args { put("rhs_range_percentile", "90,100") }).value)
        assertEquals("90,100", parseRangeSpec(args { put("rhs_range_percentile", "90..100") }).value)
        assertEquals("90,100", parseRangeSpec(args { put("rhs_range_percentile", "[90,100]") }).value)
        assertTrue(parseRangeSpec(args { put("rhs_range_percentile", "0,100") }).isPercentile)
    }

    @Test
    fun `absolute bounds reach the engine exactly as the caller wrote them`() {
        val spec = parseRangeSpec(args { put("rhs_range", "4.00,MAX") })
        assertEquals("--rhs-range", spec.flag)
        assertEquals("4.00,MAX", spec.value, "no re-rendering of the caller's number")
        assertEquals(4.00, spec.lowerBound)
        assertNull(spec.upperBound, "MAX is unbounded")

        assertEquals("MIN,6.0", parseRangeSpec(args { put("rhs_range", "MIN..6.0") }).value)
        assertEquals("1e9,2e9", parseRangeSpec(args { put("rhs_range", "1e9,2e9") }).value)
    }

    @Test
    fun `an inverted or unparseable absolute range is rejected`() {
        assertEquals(ErrorCode.RANGE_SPEC_INVALID, rangeError { put("rhs_range", "6,4") }.code)
        assertEquals(ErrorCode.RANGE_SPEC_INVALID, rangeError { put("rhs_range", "abc,4") }.code)
        assertEquals(ErrorCode.RANGE_SPEC_INVALID, rangeError { put("rhs_range", "4") }.code)
    }

    // -- tunables -------------------------------------------------------------

    @Test
    fun `an omitted parameter is not passed to the engine at all`() {
        val spec = SearchParams.TUNABLES.single { it.name == "max_depth" }
        assertNull(readParam(args { }, spec), "so the engine applies its own default")
        assertEquals("5", readParam(args { put("max_depth", 5) }, spec))
    }

    @Test
    fun `numbers are rendered without a locale`() {
        val prob = SearchParams.TUNABLES.single { it.name == "prob_mutation" }
        assertEquals("0.75", readParam(args { put("prob_mutation", 0.75) }, prob))
        // A whole number is passed as an integer so the CLI's float parser is never handed "1.0E0".
        assertEquals("1", readParam(args { put("prob_mutation", 1.0) }, prob))
    }

    @Test
    fun `bounds and enums are validated before the engine is launched`() {
        val prob = SearchParams.TUNABLES.single { it.name == "prob_mutation" }
        assertEquals(
            ErrorCode.INVALID_ARGUMENT,
            assertFailsWith<QfarmException> { readParam(args { put("prob_mutation", 1.5) }, prob) }.code,
        )

        val roc = SearchParams.TUNABLES.single { it.name == "roc_comp" }
        assertEquals("cp", readParam(args { put("roc_comp", "cp") }, roc))
        assertEquals(
            ErrorCode.INVALID_ARGUMENT,
            assertFailsWith<QfarmException> { readParam(args { put("roc_comp", "zzz") }, roc) }.code,
        )

        val depth = SearchParams.TUNABLES.single { it.name == "max_depth" }
        assertEquals(
            ErrorCode.INVALID_ARGUMENT,
            assertFailsWith<QfarmException> { readParam(args { put("max_depth", 2.5) }, depth) }.code,
        )
    }

    @Test
    fun `the catalogue covers every flag of the engine's search sub-command`() {
        // From `java -jar qfarm-0.1.23.jar search --help`, minus --data (which the upload supplies)
        // and --seed (left at the engine's own default).
        val engineFlags = setOf(
            "--rhs", "--rhs-range", "--rhs-range-percentile", "--name", "--excl-cols",
            "--min-support", "--max-support", "--max-depth", "--max-children", "--max-first-children",
            "--evo-cheap-pop", "--evo-cheap-gen", "--evo-full-pop", "--evo-full-gen",
            "--prob-mutation", "--std-mutation", "--alpha-threshold", "--max-width",
            "--roc-comp", "--rand-auc-cols",
            "--stop-window", "--stop-std-limit", "--stop-std-per-pop", "--stop-std-fixed",
        )
        assertEquals(engineFlags, SearchParams.ALL.map { it.cliFlag }.toSet())
    }

    @Test
    fun `evo_cheap_pop defaults to the engine's 200 and refuses populations the stop rule cannot handle`() {
        val pop = SearchParams.TUNABLES.single { it.name == "evo_cheap_pop" }
        assertEquals("200", pop.default.toString())
        assertEquals("150", readParam(args { put("evo_cheap_pop", 150) }, pop))
        assertEquals(
            ErrorCode.INVALID_ARGUMENT,
            assertFailsWith<QfarmException> { readParam(args { put("evo_cheap_pop", 100) }, pop) }.code,
        )
    }

    @Test
    fun `stop_std_fixed replaces the formula and cannot be combined with its terms`() {
        checkStopCriterion(args { put("stop_std_fixed", 0.03) })
        checkStopCriterion(args { put("stop_std_limit", 0.01); put("stop_std_per_pop", 5.0) })

        val e = assertFailsWith<QfarmException> {
            checkStopCriterion(args { put("stop_std_fixed", 0.03); put("stop_std_per_pop", 5.0) })
        }
        assertEquals(ErrorCode.INVALID_ARGUMENT, e.code)
        assertTrue("stop_std_per_pop" in e.message, e.message)
    }

    @Test
    fun `the std limits carry no server default so they never collide with stop_std_fixed`() {
        listOf("stop_std_limit", "stop_std_per_pop", "stop_std_fixed").forEach { name ->
            assertNull(SearchParams.byName(name)!!.default, name)
        }
    }
}
