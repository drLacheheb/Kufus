package io.github.drlacheheb.kufus.data.preferences

import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import java.util.UUID
import java.util.prefs.Preferences
import kotlin.test.Test

class JvmAppPreferencesRepositoryTest {
    @Test
    fun persistsAndReadsThemeAndUpdateChannelPreferences() {
        val nodePath = "io/github/drlacheheb/kufus/test-${UUID.randomUUID()}"
        val repo =
            JvmAppPreferencesRepository(
                preferencesNodeProvider = { Preferences.userRoot().node(nodePath) },
            )
        try {
            repo.getIncludePreReleases().shouldBeNull()
            repo.getDarkTheme().shouldBeNull()

            repo.setIncludePreReleases(true)
            repo.setDarkTheme(false)
            repo.getIncludePreReleases() shouldBe true
            repo.getDarkTheme() shouldBe false

            repo.setIncludePreReleases(false)
            repo.setDarkTheme(true)
            repo.getIncludePreReleases() shouldBe false
            repo.getDarkTheme() shouldBe true
        } finally {
            runCatching {
                Preferences.userRoot().node(nodePath).removeNode()
                Preferences.userRoot().flush()
            }
        }
    }
}
