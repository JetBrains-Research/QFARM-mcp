package org.jetbrains.bio.qfarm.mcp.server

import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.server.ServerSession
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.EmptyJsonObject
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ReadResourceResult
import io.modelcontextprotocol.kotlin.sdk.types.ResourceLink
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TaskSupport
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.TextResourceContents
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolExecution
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import org.jetbrains.bio.qfarm.mcp.jobs.ProgressMonitor
import org.jetbrains.bio.qfarm.mcp.model.ErrorBody
import org.jetbrains.bio.qfarm.mcp.model.ErrorCode
import org.jetbrains.bio.qfarm.mcp.model.ErrorEnvelope
import org.jetbrains.bio.qfarm.mcp.model.JobStatus
import org.jetbrains.bio.qfarm.mcp.model.ParamSpec
import org.jetbrains.bio.qfarm.mcp.model.QfarmException
import org.jetbrains.bio.qfarm.mcp.model.QfarmJson
import org.jetbrains.bio.qfarm.mcp.model.SearchParams
import org.jetbrains.bio.qfarm.mcp.model.ValidateParams
import org.jetbrains.bio.qfarm.mcp.store.JobRow
import org.jetbrains.bio.qfarm.mcp.tools.ArtifactKind
import org.jetbrains.bio.qfarm.mcp.tools.ProfileTool
import org.jetbrains.bio.qfarm.mcp.tools.SearchTool
import org.jetbrains.bio.qfarm.mcp.tools.SupportTools
import org.jetbrains.bio.qfarm.mcp.tools.ToolContext
import org.jetbrains.bio.qfarm.mcp.tools.requireUploadUuid
import org.jetbrains.bio.qfarm.mcp.tools.ValidateTool
import org.jetbrains.bio.qfarm.mcp.tools.toJsonObject
import org.jetbrains.bio.qfarm.mcp.runner.EnginePin

/** A tool the server exposes, with both its synchronous and its task-augmented entry points. */
class QfarmTool(
    val tool: Tool,
    val taskSupported: Boolean,
    val taskRequired: Boolean,
    val direct: suspend (CallToolRequest) -> CallToolResult,
    // Suspending: submission asks the engine to check the dataset before a job is queued.
    val submit: (suspend (CallToolRequest, Long?) -> JobRow)? = null,
)

/**
 * Routes `tools/call` for both the plain and the task-augmented paths, and rebuilds a finished task's
 * payload for `tasks/result` from the persisted artifact row.
 */
class ToolDispatcher(private val ctx: ToolContext) {
    private val registry = ConcurrentHashMap<String, QfarmTool>()

    fun register(tool: QfarmTool) {
        registry[tool.tool.name] = tool
    }

    fun find(name: String): QfarmTool? = registry[name]

    val tools: List<Tool> get() = registry.values.map { it.tool }.sortedBy { it.name }

    suspend fun invokeDirect(request: CallToolRequest): CallToolResult {
        val tool = registry[request.name] ?: return toolNotFound(request.name)
        return tool.direct(request)
    }

    suspend fun invokeAsTask(request: CallToolRequest, ttlMs: Long?): JobRow {
        val tool = registry[request.name] ?: error("Tool ${request.name} not found")
        val submit = tool.submit ?: error("Tool ${request.name} has no task entry point")
        return submit(request, ttlMs)
    }

