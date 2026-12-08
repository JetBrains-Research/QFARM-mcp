package org.jetbrains.bio.qfarm.mcp

import io.ktor.server.application.Application
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.engine.sslConnector
import io.ktor.server.netty.Netty
import io.ktor.server.routing.routing
import io.modelcontextprotocol.kotlin.sdk.server.mcpStreamableHttp
import java.security.KeyStore
import kotlin.io.path.exists
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import org.jetbrains.bio.qfarm.mcp.jobs.JobManager
import org.jetbrains.bio.qfarm.mcp.model.Config
import org.jetbrains.bio.qfarm.mcp.retention.Reaper
import org.jetbrains.bio.qfarm.mcp.runner.EnginePin
import org.jetbrains.bio.qfarm.mcp.runner.QfarmRunner
import org.jetbrains.bio.qfarm.mcp.server.QfarmMcpServer
import org.jetbrains.bio.qfarm.mcp.server.qfarmRestRoutes
import org.jetbrains.bio.qfarm.mcp.store.MetadataDb
import org.jetbrains.bio.qfarm.mcp.store.Storage
import org.jetbrains.bio.qfarm.mcp.tools.ToolContext

private val log = LoggerFactory.getLogger("org.jetbrains.bio.qfarm.mcp.Main")

/**
 * Entry point: the HTTP server by default, which also runs the retention sweep on a timer. `--reap-once`
 * runs a single sweep and exits instead, for an external scheduler or a test.
 */
fun main(args: Array<String>) {
    val config = Config.fromEnv()
    when {
        args.contains("--reap-once") -> reapOnce(config)
        else -> runServer(config)
    }
}

/** One retention sweep, then exit. Safe while the server runs: SQLite arbitrates the shared file. */
private fun reapOnce(config: Config) {
    MetadataDb(config.metadataDbPath).use { db ->
        db.migrate()
        val report = Reaper(config, db, Storage(config.storageDir)).sweep()
        log.info(
            "Single sweep removed {} uploads, {} searches, {} validations, {} job rows",
            report.uploads, report.searches, report.validations, report.jobs,
        )
    }
}

private fun runServer(config: Config) {
    if (!config.qfarmJarPath.exists()) {
        log.error(
            "QFARM engine jar not found at {}. Set QFARM_JAR_PATH to the qfarm.jar location.",
            config.qfarmJarPath,
        )
        kotlin.system.exitProcess(2)
    }

    val db = MetadataDb(config.metadataDbPath)
    db.migrate()
    val orphans = db.failOrphanedJobs()
    if (orphans > 0) log.warn("Marked {} job(s) left running by a previous process as failed", orphans)

    val storage = Storage(config.storageDir)
    val runner = QfarmRunner(config)
    val jobs = JobManager(config, db, storage)
    val ctx = ToolContext(config, db, storage, runner, jobs)
    val mcp = QfarmMcpServer(ctx)

    // The retention sweep runs in-process; there is no separate reaper service.
    val reaper = Reaper(config, db, storage)
    val reaperThread = Thread {
        runBlocking { reaper.runForever() }
    }.apply { isDaemon = true; name = "retention-reaper" }

    log.info(
        "Starting qfarm-mcp on {}:{} — MCP at {}, REST at /v1, storage {}, engine {}",
        config.bindHost, config.port, config.mcpPath, config.storageDir, config.qfarmJarPath,
    )

    // Prove the engine runs in this environment before a user's first upload discovers it cannot.
    // Off the startup path so a slow check never delays the listener; the result lands in /v1/healthz.
    Thread {
        val result = runBlocking { runner.preflight(config.storageDir.resolve("jobs")) }
        ctx.enginePreflight = result
        if (result.matchesPin == false) {
            log.warn(
                "{} is not the QFARM {} build pinned in engine.properties (sha256 {}); the engine " +
                    "version reported by /v1/healthz does not describe it. Run scripts/fetch-engine.sh.",
                config.qfarmJarPath, EnginePin.version, EnginePin.sha256,
            )
        }
        if (result.ok) {
            log.info("QFARM engine {} preflight passed", EnginePin.version)
        } else {
            log.error(
                "QFARM ENGINE PREFLIGHT FAILED — searches will not run: {}. " +
                    "Check that {} exists and that the JVM includes the jdk.random module " +
                    "(the Temurin -jre images do not; use a JDK image).",
                result.error, config.qfarmJarPath,
            )
        }
    }.apply { isDaemon = true; name = "engine-preflight" }.start()

    val server = embeddedServer(
        Netty,
        configure = {
            if (config.tlsCert != null && config.tlsKey != null) {
                log.info("TLS enabled from TLS_CERT/TLS_KEY")
                sslConnector(
                    keyStore = loadKeyStore(config),
                    keyAlias = TLS_ALIAS,
                    keyStorePassword = { TLS_PASSWORD.toCharArray() },
                    privateKeyPassword = { TLS_PASSWORD.toCharArray() },
                ) {
                    host = config.bindHost
                    port = config.port
                }
            } else {
                connector {
                    host = config.bindHost
                    port = config.port
                }
            }
        },
        module = { qfarmModule(config, ctx, mcp) },
    )

    Runtime.getRuntime().addShutdownHook(
        Thread {
            log.info("Shutting down")
            runCatching { jobs.close() }
            runCatching { db.close() }
        },
    )

    reaperThread.start()
    server.start(wait = true)
}

private fun Application.qfarmModule(config: Config, ctx: ToolContext, mcp: QfarmMcpServer) {
    // Installs ContentNegotiation(McpJson) + SSE and mounts the Streamable HTTP transport. Origin and
    // Host validation stay on (DNS-rebinding protection); authentication is deferred for this phase.
    mcpStreamableHttp(
        path = config.mcpPath,
        enableDnsRebindingProtection = !config.allowAnyOrigin,
        allowedHosts = if (config.allowAnyOrigin) null else config.allowedOrigins,
        allowedOrigins = if (config.allowAnyOrigin) null else config.allowedOrigins,
    ) {
        // One Server instance serves every session; it keeps its own session registry.
        mcp.server
    }

    routing {
        qfarmRestRoutes(ctx)
    }
}

private const val TLS_ALIAS = "qfarm"
private const val TLS_PASSWORD = "qfarm-mcp"

/**
 * Builds an in-memory keystore from the configured PEM certificate and PKCS#8 private key, so TLS can
 * be switched on with plain files and no keytool step.
 */
private fun loadKeyStore(config: Config): KeyStore {
    val certPath = requireNotNull(config.tlsCert)
    val keyPath = requireNotNull(config.tlsKey)

    val certFactory = java.security.cert.CertificateFactory.getInstance("X.509")
    val certs = java.nio.file.Files.newInputStream(certPath).use {
        certFactory.generateCertificates(it).toTypedArray()
    }

    val keyPem = java.nio.file.Files.readString(keyPath)
        .replace(Regex("-----(BEGIN|END) (RSA )?PRIVATE KEY-----"), "")
        .replace(Regex("\\s"), "")
    val keySpec = java.security.spec.PKCS8EncodedKeySpec(java.util.Base64.getDecoder().decode(keyPem))
    val privateKey = java.security.KeyFactory.getInstance("RSA").generatePrivate(keySpec)

    return KeyStore.getInstance("JKS").apply {
        load(null, TLS_PASSWORD.toCharArray())
        setKeyEntry(TLS_ALIAS, privateKey, TLS_PASSWORD.toCharArray(), certs)
    }
}
