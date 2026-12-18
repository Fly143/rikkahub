package he.rerere.rikkahub.ui.context

import androidx.compose.runtime.compositionLocalOf
import he.rerere.rikkahub.data.datastore.Settings

val LocalSettings = compositionLocalOf<Settings> {
    error("No SettingsStore provided")
}
