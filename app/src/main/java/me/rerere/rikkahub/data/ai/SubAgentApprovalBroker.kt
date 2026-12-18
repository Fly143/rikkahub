package he.rerere.rikkahub.data.ai

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** 子代理请求执行"需审批"工具时，向 UI 发出的一个审批请求 */
data class SubAgentApprovalRequest(
    val id: Long,
    val conversationId: String,
    val toolName: String,
    val input: String,
)

/**
 * 子代理审批中介，对齐 Hermes 的"子代理审批弹窗"。
 *
 * 子代理执行需要用户批准的工具时，通过 [request] 挂起等待；UI 观察 [requests] 弹出对话框，
 * 用户点允许/拒绝后调用 [resolve] 完成，子代理据此继续或跳过。
 *
 * 支持并发多个请求排队，UI 依次展示。
 */
class SubAgentApprovalBroker {
    private val seq = AtomicLong(0)
    private val deferreds = ConcurrentHashMap<Long, CompletableDeferred<Boolean>>()

    private val _requests = MutableStateFlow<List<SubAgentApprovalRequest>>(emptyList())
    val requests: StateFlow<List<SubAgentApprovalRequest>> = _requests.asStateFlow()

    /** 子代理调用：挂起直到用户决定，返回是否允许执行该工具 */
    suspend fun request(conversationId: String, toolName: String, input: String): Boolean {
        val id = seq.incrementAndGet()
        val deferred = CompletableDeferred<Boolean>()
        deferreds[id] = deferred
        _requests.update { it + SubAgentApprovalRequest(id, conversationId, toolName, input) }
        return try {
            deferred.await()
        } finally {
            deferreds.remove(id)
            _requests.update { list -> list.filterNot { it.id == id } }
        }
    }

    /** UI 调用：用户对某个请求表态 */
    fun resolve(id: Long, approved: Boolean) {
        deferreds[id]?.complete(approved)
    }
}
