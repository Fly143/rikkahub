package me.rerere.ai.agent

import kotlinx.serialization.Serializable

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
 * @param modelId 模型 ID；为 null 时复用主代理模型。设置后可通过 modelResolver 切换到其他模型（比如考据子代理用便宜模型）
 * @param tools 子代理可用的工具；为空时与主代理共享同一份工具
 * @param maxSteps 子代理最多跑多少步 agent 循环
 * @param maxConcurrent 最多同时跑几个该子代理实例（并发槽位）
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
)