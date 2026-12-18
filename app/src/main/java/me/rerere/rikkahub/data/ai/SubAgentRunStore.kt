package he.rerere.rikkahub.data.ai

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import me.rerere.ai.ui.UIMessage

/**
 * 子代理运行过程缓存：key -> 子代理当前累积的助手消息（含推理、文本、工具调用与输出）。
 *
 * 由 delegate_task 工具在运行时写入；delegate_task 的 UI 渲染器读取它来实时展示子代理工作流，
 * 让子代理像主代理一样能看到它的执行步骤。key 由工具入参派生，工具与渲染器用同一算法即可对上。
 */
object SubAgentRunStore {
    private val _runs = MutableStateFlow<Map<String, UIMessage>>(emptyMap())
    val runs: StateFlow<Map<String, UIMessage>> = _runs.asStateFlow()

    fun update(key: String, message: UIMessage) {
        _runs.update { it + (key to message) }
    }
}
