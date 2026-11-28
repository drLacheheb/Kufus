package io.github.drlacheheb.kufus.domain.repository

interface AppPreferencesRepository {
    fun getIncludePreReleases(): Boolean?

    fun setIncludePreReleases(enabled: Boolean)

    fun getDarkTheme(): Boolean?

    fun setDarkTheme(isDark: Boolean)

    data object NoOp : AppPreferencesRepository {
        override fun getIncludePreReleases(): Boolean? = null

        override fun setIncludePreReleases(enabled: Boolean) = Unit

        override fun getDarkTheme(): Boolean? = null

        override fun setDarkTheme(isDark: Boolean) = Unit
    }
}
