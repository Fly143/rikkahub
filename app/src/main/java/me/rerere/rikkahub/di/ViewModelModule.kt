package he.rerere.rikkahub.di

import he.rerere.rikkahub.ui.pages.assistant.AssistantVM
import he.rerere.rikkahub.ui.pages.assistant.detail.AssistantDetailVM
import he.rerere.rikkahub.ui.pages.backup.BackupVM
import he.rerere.rikkahub.ui.pages.chat.ChatDrawerVM
import he.rerere.rikkahub.ui.pages.chat.ChatVM
import he.rerere.rikkahub.ui.pages.debug.DebugVM
import he.rerere.rikkahub.ui.pages.extensions.PromptVM
import he.rerere.rikkahub.ui.pages.extensions.QuickMessagesVM
import he.rerere.rikkahub.ui.pages.extensions.skills.SkillDetailVM
import he.rerere.rikkahub.ui.pages.extensions.skills.SkillsVM
import he.rerere.rikkahub.ui.pages.extensions.workspace.WorkspaceDetailVM
import he.rerere.rikkahub.ui.pages.extensions.workspace.WorkspaceSshEditorVM
import he.rerere.rikkahub.ui.pages.extensions.workspace.WorkspaceVM
import he.rerere.rikkahub.ui.pages.favorite.FavoriteVM
import he.rerere.rikkahub.ui.pages.history.HistoryVM
import he.rerere.rikkahub.ui.pages.home.HomeVM
import he.rerere.rikkahub.ui.pages.home.ProfileVM
import he.rerere.rikkahub.ui.pages.imggen.ImgGenVM
import he.rerere.rikkahub.ui.pages.mediacreation.MediaCreationSessionsVM
import he.rerere.rikkahub.ui.pages.mediacreation.MediaCreationVM
import he.rerere.rikkahub.ui.pages.memory.MemoryFileVM
import he.rerere.rikkahub.ui.pages.quickstart.QuickStartVM
import he.rerere.rikkahub.ui.pages.search.SearchVM
import he.rerere.rikkahub.ui.pages.setting.SettingVM
import he.rerere.rikkahub.ui.pages.share.handler.ShareHandlerVM
import he.rerere.rikkahub.ui.pages.stats.StatsVM
import he.rerere.rikkahub.ui.pages.translator.TranslatorVM
import he.rerere.rikkahub.ui.pages.extensions.workspace.WorkspaceSandboxEditorVM
import org.koin.core.module.dsl.viewModel
import org.koin.core.module.dsl.viewModelOf
import org.koin.dsl.module

val viewModelModule = module {
    viewModel<ChatVM> { params ->
        ChatVM(
            id = params[0],
            assistantId = params[1],
            context = get(),
            settingsStore = get(),
            chatService = get(),
            updateChecker = get(),
            analytics = runCatching { get<com.google.firebase.analytics.FirebaseAnalytics>() }.getOrNull(),
            filesManager = get(),
            favoriteRepository = get(),
            backgroundShellManager = get(),
            draftStore = get(),
            appScope = get(),
        )
    }
    viewModelOf(::ChatDrawerVM)
    viewModelOf(::HomeVM)
    viewModelOf(::ProfileVM)
    viewModelOf(::SettingVM)
    viewModelOf(::DebugVM)
    viewModelOf(::HistoryVM)
    viewModelOf(::AssistantVM)
    viewModel<AssistantDetailVM> {
        AssistantDetailVM(
            id = it.get(),
            settingsStore = get(),
            memoryRepository = get(),
            memoryConsolidationScheduler = get(),
            filesManager = get(),
            skillManager = get(),
            workspaceRepository = get(),
        )
    }
    viewModel<MemoryFileVM> {
        MemoryFileVM(
            memoryId = it[0],
            path = it[1],
            memoryRepository = get(),
        )
    }
    viewModelOf(::TranslatorVM)
    viewModel<ShareHandlerVM> {
        ShareHandlerVM(
            text = it.get(),
            settingsStore = get(),
        )
    }
    viewModelOf(::BackupVM)
    viewModelOf(::QuickStartVM)
    viewModelOf(::ImgGenVM)
    viewModelOf(::MediaCreationSessionsVM)
    viewModel<MediaCreationVM> {
        MediaCreationVM(
            id = it.get(),
            context = get(),
            settingsStore = get(),
            repository = get(),
            service = get(),
            remoteFileStore = get(),
            appScope = get(),
        )
    }
    viewModelOf(::PromptVM)
    viewModelOf(::QuickMessagesVM)
    viewModelOf(::SkillsVM)
    viewModelOf(::SkillDetailVM)
    viewModelOf(::WorkspaceVM)
    viewModel<WorkspaceDetailVM> {
        WorkspaceDetailVM(
            id = it.get(),
            repository = get(),
            terminalSessionManager = get(),
            backgroundShellManager = get(),
        )
    }
    viewModel<WorkspaceSshEditorVM> {
        WorkspaceSshEditorVM(
            id = it.getOrNull(),
            repository = get(),
        )
    }
    viewModel<WorkspaceSandboxEditorVM> {
        WorkspaceSandboxEditorVM(
            id = it.getOrNull(),
            repository = get(),
        )
    }
    viewModelOf(::FavoriteVM)
    viewModelOf(::SearchVM)
    viewModelOf(::StatsVM)
}
