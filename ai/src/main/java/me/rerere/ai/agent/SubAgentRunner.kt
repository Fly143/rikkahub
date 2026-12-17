package me.rerere.ai.agent

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/**
 * 子代理运行器：管理子代理的 spawn、并发控制、超时和结果回收。
 *
 * 对齐 Hermes 的子代理设计：
 * - 并发控制：每个子代理类型独立的 Semaphore，防止资源耗尽
 * - 超时保护：全局默认超时 + 按需覆盖，防止子代理挂起
 * - 上下文隔离：子代理默认不继承主代理历史，可通过 [sharedContext] 显式传递
 * - 批量 spawn：一次 spawn 多个子代理，并发执行
 * - outputSchema：JSON Schema 约束输出格式，校验失败自动重试一次
 * - 后台模式：fire-and-forget spawn，不阻塞调用方
 *
 * 线程安全：Semaphore 和 ConcurrentHashMap 保证多协程并发下的正确性。
 */
class SubAgentRunner(
    private val scope: CoroutineScope,
    /** 全局默认超时（秒），子代理超过此时间未返回则被取消 */
    private val defaultTimeoutSeconds: Long = 120,
    /** JSON 解析器，用于 outputSchema 校验 */
    private val json: Json = Json { ignoreUnknownKeys = true; coerceNullValues = true },
) {
    /** name -> Semaphore，限制每种子代理的并发数 */
    private val semaphores = ConcurrentHashMap<String, Semaphore>()

    /** 子代理调用 id -> Job，用于取消 */
    private val jobs = ConcurrentHashMap<String, Job>()

    /** name -> 当前活跃实例数（用于监控） */
    private val activeCounts = ConcurrentHashMap<String, Int>()

    private fun semaphoreFor(subAgent: SubAgent): Semaphore {
        return semaphores.getOrPut(subAgent.name) {
            Semaphore(subAgent.maxConcurrent)
        }
    }

    /**
     * Spawn 一个子代理去执行 [task]，返回结构化的 [SubAgentResult]。
     *
     * 对齐 Hermes 的 `delegate_task(goal, context)`：
     * - 子代理在独立上下文中运行，默认只接收 [task]，不携带主代理历史
     * - 可通过 [sharedContext] 显式传递额外上下文
     * - 模型默认复用 [fallbackModel]，子代理配置了 [SubAgent.modelId] 时可通过 [modelResolver] 切换
     * - 如果配置了 [SubAgent.outputSchema]，子代理的输出会被校验；校验失败时自动重试一次
     *
     * @return [SubAgentResult] 包含摘要文本和 schema 校验结果
     */
    suspend fun spawn(
        subAgent: SubAgent,
        task: String,
        fallbackProvider: Provider<ProviderSetting>,
        fallbackProviderSetting: ProviderSetting,
        fallbackModel: Model,
        fallbackTools: List<Tool>,
        fallbackMaxSteps: Int = 256,
        sharedContext: String? = null,
        timeoutSeconds: Long? = null,
        modelResolver: ((String) -> Model)? = null,
        onProgress: ((String) -> Unit)? = null,
    ): SubAgentResult {
        val callId = Uuid.random().toString()
        val semaphore = semaphoreFor(subAgent)
        val timeout = timeoutSeconds ?: defaultTimeoutSeconds

        val job = scope.async {
            withPermit(semaphore) {
                runSubAgent(
                    callId = callId,
                    subAgent = subAgent,
                    task = task,
                    fallbackProvider = fallbackProvider,
                    fallbackProviderSetting = fallbackProviderSetting,
                    fallbackModel = fallbackModel,
                    fallbackTools = fallbackTools,
                    fallbackMaxSteps = fallbackMaxSteps,
                    sharedContext = sharedContext,
                    modelResolver = modelResolver,
                    onProgress = onProgress,
                )
            }
        }
        jobs[callId] = job
        try {
            val result = withTimeout(timeout.seconds) { job.await() }
            return result
        } finally {
            jobs.remove(callId)
            activeCounts.compute(subAgent.name) { _, count -> maxOf(0, (count ?: 1) - 1) }
        }
    }

    /**
     * 后台 spawn：不阻塞调用方，子代理完成后通过 [onComplete] 回调。
     *
     * 对齐 Hermes 的后台模式：主代理继续执行，子代理独立运行，完成后回报结果。
     * 适用于并行工作流——同时跑多个子代理，各自完成后汇总。
     *
     * @return [Job] 可用于取消子代理
     */
    fun spawnBackground(
        subAgent: SubAgent,
        task: String,
        fallbackProvider: Provider<ProviderSetting>,
        fallbackProviderSetting: ProviderSetting,
        fallbackModel: Model,
        fallbackTools: List<Tool>,
        fallbackMaxSteps: Int = 256,
        sharedContext: String? = null,
        timeoutSeconds: Long? = null,
        modelResolver: ((String) -> Model)? = null,
        onComplete: (SubAgentResult) -> Unit,
        onError: (Throwable) -> Unit = {},
        onProgress: ((String) -> Unit)? = null,
    ): Job {
        val callId = Uuid.random().toString()
        val semaphore = semaphoreFor(subAgent)
        val timeout = timeoutSeconds ?: defaultTimeoutSeconds

        val job = scope.async {
            withPermit(semaphore) {
                try {
                    val result = withTimeout(timeout.seconds) {
                        runSubAgent(
                            callId = callId,
                            subAgent = subAgent,
                            task = task,
                            fallbackProvider = fallbackProvider,
                            fallbackProviderSetting = fallbackProviderSetting,
                            fallbackModel = fallbackModel,
                            fallbackTools = fallbackTools,
                            fallbackMaxSteps = fallbackMaxSteps,
                            sharedContext = sharedContext,
                            modelResolver = modelResolver,
                            onProgress = onProgress,
                        )
                    }
                    onComplete(result)
                } catch (e: Throwable) {
                    onError(e)
                }
            }
        }
        jobs[callId] = job
        // 清理在 job 完成后自动执行
        scope.launch {
            try {
                job.await()
            } finally {
                jobs.remove(callId)
                activeCounts.compute(subAgent.name) { _, count -> maxOf(0, (count ?: 1) - 1) }
            }
        }
        return job
    }

    /**
     * 批量 spawn：一次提交多个子代理任务，并发执行，返回所有结果。
     *
     * 对齐 Hermes 的 `delegate_task(tasks=[...])` 批量模式。
     * 每个子代理独立运行，上下文互不共享。
     *
     * @return 按输入顺序排列的结果列表
     */
    suspend fun spawnBatch(
        subAgent: SubAgent,
        tasks: List<String>,
        fallbackProvider: Provider<ProviderSetting>,
        fallbackProviderSetting: ProviderSetting,
        fallbackModel: Model,
        fallbackTools: List<Tool>,
        fallbackMaxSteps: Int = 256,
        sharedContext: String? = null,
        timeoutSeconds: Long? = null,
        modelResolver: ((String) -> Model)? = null,
    ): List<SubAgentResult> = tasks.map { task ->
        async {
            spawn(
                subAgent = subAgent,
                task = task,
                fallbackProvider = fallbackProvider,
                fallbackProviderSetting = fallbackProviderSetting,
                fallbackModel = fallbackModel,
                fallbackTools = fallbackTools,
                fallbackMaxSteps = fallbackMaxSteps,
                sharedContext = sharedContext,
                timeoutSeconds = timeoutSeconds,
                modelResolver = modelResolver,
            )
        }
    }.map { it.await() }

    /**
     * 取消指定名称的所有活跃子代理。
     */
    fun cancel(name: String) {
        jobs.entries.filter { it.key.startsWith(name) }.forEach { it.value.cancel() }
    }

    /**
     * 取消所有活跃子代理。
     */
    fun cancelAll() {
        jobs.values.forEach { it.cancel() }
    }

    /**
     * 指定子代理类型的当前活跃实例数。
     */
    fun activeCount(name: String): Int = activeCounts[name] ?: 0

    /**
     * 指定子代理类型的可用并发槽位数。
     */
    fun availablePermits(name: String): Int {
        val sem = semaphores[name] ?: return 0
        return sem.availablePermits
    }

    private suspend fun runSubAgent(
        callId: String,
        subAgent: SubAgent,
        task: String,
        fallbackProvider: Provider<ProviderSetting>,
        fallbackProviderSetting: ProviderSetting,
        fallbackModel: Model,
        fallbackTools: List<Tool>,
        fallbackMaxSteps: Int,
        sharedContext: String?,
        modelResolver: ((String) -> Model)?,
        onProgress: ((String) -> Unit)?,
    ): SubAgentResult {
        activeCounts.compute(subAgent.name) { _, count -> (count ?: 0) + 1 }
        try {
            // 模型解析：子代理配置了 modelId 时尝试切换模型
            val model = if (subAgent.modelId != null && modelResolver != null) {
                modelResolver.invoke(subAgent.modelId)
            } else {
                fallbackModel
            }
            val tools = subAgent.tools.ifEmpty { fallbackTools }
            val maxSteps = subAgent.maxSteps.coerceAtMost(fallbackMaxSteps)

            // 构建子代理的用户消息：task + 可选的 sharedContext
            val taskMessage = if (!sharedContext.isNullOrBlank()) {
                "$task\n\n## Context\n$sharedContext"
            } else {
                task
            }

            // 第一次执行
            val firstResult = executeSubAgentTurn(
                subAgent = subAgent,
                model = model,
                task = taskMessage,
                fallbackProvider = fallbackProvider,
                fallbackProviderSetting = fallbackProviderSetting,
                tools = tools,
                maxSteps = maxSteps,
                onProgress = onProgress,
            )

            // outputSchema 校验 + 失败重试（对齐 Hermes 的 one bounded correction turn）
            val schema = subAgent.outputSchema
            if (schema == null) {
                return SubAgentResult(
                    summary = firstResult,
                    schemaValid = null,
                    schemaErrors = null,
                )
            }

            val validation = validateSchema(firstResult, schema)
            if (validation.isValid) {
                return SubAgentResult(
                    summary = firstResult,
                    schemaValid = true,
                    schemaErrors = null,
                )
            }

            // 校验失败：带着错误信息重试一次
            val retryTask = "$taskMessage\n\n## Output Contract\nYour FINAL response must be ONLY the JSON value that validates against this JSON Schema:\n```json\n${json.encodeToString(JsonObject::class, schema)}\n```\n\nPrevious attempt failed validation:\n/validation_errors\n${validation.errors}\n/validation_errors"
            val retryResult = executeSubAgentTurn(
                subAgent = subAgent,
                model = model,
                task = retryTask,
                fallbackProvider = fallbackProvider,
                fallbackProviderSetting = fallbackProviderSetting,
                tools = tools,
                maxSteps = maxSteps,
                onProgress = onProgress,
            )

            val retryValidation = validateSchema(retryResult, schema)
            return SubAgentResult(
                summary = retryResult,
                schemaValid = retryValidation.isValid,
                schemaErrors = if (retryValidation.isValid) null else retryValidation.errors,
            )
        } finally {
            activeCounts.compute(subAgent.name) { _, count -> maxOf(0, (count ?: 1) - 1) }
        }
    }

    /**
     * 执行一次子代理推理，返回最终文本。
     */
    private suspend fun executeSubAgentTurn(
        subAgent: SubAgent,
        model: Model,
        task: String,
        fallbackProvider: Provider<ProviderSetting>,
        fallbackProviderSetting: ProviderSetting,
        tools: List<Tool>,
        maxSteps: Int,
        onProgress: ((String) -> Unit)?,
    ): String {
        val userMessage = UIMessage.user(task)
        val request = AgentRequest(
            provider = fallbackProvider,
            providerSetting = fallbackProviderSetting,
            messages = listOf(userMessage),
            tools = tools,
            stream = false,
            maxSteps = maxSteps,
        )
        val hooks = SubAgentHooks(
            subAgent = subAgent,
            model = model,
            tools = tools,
            onProgress = onProgress,
        )
        val result = StringBuilder()
        runAgent(request, hooks).collect { event ->
            when (event) {
                is AgentEvent.MessageUpdated -> {
                    val text = event.message.toText()
                    if (text.isNotBlank()) {
                        result.clear()
                        result.append(text)
                        onProgress?.invoke(text)
                    }
                }
                is AgentEvent.Finished -> { /* 最终结果已 captured */ }
                is AgentEvent.Retrying -> { /* ignore */ }
            }
        }
        return result.toString().trim().ifBlank { "(子代理 ${subAgent.name} 未产生输出)" }
    }

    /**
     * 校验子代理输出是否符合 JSON Schema。
     *
     * 对齐 Hermes 的校验逻辑：容忍 JSON 前后的散文文字和代码围栏。
     */
    private fun validateSchema(output: String, schema: JsonObject): SchemaValidation {
        // 尝试从输出中提取 JSON（容忍前后散文和代码围栏）
        val jsonText = extractJson(output) ?: return SchemaValidation(
            isValid = false,
            errors = "Output is not valid JSON. Expected JSON matching schema.",
        )

        return try {
            val jsonElement = json.parseToJsonElement(jsonText)
            validateAgainstSchema(jsonElement, schema)
        } catch (e: Exception) {
            SchemaValidation(
                isValid = false,
                errors = "JSON parse error: ${e.message}",
            )
        }
    }

    /**
     * 从输出中提取 JSON：容忍前后散文、代码围栏。
     */
    private fun extractJson(output: String): String? {
        val trimmed = output.trim()
        // 直接是 JSON
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            // 找到匹配的闭合括号
            val end = findJsonEnd(trimmed, 0)
            if (end >= 0) return trimmed.substring(0, end + 1)
        }
        // 在代码围栏中
        val fenceMatch = Regex("```(?:json)?\\s*\\n?([\\s\\S]*?)```").find(output)
        if (fenceMatch != null) {
            val inner = fenceMatch.groupValues[1].trim()
            return inner
        }
        // 在散文中找 JSON 对象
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

    /**
     * 简化的 JSON Schema 校验：只检查 type 和 required 字段。
     * 生产环境建议使用第三方库（如 json-schema-validator）。
     */
    private fun validateAgainstSchema(element: JsonElement, schema: JsonObject): SchemaValidation {
        val type = schema["type"]?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
        val required = schema["required"]?.let { arr ->
            (arr as? kotlinx.serialization.json.JsonArray).map { (it as? kotlinx.serialization.json.JsonPrimitive).content }
        }

        // type check
        if (type != null) {
            val actualType = when (element) {
                is JsonObject -> "object"
                is kotlinx.serialization.json.JsonArray -> "array"
                is kotlinx.serialization.json.JsonPrimitive -> {
                    when {
                        element.isString -> "string"
                        element.isBoolean -> "boolean"
                        element.isNumber -> "number"
                        element.isNull -> "null"
                        else -> "unknown"
                    }
                }
                else -> "unknown"
            }
            if (actualType != type) {
                return SchemaValidation(false, "Expected type '$type' but got '$actualType'")
            }
        }

        // required check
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

    /**
     * 子代理专用的 hooks：只提供系统提示词，不注入主代理的上下文。
     */
    private class SubAgentHooks(
        subAgent: SubAgent,
        model: Model,
        tools: List<Tool>,
        onProgress: ((String) -> Unit)?,
    ) : AgentHooks {
        private val systemPrompt = subAgent.systemPrompt
        private val toolSystemPrompts: Map<String, String> = tools.associate { tool ->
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
                params = TextGenerationParams(
                    model = model,
                    tools = tools,
                ),
            )
        }

        override suspend fun previewStep(message: UIMessage, newPartsFrom: Int) = message
        override suspend fun finishStep(message: UIMessage, newPartsFrom: Int) = message
        override suspend fun pendingParts() = emptyList<UIMessagePart>()
        override suspend fun shouldPause(message: UIMessage) = false
    }
}

/**
 * JSON Schema 校验结果。
 */
private data class SchemaValidation(
    val isValid: Boolean,
    val errors: String?,
)