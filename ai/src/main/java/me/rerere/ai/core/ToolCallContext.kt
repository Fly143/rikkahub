package me.rerere.ai.core

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * 当前正在执行的工具调用 id。
 *
 * 工具执行时通过协程上下文拿到自己的 toolCallId（工具签名里没有这个参数），
 * 用于「后台子代理结束后把结果回填到原工具消息」这类需要精确定位工具调用的场景，
 * 避免按入参匹配导致重复调用时匹配错。
 */
class ToolCallIdContext(val toolCallId: String) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ToolCallIdContext>
}

/** 取当前工具调用的 id；不在工具执行上下文里时为 null */
val CoroutineContext.toolCallIdOrNull: String?
    get() = this[ToolCallIdContext]?.toolCallId