    /**
     * The `tools/call` result a terminal task would have returned, rebuilt from the artifact row so
     * it survives a restart. Failures come back as an error result rather than a JSON-RPC error,
     * because the call itself succeeded — it was the work that failed.
     */
    fun resultPayload(row: JobRow): JsonObject {
        val result = when (row.status) {
            JobStatus.completed -> {
                val uuid = row.resultUuid
                if (uuid == null) {
                    errorResult(ErrorBody(ErrorCode.JOB_FAILED.name, "Job completed without a result id"))
                } else {
                    when (row.kind) {
                        "search" -> structuredResult(ctx.requireCompletedSearch(uuid).result!!, searchLinks(uuid))
                        "validate" -> structuredResult(ctx.requireValidation(uuid).result!!, validationLinks(uuid))
                        else -> errorResult(ErrorBody(ErrorCode.JOB_FAILED.name, "Unknown job kind ${row.kind}"))
                    }
                }
            }

            JobStatus.failed -> errorResult(
                row.error ?: ErrorBody(ErrorCode.JOB_FAILED.name, "Job failed"),
            )

            JobStatus.cancelled -> errorResult(
                row.error ?: ErrorBody(ErrorCode.JOB_CANCELLED.name, "Job cancelled"),
            )

            JobStatus.working -> errorResult(
                ErrorBody(ErrorCode.JOB_FAILED.name, "Task is still working"),
            )
        }
        return QfarmJson.encodeToJsonElement(CallToolResult.serializer(), result) as JsonObject
    }

    fun searchLinks(uuid: String): List<ResourceLink> = listOf(
        ResourceLink(
            name = "final_rules_summary.txt",
            uri = ctx.summaryUri(ArtifactKind.RESULTS, uuid),
            mimeType = "text/plain",
            description = "Verbatim rule summary produced by the search: the accepted rule tree, one " +
                "row per node with its DeLong p-value, its AUC, and a plot per attribute showing the " +
                "fraction of the node's Pareto front covering each percentile range. Node ids and " +
                "areas are in the archive's final_rules_table.csv.",
        ),
        ResourceLink(
            name = "representative_rules.tsv",
            uri = ctx.representativeRulesUri(uuid),
            mimeType = "text/tab-separated-values",
            description = "The representative rules themselves, one row per rule: antecedent, " +
                "support, confidence, lift, confusion counts and DeLong statistics. Read this rather " +
                "than the archive when you want the rules.",
        ),
        ResourceLink(
            name = "archive.zip",
            uri = "qfarm://results/$uuid/archive.zip",
            mimeType = "application/zip",
            description = "Everything else: the per-node rule table, the rendered tree, the " +
                "interactive Pareto-front plots and log.jsonl.",
        ),
    )

    fun validationLinks(uuid: String): List<ResourceLink> = listOf(
        ResourceLink(
            name = "validation_summary.txt",
            uri = ctx.summaryUri(ArtifactKind.VALIDATIONS, uuid),
            mimeType = "text/plain",
            description = "Verbatim validation report.",
        ),
        ResourceLink(
            name = "archive.zip",
            uri = "qfarm://validations/$uuid/archive.zip",
            mimeType = "application/zip",
            description = "Full validation results directory.",
        ),
    )
}

// -- result helpers ----------------------------------------------------------

fun structuredResult(structured: JsonObject, links: List<ResourceLink> = emptyList()): CallToolResult =
    CallToolResult(
        content = listOf(TextContent(QfarmJson.encodeToString(JsonObject.serializer(), structured))) + links,
        isError = false,
        structuredContent = structured,
    )

fun errorResult(body: ErrorBody): CallToolResult {
    val envelope = QfarmJson.encodeToJsonElement(ErrorEnvelope.serializer(), ErrorEnvelope(body)) as JsonObject
    return CallToolResult(
        content = listOf(TextContent("${body.code}: ${body.message}")),
        isError = true,
        structuredContent = envelope,
    )
}

fun toolNotFound(name: String) = errorResult(ErrorBody(ErrorCode.INVALID_ARGUMENT.name, "Tool '$name' not found"))

/** Renders any failure as the structured error ([ErrorCode]) instead of letting it escape as a transport error. */
inline fun guarded(block: () -> CallToolResult): CallToolResult = try {
    block()
} catch (e: QfarmException) {
    errorResult(ErrorBody(e.code.name, e.message, e.details))
} catch (e: kotlinx.coroutines.CancellationException) {
    throw e
} catch (e: Exception) {
    errorResult(ErrorBody(ErrorCode.INTERNAL.name, e.message ?: e::class.simpleName ?: "Internal error"))
}

