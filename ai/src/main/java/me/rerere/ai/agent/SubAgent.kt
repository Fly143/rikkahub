package me.rerere.ai.agent

import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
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
 * @param modelId 模型 ID（匹配 Model.id 或 Model.modelId）；为 null 时复用主代理模型
 * @param tools 子代理可用的工具；为空时与主代理共享同一份工具
 * @param maxSteps 子代理最多跑多少步 agent 循环
 * @param maxConcurrent 最多同时跑几个该子代理实例（并发槽位）
 * @param outputSchema 可选的 JSON Schema，约束子代理的输出格式
 */
data class SubAgent(
    val name: String,
    val description: String,
    val systemPrompt: String,
    val modelId: String? = null,
    val tools: List<Tool> = emptyList(),
    val maxSteps: Int = 256,
    val maxConcurrent: Int = 4,
    val outputSchema: JsonObject? = null,
)

/**
 * 一次子代理运行的目标环境：用哪个 provider/模型、能用哪些工具、最多几步。
 *
 * 主代理默认用一份 [SubAgentTarget]（主对话的 provider/模型/工具）；
 * 子代理配置了 modelId 时由调用方解析出另一份 target 传进来，即可实现换模型。
 */
data class SubAgentTarget(
    val provider: Provider<ProviderSetting>,
    val providerSetting: ProviderSetting,
    val model: Model,
    val tools: List<Tool>,
    val maxSteps: Int = 256,
    /**
     * 生成参数：默认继承主代理的设置（温度、maxTokens、思考级别、自定义请求头/体）。
     * 子代理不能只给 model + tools，否则会退回全默认值（reasoningLevel=OFF 等），
     * 请求体和主代理不一致，某些 provider 会拒绝或表现异常。
     *
     * 注意 [customHeaders] / [customBody] 只放**助手级**的；模型级的在请求时按 [model] 现取
     * （见 SubAgentHooks.prepareStep）。这样换模型——助手里配的子代理模型，或 delegate_task 的
     * model 参数——不会把主模型的自定义头/体发到另一个供应商。
     */
    val temperature: Float? = null,
    val topP: Float? = null,
    val maxTokens: Int? = null,
    val reasoningLevel: ReasoningLevel = ReasoningLevel.OFF,
    val customHeaders: List<CustomHeader> = emptyList(),
    val customBody: List<CustomBody> = emptyList(),
)

/**
 * 子代理的执行结果。
 *
 * - `summary`：子代理的最终回复文本
 * - `schemaValid`：是否通过 outputSchema 校验（null 表示未配置 schema）
 * - `schemaErrors`：校验失败时的错误信息
 */
data class SubAgentResult(
    val summary: String,
    val schemaValid: Boolean?,
    val schemaErrors: String?,
)
