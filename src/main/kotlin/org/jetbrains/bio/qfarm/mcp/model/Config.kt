package org.jetbrains.bio.qfarm.mcp.model

import java.nio.file.Path
import kotlin.io.path.Path

/**
 * Server configuration, read once from the environment (README "Configuration").
 */
data class Config(
    val qfarmJarPath: Path,
    val javaBin: String,
    val javaOpts: List<String>,
    val storageDir: Path,
    /** The SQLite metadata file; defaults to `metadata.db` under [storageDir]. */
    val metadataDbPath: Path,
    val retentionDays: Long,
    val reaperIntervalSec: Long,
    val maxUploadBytes: Long,
    val maxConcurrentJobs: Int,
    val jobTimeoutSec: Long,
    val jobCpus: Int?,
    val jobMemory: String?,
    val bindHost: String,
    val port: Int,
    val mcpPath: String,
    val allowedOrigins: List<String>,
    val publicBaseUrl: String?,
    val tlsCert: Path?,
    val tlsKey: Path?,
) {
    /** `true` when `ALLOWED_ORIGINS` is `*`, i.e. any Origin is accepted. */
    val allowAnyOrigin: Boolean get() = allowedOrigins.any { it == "*" }

    companion object {
        fun fromEnv(env: Map<String, String> = System.getenv()): Config {
            fun str(key: String, default: String) = env[key]?.takeIf { it.isNotBlank() } ?: default
            fun strOrNull(key: String) = env[key]?.takeIf { it.isNotBlank() }
            fun long(key: String, default: Long) = strOrNull(key)?.toLongOrNull() ?: default
            fun int(key: String, default: Int) = strOrNull(key)?.toIntOrNull() ?: default

            val storageDir = Path(str("STORAGE_DIR", "/data"))
            return Config(
                qfarmJarPath = Path(str("QFARM_JAR_PATH", "/opt/qfarm/qfarm.jar")),
                javaBin = str("JAVA_BIN", "java"),
                // Locale is pinned so the JAR's text reports use '.' as the decimal separator;
                // its own JSON output is locale-independent, but final_rules_summary.txt is not.
                javaOpts = str("JAVA_OPTS", "-XX:MaxRAMPercentage=75 -XX:ActiveProcessorCount=2")
                    .split(" ").filter { it.isNotBlank() } +
                    listOf("-Duser.language=en", "-Duser.country=US", "-Dfile.encoding=UTF-8"),
                storageDir = storageDir,
                metadataDbPath = strOrNull("METADATA_DB_PATH")?.let { Path(it) } ?: storageDir.resolve("metadata.db"),
                retentionDays = long("RETENTION_DAYS", 30),
                reaperIntervalSec = long("REAPER_INTERVAL_SEC", 86_400),
                maxUploadBytes = long("MAX_UPLOAD_MB", 256) * 1024 * 1024,
                maxConcurrentJobs = int("MAX_CONCURRENT_JOBS", 2),
                jobTimeoutSec = long("JOB_TIMEOUT_SEC", 3600),
                // Turned into explicit -XX:ActiveProcessorCount / -Xmx flags on the engine JVM, so the
                // per-job ceiling holds even when the container itself is given more headroom.
                jobCpus = strOrNull("JOB_CPUS")?.toDoubleOrNull()?.toInt()?.coerceAtLeast(1),
                jobMemory = strOrNull("JOB_MEMORY"),
                bindHost = str("BIND_HOST", "0.0.0.0"),
                port = int("PORT", 8080),
                mcpPath = str("MCP_PATH", "/mcp"),
                allowedOrigins = str("ALLOWED_ORIGINS", "*").split(",").map { it.trim() }.filter { it.isNotEmpty() },
                publicBaseUrl = strOrNull("PUBLIC_BASE_URL")?.trimEnd('/'),
                tlsCert = strOrNull("TLS_CERT")?.let { Path(it) },
                tlsKey = strOrNull("TLS_KEY")?.let { Path(it) },
            )
        }
    }
}