/**
 * Builds the MCP server: tool and resource registration, capability advertisement, and the per-session
 * hook that installs the Tasks extension handlers.
 */
class QfarmMcpServer(private val ctx: ToolContext) {

    private val log = LoggerFactory.getLogger(QfarmMcpServer::class.java)

    private val profileTool = ProfileTool(ctx)
    private val searchTool = SearchTool(ctx)
    private val validateTool = ValidateTool(ctx)
    private val supportTools = SupportTools(ctx)

    val dispatcher = ToolDispatcher(ctx)

    val server: Server = Server(
        // `version` is `<server>-<engine>`, like the dist package; the title and the instructions name
        // the engine on its own, for people and for the model.
        serverInfo = Implementation(
            name = "qfarm-mcp",
            version = ServerVersion.combined,
            title = "QFARM (engine ${EnginePin.version})",
        ),
        options = ServerOptions(
            capabilities = ServerCapabilities(
                tools = ServerCapabilities.Tools(listChanged = false),
                resources = ServerCapabilities.Resources(listChanged = false, subscribe = false),
                logging = ServerCapabilities.Logging,
                // The Tasks extension: task-augmented tools/call, plus tasks/list and tasks/cancel.
                tasks = ServerCapabilities.Tasks(
                    list = EmptyJsonObject,
                    cancel = EmptyJsonObject,
                    requests = ServerCapabilities.Tasks.Requests(
                        tools = ServerCapabilities.Tasks.Requests.Tools(call = EmptyJsonObject),
                    ),
                ),
            ),
        ),
        instructions = instructionsFor(ctx),
    )

    private val taskProtocol = TaskProtocol(ctx.jobs, dispatcher)
    private val augmented = java.util.Collections.newSetFromMap(java.util.WeakHashMap<ServerSession, Boolean>())

    init {
        registerTools()
        registerResources()
        // The SDK owns session construction, so the Tasks handlers are installed from onConnect, which
        // fires after the transport is attached but before the first message is dispatched.
        server.onConnect {
            server.sessions.values.forEach { session ->
                synchronized(augmented) {
                    if (augmented.add(session)) {
                        taskProtocol.install(session)
                        session.onClose { taskProtocol.forget(session) }
                        log.debug("Installed task handlers on session {}", session.sessionId)
                    }
                }
            }
        }
    }

    // -- tools ---------------------------------------------------------------

    private fun registerTools() {
        registerProfileDataset()
        registerSearch()
        registerValidate()
        registerGetResult()
        registerListParameters()
        registerGetJobStatus()
        registerCancelJob()

        // The SDK registry backs tools/list; the dispatcher backs tools/call. Both see the same Tool.
        dispatcher.tools.forEach { tool ->
            server.addTool(tool) { request ->
                dispatcher.find(request.name)?.direct?.invoke(request) ?: toolNotFound(request.name)
            }
        }
    }

    private fun registerProfileDataset() = dispatcher.register(
        QfarmTool(
            tool = Tool(
                name = "qfarm.profile_dataset",
                title = "Profile a dataset",
                description = """
                    Return the profile of a previously uploaded dataset: numeric columns with their
                    quantiles (p0..p100), the non-numeric columns QFARM will ignore, the number of
                    rows that are complete across all numeric columns, whether the QFARM engine can
                    load the file, and the engine's own error message if it cannot.

                    `check_status` is the engine's own verdict from `qfarm.jar check` — READY,
                    WARNING or ERROR — and `warnings` lists the non-fatal issues it found, such as
                    constant columns or columns with missing values. A WARNING dataset still searches.

                    Upload the CSV first with `POST /v1/uploads` (multipart, field name `file`) to get
                    an upload_uuid. Quantiles let you translate between the absolute `rhs_range` and
                    the percentile `rhs_range_percentile` accepted by qfarm.search.
                """.trimIndent(),
                inputSchema = ToolSchema(
                    properties = buildJsonObject {
                        put(
                            "upload_uuid",
                            buildJsonObject {
                                put("type", "string")
                                put("format", "uuid")
                                put("description", "The upload_uuid returned by POST /v1/uploads.")
                            },
                        )
                    },
                    required = listOf("upload_uuid"),
                ),
                annotations = ToolAnnotations(readOnlyHint = true, idempotentHint = true, openWorldHint = false),
            ),
            taskSupported = false,
            taskRequired = false,
            direct = { request ->
                guarded {
                    val args = request.params.arguments ?: JsonObject(emptyMap())
                    val uuid = ctx.requireUploadUuid(args)
                    val profile = profileTool.read(uuid)
                    structuredResult(
                        profile.toJsonObject(),
                        listOf(
                            ResourceLink(
                                name = "profile.json",
                                uri = "qfarm://uploads/$uuid/profile.json",
                                mimeType = "application/json",
                                description = "The stored profile document.",
                            ),
                        ),
                    )
                }
            },
        ),
    )

