package he.rerere.rikkahub.di

import android.content.Context
import com.google.firebase.Firebase
import com.google.firebase.analytics.analytics
import com.google.firebase.crashlytics.crashlytics
import kotlinx.serialization.json.Json
import he.rerere.rikkahub.AppScope
import he.rerere.rikkahub.data.ai.ChatRequestFactory
import he.rerere.rikkahub.data.ai.SubAgentApprovalBroker
import he.rerere.rikkahub.data.ai.tools.ChatToolFactory
import me.rerere.ai.agent.SubAgentRunner
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import he.rerere.rikkahub.data.datastore.SettingsStore
import he.rerere.rikkahub.data.ai.tools.SubAgentToolFactory
import he.rerere.rikkahub.data.ai.tools.local.LocalTools
import he.rerere.rikkahub.data.event.AppEventBus
import he.rerere.rikkahub.phoneuse.PhoneUseManager
import he.rerere.rikkahub.service.BackgroundShellManager
import he.rerere.rikkahub.service.ChatFloatingTracker
import he.rerere.rikkahub.service.ChatNotificationManager
import he.rerere.rikkahub.service.ChatService
import he.rerere.rikkahub.service.MediaCreationService
import he.rerere.rikkahub.ui.floating.ChatFloatingWindows
import he.rerere.rikkahub.ui.pages.extensions.workspace.WorkspaceTerminalSessionManager
import he.rerere.rikkahub.utils.EmojiData
import he.rerere.rikkahub.utils.EmojiUtils
import he.rerere.rikkahub.utils.JsonInstant
import he.rerere.rikkahub.utils.SoundEffectPlayer
import he.rerere.rikkahub.utils.UpdateChecker
import he.rerere.rikkahub.web.WebServerManager
import he.rerere.rikkahub.data.files.DocumentReader
import me.rerere.tts.provider.TTSManager
import org.koin.dsl.module

