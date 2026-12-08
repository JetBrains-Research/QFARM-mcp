package org.jetbrains.bio.qfarm.mcp.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** The error catalogue; README "Errors" documents it. */
enum class ErrorCode(val http: Int) {
    INVALID_CSV(400),
    PAYLOAD_TOO_LARGE(413),
    NO_NUMERIC_COLUMNS(422),
    RHS_NOT_FOUND(422),
    RHS_NOT_NUMERIC(422),
    RANGE_SPEC_INVALID(422),
    UPLOAD_NOT_FOUND(404),
    UPLOAD_EXPIRED(410),
    SEARCH_NOT_FOUND(404),
    SEARCH_EXPIRED(410),
    VALIDATION_NOT_FOUND(404),
    VALIDATION_EXPIRED(410),
    NO_COMMON_COLUMNS(422),
    JAR_EXECUTION_ERROR(500),
    JOB_TIMEOUT(504),
    JOB_FAILED(500),
    JOB_CANCELLED(499),
    JOB_NOT_FOUND(404),
    INVALID_ARGUMENT(400),
    FORBIDDEN(403),
    INTERNAL(500),
}

@Serializable
data class ErrorBody(val code: String, val message: String, val details: JsonObject? = null)

@Serializable
data class ErrorEnvelope(val error: ErrorBody)

/**
 * Every failure that is meaningful to a caller is raised as a [QfarmException] so that the REST
 * layer and the MCP tool layer can render the same structured error.
 */
class QfarmException(
    val code: ErrorCode,
    override val message: String,
    val details: JsonObject? = null,
    cause: Throwable? = null,
) : RuntimeException(message, cause) {
    fun toEnvelope() = ErrorEnvelope(ErrorBody(code.name, message, details))
}

fun fail(code: ErrorCode, message: String, details: JsonObject? = null): Nothing =
    throw QfarmException(code, message, details)
