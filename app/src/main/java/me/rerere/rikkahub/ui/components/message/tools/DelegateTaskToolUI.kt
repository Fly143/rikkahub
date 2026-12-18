package he.rerere.rikkahub.ui.components.message.tools

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import he.rerere.rikkahub.data.ai.SubAgentRunStore
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

/**
 * delegate_task 的渲染器：把子代理的工作流（每步推理/文本/工具调用与输出）展示出来，
 * 让子代理像主代理一样可见，而不是只有一个转圈的 delegate_task。
 */
object DelegateTaskToolUI : ToolUIRenderer {
    override val toolName: String = "delegate_task"

    private fun runKey(context: ToolUIContext): String = context.arguments.toString().hashCode().toString()

    private fun messages(context: ToolUIContext, runs: Map<String, UIMessage>): List<UIMessage> {
        val key = runKey(context)
        runs[key]?.let { return listOf(it) }
        return runs.entries
            .filter { it.key.startsWith("$key#") }
            .sortedBy { it.key.substringAfterLast('#').toIntOrNull() ?: 0 }
            .map { it.value }
    }

    @Composable
    override fun title(context: ToolUIContext): String {
        val goal = context.arguments.getStringContent("goal")
        return "子代理 · " + (goal?.take(40) ?: "多任务")
    }

    override fun hasSummary(context: ToolUIContext): Boolean = true

    @Composable
    override fun Summary(context: ToolUIContext) {
        val runs by SubAgentRunStore.runs.collectAsStateWithLifecycle()
        val msgs = messages(context, runs)
        val toolCount = msgs.sumOf { m -> m.parts.count { it is UIMessagePart.Tool } }
        val text = if (context.loading) {
            "子代理工作中… 已调用工具 $toolCount 次"
        } else {
            "子代理已完成 · 共调用工具 $toolCount 次"
        }
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }

    @Composable
    override fun Preview(context: ToolUIContext, onDismissRequest: () -> Unit) {
        val runs by SubAgentRunStore.runs.collectAsStateWithLifecycle()
        val msgs = messages(context, runs)
        Column(
            modifier = Modifier
                .fillMaxHeight(0.8f)
                .fillMaxWidth()
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(text = "子代理工作流", style = MaterialTheme.typography.headlineSmall)

            val goal = context.arguments.getStringContent("goal")
            val ctxText = context.arguments.getStringContent("context")
            if (!goal.isNullOrBlank()) {
                Text(text = "任务：${goal.take(300)}", style = MaterialTheme.typography.bodySmall)
            }
            if (!ctxText.isNullOrBlank()) {
                Text(text = "上下文：${ctxText.take(300)}", style = MaterialTheme.typography.bodySmall)
            }

            if (msgs.isEmpty()) {
                Text(text = "等待子代理输出…", style = MaterialTheme.typography.bodySmall)
            }

            msgs.forEachIndexed { idx, msg ->
                if (msgs.size > 1) {
                    Text(text = "任务 ${idx + 1}", style = MaterialTheme.typography.titleSmall)
                }
                msg.parts.forEach { part ->
                    when (part) {
                        is UIMessagePart.Reasoning -> {
                            val r = part.reasoning.trim()
                            if (r.isNotEmpty()) {
                                Text(
                                    text = r,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 6,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        is UIMessagePart.Text -> {
                            val t = part.text.trim()
                            if (t.isNotEmpty()) {
                                Text(text = t, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                        is UIMessagePart.Tool -> {
                            val out = part.output
                                .filterIsInstance<UIMessagePart.Text>()
                                .joinToString("\n") { it.text }
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(text = "工具 ${part.toolName}", style = MaterialTheme.typography.titleSmall)
                                if (part.input.isNotBlank()) {
                                    Text(
                                        text = part.input.take(400),
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = FontFamily.Monospace,
                                    )
                                }
                                if (out.isNotBlank()) {
                                    Text(
                                        text = out.take(600),
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                        else -> {}
                    }
                }
            }
        }
    }
}
