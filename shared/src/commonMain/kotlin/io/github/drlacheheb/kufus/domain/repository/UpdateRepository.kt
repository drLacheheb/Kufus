package io.github.drlacheheb.kufus.domain.repository

import io.github.drlacheheb.kufus.disk.model.HostOsKind
import io.github.drlacheheb.kufus.domain.update.AppRelease
import io.github.drlacheheb.kufus.domain.update.AppVersion
import io.github.drlacheheb.kufus.domain.update.ReleaseAsset
import io.github.drlacheheb.kufus.domain.update.UpdateCheckResult
import io.github.drlacheheb.kufus.domain.update.UpdateDownloadProgress
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

interface UpdateRepository {
    suspend fun checkForUpdates(
        currentVersion: String,
        hostOs: HostOsKind,
        includePreReleases: Boolean = AppVersion.parse(currentVersion)?.isPreRelease == true,
    ): Result<UpdateCheckResult>

    fun downloadAndVerifyUpdate(
        release: AppRelease,
        asset: ReleaseAsset,
    ): Flow<UpdateDownloadProgress>

    suspend fun launchUpdateArtifact(
        filePath: String,
        hostOs: HostOsKind,
    ): Result<Unit>

    suspend fun openReleasePage(url: String): Result<Unit>

    data object NoOp : UpdateRepository {
        override suspend fun checkForUpdates(
            currentVersion: String,
            hostOs: HostOsKind,
            includePreReleases: Boolean,
        ): Result<UpdateCheckResult> = Result.failure(IllegalStateException("Update checks are unavailable."))

        override fun downloadAndVerifyUpdate(
            release: AppRelease,
            asset: ReleaseAsset,
        ): Flow<UpdateDownloadProgress> = emptyFlow()

        override suspend fun launchUpdateArtifact(
            filePath: String,
            hostOs: HostOsKind,
        ): Result<Unit> = Result.failure(IllegalStateException("Update launch is unavailable."))

        override suspend fun openReleasePage(url: String): Result<Unit> = Result.failure(IllegalStateException("Browser launch is unavailable."))
    }
}