    private fun registerSearch() = dispatcher.register(
        QfarmTool(
            tool = Tool(
                name = "qfarm.search",
                title = "Mine quantitative association rules",
                description = """
                    Run QFARM rule mining on an uploaded dataset. Rules have the form
                    `A ∈ [a1,a2] ∧ B ∈ [b1,b2] ∧ … → T ∈ [t1,t2]`, where the target T and its range are
                    fixed by you and the antecedent ranges are optimised by NSGA-II.

                    HOW THE RESULT IS PRODUCED. The engine explores a tree of attribute sets
                    depth-first, starting from the empty set: a node is a set of attributes, an edge
                    adds one attribute. For each candidate addition it evolves a Pareto front of
                    interval combinations (support against confidence), scores every row by how many
                    front rules it satisfies, turns those scores into a ROC curve, and keeps the child
                    only if a DeLong test shows its AUC beats its parent's. Depth-1 nodes have no
                    parent curve to compare with, so they are tested against an empirical AUC
                    distribution built from `rand_auc_cols` random columns instead.

                    HOW TO READ IT. `summary_text` is the accepted tree, one row per node: its DeLong
                    p-value, its AUC, and its attributes. The bar plot drawn after each attribute is
                    the fraction of that node's front rules covering each percentile range of the
                    attribute — where the front agrees, the rule is well localised. `tree_stats`
                    aggregates the same tree; `target` reports the absolute range and positive-label
                    count the engine resolved.

                    For the rules themselves, read the `representative_rules.tsv` resource linked on
                    the result — one row per representative rule of every node, with its antecedent,
                    support, confidence, lift, confusion counts and DeLong statistics. Do not download
                    the archive for it; the archive is for the per-node tables, the rendered tree and
                    the interactive front plots.

                    LONG-RUNNING — MINUTES, SOMETIMES LONGER. Call it task-augmented (send a `task`
                    field) and poll `tasks/get`, honouring the `pollInterval` it returns; or call it
                    plainly and poll `get_job_status` with the returned job_uuid, waiting the
                    `poll_interval_sec` seconds each response gives you. That interval is a fraction of
                    the engine's own estimate of the time remaining — long early on, short near the
                    end — so following it costs a handful of polls where a tight loop costs hundreds.
                    The snapshot also carries `percent` and `eta_sec` so you can tell the user how
                    much longer it will be.

                    Provide EXACTLY ONE of `rhs_range` (absolute, e.g. "4.0,MAX") or
                    `rhs_range_percentile` (e.g. "90,100"). Any parameter you omit keeps the engine's
                    own default; call `list_parameters` for the full catalogue.
                """.trimIndent(),
                inputSchema = ToolSchema(
                    properties = buildJsonObject {
                        put(
                            "upload_uuid",
                            buildJsonObject {
                                put("type", "string")
                                put("format", "uuid")
                                put("description", "Dataset to mine, from POST /v1/uploads.")
                            },
                        )
                        SearchParams.ALL.forEach { put(it.name, it.toSchemaJson()) }
                    },
                    required = listOf("upload_uuid", "rhs"),
                ),
                // JSON Schema `oneOf` cannot be expressed through the SDK's typed ToolSchema, so the
                // XOR between the two range spellings is published here and enforced server-side
                // (error RANGE_SPEC_INVALID).
                meta = buildJsonObject {
                    put(
                        "qfarm/input_schema_constraints",
                        buildJsonObject {
                            put(
                                "oneOf",
                                buildJsonArray {
                                    add(buildJsonObject { put("required", buildJsonArray { add(JsonPrimitive("rhs_range")) }) })
                                    add(
                                        buildJsonObject {
                                            put("required", buildJsonArray { add(JsonPrimitive("rhs_range_percentile")) })
                                        },
                                    )
                                },
                            )
                        },
                    )
                },
                execution = ToolExecution(taskSupport = TaskSupport.Optional),
                annotations = ToolAnnotations(readOnlyHint = false, destructiveHint = false, openWorldHint = false),
            ),
            taskSupported = true,
            taskRequired = false,
            direct = { request ->
                guarded {
                    val args = request.params.arguments ?: JsonObject(emptyMap())
                    val (row, searchUuid) = searchTool.submit(args, defaultTtlMs())
                    structuredResult(jobHandle(row, searchUuid, "search_uuid"))
                }
            },
            submit = { request, ttl ->
                searchTool.submit(request.params.arguments ?: JsonObject(emptyMap()), ttl ?: defaultTtlMs()).first
            },
        ),
    )

