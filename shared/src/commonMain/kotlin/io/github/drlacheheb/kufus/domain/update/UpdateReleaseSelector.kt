package io.github.drlacheheb.kufus.domain.update

import io.github.drlacheheb.kufus.disk.model.HostOsKind

private val SHA256_LINE_REGEX = Regex("""^([0-9a-fA-F]{64})\s+\*?(.+)$""")
private val TRUSTED_GITHUB_HOSTS =
    setOf(
        "github.com",
        "api.github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
        "github-releases.githubusercontent.com",
    )

fun selectBestRelease(
    currentVersion: AppVersion,
    releases: List<AppRelease>,
    includePreReleases: Boolean = currentVersion.isPreRelease,
): AppRelease? =
    releases
        .asSequence()
        .filter { release -> includePreReleases || (!release.isPreRelease && !release.version.isPreRelease) }
        .filter { release -> release.version > currentVersion }
        .maxByOrNull { release -> release.version }

fun selectLatestStableRelease(releases: List<AppRelease>): AppRelease? =
    releases
        .asSequence()
        .filter { release -> !release.isPreRelease && !release.version.isPreRelease }
        .maxByOrNull { release -> release.version }

fun selectBestAsset(
    assets: List<ReleaseAsset>,
    hostOs: HostOsKind,
    installMode: UpdateInstallMode? = null,
): ReleaseAsset? {
    val candidates = assets.filterNot { it.name.equals("SHA256SUMS.txt", ignoreCase = true) }
    if (candidates.isEmpty()) return null

    val preferredSuffixes = buildPreferredSuffixes(hostOs, installMode)
    for (suffix in preferredSuffixes) {
        val match = candidates.firstOrNull { asset -> asset.name.lowercase().endsWith(suffix) }
        if (match != null) return match
    }
    return null
}

private fun buildPreferredSuffixes(
    hostOs: HostOsKind,
    installMode: UpdateInstallMode?,
): List<String> =
    when (hostOs) {
        HostOsKind.WINDOWS ->
            when (installMode) {
                UpdateInstallMode.WINDOWS_MSI -> listOf("-windows-x64.msi", "-windows-x64-setup.exe", "-windows-x64-portable.zip")
                UpdateInstallMode.WINDOWS_PORTABLE -> listOf("-windows-x64-portable.zip", "-windows-x64-setup.exe", "-windows-x64.msi")
                else -> listOf("-windows-x64-setup.exe", "-windows-x64.msi", "-windows-x64-portable.zip")
            }
        HostOsKind.LINUX ->
            when (installMode) {
                UpdateInstallMode.LINUX_RPM -> listOf("-linux-x86_64.rpm", "-linux-x86_64.appimage", "-linux-x86_64-portable.tar.gz")
                UpdateInstallMode.LINUX_DEB -> listOf("-linux-x86_64.deb", "-linux-x86_64.appimage", "-linux-x86_64-portable.tar.gz")
                UpdateInstallMode.LINUX_PORTABLE -> listOf("-linux-x86_64-portable.tar.gz", "-linux-x86_64.appimage")
                else -> listOf("-linux-x86_64.appimage", "-linux-x86_64.rpm", "-linux-x86_64.deb", "-linux-x86_64-portable.tar.gz")
            }
        HostOsKind.MACOS ->
            when (installMode) {
                UpdateInstallMode.MACOS_PORTABLE -> listOf("-macos-arm64-portable.zip", "-macos-arm64.dmg")
                else -> listOf("-macos-arm64.dmg", "-macos-arm64-portable.zip")
            }
    }

fun parseSha256Sums(content: String): Map<String, String> {
    val checksums = LinkedHashMap<String, String>()
    content.lineSequence().forEach { rawLine ->
        val line = rawLine.trim()
        val match = SHA256_LINE_REGEX.matchEntire(line) ?: return@forEach
        val digest = match.groupValues[1].lowercase()
        val rawName = match.groupValues[2].trim()
        val fileName = rawName.substringAfterLast('/').substringAfterLast('\\')
        if (fileName.isNotEmpty()) {
            checksums[fileName] = digest
        }
    }
    return checksums
}

