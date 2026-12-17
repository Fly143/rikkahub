package me.rerere.ai.agent

import kotlinx.serialization.Serializable
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model

/**
 * 子代理的配置。
 *
 * 子代理是一个独立运行的 agent，拥有自己的上下文、工具集和模型参数。
 * 主代理通过 SubAgentTool 调用子代理，子代理执行完后把结构化摘要返回给主代理。
 *
 * @param name 子代理名称，用于日志和工具调用追踪
 * @param description 什么时候该用这个子代理，会展示给主代理的模型
 * @param systemPrompt 子代理的系统提示词
 * @param modelId 模型 ID；为 null 时复用主代理的模型
 * @param tools 子代理可用的工具；为空时与主代理共享同一份工具
 * @param maxSteps 子代理最多跑多少步 agent 循环
 * @param maxConcurrent 最多同时跑几个该子代理实例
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