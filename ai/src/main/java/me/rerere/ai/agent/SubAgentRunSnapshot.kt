package me.rerere.ai.agent

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import kotlin.uuid.Uuid

/**
 * 子代理工作流快照：运行结束后序列化进工具 metadata，
 * 这样即使内存里的实时缓存被清、甚至重开对话/重启 App，点进工具详情仍能看到子代理执行过程。
 */
@Serializable
data class SubAgentRunSnapshot(
    val messages: List<SnapshotMessage> = emptyList(),
)

/** 把快照还原成消息，交给主聊天的渲染组件展示 */
fun snapshotToMessages(snapshot: SubAgentRunSnapshot): List<UIMessage> = snapshot.messages.mapIndexed { mi, sm ->
    UIMessage(
        id = Uuid.random(),
        role = runCatching { MessageRole.valueOf(sm.role) }.getOrDefault(MessageRole.ASSISTANT),
        parts = sm.parts.mapIndexed { pi, p ->
            when (p.type) {
                "text" -> UIMessagePart.Text(p.text ?: "")
                "reasoning" -> UIMessagePart.Reasoning(reasoning = p.text ?: "")
                "tool" -> UIMessagePart.Tool(
                    toolCallId = "sub-$mi-$pi",
                    toolName = p.toolName ?: "",
                    input = p.input ?: "",
                    output = if (p.output.isNullOrEmpty()) emptyList() else listOf(UIMessagePart.Text(p.output)),
                )
                else -> null
            }
        }.filterNotNull(),
    )
}

/** 把运行过程中累积的助手消息转成可持久化的快照 */
fun buildRunSnapshot(messages: List<UIMessage>): SubAgentRunSnapshot = SubAgentRunSnapshot(
    messages = messages.map { msg ->
        SnapshotMessage(
            role = msg.role.name,
            parts = msg.parts.mapNotNull { part ->
                when (part) {
                    is UIMessagePart.Text -> SnapshotPart(type = "text", text = part.text)
                    is UIMessagePart.Reasoning -> SnapshotPart(type = "reasoning", text = part.reasoning)
                    is UIMessagePart.Tool -> SnapshotPart(
                        type = "tool",
                        toolName = part.toolName,
                        input = part.input,
                        output = part.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text },
                    )
                    else -> null
                }
            },
        )
    },
)

@Serializable
data class SnapshotMessage(
    val role: String,
    val parts: List<SnapshotPart>,
)

@Serializable
data class SnapshotPart(
    val type: String,
    /** type = text / reasoning 时用 */
    val text: String? = null,
    /** type = tool 时用 */
    val toolName: String? = null,
    val input: String? = null,
    val output: String? = null,
    /** 其余未知部件的元数据 */
    val metadata: JsonObject? = null,
)
