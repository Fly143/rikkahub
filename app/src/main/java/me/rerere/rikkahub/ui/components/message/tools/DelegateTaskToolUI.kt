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
import he.rerere.rikkahub.ui.components.message.MessagePartsBlock
import he.rerere.rikkahub.utils.JsonInstant
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.agent.SubAgentRunSnapshot
import me.rerere.ai.agent.SubAgentRunner
import me.rerere.ai.agent.snapshotToMessages
import me.rerere.ai.agent.subAgentResultForDisplay
import me.rerere.ai.agent.subAgentResultHeadline
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.koin.compose.koinInject

/**
 * delegate_task 的渲染器：把子代理的工作流（每步推理/文本/工具调用与输出）展示出来，
 * 让子代理像主代理一样可见，而不是只有一个转圈的 delegate_task。
 */
object DelegateTaskToolUI {
    /** 后台 delegate_task 的渲染器 */
    val Background = DelegateTaskToolRenderer("delegate_task")
    /** 同步 delegate_task_sync 的渲染器 */
    val Sync = DelegateTaskToolRenderer("delegate_task_sync")
}

class DelegateTaskToolRenderer(
    override val toolName: String,
) : ToolUIRenderer {
    // 工作流从工具 metadata 的 subagent_runs 还原，不依赖 JSON 输出，别被退回默认 JSON 详情
    override val needsJsonOutput: Boolean = false

    private fun runKey(context: ToolUIContext): String =
        // 和工具侧一致：优先用 toolCallId，同一份入参被调用两次也不会串
        context.tool.toolCallId ?: context.arguments.toString().hashCode().toString()

    /** 后台状态按 runKey（批量是 runKey#i）聚合：任一在跑就算在跑 */
    private fun aggregateState(
        states: Map<String, SubAgentRunner.BackgroundState>,
        key: String,
    ): SubAgentRunner.BackgroundState? {
        val own = states[key]
        val batch = states.entries.filter { it.key.startsWith("$key#") }.map { it.value }
        val all = listOfNotNull(own) + batch
        if (all.isEmpty()) return null
        return all.firstOrNull { it.status == "running" }
            ?: all.firstOrNull { it.status == "failed" }
            ?: all.maxByOrNull { it.lastUpdateMs }
    }

    private fun messages(context: ToolUIContext, runs: Map<String, UIMessage>): List<UIMessage> {
        val key = runKey(context)
        val live = buildList {
            runs[key]?.let { add(it) }
            runs.entries
                .filter { it.key.startsWith("$key#") }
                .sortedBy { it.key.substringAfterLast('#').toIntOrNull() ?: 0 }
                .forEach { add(it.value) }
        }
        if (live.isNotEmpty()) return live
        // 实时缓存为空（重开对话/重启 App）时，从工具输出里的快照还原
        return snapshotMessages(context)
    }

    private fun snapshotMessages(context: ToolUIContext): List<UIMessage> {
        val meta = context.tool.output.filterIsInstance<UIMessagePart.Text>().firstOrNull()?.metadata
            ?: return emptyList()
        val runsObj = meta["subagent_runs"] as? JsonObject ?: return emptyList()
        val key = runKey(context)
        val keys = runsObj.keys.filter { it == key || it.startsWith("$key#") }
            .sortedBy { if (it == key) -1 else it.substringAfterLast('#').toIntOrNull() ?: 0 }
        return keys.flatMap { k ->
            val el = runsObj[k] ?: return@flatMap emptyList()
            runCatching {
                JsonInstant.decodeFromJsonElement(SubAgentRunSnapshot.serializer(), el)
            }.map { snapshotToMessages(it) }.getOrDefault(emptyList())
        }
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
        val runner = koinInject<SubAgentRunner>()
        val states by runner.backgroundStates.collectAsStateWithLifecycle()
        val msgs = messages(context, runs)
        val toolCount = msgs.sumOf { m -> m.parts.count { it is UIMessagePart.Tool } }
        val st = aggregateState(states, runKey(context))
        // 内联也带一段子代理最新正文，别只看到"运行中"却看不到它在写什么
        // 结果是 JSON（配了 outputSchema）时挑标题字段，别把转义换行的原文甩出来
        val latestText = msgs.lastOrNull()
            ?.parts
            ?.filterIsInstance<UIMessagePart.Text>()
            ?.joinToString("\n") { it.text }
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?.let { raw -> subAgentResultHeadline(raw) ?: raw.replace("\n", " ").trim() }
        val text = when {
            st?.status == "failed" -> "子代理失败：${st.error ?: "未知错误"}"
            st?.status == "done" -> "子代理已完成 · ${st.stepCount} 步" +
                (latestText?.let { " · ${it.take(60)}" } ?: "")
            st?.status == "running" -> "子代理运行中 · ${st.stepCount} 步 · 已调用工具 $toolCount 次" +
                (latestText?.let { " · $it" } ?: "")
            context.loading -> "子代理工作中 · 已调用工具 $toolCount 次"
            else -> "子代理已完成 · 共调用工具 $toolCount 次"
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
        val runner = koinInject<SubAgentRunner>()
        val states by runner.backgroundStates.collectAsStateWithLifecycle()
        val msgs = messages(context, runs)
        val st = aggregateState(states, runKey(context))
        Column(
            modifier = Modifier
                .fillMaxHeight(0.8f)
                .fillMaxWidth()
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(text = "子代理工作流", style = MaterialTheme.typography.headlineSmall)

            val statusText = when {
                st?.status == "running" -> "● 运行中 · ${st.stepCount} 步 · 最后更新 ${((System.currentTimeMillis() - st.lastUpdateMs) / 1000)}s 前"
                st?.status == "failed" -> "✕ 失败：${st.error ?: "未知错误"}"
                st?.status == "done" -> "✓ 已完成 · ${st.stepCount} 步"
                context.loading -> "● 运行中"
                else -> "✓ 已完成"
            }
            Text(text = statusText, style = MaterialTheme.typography.bodySmall)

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

            // 结果是 JSON（配了 outputSchema）时单独用可读形式展示一份，
            // 别让工作流里躺着一坨带转义换行的原文
            val resultRaw = msgs.lastOrNull()
                ?.parts
                ?.filterIsInstance<UIMessagePart.Text>()
                ?.joinToString("\n") { it.text }
                ?.trim()
                ?.takeIf { it.isNotBlank() }
            val resultDisplay = resultRaw?.let { subAgentResultForDisplay(it) }
            if (resultDisplay != null && resultDisplay != resultRaw) {
                Text(text = "结果", style = MaterialTheme.typography.titleSmall)
                Text(text = resultDisplay, style = MaterialTheme.typography.bodySmall)
            }

            msgs.forEachIndexed { idx, msg ->
                if (msgs.size > 1) {
                    Text(text = "任务 ${idx + 1}", style = MaterialTheme.typography.titleSmall)
                }
                // 复用主聊天的消息内容渲染（思考链折叠、工具卡片、Markdown 等），点进去就像主聊天那样
                MessagePartsBlock(
                    assistant = context.assistant,
                    role = msg.role,
                    model = null,
                    parts = msg.parts.map { part ->
                        if (part is UIMessagePart.Text) {
                            val formatted = subAgentResultForDisplay(part.text)
                            if (formatted != part.text) part.copy(text = formatted) else part
                        } else {
                            part
                        }
                    },
                    annotations = msg.annotations,
                    loading = context.loading,
                )
            }
        }
    }
}
