package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.agent.SubAgent
import me.rerere.ai.agent.SubAgentResult
import me.rerere.ai.agent.SubAgentRunner
import me.rerere.ai.agent.SubAgentTarget
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart

/**
 * 子代理工具工厂：把已注册的子代理暴露成工具，对齐 Hermes 的 delegate_task 能力。
 *
 * - `delegate__<name>`：单任务或批量（tasks 数组，真正并行）委派
 * - `delegate_background__<name>`：后台 fire-and-forget 启动，结果进队列
 * - `delegate_results`：取回并清空后台已完成的结果
 *
 * 子代理配置了 modelId 时，通过 [resolveModelById] 解析出对应模型/提供商，实现换模型。
 */
class SubAgentToolFactory(
    private val runner: SubAgentRunner,
    private val subAgents: List<SubAgent>,
    private val providerManager: ProviderManager,
    /** 根据 modelId 解析出 (Model, ProviderSetting)；为 null 或解析不到时复用主代理模型 */
    private val resolveModelById: ((String) -> Pair<Model, ProviderSetting>?)? = null,
) {
    /**
     * 运行时上下文：主代理默认 target（工具列表由 ChatToolFactory 填好）+ 当前对话 id。
     */
    data class Context(
        val target: SubAgentTarget,
        val conversationId: String,
    )

    fun createTools(ctx: Context): List<Tool> {
        if (subAgents.isEmpty()) return emptyList()
        return buildList {
            subAgents.forEach { agent ->
                add(createDelegateTool(agent, ctx))
                add(createBackgroundTool(agent, ctx))
            }
            add(createResultsTool(ctx))
        }
    }

    /** 用子代理配置换算出本次运行实际使用的 target（可能换了模型） */
    private fun effectiveTarget(subAgent: SubAgent, ctx: Context): SubAgentTarget {
        val modelId = subAgent.modelId ?: return ctx.target
        val resolved = resolveModelById?.invoke(modelId) ?: return ctx.target
        val (model, providerSetting) = resolved
        return ctx.target.copy(
            provider = providerManager.getProviderByType(providerSetting),
            providerSetting = providerSetting,
            model = model,
        )
    }

    private fun createDelegateTool(subAgent: SubAgent, ctx: Context): Tool = Tool(
        name = "delegate__${subAgent.name}",
        description = buildString {
            append(subAgent.description)
            appendLine()
            append("委派任务给 '${subAgent.name}' 子代理。可传单个 task，或传 tasks 数组并行跑多个；")
            append("子代理在独立上下文中运行，只返回摘要。")
        },
        systemPrompt = { _, _ ->
            buildString {
                appendLine("**Sub-Agents（子代理）**")
                appendLine("可用子代理，用 `delegate__<name>` 委派；并行多任务用 tasks 数组；后台用 delegate_background__<name>，之后用 delegate_results 取回：")
                subAgents.forEach { agent ->
                    appendLine("  - `delegate__${agent.name}`: ${agent.description}")
                }
                appendLine("子代理看不到你的对话历史，任务要自包含；只返回摘要。")
            }
        },
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("task", buildJsonObject {
                        put("type", "string")
                        put("description", "单个任务。与 tasks 二选一。")
                    })
                    put("tasks", buildJsonObject {
                        put("type", "array")
                        put("items", buildJsonObject { put("type", "string") })
                        put("description", "并行执行的多个任务，各自独立上下文。与 task 二选一。")
                    })
                    put("shared_context", buildJsonObject {
                        put("type", "string")
                        put("description", "可选，给子代理的补充上下文，保持简洁。")
                    })
                }
            )
        },
        execute = {
            val obj = it.jsonObject
            val sharedContext = (obj["shared_context"] as? JsonPrimitive)?.contentOrNull?.takeIf { s -> s.isNotBlank() }
            val tasks = (obj["tasks"] as? JsonArray)
                ?.mapNotNull { e -> (e as? JsonPrimitive)?.contentOrNull?.takeIf { s -> s.isNotBlank() } }
                .orEmpty()
            val singleTask = (obj["task"] as? JsonPrimitive)?.contentOrNull?.takeIf { s -> s.isNotBlank() }
            val target = effectiveTarget(subAgent, ctx)

            when {
                tasks.isNotEmpty() -> {
                    val results = runner.spawnBatch(subAgent, tasks, target, sharedContext)
                    listOf(UIMessagePart.Text(formatBatch(tasks, results)))
                }
                singleTask != null -> {
                    val result = runner.spawn(subAgent, singleTask, target, sharedContext)
                    listOf(UIMessagePart.Text(formatResult(subAgent.name, result)))
                }
                else -> listOf(UIMessagePart.Text("错误：task 或 tasks 至少提供一个"))
            }
        },
    )

    private fun createBackgroundTool(subAgent: SubAgent, ctx: Context): Tool = Tool(
        name = "delegate_background__${subAgent.name}",
        description = "在后台启动 '${subAgent.name}' 子代理执行任务，立即返回。完成后用 delegate_results 取回结果。",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("task", buildJsonObject {
                        put("type", "string")
                        put("description", "要在后台执行的任务。")
                    })
                    put("shared_context", buildJsonObject {
                        put("type", "string")
                        put("description", "可选补充上下文。")
                    })
                },
                required = listOf("task")
            )
        },
        execute = {
            val obj = it.jsonObject
            val task = (obj["task"] as? JsonPrimitive)?.contentOrNull
            if (task.isNullOrBlank()) {
                listOf(UIMessagePart.Text("错误：task 必填"))
            } else {
                val sharedContext = (obj["shared_context"] as? JsonPrimitive)?.contentOrNull?.takeIf { s -> s.isNotBlank() }
                runner.spawnBackground(
                    conversationId = ctx.conversationId,
                    subAgent = subAgent,
                    task = task,
                    target = effectiveTarget(subAgent, ctx),
                    sharedContext = sharedContext,
                )
                listOf(UIMessagePart.Text("已在后台启动子代理 '${subAgent.name}'，完成后可用 delegate_results 取回结果。"))
            }
        },
    )

    private fun createResultsTool(ctx: Context): Tool = Tool(
        name = "delegate_results",
        description = "取回并清空所有已完成的后台子代理结果。没有已完成结果时返回提示。",
        parameters = { InputSchema.Obj(properties = buildJsonObject {}) },
        execute = {
            val results = runner.takeBackgroundResults(ctx.conversationId)
            val text = if (results.isEmpty()) {
                "当前没有已完成的后台子代理结果。"
            } else {
                buildString {
                    results.forEach { r ->
                        appendLine("### 后台子代理 ${r.subAgentName}")
                        appendLine("任务：${r.task}")
                        if (r.error != null) {
                            appendLine("失败：${r.error}")
                        } else if (r.result != null) {
                            appendLine(formatResult(r.subAgentName, r.result))
                        }
                        appendLine()
                    }
                }.trimEnd()
            }
            listOf(UIMessagePart.Text(text))
        },
    )

    private fun formatResult(name: String, result: SubAgentResult): String = buildString {
        appendLine("### 子代理 $name 结果")
        appendLine(result.summary)
        if (result.schemaValid == false) {
            appendLine()
            appendLine("[schema 校验未通过]")
            result.schemaErrors?.let { appendLine(it) }
        }
    }.trimEnd()

    private fun formatBatch(tasks: List<String>, results: List<SubAgentResult>): String = buildString {
        appendLine("### 批量委派结果（${results.size} 项，并行）")
        tasks.forEachIndexed { i, task ->
            appendLine()
            appendLine("**[${i + 1}] ${task.take(80)}**")
            val r = results.getOrNull(i)
            if (r != null) {
                appendLine(r.summary)
                if (r.schemaValid == false) {
                    appendLine("[schema 校验未通过]")
                    r.schemaErrors?.let { appendLine(it) }
                }
            }
        }
    }.trimEnd()
}