val appModule = module {
    single<Json> { JsonInstant }

    single {
        AppEventBus()
    }

    single {
        PhoneUseManager()
    }

    single {
        LocalTools(get(), get(), get(), get(), get(), get())
    }

    single {
        UpdateChecker(
            client = get(),
            appScope = get(),
        )
    }

    single {
        AppScope()
    }

    single<EmojiData> {
        EmojiUtils.loadEmoji(get())
    }

    single {
        TTSManager(get())
    }

    single {
        Firebase.crashlytics
    }

    single {
        Firebase.analytics
    }

    single {
        SoundEffectPlayer(get())
    }

    single {
        WorkspaceTerminalSessionManager(get(), get(), get(), get())
    }

    // 子代理运行器：管理子代理的 spawn、并发控制和结果回收（后台任务跑在 AppScope，不随对话协程取消）
    single {
        SubAgentRunner(scope = get<AppScope>())
    }

    // 子代理审批中介：UI 观察它弹窗，子代理执行需审批工具时在此挂起等待用户决定
    single { SubAgentApprovalBroker() }

    // 子代理工具工厂：对齐 Hermes 的通用 delegate_task
    single {
        SubAgentToolFactory(
            runner = get(),
            providerManager = get(),
            resolveModelById = { modelId ->
                val settings = get<SettingsStore>().settingsFlow.value
                settings.providers
                    .asSequence()
                    .flatMap { p -> p.models.asSequence().map { m -> m to p } }
                    .firstOrNull { (m, _) -> m.id.toString() == modelId || m.modelId == modelId }
            },
            approvalBroker = get(),
        )
    }

    // 生成通知与业务解耦：ChatService 只发事件，通知由这里消费；
    // createdAtStart 保证进程启动即订阅，否则后台生成的事件会因无订阅者而丢失
    single(createdAtStart = true) {
        ChatNotificationManager(
            context = get(),
            appScope = get(),
            eventBus = get(),
            settingsStore = get(),
        )
    }

    // ChatService 只在后台才用到，延迟创建
    single {
        ChatFloatingTracker(
            appScope = get(),
            lazyChatService = lazy { get() },
            settingsStore = get(),
        )
    }

    // 同上，进程启动即开始监听前后台切换
    single(createdAtStart = true) {
        ChatFloatingWindows(
            context = get(),
            appScope = get(),
            tracker = get(),
            phoneUseManager = get(),
            lazyChatService = lazy { get() },
        )
    }

    single { DocumentReader(cacheDir = get<Context>().cacheDir) }

    single {
        ChatToolFactory(
            context = get(),
            memoryRepository = get(),
            conversationRepository = get(),
            localTools = get(),
            mcpManager = get(),
            skillManager = get(),
            workspaceRepository = get(),
            backgroundShellManager = get(),
            documentReader = get(),
            approvalBroker = get(),
            subAgentToolFactory = get(),
        )
    }

    single {
        BackgroundShellManager(
            context = get(),
            workspaceRepository = get(),
        )
    }

    single {
        ChatRequestFactory(
            context = get(),
            providerManager = get(),
            usageRecorder = get(),
            chatToolFactory = get(),
            memoryRepository = get(),
            templateTransformer = get(),
            workspaceRepository = get(),
            documentReader = get(),
        )
    }

    single {
        ChatService(
            context = get(),
            appScope = get(),
            appEventBus = get(),
            settingsStore = get(),
            conversationRepo = get(),
            requestFactory = get(),
            memoryConsolidationScheduler = get(),
            translationHandler = get(),
            metaGenerator = get(),
            toolApprovalReviewer = get(),
            mcpManager = get(),
            filesManager = get(),
            folderRepository = get(),
            backgroundShellManager = get(),
            draftStore = get(),
        )
    }

    single {
        MediaCreationService(
            context = get(),
            appScope = get(),
            settingsStore = get(),
            repository = get(),
            manager = get(),
            remoteFileStore = get(),
            okHttpClient = get(),
        )
    }

    single {
        WebServerManager(
            context = get(),
            appScope = get(),
            chatService = get(),
            conversationRepo = get(),
            folderRepo = get(),
            settingsStore = get(),
            filesManager = get()
        )
    }

    // 后台子代理结果自动回投：完成后以「通知气泡」投回对话并触发主代理继续（对齐 Hermes）。
    // 不用 sendMessage 是因为它会写成用户消息，看起来像用户自己发了一条。
    single(createdAtStart = true) {
        val runner = get<SubAgentRunner>()
        runner.setBackgroundSink { conversationId, title, text, inputJson, snapshotJson, toolCallId, runKey ->
            runCatching {
                val chatService = get<ChatService>()
                val uid = kotlin.uuid.Uuid.parse(conversationId)
                // 用通知气泡回投，而不是 sendMessage：sendMessage 会写成用户消息，看起来像你自己发了条消息。
                // 通知节点在请求时由 expandNotices 展开成一条合成 user 消息，模型照样能收到结果。
                // 标题和正文都由 runner 格式化好（JSON 结果会挑 title 字段、按字段展开），这里不再二次解析。
                chatService.postNotice(
                    conversationId = uid,
                    key = "subagent-${runKey ?: toolCallId ?: title.hashCode()}",
                    notice = me.rerere.ai.ui.UIMessagePart.Notice(
                        title = title,
                        text = text,
                    ),
                    // 队列被暂停（上一轮失败）时也要投递，别让用户去点"继续发送"
                    force = true,
                )
                // 把工作流快照回填到原 delegate_task 工具气泡（按 toolCallId 精确定位），重开/重启后仍可查看
                chatService.attachSubAgentSnapshot(uid, toolCallId, inputJson, snapshotJson)
            }.onFailure {
                android.util.Log.w("SubAgent", "deliver background result failed", it)
            }
        }
        BackgroundWiring
    }
}

private object BackgroundWiring
