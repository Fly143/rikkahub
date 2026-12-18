package he.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.Job
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.agent.SubAgent
import me.rerere.ai.agent.SubAgentResult
import me.rerere.ai.agent.SubAgentRunner
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart

/**
 * 子代理工具工厂：根据已注册的子代理列表，生成主代理可用的 delegate 工具。
 *
 * 对齐 Hermes 的 delegate_task 设计：
 * - 每个已注册的子代理对应一个工具：delegate__<name>
 * - 子代理在独立上下文中运行，只接收 task，不携带主代理历史
 * - 执行完后把结构化摘要作为 tool result 返回
 * - 支持批量 spawn（对齐 Hermes 的 tasks=[...] 模式）
 * - 支持 outputSchema（对齐 Hermes 的结构化输出校验）
 */
class SubAgentToolFactory(
    private val runner: SubAgentRunner,
    private val subAgents: List<SubAgent>,
    /** 模型解析器：根据 modelId 返回对应的 Model。为 null 时子代理复用主代理模型。 */
    private val modelResolver: ((String) -> Model)? = null,
) {
    /**
     * 运行时上下文：每次 createTools 调用时传入，包含当次对话的模型、provider 和工具列表。
     */
    data class Context(
        val provider: Provider<ProviderSetting>,
        val providerSetting: ProviderSetting,
        val model: Model,
        val tools: List<Tool>,
        val maxSteps: Int = 256,
    )

    fun createTools(ctx: Context): List<Tool> {
        if (subAgents.isEmpty()) return emptyList()
        return subAgents.map { subAgent -> createDelegateTool(subAgent, ctx) }
    }

    private fun createDelegateTool(subAgent: SubAgent, ctx: Context): Tool {
        return Tool(
            name = "delegate__${subAgent.name}",
            description = buildString {
                append(subAgent.description)
                appendLine()
                append("Use this tool to delegate a task to the '${subAgent.name}' sub-agent. ")
                append("The sub-agent works independently and returns a summary. ")
                append("Ideal for research, review, and other focused sub-tasks.")
            },
            systemPrompt = { _, _ ->
                buildString {
                    appendLine("**Sub-Agents**")
                    appendLine("You have the following sub-agents available. Use `delegate__<name>` to delegate tasks.")
                    subAgents.forEach { agent ->
                        appendLine("  - `delegate__${agent.name}`: ${agent.description}")
                    }
                    appendLine()
                    appendLine("Sub-agents run in isolated context — they don't see your conversation history. ")
                    appendLine("Give clear, self-contained tasks. They return summaries only.")
                }
            },
            parameters = {
                me.rerere.ai.core.InputSchema.Obj(
                    properties = buildJsonObject {
                        put("task", buildJsonObject {
                            put("type", "string")
                            put("description", "The task for the sub-agent. Be specific and self-contained.")
                        })
                        put("shared_context", buildJsonObject {
                            put("type", "string")
                            put("description", "Optional context to share with the sub-agent. Keep it concise.")
                        })
                    },
                    required = listOf("task"),
                )
            },
            execute = {
                val task = it.jsonObject["task"]?.jsonPrimitive?.content
                    ?: error("task is required")
                val sharedContext = it.jsonObject["shared_context"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                val result = runner.spawn(
                    subAgent = subAgent,
                    task = task,
                    fallbackProvider = ctx.provider,
                    fallbackProviderSetting = ctx.providerSetting,
                    fallbackModel = ctx.model,
                    fallbackTools = ctx.tools,
                    fallbackMaxSteps = ctx.maxSteps,
                    sharedContext = sharedContext,
                    modelResolver = modelResolver,
                )
                buildString {
                    appendLine(result.summary)
                    if (result.schemaValid == false) {
                        appendLine()
                        appendLine("[schema validation failed]")
                        result.schemaErrors?.let { appendLine(it) }
                    }
                }.let { listOf(UIMessagePart.Text(it)) }
            },
        )
    }
}