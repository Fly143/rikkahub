package he.rerere.rikkahub.data.datastore

import me.rerere.ai.provider.ProviderSetting
import kotlin.uuid.Uuid

val DEFAULT_AUTO_MODEL_ID = Uuid.parse("b7055fb4-39f9-4042-a88a-0d80ed76cf08")

/** 快速入门页的 DeepSeek 迁移流程会跳到这个 id；本 fork 不预置它，页面会显示"未就绪" */
val DEEPSEEK_PROVIDER_ID = Uuid.parse("f099ad5b-ef03-446d-8e78-7e36787f780b")

/** Sean AI 内置提供商，推荐列表里也用同一个 id */
val SEAN_AI_PROVIDER_ID = Uuid.parse("d8a0f36a-4b57-4d6d-9952-cf63bd2fc4e7")

/**
 * 内置提供商列表。
 *
 * 本 fork 不预置任何提供商：
 * - 新装的用户从空列表开始，自己添加
 * - 老用户之前加的内置提供商，因为这里查不到对应 id，[ProviderSetting.builtIn] 保持 false
 *   （它是 @Transient，不落盘），于是删除按钮恢复可用
 */
val DEFAULT_PROVIDERS: List<ProviderSetting> = emptyList()
