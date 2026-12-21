package me.rerere.ai.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.uuid.Uuid

/** 后台子代理多久没有任何输出就判定为无响应（流式生成时 chunk 是连续到达的，这个阈值足够宽松） */
private const val STALL_TIMEOUT_MS = 180_000L

/** 看门狗检查间隔 */
private const val STALL_CHECK_INTERVAL_MS = 20_000L

/**
 * 子代理运行器：管理子代理的 spawn、并发控制、超时、批量并行和后台任务。
 *
 * 对齐 Hermes 的子代理设计：
 * - 并发控制：每个子代理类型独立 Semaphore
 * - 超时保护：全局默认超时 + 按需覆盖
 * - 上下文隔离：默认不继承主代理历史，可通过 sharedContext 显式传递
 * - 批量 spawn：一次 spawn 多个子代理，真正并行
 * - 后台 spawn：fire-and-forget，完成后把结果放进按对话归档的队列，供主代理稍后取回
 * - outputSchema：JSON Schema 约束输出，校验失败自动重试一次
 *
 * 线程安全：Semaphore 和 ConcurrentHashMap 保证多协程并发下的正确性。
 */
class SubAgentRunner(
    private val scope: CoroutineScope,
    private val json: Json = Json { ignoreUnknownKeys = true },
) {
    private val semaphores = ConcurrentHashMap<String, Semaphore>()
    private val jobs = ConcurrentHashMap<String, Job>()
    private val activeCounts = ConcurrentHashMap<String, Int>()

    /** 后台子代理运行状态，供 UI 显示"运行中/已完成/失败" */
    data class BackgroundState(
        val status: String,
        val stepCount: Int,
        val lastUpdateMs: Long,
        val error: String?,
    )

    private val _backgroundStates = kotlinx.coroutines.flow.MutableStateFlow<Map<String, BackgroundState>>(emptyMap())
    val backgroundStates: kotlinx.coroutines.flow.StateFlow<Map<String, BackgroundState>> = _backgroundStates

    private fun updateBackgroundState(runKey: String?, status: String, steps: Int, error: String? = null) {
        if (runKey == null) return
        _backgroundStates.value = _backgroundStates.value + (runKey to BackgroundState(
            status = status,
            stepCount = steps,
            lastUpdateMs = System.currentTimeMillis(),
            error = error,
        ))
    }

    /** conversationId -> 已完成的后台结果队列 */
    private val backgroundResults = ConcurrentHashMap<String, MutableList<BackgroundResult>>()

    /** conversationId -> 仍在运行中的后台子代理数量（供 delegate_results 回报进度） */
    private val backgroundPending = ConcurrentHashMap<String, Int>()

    /**
     * 后台结果投递回调：设置后，后台子代理完成后会以 (conversationId, 文本) 回调，
     * 由上层（如 ChatService）把结果作为新消息投回对话并触发主代理继续（对齐 Hermes 的自动回投）。
     * 未设置时退回内存队列，由 delegate_results 工具取回。
     */
    private val backgroundSink = AtomicReference<((String, String, String, String?, String?, String?, String) -> Unit)?>(null)

    fun setBackgroundSink(
        sink: ((
            conversationId: String,
            title: String,
            text: String,
            inputJson: String?,
            snapshotJson: String?,
            toolCallId: String?,
            runKey: String?,
        ) -> Unit)?,
    ) {
        backgroundSink.set(sink)
    }

    private fun semaphoreFor(subAgent: SubAgent): Semaphore =
        semaphores.getOrPut(subAgent.name) { Semaphore(subAgent.maxConcurrent) }

    /** 后台子代理的完成结果 */
    data class BackgroundResult(
        val subAgentName: String,
        val task: String,
        val result: SubAgentResult?,
        val error: String?,
    )

    /**
     * Spawn 一个子代理，返回结构化 [SubAgentResult]。
     */
    suspend fun spawn(
        subAgent: SubAgent,
        task: String,
        target: SubAgentTarget,
        sharedContext: String? = null,
        onApproval: (suspend (toolName: String, input: String) -> Boolean)? = null,
        onProgress: ((String) -> Unit)? = null,
        onMessage: ((UIMessage) -> Unit)? = null,
    ): SubAgentResult {
        val semaphore = semaphoreFor(subAgent)
        // 不设时间上限：子代理跑到自然结束（模型报错、步数用完、或用户停止）。
        // 防挂靠 maxSteps 步数上限 + provider 自身的读写超时 + 用户手动停止。
        return semaphore.withPermit {
            runSubAgent(subAgent, task, target, sharedContext, onApproval, onProgress, onMessage)
        }
    }

    /**
     * 批量 spawn：一次提交多个任务，真正并行执行，按输入顺序返回结果。
     */
    suspend fun spawnBatch(
        subAgent: SubAgent,
        tasks: List<String>,
        target: SubAgentTarget,
        sharedContext: String? = null,
        onApproval: (suspend (toolName: String, input: String) -> Boolean)? = null,
        onMessage: ((UIMessage) -> Unit)? = null,
    ): List<SubAgentResult> = coroutineScope {
        tasks.map { task ->
            async { spawn(subAgent, task, target, sharedContext, onApproval, null, onMessage) }
        }.awaitAll()
    }

    /**
     * 后台 spawn：立即返回，不阻塞主代理。完成后把结果放进 [conversationId] 对应的队列，
     * 主代理稍后通过 [takeBackgroundResults] 取回。
     */
    fun spawnBackground(
        conversationId: String,
        subAgent: SubAgent,
        task: String,
        target: SubAgentTarget,
        sharedContext: String? = null,
        onApproval: (suspend (toolName: String, input: String) -> Boolean)? = null,
        onMessage: ((UIMessage) -> Unit)? = null,
        inputJson: String? = null,
        toolCallId: String? = null,
        runKey: String? = null,
    ) {
        val callId = Uuid.random().toString()
        val semaphore = semaphoreFor(subAgent)
        backgroundPending.merge(conversationId, 1, Int::plus)
        updateBackgroundState(runKey, "running", 0)
        val stalled = AtomicBoolean(false)

        val job = scope.async {
            semaphore.withPermit {
                // 收集子代理过程，后台结束时把"工作流摘要"一起回投，结束后也能看到它干了什么。
                // 流式输出时同一个 message 会更新很多次，必须按 id 去重，否则会攒出几千条。
                val collected = java.util.Collections.synchronizedList(mutableListOf<UIMessage>())
                val wrappedOnMessage: ((UIMessage) -> Unit)? = { msg ->
                    synchronized(collected) {
                        val idx = collected.indexOfFirst { it.id == msg.id }
                        if (idx >= 0) collected[idx] = msg else collected.add(msg)
                    }
                    updateBackgroundState(runKey, "running", synchronized(collected) { collected.size })
                    onMessage?.invoke(msg)
                }
                val record = try {
                    val result = runSubAgent(subAgent, task, target, sharedContext, onApproval, null, wrappedOnMessage)
                    BackgroundResult(subAgent.name, task, result, null)
                } catch (e: Throwable) {
                    val message = when {
                        stalled.get() -> "无响应已停止"
                        e is CancellationException -> "已取消"
                        else -> e.message ?: e.javaClass.simpleName
                    }
                    BackgroundResult(subAgent.name, task, null, message)
                }
                val sink = backgroundSink.get()
                if (sink != null) {
                    val resultText = record.result?.summary.orEmpty()
                    val headline = subAgentResultHeadline(resultText)
                    val noticeTitle = when {
                        record.error != null -> "后台子代理失败"
                        !headline.isNullOrBlank() -> "后台子代理完成 · $headline"
                        else -> "后台子代理完成"
                    }
                    val notice = buildString {
                        appendLine(noticeTitle)
                        if (record.error != null) {
                            appendLine()
                            appendLine("失败：${record.error}")
                        } else {
                            // 结果是 JSON（配了 outputSchema）时按字段展开，别把转义换行的原文甩给用户
                            val display = subAgentResultForDisplay(resultText)
                            if (display.isNotBlank()) {
                                appendLine()
                                append(display)
                            }
                        }
                        appendLine()
                        appendLine("任务：$task")
                        val steps = synchronized(collected) { collected.toList() }
                        if (steps.isNotEmpty()) {
                            appendLine()
                            appendLine("工作流（共 ${steps.size} 步）：")
                            steps.take(40).forEachIndexed { i, m ->
                                val toolNames = m.parts.filterIsInstance<UIMessagePart.Tool>().map { it.toolName }
                                val text = subAgentResultForDisplay(
                                    m.parts.filterIsInstance<UIMessagePart.Text>().joinToString(" ") { it.text }
                                ).replace("\n", " ").trim().take(120)
                                val line = if (toolNames.isEmpty()) text.ifBlank { "（思考）" } else toolNames.joinToString("、")
                                if (line.isNotBlank()) appendLine("${i + 1}. $line")
                            }
                            if (steps.size > 40) appendLine("… 其余 ${steps.size - 40} 步省略")
                        }
                    }
                    // 快照包成 { runKey: snapshot }，ChatService 会按 key 合并进工具 metadata 的 subagent_runs，
                    // 渲染器再按同一 runKey 取回（批量任务用 runKey#i 区分）。
                    val runSnapshot = synchronized(collected) { buildRunSnapshot(collected.toList()) }
                    val snapshotJson = if (runKey == null) null else runCatching {
                        val wrapped = buildJsonObject {
                            put(runKey, json.encodeToJsonElement(SubAgentRunSnapshot.serializer(), runSnapshot))
                        }
                        json.encodeToString(JsonObject.serializer(), wrapped)
                    }.getOrNull()
                    updateBackgroundState(
                        runKey,
                        if (record.error != null) "failed" else "done",
                        synchronized(collected) { collected.size },
                        record.error,
                    )
                    runCatching {
                        sink.invoke(conversationId, noticeTitle, notice, inputJson, snapshotJson, toolCallId, runKey)
                    }
                } else {
                    backgroundResults.computeIfAbsent(conversationId) {
                        Collections.synchronizedList(mutableListOf<BackgroundResult>())
                    }.add(record)
                }
            }
        }
        jobs[callId] = job
        // 无输出看门狗：流式请求卡住时不能永远停在"运行中"，超过阈值就判定无响应并停掉
        if (runKey != null) {
            scope.launch {
                while (true) {
                    delay(STALL_CHECK_INTERVAL_MS)
                    val st = _backgroundStates.value[runKey] ?: break
                    if (st.status != "running") break
                    if (System.currentTimeMillis() - st.lastUpdateMs < STALL_TIMEOUT_MS) continue
                    stalled.set(true)
                    job.cancel()
                    updateBackgroundState(
                        runKey,
                        "failed",
                        st.stepCount,
                        "子代理 ${STALL_TIMEOUT_MS / 1000} 秒没有任何输出，已判定为无响应并停止",
                    )
                    break
                }
            }
        }
        scope.launch {
            try {
                job.await()
            } finally {
                jobs.remove(callId)
                backgroundPending.compute(conversationId) { _, c -> (c ?: 1) - 1 }
            }
        }
    }

    /** 指定对话里仍在运行的后台子代理数量 */
    fun pendingBackgroundCount(conversationId: String): Int = backgroundPending[conversationId] ?: 0

    /** 取走并清空指定对话已完成的后台结果 */
    fun takeBackgroundResults(conversationId: String): List<BackgroundResult> {
        val list = backgroundResults.remove(conversationId) ?: return emptyList()
        return synchronized(list) {
            val copy = list.toList()
            list.clear()
            copy
        }
    }

    fun cancel(name: String) {
        jobs.entries.filter { it.key.startsWith(name) }.forEach { it.value.cancel() }
    }

    fun cancelAll() {
        jobs.values.forEach { it.cancel() }
    }

    fun activeCount(name: String): Int = activeCounts[name] ?: 0

    fun availablePermits(name: String): Int = semaphores[name]?.availablePermits ?: 0

    private suspend fun runSubAgent(
        subAgent: SubAgent,
        task: String,
        target: SubAgentTarget,
        sharedContext: String?,
        onApproval: (suspend (toolName: String, input: String) -> Boolean)?,
        onProgress: ((String) -> Unit)?,
        onMessage: ((UIMessage) -> Unit)?,
    ): SubAgentResult {
        activeCounts.compute(subAgent.name) { _, c -> (c ?: 0) + 1 }
        try {
            // 子代理在自己的上下文里执行工具。需审批的工具在执行前通过 onApproval 请求用户批准
            // （对齐 Hermes 的子代理审批弹窗）；未提供审批通道时一律拒绝，绝不自动执行危险工具。
            val rawTools = subAgent.tools.ifEmpty { target.tools }
            val tools = rawTools.map { tool ->
                tool.copy(
                    needsApproval = { false }, // 由下面的 execute 自行判断，避免 AgentLoop 停在 Pending
                    execute = { input ->
                        val needs = runCatching { tool.needsApproval(input) }.getOrDefault(false)
                        if (!needs) {
                            tool.execute(input)
                        } else {
                            val approved = onApproval?.invoke(tool.name, input.toString()) ?: false
                            if (approved) {
                                tool.execute(input)
                            } else {
                                listOf(UIMessagePart.Text("工具 `${tool.name}` 需要用户审批，未获批准，已跳过。"))
                            }
                        }
                    },
                )
            }
            val maxSteps = subAgent.maxSteps.coerceAtMost(target.maxSteps)

            val schema = subAgent.outputSchema

            val taskMessage = buildString {
                append(task)
                if (!sharedContext.isNullOrBlank()) {
                    appendLine()
                    appendLine("## Context")
                    append(sharedContext)
                }
                // 输出契约第一轮就带上：否则子代理会先把正文写一遍、schema 校验失败再重写一遍，
                // 工作流里就是同一篇小说写了两遍，白烧一倍 token
                if (schema != null) {
                    appendLine()
                    append(outputContractBlock(schema))
                }
            }.trim()

            val firstResult =
                executeTurn(subAgent, target, taskMessage, tools, maxSteps, onProgress, onMessage)

            if (schema == null) {
                return SubAgentResult(firstResult, null, null)
            }

            val validation = validateSchema(firstResult, schema)
            if (validation.isValid) {
                return SubAgentResult(firstResult, true, null)
            }

            val retryTask = buildString {
                append(taskMessage)
                appendLine()
                append(outputContractBlock(schema))
                appendLine()
                appendLine("Previous attempt failed validation:")
                appendLine(validation.errors ?: "Unknown error")
            }
            val retryResult = executeTurn(subAgent, target, retryTask, tools, maxSteps, onProgress, onMessage)
            val retryValidation = validateSchema(retryResult, schema)
            return SubAgentResult(
                summary = retryResult,
                schemaValid = retryValidation.isValid,
                schemaErrors = if (retryValidation.isValid) null else retryValidation.errors,
            )
        } finally {
            activeCounts.compute(subAgent.name) { _, c -> maxOf(0, (c ?: 1) - 1) }
        }
    }

    /** 输出契约块：告诉子代理最终回复只能是符合该 JSON Schema 的 JSON 值 */
    private fun outputContractBlock(schema: JsonObject): String = buildString {
        appendLine("## Output Contract")
        appendLine("Your FINAL response must be ONLY the JSON value that validates against this JSON Schema:")
        appendLine("```json")
        append(json.encodeToString(JsonObject.serializer(), schema))
        appendLine("```")
    }

    private suspend fun executeTurn(
        subAgent: SubAgent,
        target: SubAgentTarget,
        task: String,
        tools: List<Tool>,
        maxSteps: Int,
        onProgress: ((String) -> Unit)?,
        onMessage: ((UIMessage) -> Unit)?,
    ): String {
        val userMessage = UIMessage.user(task)
        val request = AgentRequest(
            provider = target.provider,
            providerSetting = target.providerSetting,
            messages = listOf(userMessage),
            tools = tools,
            stream = true,
            maxSteps = maxSteps,
            // 子代理也要能扛住网络抖动，别一断就整单失败
            retry = RetryPolicy.SUBAGENT,
        )
        val hooks = SubAgentHooks(subAgent, target, tools, onProgress)
        val result = StringBuilder()
        var finishedTools: List<UIMessagePart.Tool> = emptyList()
        runAgent(request, hooks).collect { event ->
            when (event) {
                is AgentEvent.MessageUpdated -> {
                    onMessage?.invoke(event.message)
                    val text = event.message.toText()
                    if (text.isNotBlank()) {
                        result.clear()
                        result.append(text)
                        onProgress?.invoke(text)
                    }
                }
                is AgentEvent.Finished -> {
                    finishedTools = event.message.getTools()
                }
                is AgentEvent.Retrying -> {}
            }
        }
        val pending = finishedTools.filter { it.isPending }
        val base = result.toString().trim()
        if (pending.isEmpty()) {
            return base.ifBlank { "(子代理 ${subAgent.name} 未产生输出)" }
        }
        // 子代理没有独立的审批 UI：把需要审批的工具调用冒泡回主代理，由主代理发起以进入正常审批流程
        return buildString {
            if (base.isNotBlank()) {
                appendLine(base)
                appendLine()
            }
            appendLine("（子代理需要用户审批以下工具调用，已停在审批前；请主代理自行发起这些调用以进入正常审批流程：")
            pending.forEach { tool ->
                appendLine("- `${tool.toolName}`：${tool.input.take(300)}")
            }
            append("）")
        }
    }

    private fun validateSchema(output: String, schema: JsonObject): SchemaValidation {
        val jsonText = extractJson(output) ?: return SchemaValidation(
            isValid = false,
            errors = "Output is not valid JSON. Expected JSON matching schema.",
        )
        return try {
            val jsonElement = json.parseToJsonElement(jsonText)
            validateAgainstSchema(jsonElement, schema)
        } catch (e: Exception) {
            SchemaValidation(isValid = false, errors = "JSON parse error: ${e.message}")
        }
    }

    private fun extractJson(output: String): String? {
        val trimmed = output.trim()
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            val end = findJsonEnd(trimmed, 0)
            if (end >= 0) return trimmed.substring(0, end + 1)
        }
        val fenceMatch = Regex("```(?:json)?\\s*\\n?([\\s\\S]*?)```").find(output)
        if (fenceMatch != null) return fenceMatch.groupValues[1].trim()
        val objStart = trimmed.indexOf('{')
        if (objStart >= 0) {
            val end = findJsonEnd(trimmed, objStart)
            if (end >= 0) return trimmed.substring(objStart, end + 1)
        }
        val arrStart = trimmed.indexOf('[')
        if (arrStart >= 0) {
            val end = findJsonEnd(trimmed, arrStart)
            if (end >= 0) return trimmed.substring(arrStart, end + 1)
        }
        return null
    }

    private fun findJsonEnd(s: String, start: Int): Int {
        val open = if (start < s.length) s[start] else return -1
        val close = when (open) {
            '{' -> '}'
            '[' -> ']'
            else -> return -1
        }
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until s.length) {
            val c = s[i]
            if (escaped) { escaped = false; continue }
            if (c == '\\') { escaped = true; continue }
            if (c == '"') { inString = !inString; continue }
            if (inString) continue
            when (c) {
                open -> depth++
                close -> {
                    depth--
                    if (depth == 0) return i
                }
            }
        }
        return -1
    }

    private fun validateAgainstSchema(element: JsonElement, schema: JsonObject): SchemaValidation {
        val typeElement = schema["type"]
        val type = if (typeElement is JsonPrimitive) typeElement.content else null
        val requiredElement = schema["required"]
        val required = if (requiredElement is JsonArray) {
            requiredElement.mapNotNull { (it as? JsonPrimitive)?.content }
        } else {
            null
        }

        if (type != null) {
            val actualType = when (element) {
                is JsonObject -> "object"
                is JsonArray -> "array"
                is JsonPrimitive -> {
                    val content = element.content
                    when {
                        content == "true" || content == "false" -> "boolean"
                        content == "null" -> "null"
                        content.toLongOrNull() != null -> "number"
                        else -> "string"
                    }
                }
                else -> "unknown"
            }
            if (actualType != type) {
                return SchemaValidation(false, "Expected type '$type' but got '$actualType'")
            }
        }

        if (type == "object" && required != null) {
            val obj = element as? JsonObject
                ?: return SchemaValidation(false, "Expected object for required check")
            val missing = required.filter { it !in obj }
            if (missing.isNotEmpty()) {
                return SchemaValidation(false, "Missing required fields: ${missing.joinToString()}")
            }
        }
        return SchemaValidation(true, null)
    }

    private class SubAgentHooks(
        private val subAgent: SubAgent,
        private val target: SubAgentTarget,
        private val tools: List<Tool>,
        private val onProgress: ((String) -> Unit)?,
    ) : AgentHooks {
        private val model: Model get() = target.model
        private val systemPrompt: String get() = subAgent.systemPrompt
        private val toolSystemPrompts: Map<String, String> get() = tools.associate { tool ->
            tool.name to tool.systemPrompt(model, emptyList())
        }

        override suspend fun prepareStep(messages: List<UIMessage>): StepRequest {
            val system = buildString {
                append(systemPrompt)
                if (systemPrompt.isNotBlank()) appendLine()
                toolSystemPrompts.forEach { (_, prompt) ->
                    if (prompt.isNotBlank()) {
                        appendLine()
                        append(prompt)
                    }
                }
            }
            val systemMessage = if (system.isNotBlank()) {
                UIMessage.system(prompt = system).copy(isSynthetic = true)
            } else null
            val requestMessages = buildList {
                systemMessage?.let { add(it) }
                addAll(messages)
            }
            return StepRequest(
                messages = requestMessages,
                // 继承主代理的生成参数，别退回全默认值（否则 reasoning_effort/max_tokens/自定义头体都和主代理不一致）
                params = TextGenerationParams(
                    model = target.model,
                    temperature = target.temperature,
                    topP = target.topP,
                    maxTokens = target.maxTokens,
                    tools = tools,
                    reasoningLevel = target.reasoningLevel,
                    customHeaders = target.customHeaders,
                    customBody = target.customBody,
                ),
            )
        }

        override suspend fun previewStep(message: UIMessage, newPartsFrom: Int) = message
        override suspend fun finishStep(message: UIMessage, newPartsFrom: Int) = message
        override suspend fun pendingParts() = emptyList<UIMessagePart>()
        override suspend fun shouldPause(message: UIMessage) = false
    }
}

private data class SchemaValidation(
    val isValid: Boolean,
    val errors: String?,
)
