package io.github.drlacheheb.kufus.ui.flasher

import com.arkivanov.decompose.DefaultComponentContext
import com.arkivanov.essenty.lifecycle.LifecycleRegistry
import com.arkivanov.essenty.lifecycle.destroy
import io.github.drlacheheb.kufus.disk.model.HostOsKind
import io.github.drlacheheb.kufus.disk.model.ImageFormat
import io.github.drlacheheb.kufus.disk.model.ImageInfo
import io.github.drlacheheb.kufus.disk.model.UsbDrive
import io.github.drlacheheb.kufus.domain.repository.AppPreferencesRepository
import io.github.drlacheheb.kufus.domain.repository.DiskRepository
import io.github.drlacheheb.kufus.domain.repository.FlashRepository
import io.github.drlacheheb.kufus.domain.repository.ImageRepository
import io.github.drlacheheb.kufus.domain.repository.UpdateRepository
import io.github.drlacheheb.kufus.domain.update.AppRelease
import io.github.drlacheheb.kufus.domain.update.AppVersion
import io.github.drlacheheb.kufus.domain.update.ReleaseAsset
import io.github.drlacheheb.kufus.domain.update.UpdateCheckResult
import io.github.drlacheheb.kufus.domain.update.UpdateDownloadProgress
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FlasherUpdateFlowTest {
    private val emptyDiskRepo =
        object : DiskRepository {
            override suspend fun listUsbDrives(): Result<List<UsbDrive>> = Result.success(emptyList())

            override fun observeUsbDrives(): Flow<Result<List<UsbDrive>>> = emptyFlow()
        }

    private val sampleAsset =
        ReleaseAsset(
            name = "Kufus-1.0.0-alpha.5-windows-x64.msi",
            downloadUrl = "https://github.com/drlacheheb/Kufus/releases/download/v1.0.0-alpha.5/Kufus-1.0.0-alpha.5-windows-x64.msi",
            sizeBytes = 42_000_000L,
        )

    private val sampleRelease =
        AppRelease(
            tagName = "v1.0.0-alpha.5",
            version = requireNotNull(AppVersion.parse("1.0.0-alpha.5")),
            title = "Kufus v1.0.0-alpha.5",
            notes = "## Fixes\n- MSI upgrade",
            htmlUrl = "https://github.com/drlacheheb/Kufus/releases/tag/v1.0.0-alpha.5",
            isPreRelease = true,
            assets = listOf(sampleAsset),
        )

    @Test
    fun silentStartupCheckSwallowsOfflineErrorAndLeavesStateIdle() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val lifecycle = LifecycleRegistry()
            val repo =
                FakeUpdateRepository(
                    checkResult = Result.failure(IllegalStateException("Offline")),
                )

            val component =
                DefaultFlasherComponent(
                    componentContext = DefaultComponentContext(lifecycle),
                    diskRepository = emptyDiskRepo,
                    updateRepository = repo,
                    currentAppVersion = "1.0.0-alpha.4",
                    autoCheckForUpdates = true,
                    hostOs = HostOsKind.WINDOWS,
                    mainContext = dispatcher,
                )
            advanceUntilIdle()

            val state = component.state.value
            state.updateState shouldBe AppUpdateState.Idle
            state.hasAvailableUpdate.shouldBeFalse()

            lifecycle.destroy()
        }

    @Test
    fun manualCheckDownloadVerifyAndLaunchSucceeds() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val lifecycle = LifecycleRegistry()
            val repo =
                FakeUpdateRepository(
                    checkResult =
                        Result.success(
                            UpdateCheckResult.UpdateAvailable(
                                currentVersion = requireNotNull(AppVersion.parse("1.0.0-alpha.4")),
                                latestRelease = sampleRelease,
                                recommendedAsset = sampleAsset,
                            ),
                        ),
                    downloadEvents =
                        listOf(
                            UpdateDownloadProgress.Downloading(21_000_000L, 42_000_000L),
                            UpdateDownloadProgress.VerifyingChecksum,
                            UpdateDownloadProgress.ReadyToInstall("/tmp/Kufus-1.0.0-alpha.5-windows-x64.msi", sha256Verified = true),
                        ),
                )

            val component =
                DefaultFlasherComponent(
                    componentContext = DefaultComponentContext(lifecycle),
                    diskRepository = emptyDiskRepo,
                    updateRepository = repo,
                    currentAppVersion = "1.0.0-alpha.4",
                    hostOs = HostOsKind.WINDOWS,
                    mainContext = dispatcher,
                )

            component.onCheckForUpdates()
            advanceUntilIdle()

            val afterCheck = component.state.value
            val available = afterCheck.updateState.shouldBeInstanceOf<AppUpdateState.Available>()
            available.release shouldBe sampleRelease
            afterCheck.hasAvailableUpdate.shouldBeTrue()

            component.onDownloadUpdate()
            advanceUntilIdle()

            val afterDownload = component.state.value
            val ready = afterDownload.updateState.shouldBeInstanceOf<AppUpdateState.ReadyToInstall>()
            ready.sha256Verified.shouldBeTrue()
            ready.filePath shouldBe "/tmp/Kufus-1.0.0-alpha.5-windows-x64.msi"

            component.onInstallDownloadedUpdate()
            advanceUntilIdle()
            repo.launchedPath shouldBe "/tmp/Kufus-1.0.0-alpha.5-windows-x64.msi"
            repo.launchedOs shouldBe HostOsKind.WINDOWS
            val afterLaunchState = component.state.value
            val afterLaunch = afterLaunchState.updateState.shouldBeInstanceOf<AppUpdateState.ReadyToInstall>()
            afterLaunch.closeAppRequested.shouldBeTrue()
            afterLaunch.isLaunching.shouldBeFalse()

            component.onOpenUpdateReleasePage()
            advanceUntilIdle()
            repo.openedUrl shouldBe sampleRelease.htmlUrl

            lifecycle.destroy()
        }

    @Test
    fun manualCheckReportsUpToDateWhenAlreadyOnLatestVersion() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val lifecycle = LifecycleRegistry()
            val repo =
                FakeUpdateRepository(
                    checkResult = Result.success(UpdateCheckResult.UpToDate(requireNotNull(AppVersion.parse("1.0.0-alpha.5")))),
                )

            val component =
                DefaultFlasherComponent(
                    componentContext = DefaultComponentContext(lifecycle),
                    diskRepository = emptyDiskRepo,
                    updateRepository = repo,
                    currentAppVersion = "1.0.0-alpha.5",
                    hostOs = HostOsKind.LINUX,
                    mainContext = dispatcher,
                )

            component.onCheckForUpdates()
            advanceUntilIdle()

            val afterCheck = component.state.value
            val upToDate = afterCheck.updateState.shouldBeInstanceOf<AppUpdateState.UpToDate>()
            upToDate.currentVersion shouldBe "1.0.0-alpha.5"
            afterCheck.hasAvailableUpdate.shouldBeFalse()

            lifecycle.destroy()
        }

    @Test
    fun togglingPreReleaseChannelPersistsPreferenceAndExposesStableRollbackHint() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val lifecycle = LifecycleRegistry()
            val stableRelease =
                AppRelease(
                    tagName = "v1.0.0",
                    version = requireNotNull(AppVersion.parse("1.0.0")),
                    title = "Kufus v1.0.0",
                    notes = "",
                    htmlUrl = "https://github.com/drlacheheb/Kufus/releases/tag/v1.0.0",
                    isPreRelease = false,
                    assets = emptyList(),
                )
            val prefs =
                object : AppPreferencesRepository {
                    var stored: Boolean? = null

                    override fun getIncludePreReleases(): Boolean? = stored

                    override fun setIncludePreReleases(enabled: Boolean) {
                        stored = enabled
                    }

                    override fun getDarkTheme(): Boolean? = null

                    override fun setDarkTheme(isDark: Boolean) = Unit
                }
            val repo =
                FakeUpdateRepository(
                    checkResult =
                        Result.success(
                            UpdateCheckResult.UpToDate(
                                currentVersion = requireNotNull(AppVersion.parse("1.1.0-alpha.1")),
                                latestStableRelease = stableRelease,
                            ),
                        ),
                )

            val component =
                DefaultFlasherComponent(
                    componentContext = DefaultComponentContext(lifecycle),
                    diskRepository = emptyDiskRepo,
                    updateRepository = repo,
                    appPreferencesRepository = prefs,
                    currentAppVersion = "1.1.0-alpha.1",
                    hostOs = HostOsKind.WINDOWS,
                    mainContext = dispatcher,
                )

            val initialState = component.state.value
            initialState.includePreReleaseUpdates.shouldBeTrue()

            component.onToggleIncludePreReleaseUpdates(false)
            advanceUntilIdle()

            val updatedState = component.state.value
            updatedState.includePreReleaseUpdates.shouldBeFalse()
            prefs.stored shouldBe false
            repo.lastIncludePreReleases shouldBe false

            val upToDate = updatedState.updateState.shouldBeInstanceOf<AppUpdateState.UpToDate>()
            upToDate.fallbackStableRelease shouldBe stableRelease

            component.onOpenUpdateReleasePage()
            advanceUntilIdle()
            repo.openedUrl shouldBe stableRelease.htmlUrl

            // Verify a fresh component respects persisted preference across restarts
            val restartedLifecycle = LifecycleRegistry()
            val restarted =
                DefaultFlasherComponent(
                    componentContext = DefaultComponentContext(restartedLifecycle),
                    diskRepository = emptyDiskRepo,
                    updateRepository = repo,
                    appPreferencesRepository = prefs,
                    currentAppVersion = "1.1.0-alpha.1",
                    hostOs = HostOsKind.WINDOWS,
                    mainContext = dispatcher,
                )
            val restartedState = restarted.state.value
            restartedState.includePreReleaseUpdates.shouldBeFalse()

            restartedLifecycle.destroy()
            lifecycle.destroy()
        }

    @Test
    fun blocksInstallerLaunchWhileFlashingAndDeduplicatesConcurrentClicks() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val lifecycle = LifecycleRegistry()
            val drive = UsbDrive(id = "/dev/sdb", name = "sdb", model = "SanDisk", sizeBytes = 16_000_000_000L)
            val diskRepo =
                object : DiskRepository {
                    override suspend fun listUsbDrives(): Result<List<UsbDrive>> = Result.success(listOf(drive))

                    override fun observeUsbDrives(): Flow<Result<List<UsbDrive>>> = emptyFlow()
                }
            val imageRepo =
                ImageRepository { path ->
                    Result.success(ImageInfo(path = path, sizeBytes = 1_000_000L, format = ImageFormat.HYBRID_ISO))
                }
            val flashRepo =
                FlashRepository {
                    flow {
                        awaitCancellation()
                    }
                }
            val launchGate = CompletableDeferred<Unit>()
            val portableAsset =
                ReleaseAsset(
                    name = "Kufus-1.0.0-alpha.5-windows-x64-portable.zip",
                    downloadUrl = "https://github.com/drlacheheb/Kufus/releases/download/v1.0.0-alpha.5/Kufus-1.0.0-alpha.5-windows-x64-portable.zip",
                    sizeBytes = 42_000_000L,
                )
            val repo =
                FakeUpdateRepository(
                    checkResult =
                        Result.success(
                            UpdateCheckResult.UpdateAvailable(
                                currentVersion = requireNotNull(AppVersion.parse("1.0.0-alpha.4")),
                                latestRelease = sampleRelease.copy(assets = listOf(portableAsset)),
                                recommendedAsset = portableAsset,
                            ),
                        ),
                    downloadEvents =
                        listOf(
                            UpdateDownloadProgress.ReadyToInstall("/tmp/Kufus-1.0.0-alpha.5-windows-x64-portable.zip", sha256Verified = true),
                        ),
                    launchGate = launchGate,
                )

            val component =
                DefaultFlasherComponent(
                    componentContext = DefaultComponentContext(lifecycle),
                    diskRepository = diskRepo,
                    imageRepository = imageRepo,
                    flashRepository = flashRepo,
                    updateRepository = repo,
                    currentAppVersion = "1.0.0-alpha.4",
                    hostOs = HostOsKind.WINDOWS,
                    mainContext = dispatcher,
                )
            advanceUntilIdle()

            component.onCheckForUpdates()
            advanceUntilIdle()
            component.onDownloadUpdate()
            advanceUntilIdle()

            // Start an active flash so update launch must be blocked
            component.onSelectImagePath("/tmp/linux.iso")
            advanceUntilIdle()
            component.onRequestFlash()
            component.onConfirmFlash()
            val flashingState = component.state.value
            flashingState.isFlashing.shouldBeTrue()

            component.onInstallDownloadedUpdate()
            advanceUntilIdle()
            repo.launchCount shouldBe 0

            // Cancel flash; rapid double-click should only invoke launch once
            component.onCancelFlash()
            val idleState = component.state.value
            idleState.isFlashing.shouldBeFalse()
            component.onInstallDownloadedUpdate()
            component.onInstallDownloadedUpdate()
            val launchingState = component.state.value
            val launchingReady = launchingState.updateState.shouldBeInstanceOf<AppUpdateState.ReadyToInstall>()
            launchingReady.isLaunching.shouldBeTrue()

            launchGate.complete(Unit)
            advanceUntilIdle()
            repo.launchCount shouldBe 1
            val finalState = component.state.value
            val finalReady = finalState.updateState.shouldBeInstanceOf<AppUpdateState.ReadyToInstall>()
            finalReady.isLaunching.shouldBeFalse()
            // Portable zip should NOT close Kufus automatically
            finalReady.closeAppRequested.shouldBeFalse()

            lifecycle.destroy()
        }

    private class FakeUpdateRepository(
        private val checkResult: Result<UpdateCheckResult>,
        private val downloadEvents: List<UpdateDownloadProgress> = emptyList(),
        private val launchGate: CompletableDeferred<Unit>? = null,
    ) : UpdateRepository {
        var launchedPath: String? = null
        var launchedOs: HostOsKind? = null
        var launchCount: Int = 0
        var openedUrl: String? = null
        var lastIncludePreReleases: Boolean? = null

        override suspend fun checkForUpdates(
            currentVersion: String,
            hostOs: HostOsKind,
            includePreReleases: Boolean,
        ): Result<UpdateCheckResult> {
            lastIncludePreReleases = includePreReleases
            return checkResult
        }

        override fun downloadAndVerifyUpdate(
            release: AppRelease,
            asset: ReleaseAsset,
        ): Flow<UpdateDownloadProgress> =
            flow {
                for (event in downloadEvents) {
                    emit(event)
                }
            }

        override suspend fun launchUpdateArtifact(
            filePath: String,
            hostOs: HostOsKind,
        ): Result<Unit> {
            launchGate?.await()
            launchCount += 1
            launchedPath = filePath
            launchedOs = hostOs
            return Result.success(Unit)
        }

        override suspend fun openReleasePage(url: String): Result<Unit> {
            openedUrl = url
            return Result.success(Unit)
        }
    }
}
