package he.rerere.rikkahub.ui.context

import androidx.compose.runtime.compositionLocalOf
import he.rerere.rikkahub.ui.hooks.CustomAsrState

val LocalASRState = compositionLocalOf<CustomAsrState> { error("Not provided yet") }