fun isTrustedGitHubDownloadUrl(url: String): Boolean {
    val trimmed = url.trim()
    if (!trimmed.startsWith("https://", ignoreCase = true)) return false
    val withoutScheme = trimmed.substringAfter("://")
    val authority = withoutScheme.substringBefore('/').substringBefore('?').substringBefore('#')
    if (authority.contains('@')) return false
    val host = authority.substringBefore(':').lowercase()
    return host in TRUSTED_GITHUB_HOSTS
}

fun resolveInstallMode(
    hostOs: HostOsKind,
    appPath: String,
    hasInnoUninstaller: Boolean,
    isAppImage: Boolean,
    isRpmDistro: Boolean,
    isDebDistro: Boolean,
): UpdateInstallMode =
    when (hostOs) {
        HostOsKind.WINDOWS -> resolveWindowsInstallMode(appPath, hasInnoUninstaller)
        HostOsKind.LINUX -> resolveLinuxInstallMode(appPath, isAppImage, isRpmDistro, isDebDistro)
        HostOsKind.MACOS ->
            if (appPath.isNotBlank() && !appPath.contains("/Applications/", ignoreCase = true)) {
                UpdateInstallMode.MACOS_PORTABLE
            } else {
                UpdateInstallMode.MACOS_DMG
            }
    }

private fun resolveWindowsInstallMode(
    appPath: String,
    hasInnoUninstaller: Boolean,
): UpdateInstallMode {
    if (hasInnoUninstaller) return UpdateInstallMode.WINDOWS_SETUP_EXE
    val normalized = appPath.replace('/', '\\').lowercase()
    return when {
        normalized.contains("\\appdata\\local\\kufus\\") || normalized.contains("\\program files\\kufus\\") ->
            UpdateInstallMode.WINDOWS_MSI
        normalized.isNotBlank() -> UpdateInstallMode.WINDOWS_PORTABLE
        else -> UpdateInstallMode.WINDOWS_SETUP_EXE
    }
}

private fun resolveLinuxInstallMode(
    appPath: String,
    isAppImage: Boolean,
    isRpmDistro: Boolean,
    isDebDistro: Boolean,
): UpdateInstallMode =
    when {
        isAppImage -> UpdateInstallMode.LINUX_APPIMAGE
        appPath.startsWith("/opt/kufus") ->
            when {
                isRpmDistro -> UpdateInstallMode.LINUX_RPM
                isDebDistro -> UpdateInstallMode.LINUX_DEB
                else -> UpdateInstallMode.LINUX_RPM
            }
        appPath.isNotBlank() -> UpdateInstallMode.LINUX_PORTABLE
        else -> UpdateInstallMode.LINUX_APPIMAGE
    }

fun isArchiveOrPortableAsset(fileName: String): Boolean {
    val lower = fileName.lowercase()
    return lower.endsWith(".zip") || lower.endsWith(".tar.gz") || lower.endsWith(".appimage")
}

fun shouldCloseAppAfterLaunchingUpdate(
    hostOs: HostOsKind,
    fileName: String,
): Boolean {
    if (hostOs != HostOsKind.WINDOWS) return false
    val lower = fileName.lowercase()
    return lower.endsWith(".msi") || lower.endsWith(".exe")
}

fun formatReleaseNotesSummary(
    markdown: String,
    maxLines: Int = 10,
): String {
    val cleanedLines =
        markdown
            .lineSequence()
            .map { line -> line.trim() }
            .filter { line -> line.isNotEmpty() && !line.startsWith("**Full Changelog**") }
            .map { line ->
                line
                    .removePrefix("### ")
                    .removePrefix("## ")
                    .removePrefix("# ")
                    .replace(Regex("""\*\*(.+?)\*\*"""), "$1")
                    .replace(Regex("""\[(.+?)]\(.+?\)"""), "$1")
            }.take(maxLines)
            .toList()
    return cleanedLines.joinToString("\n")
}
