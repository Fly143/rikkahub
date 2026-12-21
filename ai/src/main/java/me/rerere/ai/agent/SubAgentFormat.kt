package me.rerere.ai.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * 子代理结果的展示工具。
 *
 * 子代理配了 outputSchema 时，最终回复是 JSON（例如写小说的 `{title, body}`）。
 * 直接把这段 JSON 塞进通知标题/摘要里很难看（转义换行、引号、一长串），
 * 所以在这里统一格式化：能解析成 JSON 就挑字段可读地展开，解析不了就原样返回。
 *
 * 纯展示层，不参与校验、也不改模型行为。
 */
private val displayJson = Json { ignoreUnknownKeys = true }

/** 结果里适合当标题的字段，按优先级 */
private val HEADLINE_KEYS = listOf("title", "name", "headline", "subject", "summary", "topic")

/** 从子代理结果里挑一个短标题；不是 JSON 对象或没有合适字段时返回 null */
fun subAgentResultHeadline(raw: String): String? {
    val obj = runCatching { displayJson.parseToJsonElement(raw.trim()).jsonObject }.getOrNull()
        ?: return null
    HEADLINE_KEYS.forEach { key ->
        val value = (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
        if (!value.isNullOrBlank()) return value.take(60)
    }
    // 没有标题类字段时，退而取第一个非空字符串字段
    obj.values.forEach { value ->
        val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
        if (!text.isNullOrBlank()) return text.take(60)
    }
    return null
}

/**
 * 子代理结果的可读形式：JSON 对象按字段展开成 `【字段】值`，其余原样返回。
 * 用于通知正文、工作流摘要这类给人看的地方。
 */
fun subAgentResultForDisplay(raw: String): String {
    val trimmed = raw.trim()
    if (!trimmed.startsWith("{")) return raw
    val obj = runCatching { displayJson.parseToJsonElement(trimmed).jsonObject }.getOrNull()
        ?: return raw
    if (obj.isEmpty()) return raw
    return buildString {
        obj.forEach { (key, value) ->
            val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: value.toString()
            if (text.isBlank()) return@forEach
            appendLine("【$key】")
            appendLine(text.trim())
            appendLine()
        }
    }.trim().ifBlank { raw }
}
