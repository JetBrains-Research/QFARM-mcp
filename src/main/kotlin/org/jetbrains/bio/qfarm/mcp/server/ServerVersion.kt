package org.jetbrains.bio.qfarm.mcp.server

import java.util.Properties
import org.jetbrains.bio.qfarm.mcp.runner.EnginePin

/**
 * The version this server reports, in MCP `serverInfo.version` and `/v1/healthz`: `<server>-<engine>`,
 * e.g. `0.1.0-0.1.23`, the same as the dist package's name. The server half is `build.gradle.kts`'s
 * `version`, which the build writes into the jar at [RESOURCE]; the engine half is [EnginePin.version].
 */
object ServerVersion {
    const val RESOURCE = "/org/jetbrains/bio/qfarm/mcp/version.properties"

    /** This server's own version, from `build.gradle.kts`. */
    val server: String by lazy {
        val stream = ServerVersion::class.java.getResourceAsStream(RESOURCE)
            ?: error("$RESOURCE is missing from the classpath; the build writes it there")
        val version = Properties().apply { stream.use { load(it) } }.getProperty("server.version")?.trim()
        require(!version.isNullOrEmpty() && !version.contains('$')) { "$RESOURCE has no server.version" }
        version
    }

    /** `<server>-<engine>`. */
    val combined: String by lazy { "$server-${EnginePin.version}" }
}
