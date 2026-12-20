package he.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.agent.SubAgent
import me.rerere.ai.agent.SubAgentResult
import me.rerere.ai.agent.SubAgentRunner
import me.rerere.ai.agent.SubAgentTarget
import me.rerere.ai.agent.SubAgentRunSnapshot
import me.rerere.ai.agent.buildRunSnapshot
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolCallIdContext
import me.rerere.ai.core.toolCallIdOrNull
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import he.rerere.rikkahub.data.ai.SubAgentApprovalBroker
import he.rerere.rikkahub.data.ai.SubAgentRunStore
import he.rerere.rikkahub.utils.JsonInstant
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/**
 * 子代理工具工厂，对齐 Hermes 的 delegate_task 模型：**一个通用 `delegate_task`**，
 * 而不是预定义一堆命名专家。模型每次调用现传 goal/context，派一个全新通用子代理。
 *
 * 支持：
 * - `delegate_task(goal, context)`：单任务
 * - `delegate_task(tasks=[{goal, context}])`：批量并行
 * - `delegate_task(..., output_schema=...)`：结构化输出契约（校验失败自动重试）
 * - `delegate_task(..., model=...)`：指定子代理用的模型
 * - `delegate_task(..., background=true)`：后台 fire-and-forget，稍后用 `delegate_results` 取回
 */
