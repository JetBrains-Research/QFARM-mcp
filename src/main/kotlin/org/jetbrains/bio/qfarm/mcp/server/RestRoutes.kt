package org.jetbrains.bio.qfarm.mcp.server

import io.ktor.http.ContentDisposition
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.PartData
import io.ktor.http.content.forEachPart
import io.ktor.utils.io.jvm.javaio.toInputStream
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.request.receiveMultipart
import io.ktor.server.response.header
import io.ktor.server.response.respondFile
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import java.net.URI
import kotlin.io.path.exists
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import org.jetbrains.bio.qfarm.mcp.model.DatasetProfile
import org.jetbrains.bio.qfarm.mcp.model.ErrorCode
import org.jetbrains.bio.qfarm.mcp.model.ErrorEnvelope
import org.jetbrains.bio.qfarm.mcp.model.QfarmException
import org.jetbrains.bio.qfarm.mcp.model.QfarmJson
import org.jetbrains.bio.qfarm.mcp.runner.EnginePin
import org.jetbrains.bio.qfarm.mcp.model.QfarmJsonPretty
import org.jetbrains.bio.qfarm.mcp.tools.ArtifactKind
import org.jetbrains.bio.qfarm.mcp.tools.ProfileTool
import org.jetbrains.bio.qfarm.mcp.tools.ToolContext
import org.jetbrains.bio.qfarm.mcp.tools.validUuid

private val log = LoggerFactory.getLogger("org.jetbrains.bio.qfarm.mcp.rest")

/**
 * The REST companion to the MCP endpoint: CSV upload in, artifacts out.
 *
 * File bytes deliberately do not travel over JSON-RPC — uploads stream to disk and archives stream
 * back out, so a 200 MB dataset never has to be base64-encoded into a protocol message.
 */
fun Route.qfarmRestRoutes(ctx: ToolContext) {
    val profileTool = ProfileTool(ctx)

    route("/v1") {
        get("/healthz") {
            val preflight = ctx.enginePreflight
            call.respondJson(
                HttpStatusCode.OK,
                buildJsonObject {
                    put("status", "ok")
                    put("service", "qfarm-mcp")
                    put("version", ServerVersion.combined)   // <server>-<engine>, like the dist package
                    put(
                        "engine",
                        buildJsonObject {
                            // null while the start-up check is still running.
                            put("ok", preflight?.ok)
                            put("error", preflight?.error)
                            put("jar", ctx.config.qfarmJarPath.toString())
                            // From engine.properties, packaged into the server jar.
                            put("version", EnginePin.version)
                            // Whether the jar is that pinned build (SHA-256); null while the
                            // start-up check is still running.
                            put("matches_pin", preflight?.matchesPin)
                        },
                    )
                },
            )
        }

        post("/uploads") {
            if (!call.originAllowed(ctx)) return@post call.respondError(forbiddenOrigin())

            val declaredLength = call.request.header(HttpHeaders.ContentLength)?.toLongOrNull()
            if (declaredLength != null && declaredLength > ctx.config.maxUploadBytes) {
                return@post call.respondError(
                    QfarmException(
                        ErrorCode.PAYLOAD_TOO_LARGE,
                        "Upload of $declaredLength bytes exceeds the ${ctx.config.maxUploadBytes} byte limit.",
                    ),
                )
            }

            var profile: DatasetProfile? = null
            var failure: QfarmException? = null
            try {
                call.receiveMultipart(formFieldLimit = ctx.config.maxUploadBytes).forEachPart { part ->
                    if (part is PartData.FileItem && profile == null && failure == null) {
                        val filename = part.originalFileName
                        try {
                            profile = withContext(Dispatchers.IO) {
                                part.provider().toInputStream().use { stream ->
                                    profileTool.ingest(filename, stream)
                                }
                            }
                        } catch (e: QfarmException) {
                            failure = e
                        }
                    }
                    part.release()
                }
            } catch (e: QfarmException) {
                failure = e
            }

            failure?.let { return@post call.respondError(it) }
            val result = profile ?: return@post call.respondError(
                QfarmException(
                    ErrorCode.INVALID_ARGUMENT,
                    "The request must be multipart/form-data with a file part (field name 'file').",
                ),
            )
            call.respondText(
                QfarmJsonPretty.encodeToString(DatasetProfile.serializer(), result),
                ContentType.Application.Json,
                HttpStatusCode.OK,
            )
        }

        get("/uploads/{upload_uuid}/profile.json") {
            if (!call.originAllowed(ctx)) return@get call.respondError(forbiddenOrigin())
            call.guardRest {
                val uuid = call.parameters["upload_uuid"].orEmpty().validUuid("upload_uuid")
                val profile = profileTool.read(uuid)
                call.respondText(
                    QfarmJsonPretty.encodeToString(DatasetProfile.serializer(), profile),
                    ContentType.Application.Json,
                    HttpStatusCode.OK,
                )
            }
        }

        get("/results/{search_uuid}/archive.zip") {
            if (!call.originAllowed(ctx)) return@get call.respondError(forbiddenOrigin())
            call.guardRest {
                val uuid = call.parameters["search_uuid"].orEmpty().validUuid("search_uuid")
                ctx.requireCompletedSearch(uuid)
                call.respondArchive(ctx, ArtifactKind.RESULTS, uuid)
            }
        }

        get("/validations/{validation_uuid}/archive.zip") {
            if (!call.originAllowed(ctx)) return@get call.respondError(forbiddenOrigin())
            call.guardRest {
                val uuid = call.parameters["validation_uuid"].orEmpty().validUuid("validation_uuid")
                val row = ctx.requireValidation(uuid)
                if (row.status != "completed") {
                    throw QfarmException(
                        ErrorCode.VALIDATION_NOT_FOUND,
                        "Validation '$uuid' is '${row.status}', not completed; no archive exists yet.",
                    )
                }
                call.respondArchive(ctx, ArtifactKind.VALIDATIONS, uuid)
            }
        }
    }
}

