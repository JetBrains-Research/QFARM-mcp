package org.jetbrains.bio.qfarm.mcp

import java.nio.file.Files
import java.util.Properties
import kotlin.io.path.Path
import kotlin.io.path.exists
import kotlin.io.path.reader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.jetbrains.bio.qfarm.mcp.runner.EnginePin

/** The engine version the server reports is the repository's engine.properties, packaged by the build. */
class EnginePinTest {

    /** Gradle runs tests from the project directory, where the pin lives. */
    private val repositoryPin = Properties().apply { Path("engine.properties").reader().use { load(it) } }

    @Test
    fun `the packaged pin is the repository's engine properties`() {
        assertEquals(repositoryPin.getProperty("QFARM_VERSION"), EnginePin.version)
        assertEquals(repositoryPin.getProperty("QFARM_SHA256"), EnginePin.sha256)
    }

    @Test
    fun `a jar other than the pinned build does not match`() {
        val other = Files.createTempFile("not-qfarm", ".jar")
        try {
            Files.writeString(other, "not the engine")
            assertFalse(EnginePin.matches(other))
        } finally {
            Files.deleteIfExists(other)
        }
    }

    @Test
    fun `the installed engine jar matches the pin`() {
        val jar = Path("engine/qfarm.jar")
        assumeTrue(jar.exists(), "no engine jar: run scripts/fetch-engine.sh")
        assertTrue(EnginePin.matches(jar))
    }
}