class SubAgentToolFactory(
    private val runner: SubAgentRunner,
    private val providerManager: ProviderManager,
    /** 根据 modelId 解析出 (Model, ProviderSetting)；为 null 或解析不到时复用主代理模型 */
    private val resolveModelById: ((String) -> Pair<Model, ProviderSetting>?)? = null,
    private val approvalBroker: SubAgentApprovalBroker? = null,
    private val defaultMaxConcurrent: Int = 10,
    private val defaultMaxSteps: Int = 256,
) {
    /** 运行时上下文：主代理默认 target（工具列表由 ChatToolFactory 填好）+ 当前对话 id */
    data class Context(
        val target: SubAgentTarget,
        val conversationId: String,
    )

    fun createTools(ctx: Context): List<Tool> = listOf(
        createDelegateTaskTool(ctx),
        createResultsTool(ctx),
    )

    /** 每次调用现造一个通用子代理配置（无固定人格） */
    private fun genericSubAgent(outputSchema: JsonObject?): SubAgent = SubAgent(
        name = "delegate",
        description = "",
        systemPrompt = GENERIC_SUBAGENT_PROMPT,
        modelId = null,
        tools = emptyList(),
        maxSteps = defaultMaxSteps,
        maxConcurrent = defaultMaxConcurrent,
        outputSchema = outputSchema,
    )

    private fun resolveTarget(modelId: String?, ctx: Context): SubAgentTarget {
        if (modelId.isNullOrBlank()) return ctx.target
        val resolved = resolveModelById?.invoke(modelId) ?: return ctx.target
        val (model, providerSetting) = resolved
        return ctx.target.copy(
            provider = providerManager.getProviderByType(providerSetting),
            providerSetting = providerSetting,
            model = model,
        )
    }

    private fun approvalHandler(ctx: Context): (suspend (String, String) -> Boolean)? {
        val broker = approvalBroker ?: return null
        return { toolName, input -> broker.request(ctx.conversationId, toolName, input) }
    }

    private fun createDelegateTaskTool(ctx: Context): Tool = Tool(
        name = "delegate_task",
        description = "把一个自包含的任务委派给一个在独立上下文中运行的子代理。默认后台执行：立即返回，主代理可继续对话，完成后结果会自动发到本对话。" +
            "返回后立即结束本轮，不要轮询 delegate_results。" +
            "可传 goal 单个任务，或 tasks 数组并行跑多个；子代理看不到你的对话历史。",
        systemPrompt = { _, _ ->
            buildString {
                appendLine("**Sub-Agent（delegate_task）**")
                appendLine("需要时用 `delegate_task` 把任务派给子代理，它在独立上下文运行、只回摘要，你看不到它的中间过程。")
                appendLine("- 单任务：`delegate_task(goal=..., context=...)`")
                appendLine("- 并行批处理：`delegate_task(tasks=[{goal, context}, ...])`")
                appendLine("- 结构化输出：加 `output_schema`（JSON Schema），子代理最终回复必须是符合它的 JSON")
                appendLine("- 换模型：加 `model`（模型 id）")
                appendLine("- 后台：加 `background=true` 立即返回，之后用 `delegate_results` 取回结果")
                appendLine("任务要自包含，因为子代理不知道你们之前聊了什么。")
            }
        },
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("goal", buildJsonObject {
                        put("type", "string")
                        put("description", "单个任务目标。与 tasks 二选一。")
                    })
                    put("context", buildJsonObject {
                        put("type", "string")
                        put("description", "给子代理的补充上下文（配合 goal 使用）。")
                    })
                    put("tasks", buildJsonObject {
                        put("type", "array")
                        put("description", "并行执行的多个任务，每项形如 {goal, context}。与 goal 二选一。")
                        put("items", buildJsonObject {
                            put("type", "object")
                            put("properties", buildJsonObject {
                                put("goal", buildJsonObject { put("type", "string") })
                                put("context", buildJsonObject { put("type", "string") })
                            })
                            put("required", buildJsonObject {})
                        })
                    })
                    put("output_schema", buildJsonObject {
                        put("type", "object")
                        put("description", "可选 JSON Schema，约束子代理最终输出（仅单任务生效）。")
                    })
                    put("model", buildJsonObject {
                        put("type", "string")
                        put("description", "可选，子代理使用的模型 id。省略则复用主代理模型。")
                    })
                    put("background", buildJsonObject {
                        put("type", "boolean")
                        put("description", "（已默认后台，可忽略）")
                    })
                    put("wait", buildJsonObject {
                        put("type", "boolean")
                        put("description", "默认 false：后台执行并立即返回，结果稍后自动发到对话。传 true 则同步等待结果并返回完整工作流。")
                    })
                }
            )
        },
        execute = {
            val obj = it.jsonObject
            val modelId = (obj["model"] as? JsonPrimitive)?.contentOrNull
            val target = resolveTarget(modelId, ctx)
            val background = (obj["background"] as? JsonPrimitive)?.contentOrNull?.toBoolean()
            val outputSchema = obj["output_schema"] as? JsonObject
            val context = (obj["context"] as? JsonPrimitive)?.contentOrNull?.takeIf { s -> s.isNotBlank() }
            val goal = (obj["goal"] as? JsonPrimitive)?.contentOrNull?.takeIf { s -> s.isNotBlank() }

            val taskList = parseTasks(obj["tasks"])
            // 子代理工作流缓存 key：工具入参与渲染器 arguments 都是同一份解析结果，toString 一致即可对上
            val runKey = obj.toString().hashCode().toString()

            // 收集子代理每一步消息，结束后序列化成快照写进工具 metadata，重开对话也能看到工作流
            val collectors = java.util.Collections.synchronizedMap(LinkedHashMap<String, MutableList<UIMessage>>())
            fun collector(key: String): MutableList<UIMessage> =
                collectors.computeIfAbsent(key) { java.util.Collections.synchronizedList(mutableListOf()) }
            fun onMessage(key: String, msg: UIMessage) {
                SubAgentRunStore.update(key, msg)
                val list = collector(key)
                synchronized(list) {
                    val idx = list.indexOfFirst { it.id == msg.id }
                    if (idx >= 0) list[idx] = msg else list.add(msg)
                }
            }
            fun snapshotMetadata(): JsonObject? {
                if (collectors.isEmpty()) return null
                val runs = buildJsonObject {
                    collectors.forEach { (k, list) ->
                        val snapshot = synchronized(list) { buildRunSnapshot(list.toList()) }
                        put(k, JsonInstant.encodeToJsonElement(SubAgentRunSnapshot.serializer(), snapshot))
                    }
                }
                return buildJsonObject { put("subagent_runs", runs) }
            }

            val wait = (obj["wait"] as? JsonPrimitive)?.contentOrNull?.toBoolean() ?: false

            when {
                // 默认后台（对齐 Hermes）：立即返回 handle，主代理可以继续对话，完成后自动回投
                !wait && taskList.isNotEmpty() -> {
                    val subAgent = genericSubAgent(null)
                    val onApproval = approvalHandler(ctx)
                    taskList.forEachIndexed { i, t ->
                        runner.spawnBackground(
                            conversationId = ctx.conversationId,
                            subAgent = subAgent,
                            task = t,
                            target = target,
                            onApproval = onApproval,
                            onMessage = { msg -> onMessage("$runKey#$i", msg) },
                        )
                    }
                    listOf(UIMessagePart.Text("已派出 ${taskList.size} 个后台子代理。本轮到此结束即可，不要轮询；结果完成后会自动发到本对话。"))
                }
                !wait && goal != null -> {
                    val fullTask = taskWithContext(goal, context)
                    runner.spawnBackground(
                        conversationId = ctx.conversationId,
                        subAgent = genericSubAgent(outputSchema),
                        task = fullTask,
                        target = target,
                        onApproval = approvalHandler(ctx),
                        onMessage = { msg -> onMessage(runKey, msg) },
                        inputJson = obj.toString(),
                        toolCallId = kotlin.coroutines.coroutineContext.toolCallIdOrNull,
                        runKey = runKey,
                    )
                    listOf(UIMessagePart.Text("已在后台派出子代理。本轮到此结束即可，不要轮询 delegate_results；结果完成后会自动发到本对话。"))
                }
                // wait=true：同步等结果，返回时把工作流快照写进 metadata
                taskList.isNotEmpty() -> {
                    val subAgent = genericSubAgent(null)
                    val onApproval = approvalHandler(ctx)
                    val results = coroutineScope {
                        taskList.mapIndexed { i, t ->
                            async {
                                runner.spawn(
                                    subAgent = subAgent,
                                    task = t,
                                    target = target,
                                    onApproval = onApproval,
                                    onMessage = { msg -> onMessage("$runKey#$i", msg) },
                                )
                            }
                        }.awaitAll()
                    }
                    listOf(UIMessagePart.Text(formatBatch(taskList, results), metadata = snapshotMetadata()))
                }
                goal != null -> {
                    val fullTask = taskWithContext(goal, context)
                    val result = runner.spawn(
                        subAgent = genericSubAgent(outputSchema),
                        task = fullTask,
                        target = target,
                        onApproval = approvalHandler(ctx),
                        onMessage = { msg -> onMessage(runKey, msg) },
                    )
                    listOf(UIMessagePart.Text(formatResult(result), metadata = snapshotMetadata()))
                }
                else -> listOf(UIMessagePart.Text("错误：需要 goal 或 tasks 之一"))
            }
        },
    )

    private fun createResultsTool(ctx: Context): Tool = Tool(
        name = "delegate_results",
        description = "取回已完成的后台子代理结果；若仍有任务在运行会报告进度。注意：后台结果完成后也会自动发送到本对话。",
        parameters = { InputSchema.Obj(properties = buildJsonObject {}) },
        execute = {
            val results = runner.takeBackgroundResults(ctx.conversationId)
            val pending = runner.pendingBackgroundCount(ctx.conversationId)
            val text = when {
                results.isEmpty() && pending > 0 ->
                    "后台子代理仍在运行（${pending} 个任务未完成）。不要再轮询了，结果完成后会自动发送到本对话。"
                results.isEmpty() -> "当前没有后台子代理任务。"
                else -> buildString {
                    results.forEach { r ->
                        appendLine("### 后台子代理")
                        appendLine("任务：${r.task}")
                        val err = r.error
                        val res = r.result
                        if (err != null) {
                            appendLine("失败：$err")
                        } else if (res != null) {
                            appendLine(formatResult(res))
                        }
                        appendLine()
                    }
                    if (pending > 0) {
                        appendLine()
                        appendLine("（另有 $pending 个后台子代理仍在运行，完成后会自动发送。）")
                    }
                }.trimEnd()
            }
            listOf(UIMessagePart.Text(text))
        },
    )

    private fun parseTasks(element: kotlinx.serialization.json.JsonElement?): List<String> {
        val arr = element as? JsonArray ?: return emptyList()
        return arr.mapNotNull { item ->
            when (item) {
                is JsonPrimitive -> item.contentOrNull?.takeIf { s -> s.isNotBlank() }
                is JsonObject -> {
                    val g = (item["goal"] as? JsonPrimitive)?.contentOrNull?.takeIf { s -> s.isNotBlank() }
                    val c = (item["context"] as? JsonPrimitive)?.contentOrNull?.takeIf { s -> s.isNotBlank() }
                    if (g != null) taskWithContext(g, c) else null
                }
                else -> null
            }
        }
    }

    private fun taskWithContext(goal: String, context: String?): String =
        if (context != null) "$goal\n\n## Context\n$context" else goal

    private fun formatResult(result: SubAgentResult): String = buildString {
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
            results.getOrNull(i)?.let { r ->
                appendLine(r.summary)
                if (r.schemaValid == false) {
                    appendLine("[schema 校验未通过]")
                    r.schemaErrors?.let { appendLine(it) }
                }
            }
        }
    }.trimEnd()

    companion object {
        private val GENERIC_SUBAGENT_PROMPT = """
            你是一个被委派执行单个任务的子代理。你没有主对话的历史，只能看到这次给你的任务。
            请独立、专注地把任务做完，然后给出简洁的最终结果。
            如果任务给了 JSON Schema 输出契约，你的最终回复必须只包含符合该 schema 的 JSON 值，不要有多余文字。
        """.trimIndent()
    }
}
