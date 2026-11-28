package io.github.drlacheheb.kufus.data.preferences

import io.github.drlacheheb.kufus.domain.repository.AppPreferencesRepository
import java.util.prefs.Preferences

private const val DEFAULT_PREFS_NODE_PATH = "io/github/drlacheheb/kufus/preferences"
private const val KEY_INCLUDE_PRE_RELEASES = "includePreReleases"
private const val KEY_DARK_THEME = "darkTheme"

class JvmAppPreferencesRepository(
    private val preferencesNodeProvider: () -> Preferences = {
        Preferences.userRoot().node(DEFAULT_PREFS_NODE_PATH)
    },
) : AppPreferencesRepository {
    override fun getIncludePreReleases(): Boolean? = readBoolean(KEY_INCLUDE_PRE_RELEASES)

    override fun setIncludePreReleases(enabled: Boolean) = writeBoolean(KEY_INCLUDE_PRE_RELEASES, enabled)

    override fun getDarkTheme(): Boolean? = readBoolean(KEY_DARK_THEME)

    override fun setDarkTheme(isDark: Boolean) = writeBoolean(KEY_DARK_THEME, isDark)

    private fun readBoolean(key: String): Boolean? =
        runCatching {
            val raw = preferencesNodeProvider().get(key, null)
            raw?.toBooleanStrictOrNull()
        }.getOrNull()

    private fun writeBoolean(
        key: String,
        value: Boolean,
    ) {
        runCatching {
            val node = preferencesNodeProvider()
            node.put(key, value.toString())
            node.flush()
        }
    }
}
