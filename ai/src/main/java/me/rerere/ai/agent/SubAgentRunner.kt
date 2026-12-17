package me.rerere.ai.agent

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
 * - 并发控制：每种子代理类型独立 Semaphore，防止资源耗尽
 * - 超时保护：全局默认超时 + 按需覆盖
 * - 上下文隔离：默认不继承主代理历史，可通过 sharedContext 显式传递
 * - 批量 spawn：一次 spawn 多个子代理
 * - outputSchema：JSON Schema 约束输出，校验失败自动重试一次
 * - 后台模式：fire-and-forget spawn
 */
class SubAgentRunner(
    private val scope: CoroutineScope,
    private val defaultTimeoutSeconds: Long = 120,
    private val json: Json = Json { ignoreUnknownKeys = true },
) {
    private val semaphores = ConcurrentHashMap<String, Semaphore>()
    private val jobs = ConcurrentHashMap<String, Job>()
    private val activeCounts = ConcurrentHashMap<String, Int>()

    private fun semaphoreFor(subAgent: SubAgent): Semaphore {
        return semaphores.getOrPut(subAgent.name) {
            Semaphore(subAgent.maxConcurrent)
        }
    }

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
            semaphore.withPermit {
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
            semaphore.withPermit {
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
        scope.async {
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

    fun cancel(name: String) {
        jobs.entries.filter { it.key.startsWith(name) }.forEach { it.value.cancel() }
    }

    fun cancelAll() {
        jobs.values.forEach { it.cancel() }
    }

    fun activeCount(name: String): Int = activeCounts[name] ?: 0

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
            val model = if (subAgent.modelId != null && modelResolver != null) {
                modelResolver.invoke(subAgent.modelId)
            } else {
                fallbackModel
            }
            val tools = subAgent.tools.ifEmpty { fallbackTools }
            val maxSteps = subAgent.maxSteps.coerceAtMost(fallbackMaxSteps)

            val taskMessage = if (!sharedContext.isNullOrBlank()) {
                "$task\n\n## Context\n$sharedContext"
            } else {
                task
            }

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

            val retryTask = buildString {
                append(taskMessage)
                appendLine()
                appendLine("## Output Contract")
                append("Your FINAL response must be ONLY the JSON value that validates against this JSON Schema:")
                appendLine("```json")
                append(json.encodeToString(schema))
                appendLine("```")
                appendLine()
                appendLine("Previous attempt failed validation:")
                appendLine("/validation_errors")
                appendLine(validation.errors ?: "Unknown error")
                appendLine("/validation_errors")
            }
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
                is AgentEvent.Finished -> {}
                is AgentEvent.Retrying -> {}
            }
        }
        return result.toString().trim().ifBlank { "(子代理 ${subAgent.name} 未产生输出)" }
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
            SchemaValidation(
                isValid = false,
                errors = "JSON parse error: ${e.message}",
            )
        }
    }

    private fun extractJson(output: String): String? {
        val trimmed = output.trim()
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            val end = findJsonEnd(trimmed, 0)
            if (end >= 0) return trimmed.substring(0, end + 1)
        }
        val fenceMatch = Regex("```(?:json)?\\s*\\n?([\\s\\S]*?)```").find(output)
        if (fenceMatch != null) {
            return fenceMatch.groupValues[1].trim()
        }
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
                        content.toLongOrNull() != null -> "number"
                        content == "null" -> "null"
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
        private val model: Model,
        private val tools: List<Tool>,
        private val onProgress: ((String) -> Unit)?,
    ) : AgentHooks {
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

private data class SchemaValidation(
    val isValid: Boolean,
    val errors: String?,
)