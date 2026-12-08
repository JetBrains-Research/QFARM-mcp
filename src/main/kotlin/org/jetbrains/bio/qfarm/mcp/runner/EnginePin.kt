package org.jetbrains.bio.qfarm.mcp.runner

import java.nio.file.Path
import java.util.Properties
import org.jetbrains.bio.qfarm.mcp.store.Storage

/**
 * The QFARM engine this server is built and tested against: the repository's `engine.properties`,
 * which the build packages into the jar at [RESOURCE]. It is the only source of the engine version
 * the server reports, so the report is the same whether the server runs from the jar, a development
 * image or the dist package.
 */
object EnginePin {
    const val RESOURCE = "/org/jetbrains/bio/qfarm/mcp/engine.properties"

    private val properties: Properties by lazy {
        val stream = EnginePin::class.java.getResourceAsStream(RESOURCE)
            ?: error("$RESOURCE is missing from the classpath; the build packages engine.properties there")
        Properties().apply { stream.use { load(it) } }
    }

    private fun pin(key: String): String =
        properties.getProperty(key)?.trim()?.takeIf { it.isNotEmpty() } ?: error("engine.properties has no $key")

    /** `QFARM_VERSION`, e.g. `0.1.23`. */
    val version: String by lazy { pin("QFARM_VERSION") }

    /** `QFARM_SHA256`: what actually identifies the pinned build. */
    val sha256: String by lazy { pin("QFARM_SHA256") }

    /**
     * Whether [jar] is the pinned build. A jar that is not would make [version] a claim about a
     * different engine, e.g. after the pin is bumped without re-running scripts/fetch-engine.sh.
     */
    fun matches(jar: Path): Boolean = Storage.sha256(jar).equals(sha256, ignoreCase = true)
}