    private fun registerValidate() = dispatcher.register(
        QfarmTool(
            tool = Tool(
                name = "qfarm.validate",
                title = "Validate rules on a second dataset",
                description = """
                    Re-evaluate the rules found by a previous search on a second uploaded dataset.

                    The server first intersects the numeric columns of the two datasets; rules that use
                    a column the validation dataset does not have are reported as
                    SKIPPED_MISSING_COLUMN and never reach the engine. The engine then re-optimises the
                    surviving rules on the new data and reports ROC and distribution checks per rule.

                    Long-running: task-augmented and poll `tasks/get`, honouring its `pollInterval`;
                    or poll `get_job_status` with the returned job_uuid, waiting the
                    `poll_interval_sec` seconds each snapshot gives you rather than looping tightly.
                """.trimIndent(),
                inputSchema = ToolSchema(
                    properties = buildJsonObject {
                        put(
                            "search_uuid",
                            buildJsonObject {
                                put("type", "string")
                                put("format", "uuid")
                                put("description", "The completed search whose rules should be validated.")
                            },
                        )
                        put(
                            "upload_uuid",
                            buildJsonObject {
                                put("type", "string")
                                put("format", "uuid")
                                put("description", "The validation dataset, from POST /v1/uploads.")
                            },
                        )
                        ValidateParams.TUNABLES.forEach { put(it.name, it.toSchemaJson()) }
                    },
                    required = listOf("search_uuid", "upload_uuid"),
                ),
                execution = ToolExecution(taskSupport = TaskSupport.Optional),
                annotations = ToolAnnotations(readOnlyHint = false, destructiveHint = false, openWorldHint = false),
            ),
            taskSupported = true,
            taskRequired = false,
            direct = { request ->
                guarded {
                    val args = request.params.arguments ?: JsonObject(emptyMap())
                    val (row, validationUuid) = validateTool.submit(args, defaultTtlMs())
                    structuredResult(jobHandle(row, validationUuid, "validation_uuid"))
                }
            },
            submit = { request, ttl ->
                validateTool.submit(request.params.arguments ?: JsonObject(emptyMap()), ttl ?: defaultTtlMs()).first
            },
        ),
    )

