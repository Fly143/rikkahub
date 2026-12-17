package me.rerere.ai.agent

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

/**
 * 子代理运行器：管理子代理的 spawn、并发控制和结果回收。
 *
 * 线程安全：所有状态操作都在 [scope] 的协程上下文中进行；
 * 实例本身不持有可变状态，可以全局单例复用。
 */
class SubAgentRunner(
    private val scope: CoroutineScope,
) {
    /** name -> 当前活跃实例数 */
    private val activeCounts = ConcurrentHashMap<String, Int>()

    /** 子代理调用 id -> Job，用于取消 */
    private val jobs = ConcurrentHashMap<String, Job>()

    /**
     * Spawn 一个子代理去执行 [task]，返回结构化的摘要文本。
     *
     * 子代理在独立的上下文中运行：
     * - 只接收 [task] 作为用户消息，不携带主代理的历史
     * - 使用 [subAgent.tools]（为空时复用 [fallbackTools]）
     * - 模型默认复用主代理的 [fallbackModel]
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
        onProgress: ((String) -> Unit)? = null,
    ): String {
        val callId = Uuid.random().toString()
        val job = scope.async {
            runSubAgent(
                callId = callId,
                subAgent = subAgent,
                task = task,
                fallbackProvider = fallbackProvider,
                fallbackProviderSetting = fallbackProviderSetting,
                fallbackModel = fallbackModel,
                fallbackTools = fallbackTools,
                fallbackMaxSteps = fallbackMaxSteps,
                onProgress = onProgress,
            )
        }
        jobs[callId] = job
        try {
            return job.await()
        } finally {
            jobs.remove(callId)
            activeCounts.compute(subAgent.name) { _, count -> maxOf(0, (count ?: 1) - 1) }
        }
    }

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
     * 当前活跃子代理数量。
     */
    fun activeCount(name: String): Int = activeCounts[name] ?: 0

    private suspend fun runSubAgent(
        callId: String,
        subAgent: SubAgent,
        task: String,
        fallbackProvider: Provider<ProviderSetting>,
        fallbackProviderSetting: ProviderSetting,
        fallbackModel: Model,
        fallbackTools: List<Tool>,
        fallbackMaxSteps: Int,
        onProgress: ((String) -> Unit)?,
    ): String {
        activeCounts.compute(subAgent.name) { _, count -> (count ?: 0) + 1 }
        try {
            val model = fallbackModel
            val tools = subAgent.tools.ifEmpty { fallbackTools }
            val maxSteps = subAgent.maxSteps.coerceAtMost(fallbackMaxSteps)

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