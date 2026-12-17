package me.rerere.ai.agent

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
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
 *
 * 线程安全：Semaphore 和 ConcurrentHashMap 保证多协程并发下的正确性。
 */
class SubAgentRunner(
    private val scope: CoroutineScope,
    /** 全局默认超时（秒），子代理超过此时间未返回则被取消 */
    private val defaultTimeoutSeconds: Long = 120,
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
     * Spawn 一个子代理去执行 [task]，返回结构化的摘要文本。
     *
     * 对齐 Hermes 的 `delegate_task(goal, context)`：
     * - 子代理在独立上下文中运行，默认只接收 [task]，不携带主代理历史
     * - 可通过 [sharedContext] 显式传递额外上下文
     * - 模型默认复用 [fallbackModel]，子代理配置了 [SubAgent.modelId] 时可通过 [modelResolver] 切换
     *
     * @return 子代理最终回复的文本摘要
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
    ): String {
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
            withTimeout(timeout.seconds) {
                job.await()
            }
        } finally {
            jobs.remove(callId)
            activeCounts.compute(subAgent.name) { _, count -> maxOf(0, (count ?: 1) - 1) }
        }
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
    ): List<String> = tasks.map { task ->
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
    ): String {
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
            val userMessage = UIMessage.user(taskMessage)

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
            val summary = result.toString().trim()
            return summary.ifBlank { "(子代理 ${subAgent.name} 未产生输出)" }
        } finally {
            activeCounts.compute(subAgent.name) { _, count -> maxOf(0, (count ?: 1) - 1) }
        }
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