    private fun registerGetResult() = dispatcher.register(
        QfarmTool(
            tool = Tool(
                name = "get_result",
                title = "Fetch a completed run",
                description = "Re-fetch the full result of a completed search or validation by its uuid.",
                inputSchema = ToolSchema(
                    properties = buildJsonObject {
                        put(
                            "search_uuid",
                            buildJsonObject {
                                put("type", "string")
                                put("format", "uuid")
                                put("description", "Search to fetch. Provide this or validation_uuid.")
                            },
                        )
                        put(
                            "validation_uuid",
                            buildJsonObject {
                                put("type", "string")
                                put("format", "uuid")
                                put("description", "Validation to fetch. Provide this or search_uuid.")
                            },
                        )
                    },
                ),
                annotations = ToolAnnotations(readOnlyHint = true, idempotentHint = true, openWorldHint = false),
            ),
            taskSupported = false,
            taskRequired = false,
            direct = { request ->
                guarded {
                    val args = request.params.arguments ?: JsonObject(emptyMap())
                    val (structured, kind, uuid) = supportTools.getResult(args)
                    structuredResult(
                        structured,
                        if (kind == ArtifactKind.RESULTS) dispatcher.searchLinks(uuid) else dispatcher.validationLinks(uuid),
                    )
                }
            },
        ),
    )

    private fun registerListParameters() = dispatcher.register(
        QfarmTool(
            tool = Tool(
                name = "list_parameters",
                title = "List QFARM parameters",
                description = "The catalogue of search and validate parameters: name, CLI flag, type, " +
                    "default, allowed values and description.",
                inputSchema = ToolSchema(properties = buildJsonObject { }),
                annotations = ToolAnnotations(readOnlyHint = true, idempotentHint = true, openWorldHint = false),
            ),
            taskSupported = false,
            taskRequired = false,
            direct = { guarded { structuredResult(supportTools.listParameters()) } },
        ),
    )

    private fun registerGetJobStatus() = dispatcher.register(
        QfarmTool(
            tool = Tool(
                name = "get_job_status",
                title = "Poll an async job",
                description = "Status, progress snapshot and result uuid of a job. This is the polling " +
                    "fallback for clients that do not implement the MCP Tasks extension; the job_uuid " +
                    "is the same identifier as the task id.\n\n" +
                    "While `status` is `working`, wait `progress.poll_interval_sec` seconds before " +
                    "calling again — it is a fraction of the engine's own estimate of the time " +
                    "remaining, so it is long early in a run and shortens as the run nears its end. " +
                    "`progress.percent` and `progress.eta_sec` say how far along the run is and how " +
                    "much longer it needs. Polling faster than the interval usually returns the same " +
                    "snapshot and buys nothing.",
                inputSchema = ToolSchema(
                    properties = buildJsonObject {
                        put(
                            "job_uuid",
                            buildJsonObject {
                                put("type", "string")
                                put("format", "uuid")
                                put("description", "Job identifier returned by qfarm.search or qfarm.validate.")
                            },
                        )
                    },
                    required = listOf("job_uuid"),
                ),
                annotations = ToolAnnotations(readOnlyHint = true, openWorldHint = false),
            ),
            taskSupported = false,
            taskRequired = false,
            direct = { request ->
                guarded {
                    structuredResult(supportTools.jobStatus(request.params.arguments ?: JsonObject(emptyMap())))
                }
            },
        ),
    )

    private fun registerCancelJob() = dispatcher.register(
        QfarmTool(
            tool = Tool(
                name = "cancel_job",
                title = "Cancel a running job",
                description = "Cooperatively cancel a running search or validation; equivalent to tasks/cancel. " +
                    "The engine subprocess is terminated and the job reaches the 'cancelled' state.",
                inputSchema = ToolSchema(
                    properties = buildJsonObject {
                        put(
                            "job_uuid",
                            buildJsonObject {
                                put("type", "string")
                                put("format", "uuid")
                                put("description", "Job identifier to cancel.")
                            },
                        )
                    },
                    required = listOf("job_uuid"),
                ),
                annotations = ToolAnnotations(readOnlyHint = false, destructiveHint = false, openWorldHint = false),
            ),
            taskSupported = false,
            taskRequired = false,
            direct = { request ->
                guarded {
                    structuredResult(supportTools.cancelJob(request.params.arguments ?: JsonObject(emptyMap())))
                }
            },
        ),
    )

