package org.jetbrains.bio.qfarm.mcp

import java.nio.file.Files
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.jetbrains.bio.qfarm.mcp.model.ErrorCode
import org.jetbrains.bio.qfarm.mcp.model.QfarmException
import org.jetbrains.bio.qfarm.mcp.runner.LogParser
import org.jetbrains.bio.qfarm.mcp.tools.ValidateTool

/**
 * The column-intersection semantics of validate: a rule is validated only when every attribute it uses,
 * and the target, exist as numeric columns in the validation dataset too.
 */
class ColumnIntersectionTest {

    private fun logOf(vararg rules: List<String>): org.jetbrains.bio.qfarm.mcp.runner.QfarmLog {
        val metadata = """{"type":"metadata","rhs":{"rhs":"y","low":1.0,"high":2.0},""" +
            """"hyperparameters":{},"timestamp":"2026-08-10T12:00:00Z"}"""
        val lines = rules.joinToString("\n") { attrs ->
            """{"type":"rule","rule":[${attrs.joinToString(",") { "\"$it\"" }}],"depth":${attrs.size},""" +
                """"deltaArea":0.0,"totalArea":0.0,"deLong":null,"label":"x","createdAt":"2026-08-10T12:00:01Z"}"""
        }
        val file = Files.createTempDirectory("qfarm-log").resolve("log.jsonl")
        file.writeText("$metadata\n$lines\n")
        return LogParser.parseLog(file)
    }

    @Test
    fun `keeps rules whose every attribute is shared and skips the rest`() {
        val log = logOf(listOf("x0"), listOf("x0", "x1"), listOf("x0", "x3"), listOf("x3"))
        val result = ValidateTool.intersect(
            log,
            initialNumeric = listOf("x0", "x1", "x3", "y"),
            validationNumeric = listOf("x0", "x1", "z0", "y"),
        )

        assertContentEquals(listOf("x0", "x1", "y"), result.common)
        assertContentEquals(listOf("x3"), result.initialOnly)
        assertContentEquals(listOf("z0"), result.validationOnly)
        assertEquals(2, result.keptRules.size)
        assertContentEquals(listOf(listOf("x0"), listOf("x0", "x1")), result.keptRules.map { it.attributes })
        assertContentEquals(listOf("x0 ∧ x3", "x3"), result.skippedRules)
    }

    @Test
    fun `keeping whole-antecedent matches also keeps every ancestor`() {
        // The engine reconstructs the tree from prefixes, so a kept rule must not lose its parent.
        val log = logOf(listOf("x0"), listOf("x0", "x1"), listOf("x0", "x1", "x2"))
        val kept = ValidateTool.intersect(
            log,
            initialNumeric = listOf("x0", "x1", "x2", "y"),
            validationNumeric = listOf("x0", "x1", "x2", "y"),
        ).keptRules.map { it.attributes }

        assertTrue(kept.containsAll(listOf(listOf("x0"), listOf("x0", "x1"), listOf("x0", "x1", "x2"))))
    }

    @Test
    fun `a missing target column makes the whole validation impossible`() {
        val log = logOf(listOf("x0"))
        val e = assertFailsWith<QfarmException> {
            ValidateTool.intersect(log, listOf("x0", "y"), validationNumeric = listOf("x0", "z0"))
        }
        assertEquals(ErrorCode.NO_COMMON_COLUMNS, e.code)
        assertTrue("'y'" in e.message, e.message)
    }

    @Test
    fun `no shared columns at all is rejected`() {
        val log = logOf(listOf("x0"))
        val e = assertFailsWith<QfarmException> {
            ValidateTool.intersect(log, listOf("x0", "y"), validationNumeric = listOf("y"))
        }
        assertEquals(ErrorCode.NO_COMMON_COLUMNS, e.code)
    }

    @Test
    fun `every rule being out of scope is rejected rather than run empty`() {
        val log = logOf(listOf("x3"), listOf("x3", "x4"))
        val e = assertFailsWith<QfarmException> {
            ValidateTool.intersect(log, listOf("x0", "x3", "x4", "y"), validationNumeric = listOf("x0", "y"))
        }
        assertEquals(ErrorCode.NO_COMMON_COLUMNS, e.code)
        assertTrue("No rule from search survives" in e.message, e.message)
    }
}
