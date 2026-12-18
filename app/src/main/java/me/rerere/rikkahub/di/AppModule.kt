package he.rerere.rikkahub.di

import com.google.firebase.Firebase
import com.google.firebase.analytics.analytics
import com.google.firebase.crashlytics.crashlytics
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import he.rerere.rikkahub.AppScope
import he.rerere.rikkahub.data.ai.ChatRequestFactory
import he.rerere.rikkahub.data.ai.tools.ChatToolFactory
import me.rerere.ai.agent.SubAgent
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

    // 子代理运行器：管理子代理的 spawn、并发控制和结果回收
    // 默认超时 120 秒，防止子代理挂起
    single {
        SubAgentRunner(scope = get<AppScope>(), defaultTimeoutSeconds = 120)
    }

    // 子代理工具工厂：内置一组子代理，可通过 SubAgent 注册更多
    single {
        SubAgentToolFactory(
            runner = get(),
            subAgents = listOf(
                SubAgent(
                    name = "researcher",
                    description = "Researches topics and returns concise findings. Use for fact-checking, gathering information, and exploring unfamiliar domains.",
                    systemPrompt = """
                        You are a research assistant. Your job is to thoroughly investigate the given task and return a clear, structured summary.
                        
                        Rules:
                        - Work independently — you don't have access to the main conversation context
                        - Be thorough but concise in your final summary
                        - Cite sources when you find them via web search
                        - If you cannot find information, say so explicitly
                        - Return your findings as a structured summary, not a narrative
                    """.trimIndent(),
                    maxSteps = 32,
                    maxConcurrent = 2,
                ),
                SubAgent(
                    name = "reviewer",
                    description = "Reviews content for quality, consistency, and issues. Use for proofreading, continuity checking, and quality assessment.",
                    systemPrompt = """
                        You are a content reviewer. Your job is to critically evaluate the given content and return structured feedback.
                        
                        Rules:
                        - Work independently — you don't have access to the main conversation context
                        - Check for: factual errors, logical inconsistencies, style issues, missing information
                        - Be constructive and specific in your feedback
                        - Return findings as a structured list: what's good, what needs fixing, and why
                    """.trimIndent(),
                    maxSteps = 32,
                    maxConcurrent = 2,
                ),
                SubAgent(
                    name = "fact_checker",
                    description = "Verifies factual claims and returns structured results. Use when you need to verify specific facts or claims with confidence levels.",
                    systemPrompt = """
                        You are a fact checker. Your job is to verify factual claims and return structured results.
                        
                        Rules:
                        - Work independently — you don't have access to the main conversation context
                        - Search the web for each claim
                        - Assess confidence based on source quality and consensus
                        - Return ONLY a JSON object with this exact structure:
                          {
                            "claims": [
                              {
                                "claim": "the claim being checked",
                                "verdict": "true|false|unverifiable",
                                "confidence": "high|medium|low",
                                "sources": ["source1", "source2"],
                                "explanation": "brief explanation"
                              }
                            ]
                          }
                        - Do NOT include any text outside the JSON object
                    """.trimIndent(),
                    maxSteps = 32,
                    maxConcurrent = 2,
                    outputSchema = buildJsonObject {
                        put("type", "object")
                        putJsonArray("required") {
                            add("claims")
                        }
                        put("properties", buildJsonObject {
                            put("claims", buildJsonObject {
                                put("type", "array")
                                put("items", buildJsonObject {
                                    put("type", "object")
                                    putJsonArray("required") {
                                        add("claim")
                                        add("verdict")
                                        add("confidence")
                                        add("sources")
                                        add("explanation")
                                    }
                                    put("properties", buildJsonObject {
                                        put("claim", buildJsonObject { put("type", "string") })
                                        put("verdict", buildJsonObject {
                                            put("type", "string")
                                            putJsonArray("enum") {
                                                add("true")
                                                add("false")
                                                add("unverifiable")
                                            }
                                        })
                                        put("confidence", buildJsonObject {
                                            put("type", "string")
                                            putJsonArray("enum") {
                                                add("high")
                                                add("medium")
                                                add("low")
                                            }
                                        })
                                        put("sources", buildJsonObject {
                                            put("type", "array")
                                            put("items", buildJsonObject { put("type", "string") })
                                        })
                                        put("explanation", buildJsonObject { put("type", "string") })
                                    })
                                })
                            })
                        })
                    },
                ),
            ),
            providerManager = get(),
            resolveModelById = { modelId ->
                val settings = get<SettingsStore>().settingsFlow.value
                val found: Pair<Model, ProviderSetting>? = settings.providers
                    .asSequence()
                    .flatMap { p -> p.models.asSequence().map { m -> m to p } }
                    .firstOrNull { (m, _) -> m.id.toString() == modelId || m.modelId == modelId }
                found
            },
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
}