    /** The `{ job_uuid, status }` handle returned when a client calls an async tool without Tasks. */
    private fun jobHandle(row: JobRow, resultUuid: String, resultKey: String): JsonObject = buildJsonObject {
        put("job_uuid", row.taskId)
        put("status", row.status.name)
        put(resultKey, resultUuid)
        put("kind", row.kind)
        put("poll_with", "get_job_status")
        // The cadence travels with the handle as well as with every snapshot, so a caller knows how
        // long to wait before its first poll and never has to guess.
        put("poll_interval_sec", row.progress?.pollIntervalSec ?: ProgressMonitor.MIN_POLL_SEC)
        put("created_at", row.createdAt.toString())
        put(
            "note",
            "Accepted asynchronously. Wait poll_interval_sec seconds, then call get_job_status with " +
                "this job_uuid; each snapshot carries the next poll_interval_sec, which tracks the " +
                "engine's estimate of the time remaining. Do not poll in a tight loop — a run can " +
                "take many minutes and every extra poll is a wasted round trip. Or re-issue the call " +
                "task-augmented to use tasks/get, which carries the same cadence as pollInterval.",
        )
    }

    private fun defaultTtlMs(): Long = java.time.Duration.ofDays(ctx.config.retentionDays).toMillis()

    // -- resources -----------------------------------------------------------

    private fun registerResources() {
        server.addResourceTemplate(
            uriTemplate = "qfarm://uploads/{upload_uuid}/profile.json",
            name = "Dataset profile",
            description = "Numeric columns with quantiles, non-numeric columns and loadability of an upload.",
            mimeType = "application/json",
        ) { request, vars ->
            val uuid = vars.getValue("upload_uuid")
            textResource(request.uri, "application/json") {
                QfarmJson.encodeToString(
                    org.jetbrains.bio.qfarm.mcp.model.DatasetProfile.serializer(),
                    profileTool.read(uuid),
                )
            }
        }

        server.addResourceTemplate(
            uriTemplate = "qfarm://results/{search_uuid}/summary.txt",
            name = "Search summary",
            description = "final_rules_summary.txt of a completed search, verbatim: the accepted rule " +
                "tree drawn as Tree | DeLong p-val | AUC | plots, one row per node. The plot after " +
                "each attribute is the fraction of that node's Pareto front covering each percentile " +
                "range of the attribute.",
            mimeType = "text/plain",
        ) { request, vars ->
            val uuid = vars.getValue("search_uuid")
            ctx.requireSearch(uuid)
            textResource(request.uri, "text/plain") {
                ctx.runDirOf(ArtifactKind.RESULTS, uuid).resolve("final_rules_summary.txt").readOrThrow()
            }
        }

        // Served on its own so an agent that wants the rules themselves does not have to pull down a
        // whole archive — which is what they did when the archive was the only way to reach this file.
        server.addResourceTemplate(
            uriTemplate = "qfarm://results/{search_uuid}/representative_rules.tsv",
            name = "Representative rules",
            description = "representative_rules_table.tsv of a completed search, verbatim: one row " +
                "per representative rule of every accepted node, with its antecedent, support, " +
                "confidence, lift, confusion counts and DeLong statistics.",
            mimeType = "text/tab-separated-values",
        ) { request, vars ->
            val uuid = vars.getValue("search_uuid")
            ctx.requireSearch(uuid)
            textResource(request.uri, "text/tab-separated-values") {
                ctx.runDirOf(ArtifactKind.RESULTS, uuid).resolve("representative_rules_table.tsv").readOrThrow()
            }
        }

        server.addResourceTemplate(
            uriTemplate = "qfarm://validations/{validation_uuid}/summary.txt",
            name = "Validation summary",
            description = "validation_summary.txt of a completed validation, verbatim.",
            mimeType = "text/plain",
        ) { request, vars ->
            val uuid = vars.getValue("validation_uuid")
            ctx.requireValidation(uuid)
            textResource(request.uri, "text/plain") {
                ctx.runDirOf(ArtifactKind.VALIDATIONS, uuid).resolve("validation_summary.txt").readOrThrow()
            }
        }

        // Archives are binary and can be large: the resource points at the REST download rather than
        // inlining a base64 blob into the JSON-RPC channel.
        server.addResourceTemplate(
            uriTemplate = "qfarm://results/{search_uuid}/archive.zip",
            name = "Search archive",
            description = "Download link and checksum for the full results archive of a search.",
            mimeType = "application/json",
        ) { request, vars ->
            val uuid = vars.getValue("search_uuid")
            val row = ctx.requireCompletedSearch(uuid)
            textResource(request.uri, "application/json") {
                QfarmJson.encodeToString(JsonObject.serializer(), archivePointer(row.result!!, "results", uuid))
            }
        }

        server.addResourceTemplate(
            uriTemplate = "qfarm://validations/{validation_uuid}/archive.zip",
            name = "Validation archive",
            description = "Download link and checksum for the full results archive of a validation.",
            mimeType = "application/json",
        ) { request, vars ->
            val uuid = vars.getValue("validation_uuid")
            val row = ctx.requireValidation(uuid)
            textResource(request.uri, "application/json") {
                QfarmJson.encodeToString(
                    JsonObject.serializer(),
                    archivePointer(row.result ?: JsonObject(emptyMap()), "validations", uuid),
                )
            }
        }
    }

