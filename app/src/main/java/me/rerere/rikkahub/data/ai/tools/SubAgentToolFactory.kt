package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.agent.SubAgent
import me.rerere.ai.agent.SubAgentRunner
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart

/**
 * 子代理工具工厂：根据已注册的子代理列表，生成主代理可用的 delegate 工具。
 *
 * 每个已注册的子代理对应一个工具，模型看到的是：
 * - delegate__<name>：调用该子代理执行任务
 *
 * 子代理在独立上下文中运行，只接收 task 参数，不携带主代理历史；
 * 执行完后把结构化摘要作为 tool result 返回。
 */
class SubAgentToolFactory(
    private val runner: SubAgentRunner,
    private val subAgents: List<SubAgent>,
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
                append("The sub-agent will work independently and return a summary. ")
                append("Use this for tasks that benefit from focused, isolated execution.")
            },
            systemPrompt = { _, _ ->
                buildString {
                    appendLine("**Sub-Agents**")
                    appendLine("You have access to the following sub-agents. Use the `delegate__<name>` tool to delegate tasks.")
                    subAgents.forEach { agent ->
                        appendLine("  - `delegate__${agent.name}`: ${agent.description}")
                    }
                    appendLine()
                    appendLine("Sub-agents run in isolated context — they don't see your conversation history. ")
                    appendLine("Give them clear, self-contained tasks. They return summaries only.")
                }
            },
            parameters = {
                me.rerere.ai.core.InputSchema.Obj(
                    properties = buildJsonObject {
                        put("task", buildJsonObject {
                            put("type", "string")
                            put("description", "The task for the sub-agent to complete. Be specific and self-contained.")
                        })
                    },
                    required = listOf("task"),
                )
            },
            execute = {
                val task = it.jsonObject["task"]?.jsonPrimitive?.content
                    ?: error("task is required")
                val summary = runner.spawn(
                    subAgent = subAgent,
                    task = task,
                    fallbackProvider = ctx.provider,
                    fallbackProviderSetting = ctx.providerSetting,
                    fallbackModel = ctx.model,
                    fallbackTools = ctx.tools,
                    fallbackMaxSteps = ctx.maxSteps,
                )
                listOf(UIMessagePart.Text(summary))
            },
        )
    }
}