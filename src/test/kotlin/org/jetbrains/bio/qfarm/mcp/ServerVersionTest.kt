package org.jetbrains.bio.qfarm.mcp

import kotlin.io.path.Path
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import org.jetbrains.bio.qfarm.mcp.runner.EnginePin
import org.jetbrains.bio.qfarm.mcp.server.ServerVersion

/** The reported version is `<server>-<engine>`, built from build.gradle.kts and engine.properties. */
class ServerVersionTest {

    /** Read the way scripts/build-bundle.sh reads it, so the server and the package name agree. */
    private val gradleVersion = Regex("""(?m)^version = "(.*)"$""")
        .find(Path("build.gradle.kts").readText())!!.groupValues[1]

    @Test
    fun `the server half is the build's version`() {
        assertEquals(gradleVersion, ServerVersion.server)
    }

    @Test
    fun `the combined version is server then engine, like the dist package`() {
        assertEquals("$gradleVersion-${EnginePin.version}", ServerVersion.combined)
    }
}
