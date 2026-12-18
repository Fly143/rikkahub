package he.rerere.rikkahub.ui.context

import androidx.compose.runtime.compositionLocalOf
import he.rerere.rikkahub.ui.hooks.CustomTtsState

val LocalTTSState = compositionLocalOf<CustomTtsState> { error("Not provided yet") }