    private fun archivePointer(result: JsonObject, segment: String, uuid: String): JsonObject = buildJsonObject {
        put("uri", "qfarm://$segment/$uuid/archive.zip")
        put("download_url", "${ctx.baseUrl}/v1/$segment/$uuid/archive.zip")
        result["archive"]?.let { put("archive", it) }
    }

    private fun java.nio.file.Path.readOrThrow(): String {
        if (!exists()) {
            throw QfarmException(ErrorCode.SEARCH_NOT_FOUND, "Artifact ${fileName} is no longer on disk.")
        }
        return readText()
    }

    private inline fun textResource(uri: String, mimeType: String, body: () -> String): ReadResourceResult = try {
        ReadResourceResult(contents = listOf(TextResourceContents(text = body(), uri = uri, mimeType = mimeType)))
    } catch (e: QfarmException) {
        ReadResourceResult(
            contents = listOf(
                TextResourceContents(
                    text = QfarmJson.encodeToString(ErrorEnvelope.serializer(), e.toEnvelope()),
                    uri = uri,
                    mimeType = "application/json",
                ),
            ),
        )
    }

    companion object {
        /**
         * Sent to the client on `initialize`. It leads with the upload step because that step happens
         * over REST, outside MCP: nothing in the tool schemas can tell an agent where an `upload_uuid`
         * comes from, and some clients have no way to make the call at all.
         */
        fun instructionsFor(ctx: ToolContext): String = """
            QFARM mines quantitative association rules of the form
            `A in [a1,a2] AND B in [b1,b2] AND ... => T in [t1,t2]` from numeric tabular data.
            This server runs QFARM engine ${EnginePin.version}; every search and validation result
            records it as `engine_version`.

            IMPORTANT — datasets are uploaded over REST, not through MCP. There is no MCP tool that
            takes a file. Every tool here starts from an `upload_uuid`, which you get by POSTing the
            CSV to:

                curl -F "file=@/path/to/dataset.csv" ${ctx.baseUrl}/v1/uploads

            The response body is the dataset profile and contains the upload_uuid. If you have a shell
            or HTTP tool, run that yourself; if you do not, ask the user to run it and paste back the
            upload_uuid.

            Then:
              1. `qfarm.profile_dataset` — check `loadable`, review the numeric columns and their
                 quantiles, and pick a target column and range.
              2. `qfarm.search` — long-running. Call it task-augmented and poll `tasks/get`, or call it
                 plainly and poll `get_job_status` with the returned job_uuid.
              3. Optionally upload a second dataset and run `qfarm.validate` against the search.

            Results are kept for ${ctx.config.retentionDays} days; after that any uuid answers 410 Gone.
        """.trimIndent()
    }
}

