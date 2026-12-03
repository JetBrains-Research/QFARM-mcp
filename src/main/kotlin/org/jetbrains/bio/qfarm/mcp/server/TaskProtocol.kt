package org.jetbrains.bio.qfarm.mcp.server

import io.modelcontextprotocol.kotlin.sdk.server.ServerSession
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.CancelTaskRequest
import io.modelcontextprotocol.kotlin.sdk.types.CreateTaskResult
import io.modelcontextprotocol.kotlin.sdk.types.GetTaskPayloadRequest
import io.modelcontextprotocol.kotlin.sdk.types.GetTaskPayloadResult
import io.modelcontextprotocol.kotlin.sdk.types.GetTaskRequest
import io.modelcontextprotocol.kotlin.sdk.types.GetTaskResult
import io.modelcontextprotocol.kotlin.sdk.types.ListTasksRequest
import io.modelcontextprotocol.kotlin.sdk.types.ListTasksResult
import io.modelcontextprotocol.kotlin.sdk.types.McpException
import io.modelcontextprotocol.kotlin.sdk.types.Method
import io.modelcontextprotocol.kotlin.sdk.types.ProgressNotification
import io.modelcontextprotocol.kotlin.sdk.types.ProgressNotificationParams
import io.modelcontextprotocol.kotlin.sdk.types.ProgressToken
import io.modelcontextprotocol.kotlin.sdk.types.RPCError
import io.modelcontextprotocol.kotlin.sdk.types.Task
import io.modelcontextprotocol.kotlin.sdk.types.TaskStatus
import io.modelcontextprotocol.kotlin.sdk.types.TaskStatusNotification
import io.modelcontextprotocol.kotlin.sdk.types.TaskStatusNotificationParams
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import org.slf4j.LoggerFactory
import org.jetbrains.bio.qfarm.mcp.jobs.JobListener
import org.jetbrains.bio.qfarm.mcp.jobs.JobManager
import org.jetbrains.bio.qfarm.mcp.model.JobProgress
import org.jetbrains.bio.qfarm.mcp.model.JobStatus
import org.jetbrains.bio.qfarm.mcp.store.JobRow

/**
 * The MCP Tasks extension, layered over [JobManager].
 *
 * The Kotlin SDK ships the Tasks *types* and negotiates protocol 2025-11-25, but leaves the task
 * lifecycle to the server: `Server.addTool` handlers can only return a [CallToolResult], never a
 * [CreateTaskResult]. This class supplies the missing half — it replaces the session's `tools/call`
 * handler with one that can answer either way, and registers `tasks/get`, `tasks/result`,
 * `tasks/list` and `tasks/cancel`.
 *
 * Task state is not held in memory: a task *is* a row of the `jobs` table plus the artifact row its
 * result points at, so `tasks/get` keeps answering correctly across a server restart.
 */
