package he.rerere.rikkahub.di

import android.content.Context
import he.rerere.rikkahub.data.files.ChatDraftStore
import he.rerere.rikkahub.data.files.FileFolders
import he.rerere.rikkahub.data.files.FilesManager
import he.rerere.rikkahub.data.repository.ConversationRepository
import he.rerere.rikkahub.data.repository.FavoriteRepository
import he.rerere.rikkahub.data.repository.FilesRepository
import he.rerere.rikkahub.data.repository.FolderRepository
import he.rerere.rikkahub.data.repository.GenMediaRepository
import he.rerere.rikkahub.data.repository.MediaCreationRepository
import he.rerere.rikkahub.data.repository.MemoryRepository
import he.rerere.rikkahub.data.repository.TranslationHistoryRepository
import he.rerere.rikkahub.data.repository.WorkspaceRepository
import he.rerere.rikkahub.data.skills.SkillManager
import he.rerere.rikkahub.data.sync.importer.DeepSeekMigrator
import he.rerere.rikkahub.data.ai.AIRequestInterceptor
import he.rerere.rikkahub.data.ai.RequestLoggingInterceptor
import he.rerere.rikkahub.data.db.dao.WorkspaceDAO
import me.rerere.workspace.ProotShellRunner
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceBindMount
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.sandbox.SandboxIdStore
import me.rerere.workspace.sandbox.SandboxSessions
import me.rerere.workspace.ssh.SshConnectionPool
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import org.koin.dsl.module
import org.koin.dsl.onClose
import java.io.File

val repositoryModule = module {
    single {
        ConversationRepository(get(), get(), get(), get(), get(), get(), get())
    }

    single {
        FolderRepository(get(), get())
    }

    single {
        MemoryRepository(get())
    }

    single {
        TranslationHistoryRepository(get())
    }

    single {
        GenMediaRepository(get())
    }

    single {
        MediaCreationRepository(context = get(), database = get(), dao = get(), json = get())
    }

    single {
        FilesRepository(get())
    }

    single {
        FavoriteRepository(get())
    }

    single {
        val context: Context = get()
        WorkspaceManager(
            baseDir = File(context.filesDir, "workspaces"),
            shellRunner = ProotShellRunner(
                nativeLibraryDir = File(context.applicationInfo.nativeLibraryDir),
            ),
            // 同一份挂载表同时用于 PRoot 的 -b 参数 (命令执行与终端)、文件工具的路径解析和写入审批, 避免多处漂移
            bindMounts = listOf(
                WorkspaceBindMount(
                    source = File(context.filesDir, FileFolders.SKILLS).apply { mkdirs() },
                    target = "/skills",
                    writable = true,
                ),
                WorkspaceBindMount(
                    source = File(context.filesDir, FileFolders.BUILTIN_SKILLS).apply { mkdirs() },
                    target = "/builtin_skills",
                ),
                WorkspaceBindMount(
                    source = File(context.filesDir, FileFolders.TOOL_OUTPUTS).apply { mkdirs() },
                    target = "/tool_outputs",
                ),
                WorkspaceBindMount(
                    source = File(context.filesDir, FileFolders.UPLOAD).apply { mkdirs() },
                    target = "/upload",
                ),
            ),
        )
    }

    single {
        RootfsInstaller(get())
    }

    single {
        SshConnectionPool()
    } onClose { it?.close() }

    single {
        val dao: WorkspaceDAO = get()
        // 复用代理等网络设置, 去掉会把 API Key 和访问令牌写进日志的拦截器
        val http = get<OkHttpClient>().newBuilder().apply {
            interceptors().removeAll { it is HttpLoggingInterceptor || it is AIRequestInterceptor }
            networkInterceptors().removeAll { it is RequestLoggingInterceptor }
        }.build()
        SandboxSessions(
            http = http,
            store = object : SandboxIdStore {
                override fun load(workspaceId: String): String? = dao.getSandboxId(workspaceId)

                override fun save(workspaceId: String, sandboxId: String?): Boolean =
                    dao.setSandboxId(workspaceId, sandboxId) > 0

                override fun revision(workspaceId: String): String? = dao.getSandboxConfig(workspaceId)
            },
        )
    }

    single {
        WorkspaceRepository(get(), get(), get(), get(), get(), get())
    }

    single {
        FilesManager(get(), get(), get(), get())
    }

    single {
        ChatDraftStore(get(), get())
    }

    single {
        SkillManager(get(), get())
    }

    single {
        DeepSeekMigrator(get(), get(), get(), get())
    }
}
