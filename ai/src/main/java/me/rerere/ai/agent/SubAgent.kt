package me.rerere.ai.agent

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * 子代理的配置。
 *
 * 对齐 Hermes 的子代理设计：
 * - 每个子代理有独立的 systemPrompt、工具集和模型偏好
 * - 通过 SubAgentToolFactory 暴露为 delegate__<name> 工具
 * - 子代理在独立上下文中运行，不继承主代理历史
 *
 * @param name 子代理名称，用于工具名前缀（delegate__<name>）和日志
 * @param description 什么时候该用这个子代理，会展示给主代理的模型
 * @param systemPrompt 子代理的系统提示词
 * @param modelId 模型 ID；为 null 时复用主代理模型。设置后可通过 modelResolver 切换到其他模型
 * @param tools 子代理可用的工具；为空时与主代理共享同一份工具
 * @param maxSteps 子代理最多跑多少步 agent 循环
 * @param maxConcurrent 最多同时跑几个该子代理实例（并发槽位）
 * @param outputSchema 可选的 JSON Schema，约束子代理的输出格式。子代理会看到这个 schema 作为输出契约。
 */
@Serializable
data class SubAgent(
    val name: String,
    val description: String,
    val systemPrompt: String,
    val modelId: String? = null,
    val tools: List<Tool> = emptyList(),
    val maxSteps: Int = 64,
    val maxConcurrent: Int = 4,
    val outputSchema: JsonObject? = null,
)

/**
 * 子代理的执行结果。
 *
 * 对齐 Hermes 的 delegate_task 结果格式：
 * - `summary`：子代理的最终回复文本
 * - `schemaValid`：是否通过 outputSchema 校验（null 表示未配置 schema）
 * - `schemaErrors`：校验失败时的错误信息
 */
data class SubAgentResult(
    val summary: String,
    val schemaValid: Boolean?,
    val schemaErrors: String?,
)