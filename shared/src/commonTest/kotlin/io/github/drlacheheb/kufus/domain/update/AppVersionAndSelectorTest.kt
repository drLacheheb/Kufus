package io.github.drlacheheb.kufus.domain.update

import io.github.drlacheheb.kufus.disk.model.HostOsKind
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import kotlin.test.Test

class AppVersionAndSelectorTest {
    @Test
    fun parsesAndOrdersSemVerWithPreReleases() {
        val alpha4 = requireNotNull(AppVersion.parse("v1.0.0-alpha.4"))
        val alpha5 = requireNotNull(AppVersion.parse("1.0.0-alpha.5"))
        val alpha10 = requireNotNull(AppVersion.parse("1.0.0-alpha.10"))
        val beta1 = requireNotNull(AppVersion.parse("v1.0.0-beta.1"))
        val rc1 = requireNotNull(AppVersion.parse("1.0.0-rc.1"))
        val stable = requireNotNull(AppVersion.parse("v1.0.0"))
        val patch = requireNotNull(AppVersion.parse("1.0.1"))

        alpha4.normalized shouldBe "1.0.0-alpha.4"
        alpha4.isPreRelease.shouldBeTrue()
        stable.isPreRelease.shouldBeFalse()

        alpha5 shouldBeGreaterThan alpha4
        alpha10 shouldBeGreaterThan alpha5
        beta1 shouldBeGreaterThan alpha10
        rc1 shouldBeGreaterThan beta1
        stable shouldBeGreaterThan rc1
        patch shouldBeGreaterThan stable
    }

    @Test
    fun rejectsInvalidVersionStrings() {
        AppVersion.parse("").shouldBeNull()
        AppVersion.parse("1.0").shouldBeNull()
        AppVersion.parse("v1.0.0-").shouldBeNull()
        AppVersion.parse("v1.0.0-alpha..1").shouldBeNull()
    }

    @Test
    fun selectBestReleaseFollowsPreReleaseAndStableChannels() {
        val alpha5 = release("v1.0.0-alpha.5", preRelease = true)
        val stable100 = release("v1.0.0", preRelease = false)
        val alphaNext = release("v1.0.1-alpha.1", preRelease = true)
        val stable101 = release("v1.0.1", preRelease = false)

        val alphaCurrent = requireNotNull(AppVersion.parse("1.0.0-alpha.4"))
        selectBestRelease(alphaCurrent, listOf(alpha5)) shouldBe alpha5
        selectBestRelease(alphaCurrent, listOf(alpha5, stable100)) shouldBe stable100

        val stableCurrent = requireNotNull(AppVersion.parse("1.0.0"))
        selectBestRelease(stableCurrent, listOf(alpha5, stable100, alphaNext)).shouldBeNull()
        selectBestRelease(stableCurrent, listOf(alphaNext, stable101)) shouldBe stable101
        // Explicit opt-in / opt-out overrides
        selectBestRelease(stableCurrent, listOf(alphaNext), includePreReleases = true) shouldBe alphaNext
        selectBestRelease(alphaCurrent, listOf(alpha5), includePreReleases = false).shouldBeNull()
        selectBestRelease(alphaCurrent, listOf(alpha5, stable100), includePreReleases = false) shouldBe stable100
        selectLatestStableRelease(listOf(alpha5, stable100, alphaNext, stable101)) shouldBe stable101
        selectLatestStableRelease(listOf(alpha5, alphaNext)).shouldBeNull()
    }