private suspend fun ApplicationCall.respondArchive(ctx: ToolContext, kind: ArtifactKind, uuid: String) {
    val path = ctx.archivePathOf(kind, uuid)
    if (!path.exists()) {
        val code = if (kind == ArtifactKind.RESULTS) ErrorCode.SEARCH_NOT_FOUND else ErrorCode.VALIDATION_NOT_FOUND
        throw QfarmException(code, "The archive for '$uuid' is no longer on disk.")
    }
    response.header(
        HttpHeaders.ContentDisposition,
        ContentDisposition.Attachment.withParameter(
            ContentDisposition.Parameters.FileName,
            "${kind.segment}-$uuid.zip",
        ).toString(),
    )
    respondFile(path.toFile())
}

private suspend inline fun ApplicationCall.guardRest(block: () -> Unit) {
    try {
        block()
    } catch (e: QfarmException) {
        respondError(e)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        log.error("Unhandled REST failure", e)
        respondError(QfarmException(ErrorCode.INTERNAL, e.message ?: "Internal error"))
    }
}

suspend fun ApplicationCall.respondError(e: QfarmException) {
    respondText(
        QfarmJsonPretty.encodeToString(ErrorEnvelope.serializer(), e.toEnvelope()),
        ContentType.Application.Json,
        HttpStatusCode.fromValue(e.code.http),
    )
}

private suspend fun ApplicationCall.respondJson(status: HttpStatusCode, body: JsonObject) {
    respondText(QfarmJson.encodeToString(JsonObject.serializer(), body), ContentType.Application.Json, status)
}

private fun forbiddenOrigin() = QfarmException(
    ErrorCode.FORBIDDEN,
    "The Origin header is not in ALLOWED_ORIGINS.",
    buildJsonObject { put("hint", "Set ALLOWED_ORIGINS to the origins that may reach this server.") },
)

/**
 * DNS-rebinding protection for the REST surface: a browser page on another origin must not be able to
 * drive this server through the user's network position. Requests without an `Origin` header (curl,
 * server-side clients) are allowed, which mirrors how the MCP SDK guards `/mcp`.
 *
 * Authentication is deliberately absent in this phase; this check is the only origin control.
 */
fun ApplicationCall.originAllowed(ctx: ToolContext): Boolean {
    if (ctx.config.allowAnyOrigin) return true
    val origin = request.header(HttpHeaders.Origin) ?: return true
    val host = runCatching { URI(origin).host }.getOrNull() ?: return false
    return ctx.config.allowedOrigins.any { allowed ->
        allowed == origin || allowed == host || runCatching { URI(allowed).host }.getOrNull() == host
    }
}