class TaskProtocol(
    private val jobs: JobManager,
    private val dispatcher: ToolDispatcher,
) {
    private val log = LoggerFactory.getLogger(TaskProtocol::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Progress tokens supplied on the original task-augmented call, keyed by task id. */
    private val progressTokens = ConcurrentHashMap<String, ProgressToken>()

    /** Sessions to notify about a task, keyed by task id. */
    private val subscribers = ConcurrentHashMap<String, ServerSession>()

    init {
        jobs.addListener(
            JobListener { jobId, status, progress, statusMessage ->
                scope.launch { publish(jobId, status, progress, statusMessage) }
            },
        )
    }

    /**
     * Installs the task-aware handlers on a freshly created session.
     *
     * Called from `Server.onConnect`, which the SDK invokes after the transport is attached but
     * before the first message is processed, so the client never sees the SDK's default handler.
     */
    fun install(session: ServerSession) {
        session.setRequestHandler<CallToolRequest>(Method.Defined.ToolsCall) { request, _ ->
            handleCallTool(session, request)
        }
        session.setRequestHandler<GetTaskRequest>(Method.Defined.TasksGet) { request, _ ->
            taskViewOf(requireJob(request.taskId))
        }
        session.setRequestHandler<GetTaskPayloadRequest>(Method.Defined.TasksResult) { request, _ ->
            payloadOf(requireJob(request.taskId))
        }
        session.setRequestHandler<ListTasksRequest>(Method.Defined.TasksList) { _, _ ->
            ListTasksResult(tasks = jobs.list().map { it.toTask() })
        }
        session.setRequestHandler<CancelTaskRequest>(Method.Defined.TasksCancel) { request, _ ->
            val row = requireJob(request.taskId)
            if (row.status == JobStatus.working) jobs.cancel(request.taskId)
            taskViewOf(requireJob(request.taskId))
        }
    }

    // -- tools/call ----------------------------------------------------------

    private suspend fun handleCallTool(session: ServerSession, request: CallToolRequest): io.modelcontextprotocol.kotlin.sdk.types.ServerResult {
        val taskMeta = request.params.task
        val handler = dispatcher.find(request.name)
            ?: return CallToolResult(
                content = listOf(io.modelcontextprotocol.kotlin.sdk.types.TextContent("Tool ${request.name} not found")),
                isError = true,
            )

        if (taskMeta == null) {
            if (handler.taskRequired) {
                throw McpException(
                    RPCError.ErrorCode.INVALID_PARAMS,
                    "Tool '${request.name}' requires task-augmented execution; " +
                        "send the request with a 'task' field, or use get_job_status to poll instead.",
                )
            }
            return dispatcher.invokeDirect(request)
        }

        if (!handler.taskSupported) {
            throw McpException(
                RPCError.ErrorCode.INVALID_PARAMS,
                "Tool '${request.name}' does not support task-augmented execution.",
            )
        }

        val row = dispatcher.invokeAsTask(request, taskMeta.ttl)
        request.params.meta?.progressToken?.let { progressTokens[row.taskId] = it }
        subscribers[row.taskId] = session
        return CreateTaskResult(task = row.toTask())
    }

    // -- task views ----------------------------------------------------------

    private fun requireJob(taskId: String): JobRow = jobs.find(taskId)
        ?: throw McpException(RPCError.ErrorCode.INVALID_PARAMS, "Unknown task '$taskId'")

    private fun taskViewOf(row: JobRow): GetTaskResult = GetTaskResult(
        taskId = row.taskId,
        status = row.status.toMcp(),
        statusMessage = row.statusMessage(),
        createdAt = row.createdAt.toString(),
        lastUpdatedAt = row.updatedAt.toString(),
        ttl = row.ttlMs,
        pollInterval = row.pollIntervalMs(),
        meta = row.progress?.let { progressMeta(it) },
    )

    private fun payloadOf(row: JobRow): GetTaskPayloadResult {
        if (row.status == JobStatus.working) {
            throw McpException(
                RPCError.ErrorCode.INVALID_PARAMS,
                "Task '${row.taskId}' is still working; poll tasks/get until it is terminal.",
            )
        }
        return GetTaskPayloadResult(dispatcher.resultPayload(row))
    }

    private fun JobRow.toTask() = Task(
        taskId = taskId,
        status = status.toMcp(),
        statusMessage = statusMessage(),
        createdAt = createdAt.toString(),
        lastUpdatedAt = updatedAt.toString(),
        ttl = ttlMs,
        pollInterval = pollIntervalMs(),
    )

    /**
     * The cadence the progress monitor worked out for this job, in milliseconds.
     *
     * Both halves of the protocol quote the same number — `pollInterval` here, `poll_interval_sec` in
     * the `get_job_status` snapshot — so a Tasks client and a polling client wait the same amount.
     * [POLL_INTERVAL_MS] covers the moment between accepting a job and the first snapshot.
     */
    private fun JobRow.pollIntervalMs(): Long =
        progress?.pollIntervalSec?.times(1000) ?: POLL_INTERVAL_MS

    private fun JobRow.statusMessage(): String? = when (status) {
        JobStatus.working -> progress?.message ?: "queued"
        JobStatus.completed -> "completed: $kind ${resultUuid ?: ""}".trim()
        JobStatus.failed -> error?.let { "${it.code}: ${it.message}" } ?: "failed"
        JobStatus.cancelled -> "cancelled"
    }

    private fun JobStatus.toMcp(): TaskStatus = when (this) {
        JobStatus.working -> TaskStatus.Working
        JobStatus.completed -> TaskStatus.Completed
        JobStatus.failed -> TaskStatus.Failed
        JobStatus.cancelled -> TaskStatus.Cancelled
    }

    private fun progressMeta(progress: JobProgress): JsonObject = kotlinx.serialization.json.buildJsonObject {
        put("qfarm/progress", org.jetbrains.bio.qfarm.mcp.model.QfarmJson.encodeToJsonElement(JobProgress.serializer(), progress))
    }

    // -- outbound notifications ---------------------------------------------

    private suspend fun publish(
        jobId: String,
        status: JobStatus,
        progress: JobProgress?,
        statusMessage: String?,
    ) {
        val session = subscribers[jobId] ?: return
        val now = java.time.Instant.now().toString()

        progressTokens[jobId]?.let { token ->
            if (progress != null) {
                runCatching {
                    session.notification(
                        ProgressNotification(
                            ProgressNotificationParams(
                                progressToken = token,
                                progress = progress.progress.toDouble(),
                                total = progress.total?.toDouble(),
                                message = progress.message,
                            ),
                        ),
                    )
                }.onFailure { log.debug("Progress notification dropped for {}: {}", jobId, it.message) }
            }
        }

        runCatching {
            session.notification(
                TaskStatusNotification(
                    TaskStatusNotificationParams(
                        taskId = jobId,
                        status = status.toMcp(),
                        statusMessage = statusMessage,
                        createdAt = now,
                        lastUpdatedAt = now,
                        ttl = null,
                        pollInterval = progress?.pollIntervalSec?.times(1000) ?: POLL_INTERVAL_MS,
                    ),
                ),
            )
        }.onFailure { log.debug("Task status notification dropped for {}: {}", jobId, it.message) }

        if (status != JobStatus.working) {
            progressTokens.remove(jobId)
            subscribers.remove(jobId)
        }
    }

    fun forget(session: ServerSession) {
        subscribers.entries.removeIf { it.value === session }
    }

    private companion object {
        const val POLL_INTERVAL_MS = 2000L
    }
}