    @Test
    fun selectBestAssetMatchesHostOsAndInstallMode() {
        val assets =
            listOf(
                ReleaseAsset("SHA256SUMS.txt", "https://github.com/drlacheheb/Kufus/releases/download/v1.0.0-alpha.5/SHA256SUMS.txt", 512),
                ReleaseAsset("Kufus-1.0.0-alpha.5-windows-x64.msi", "https://github.com/a/win.msi", 40_000_000),
                ReleaseAsset("Kufus-1.0.0-alpha.5-windows-x64-setup.exe", "https://github.com/a/win-setup.exe", 38_000_000),
                ReleaseAsset("Kufus-1.0.0-alpha.5-windows-x64-portable.zip", "https://github.com/a/win.zip", 42_000_000),
                ReleaseAsset("Kufus-1.0.0-alpha.5-linux-x86_64.rpm", "https://github.com/a/linux.rpm", 44_000_000),
                ReleaseAsset("Kufus-1.0.0-alpha.5-linux-x86_64.deb", "https://github.com/a/linux.deb", 44_000_000),
                ReleaseAsset("Kufus-1.0.0-alpha.5-linux-x86_64.AppImage", "https://github.com/a/linux.AppImage", 45_000_000),
                ReleaseAsset("Kufus-1.0.0-alpha.5-macos-arm64.dmg", "https://github.com/a/mac.dmg", 43_000_000),
            )

        selectBestAsset(assets, HostOsKind.WINDOWS, UpdateInstallMode.WINDOWS_MSI)?.name shouldBe
            "Kufus-1.0.0-alpha.5-windows-x64.msi"
        selectBestAsset(assets, HostOsKind.WINDOWS, UpdateInstallMode.WINDOWS_SETUP_EXE)?.name shouldBe
            "Kufus-1.0.0-alpha.5-windows-x64-setup.exe"
        selectBestAsset(assets, HostOsKind.LINUX, UpdateInstallMode.LINUX_RPM)?.name shouldBe
            "Kufus-1.0.0-alpha.5-linux-x86_64.rpm"
        selectBestAsset(assets, HostOsKind.LINUX, UpdateInstallMode.LINUX_DEB)?.name shouldBe
            "Kufus-1.0.0-alpha.5-linux-x86_64.deb"
        selectBestAsset(assets, HostOsKind.LINUX, UpdateInstallMode.LINUX_APPIMAGE)?.name shouldBe
            "Kufus-1.0.0-alpha.5-linux-x86_64.AppImage"
        selectBestAsset(assets, HostOsKind.MACOS, UpdateInstallMode.MACOS_DMG)?.name shouldBe
            "Kufus-1.0.0-alpha.5-macos-arm64.dmg"
    }

    @Test
    fun parsesSha256SumsAndValidatesTrustedGitHubUrls() {
        val digestA = "a".repeat(64)
        val digestB = "B".repeat(64)
        val parsed =
            parseSha256Sums(
                """
                $digestA  Kufus-1.0.0-alpha.5-windows-x64.msi
                $digestB *dist/Kufus-1.0.0-alpha.5-linux-x86_64.rpm
                not-a-valid-line
                """.trimIndent(),
            )

        parsed["Kufus-1.0.0-alpha.5-windows-x64.msi"] shouldBe digestA
        parsed["Kufus-1.0.0-alpha.5-linux-x86_64.rpm"] shouldBe "b".repeat(64)
        parsed.size shouldBe 2

        isTrustedGitHubDownloadUrl("https://github.com/drlacheheb/Kufus/releases/tag/v1.0.0").shouldBeTrue()
        isTrustedGitHubDownloadUrl("https://objects.githubusercontent.com/github-production-release-asset/foo").shouldBeTrue()
        isTrustedGitHubDownloadUrl("http://github.com/drlacheheb/Kufus").shouldBeFalse()
        isTrustedGitHubDownloadUrl("https://evil.example.com/Kufus.exe").shouldBeFalse()
        isTrustedGitHubDownloadUrl("https://github.com@evil.example.com/Kufus.exe").shouldBeFalse()
    }

