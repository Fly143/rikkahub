package he.rerere.rikkahub.ui.pages.quickstart

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import he.rerere.rikkahub.R
import he.rerere.rikkahub.ui.components.nav.BackButton
import he.rerere.rikkahub.ui.theme.CustomColors
import org.koin.androidx.compose.koinViewModel

/**
 * 快速入门。
 *
 * 以前这里有两个标签页：通用的「添加提供商 + 选模型」，和一个 DeepSeek 专属的
 * （迁移 DeepSeek 聊天记录 + 配 DeepSeek 的 key）。本 fork 不预置任何提供商，
 * DeepSeek 那个页面既没有预置提供商可跳，迁移功能在「设置 → 备份与恢复」里也有，
 * 所以整个页面收敛成通用的那一页。
 */
@Composable
fun QuickStartPage(vm: QuickStartVM = koinViewModel()) {
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text(stringResource(R.string.quick_start_page_title)) },
                navigationIcon = { BackButton() },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { contentPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding)
                .consumeWindowInsets(contentPadding)
        ) {
            QuickStartGeneralTab(vm = vm)
        }
    }
}
