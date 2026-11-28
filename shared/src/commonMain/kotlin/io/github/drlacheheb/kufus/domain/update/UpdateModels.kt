package io.github.drlacheheb.kufus.domain.update

import androidx.compose.runtime.Immutable

@Immutable
enum class UpdateInstallMode {
    WINDOWS_MSI,
    WINDOWS_SETUP_EXE,
    WINDOWS_PORTABLE,
    LINUX_APPIMAGE,
    LINUX_RPM,
    LINUX_DEB,
    LINUX_PORTABLE,
    MACOS_DMG,
    MACOS_PORTABLE,
}

@Immutable
data class ReleaseAsset(
    val name: String,
    val downloadUrl: String,
    val sizeBytes: Long,
)

@Immutable
data class AppRelease(
    val tagName: String,
    val version: AppVersion,
    val title: String,
    val notes: String,
    val htmlUrl: String,
    val isPreRelease: Boolean,
    val assets: List<ReleaseAsset>,
    val checksumsUrl: String? = null,
)

@Immutable
sealed interface UpdateCheckResult {
    @Immutable
    data class UpToDate(
        val currentVersion: AppVersion,
        val latestStableRelease: AppRelease? = null,
    ) : UpdateCheckResult

    @Immutable
    data class UpdateAvailable(
        val currentVersion: AppVersion,
        val latestRelease: AppRelease,
        val recommendedAsset: ReleaseAsset?,
    ) : UpdateCheckResult
}

@Immutable
sealed interface UpdateDownloadProgress {
    @Immutable
    data class Downloading(
        val bytesDownloaded: Long,
        val totalBytes: Long,
    ) : UpdateDownloadProgress

    @Immutable
    data object VerifyingChecksum : UpdateDownloadProgress

    @Immutable
    data class ReadyToInstall(
        val filePath: String,
        val sha256Verified: Boolean,
    ) : UpdateDownloadProgress

    @Immutable
    data class Failed(
        val message: String,
    ) : UpdateDownloadProgress
}