    @Test
    fun resolvesInstallModeForInstalledAndPortableBuildsAcrossAllPlatforms() {
        resolveInstallMode(
            hostOs = HostOsKind.WINDOWS,
            appPath = "C:\\Program Files\\Kufus\\Kufus.exe",
            hasInnoUninstaller = true,
            isAppImage = false,
            isRpmDistro = false,
            isDebDistro = false,
        ) shouldBe UpdateInstallMode.WINDOWS_SETUP_EXE

        resolveInstallMode(
            hostOs = HostOsKind.WINDOWS,
            appPath = "C:\\Users\\Alice\\AppData\\Local\\Kufus\\Kufus.exe",
            hasInnoUninstaller = false,
            isAppImage = false,
            isRpmDistro = false,
            isDebDistro = false,
        ) shouldBe UpdateInstallMode.WINDOWS_MSI

        resolveInstallMode(
            hostOs = HostOsKind.WINDOWS,
            appPath = "D:\\PortableApps\\Kufus\\Kufus.exe",
            hasInnoUninstaller = false,
            isAppImage = false,
            isRpmDistro = false,
            isDebDistro = false,
        ) shouldBe UpdateInstallMode.WINDOWS_PORTABLE

        resolveInstallMode(
            hostOs = HostOsKind.LINUX,
            appPath = "/tmp/.mount_Kufus/usr/bin/Kufus",
            hasInnoUninstaller = false,
            isAppImage = true,
            isRpmDistro = true,
            isDebDistro = false,
        ) shouldBe UpdateInstallMode.LINUX_APPIMAGE

        resolveInstallMode(
            hostOs = HostOsKind.LINUX,
            appPath = "/opt/kufus/bin/Kufus",
            hasInnoUninstaller = false,
            isAppImage = false,
            isRpmDistro = true,
            isDebDistro = false,
        ) shouldBe UpdateInstallMode.LINUX_RPM

        resolveInstallMode(
            hostOs = HostOsKind.LINUX,
            appPath = "/opt/kufus/bin/Kufus",
            hasInnoUninstaller = false,
            isAppImage = false,
            isRpmDistro = false,
            isDebDistro = true,
        ) shouldBe UpdateInstallMode.LINUX_DEB

        resolveInstallMode(
            hostOs = HostOsKind.LINUX,
            appPath = "/home/alice/Downloads/Kufus/bin/Kufus",
            hasInnoUninstaller = false,
            isAppImage = false,
            isRpmDistro = true,
            isDebDistro = false,
        ) shouldBe UpdateInstallMode.LINUX_PORTABLE

        resolveInstallMode(
            hostOs = HostOsKind.MACOS,
            appPath = "/Applications/Kufus.app/Contents/MacOS/Kufus",
            hasInnoUninstaller = false,
            isAppImage = false,
            isRpmDistro = false,
            isDebDistro = false,
        ) shouldBe UpdateInstallMode.MACOS_DMG

        resolveInstallMode(
            hostOs = HostOsKind.MACOS,
            appPath = "/Users/alice/Downloads/Kufus.app/Contents/MacOS/Kufus",
            hasInnoUninstaller = false,
            isAppImage = false,
            isRpmDistro = false,
            isDebDistro = false,
        ) shouldBe UpdateInstallMode.MACOS_PORTABLE

        isArchiveOrPortableAsset("Kufus-1.0.0-alpha.5-windows-x64-portable.zip").shouldBeTrue()
        isArchiveOrPortableAsset("Kufus-1.0.0-alpha.5-linux-x86_64-portable.tar.gz").shouldBeTrue()
        isArchiveOrPortableAsset("Kufus-1.0.0-alpha.5-linux-x86_64.AppImage").shouldBeTrue()
        isArchiveOrPortableAsset("Kufus-1.0.0-alpha.5-windows-x64.msi").shouldBeFalse()
        isArchiveOrPortableAsset("Kufus-1.0.0-alpha.5-windows-x64-setup.exe").shouldBeFalse()

        shouldCloseAppAfterLaunchingUpdate(HostOsKind.WINDOWS, "Kufus-1.0.0-alpha.5-windows-x64.msi").shouldBeTrue()
        shouldCloseAppAfterLaunchingUpdate(HostOsKind.WINDOWS, "Kufus-1.0.0-alpha.5-windows-x64-setup.exe").shouldBeTrue()
        shouldCloseAppAfterLaunchingUpdate(HostOsKind.WINDOWS, "Kufus-1.0.0-alpha.5-windows-x64-portable.zip").shouldBeFalse()
        shouldCloseAppAfterLaunchingUpdate(HostOsKind.LINUX, "Kufus-1.0.0-alpha.5-linux-x86_64.rpm").shouldBeFalse()
        shouldCloseAppAfterLaunchingUpdate(HostOsKind.MACOS, "Kufus-1.0.0-alpha.5-macos-arm64.dmg").shouldBeFalse()
    }

    @Test
    fun formatsReleaseNotesConciselyWithoutMarkdownNoise() {
        val raw =
            """
            ## What's Changed
            * **Fix:** Windows MSI same-version upgrade by [@user](https://github.com/user)
            **Full Changelog**: https://github.com/drlacheheb/Kufus/compare/v1.0.0-alpha.4...v1.0.0-alpha.5
            """.trimIndent()

        formatReleaseNotesSummary(raw) shouldBe
            "What's Changed\n* Fix: Windows MSI same-version upgrade by @user"
    }

    private fun release(
        tag: String,
        preRelease: Boolean,
    ): AppRelease =
        AppRelease(
            tagName = tag,
            version = requireNotNull(AppVersion.parse(tag)),
            title = "Kufus $tag",
            notes = "",
            htmlUrl = "https://github.com/drlacheheb/Kufus/releases/tag/$tag",
            isPreRelease = preRelease,
            assets = emptyList(),
        )
}
