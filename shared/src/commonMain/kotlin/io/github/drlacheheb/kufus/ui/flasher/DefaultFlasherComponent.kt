package io.github.drlacheheb.kufus.ui.flasher

import com.arkivanov.decompose.ComponentContext
import com.arkivanov.decompose.value.MutableValue
import com.arkivanov.decompose.value.Value
import com.arkivanov.decompose.value.update
import com.arkivanov.essenty.lifecycle.doOnDestroy
import io.github.drlacheheb.kufus.AppBuildConfig
import io.github.drlacheheb.kufus.disk.flash.FlashRequest
import io.github.drlacheheb.kufus.disk.format.core.sanitizeVolumeLabel
import io.github.drlacheheb.kufus.disk.format.core.supportedClusterSizes
import io.github.drlacheheb.kufus.disk.model.DEFAULT_FORMAT_VOLUME_LABEL
import io.github.drlacheheb.kufus.disk.model.FilesystemType
import io.github.drlacheheb.kufus.disk.model.FlashPhase
import io.github.drlacheheb.kufus.disk.model.FormatRequest
import io.github.drlacheheb.kufus.disk.model.HostOsKind
import io.github.drlacheheb.kufus.disk.model.ImageFormat
import io.github.drlacheheb.kufus.disk.model.ImageInfo
import io.github.drlacheheb.kufus.disk.model.PartitionScheme
import io.github.drlacheheb.kufus.disk.model.UsbDrive
import io.github.drlacheheb.kufus.disk.model.WindowsFlashRequest
import io.github.drlacheheb.kufus.disk.model.WindowsUserExperienceOptions
import io.github.drlacheheb.kufus.disk.model.WindowsVersionFamily
import io.github.drlacheheb.kufus.disk.model.WorkerEvent
import io.github.drlacheheb.kufus.domain.repository.AppPreferencesRepository
import io.github.drlacheheb.kufus.domain.repository.DiskRepository
import io.github.drlacheheb.kufus.domain.repository.FlashRepository
import io.github.drlacheheb.kufus.domain.repository.FormatRepository
import io.github.drlacheheb.kufus.domain.repository.HostUserEnvironment
import io.github.drlacheheb.kufus.domain.repository.ImageFilePicker
import io.github.drlacheheb.kufus.domain.repository.ImageRepository
import io.github.drlacheheb.kufus.domain.repository.UpdateRepository
import io.github.drlacheheb.kufus.domain.update.AppVersion
import io.github.drlacheheb.kufus.domain.update.UpdateCheckResult
import io.github.drlacheheb.kufus.domain.update.UpdateDownloadProgress
import io.github.drlacheheb.kufus.domain.update.shouldCloseAppAfterLaunchingUpdate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext

private const val RELEASES_FALLBACK_URL = "https://github.com/drlacheheb/Kufus/releases"

@Suppress("TooManyFunctions")
class DefaultFlasherComponent(
    componentContext: ComponentContext,
    private val diskRepository: DiskRepository,
    private val imageRepository: ImageRepository =
        ImageRepository { Result.failure(IllegalStateException("Image inspection unavailable.")) },
    private val imageFilePicker: ImageFilePicker = ImageFilePicker { null },
    private val flashRepository: FlashRepository = FlashRepository { emptyFlow() },
    private val formatRepository: FormatRepository = FormatRepository { emptyFlow() },
    private val hostUserEnvironment: HostUserEnvironment = HostUserEnvironment.Empty,
    private val updateRepository: UpdateRepository = UpdateRepository.NoOp,
    private val appPreferencesRepository: AppPreferencesRepository = AppPreferencesRepository.NoOp,
    private val currentAppVersion: String = AppBuildConfig.VERSION,
    autoCheckForUpdates: Boolean = false,
    platformName: String = "",
    hostOs: HostOsKind = HostOsKind.LINUX,
    mainContext: CoroutineContext = Dispatchers.Main,
) : FlasherComponent,
    ComponentContext by componentContext {
    private val scope = CoroutineScope(SupervisorJob() + mainContext)
    private val _state =
        MutableValue(
            FlasherUiState(
                platformName = platformName,
                hostOs = hostOs,
                includePreReleaseUpdates =
                    appPreferencesRepository.getIncludePreReleases()
                        ?: (AppVersion.parse(currentAppVersion)?.isPreRelease == true),
            ),
        )
    override val state: Value<FlasherUiState> = _state
    private var refreshJob: Job? = null
    private var watchJob: Job? = null
    private var browseJob: Job? = null
    private var inspectJob: Job? = null
    private var flashJob: Job? = null
    private var updateCheckJob: Job? = null
    private var updateDownloadJob: Job? = null

    init {
        lifecycle.doOnDestroy { scope.cancel() }
        onRefreshDrives()
        observeHotplugDrives()
        if (autoCheckForUpdates) {
            checkForUpdatesInternal(silent = true)
        }
    }

    override fun onRefreshDrives() {
        if (_state.value.isFlashing) return
        refreshJob?.cancel()
        refreshJob =
            scope.launch {
                _state.update { it.copy(isScanning = true, errorMessage = null) }
                diskRepository
                    .listUsbDrives()
                    .onSuccess(::applyDriveList)
                    .onFailure { error ->
                        _state.update { current ->
                            current.copy(
                                isScanning = false,
                                errorMessage = error.message ?: "Failed to scan USB drives.",
                            )
                        }
                    }
            }
    }

    override fun onSelectDrive(driveId: String) {
        if (_state.value.isFlashing) return
        _state.update { current -> FlasherStateReducer.applySelectedDrive(current, driveId) }
    }

    override fun onSelectBootSelectionMode(mode: BootSelectionMode) {
        if (_state.value.isFlashing) return
        _state.update { current -> FlasherStateReducer.applyBootSelectionMode(current, mode) }
    }

    override fun onSelectImagePath(path: String) {
        if (_state.value.isFlashing) return
        if (path.isBlank()) {
            _state.update {
                it.copy(
                    bootSelectionMode = BootSelectionMode.DISK_OR_ISO,
                    isInspectingImage = false,
                    imageErrorMessage = "Image path cannot be blank.",
                )
            }
            return
        }
        inspectJob?.cancel()
        _state.update {
            it.copy(
                bootSelectionMode = BootSelectionMode.DISK_OR_ISO,
                selectedImagePath = path,
                inspectedImage = null,
                isInspectingImage = true,
                imageErrorMessage = null,
                flashState = FlashOperationState.Idle,
            )
        }
        inspectJob =
            scope.launch {
                imageRepository
                    .inspectImage(path)
                    .onSuccess { info ->
                        _state.update { current ->
                            if (current.selectedImagePath != path) {
                                current
                            } else {
                                applyInspectedImageState(current, info)
                            }
                        }
                    }.onFailure { error ->
                        _state.update { current ->
                            if (current.selectedImagePath != path) {
                                current
                            } else {
                                current.copy(
                                    inspectedImage = null,
                                    isInspectingImage = false,
                                    imageErrorMessage = error.message ?: "Failed to inspect image.",
                                )
                            }
                        }
                    }
            }
    }

    override fun onBrowseImage() {
        if (_state.value.isFlashing) return
        browseJob?.cancel()
        browseJob =
            scope.launch {
                val pickedPath =
                    try {
                        imageFilePicker.pickImagePath()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (
                        @Suppress("TooGenericExceptionCaught") e: Exception,
                    ) {
                        _state.update { it.copy(imageErrorMessage = e.message ?: "Failed to open file picker.") }
                        null
                    }
                if (!pickedPath.isNullOrBlank()) {
                    onSelectImagePath(pickedPath)
                }
            }
    }

    override fun onClearImage() {
        if (_state.value.isFlashing) return
        inspectJob?.cancel()
        _state.update {
            it.copy(
                selectedImagePath = null,
                inspectedImage = null,
                isInspectingImage = false,
                imageErrorMessage = null,
                flashState = FlashOperationState.Idle,
            )
        }
    }

    override fun onSelectPartitionScheme(scheme: PartitionScheme) {
        if (_state.value.isFlashing) return
        _state.update { it.copy(formatOptions = it.formatOptions.copy(partitionScheme = scheme)) }
    }

    override fun onSelectFilesystem(filesystem: FilesystemType) {
        if (_state.value.isFlashing) return
        _state.update { current -> FlasherStateReducer.applySelectedFilesystem(current, filesystem) }
    }

    override fun onUpdateVolumeLabel(label: String) {
        if (_state.value.isFlashing) return
        _state.update { current ->
            current.copy(
                formatOptions =
                    current.formatOptions.copy(
                        volumeLabel = label,
                        isVolumeLabelUserEdited = true,
                    ),
            )
        }
    }

    override fun onSelectClusterSize(clusterSizeBytes: Int?) {
        if (_state.value.isFlashing) return
        _state.update { current ->
            val validClusters = supportedClusterSizes(current.formatOptions.filesystem)
            if (clusterSizeBytes !in validClusters) return@update current
            current.copy(formatOptions = current.formatOptions.copy(clusterSizeBytes = clusterSizeBytes))
        }
    }

    override fun onToggleQuickFormat(enabled: Boolean) {
        if (_state.value.isFlashing) return
        _state.update { current ->
            current.copy(formatOptions = current.formatOptions.copy(quickFormat = enabled))
        }
    }

    override fun onRequestFlash() {
        val current = _state.value
        if (!current.canFlash) return
        val nextConfirmState: FlashOperationState =
            if (current.isWindowsIsoSelected) {
                val versionFamily = current.inspectedImage?.windowsMetadata?.versionFamily ?: WindowsVersionFamily.UNKNOWN
                if (versionFamily == WindowsVersionFamily.WINDOWS_LEGACY) {
                    FlashOperationState.Confirming(
                        verifyAfterWrite = false,
                        ejectAfterWrite = true,
                        windowsOptions = WindowsUserExperienceOptions.Disabled,
                    )
                } else {
                    FlashOperationState.ConfirmingWindows(
                        options =
                            WindowsUserExperienceOptions(
                                bypassSystemRequirements = versionFamily != WindowsVersionFamily.WINDOWS_10,
                            ),
                        ejectAfterWrite = true,
                        defaultUsername = hostUserEnvironment.defaultUsername,
                        defaultLocaleTag = hostUserEnvironment.defaultLocaleTag,
                        versionFamily = versionFamily,
                    )
                }
            } else {
                FlashOperationState.Confirming(verifyAfterWrite = true, ejectAfterWrite = true)
            }
        _state.update { it.copy(flashState = nextConfirmState) }
    }

    override fun onUpdateWindowsUserExperience(options: WindowsUserExperienceOptions) {
        _state.update { current ->
            val confirming = current.flashState as? FlashOperationState.ConfirmingWindows ?: return@update current
            current.copy(flashState = confirming.copy(options = options))
        }
    }

    override fun onConfirmWindowsUserExperience() {
        _state.update { current ->
            val confirming = current.flashState as? FlashOperationState.ConfirmingWindows ?: return@update current
            current.copy(
                flashState =
                    FlashOperationState.Confirming(
                        verifyAfterWrite = false,
                        ejectAfterWrite = confirming.ejectAfterWrite,
                        windowsOptions = confirming.options,
                    ),
            )
        }
    }

    override fun onToggleVerifyAfterWrite(enabled: Boolean) {
        _state.update { current ->
            val confirming = current.flashState as? FlashOperationState.Confirming ?: return@update current
            current.copy(flashState = confirming.copy(verifyAfterWrite = enabled))
        }
    }

    override fun onToggleEjectAfterWrite(enabled: Boolean) {
        _state.update { current ->
            when (val flashState = current.flashState) {
                is FlashOperationState.Confirming -> current.copy(flashState = flashState.copy(ejectAfterWrite = enabled))
                is FlashOperationState.ConfirmingWindows -> current.copy(flashState = flashState.copy(ejectAfterWrite = enabled))
                else -> current
            }
        }
    }

    override fun onRequestFormat() {
        if (!_state.value.canFormat) return
        _state.update {
            it.copy(flashState = FlashOperationState.ConfirmingFormat(ejectAfterFormat = false))
        }
    }

    override fun onToggleEjectAfterFormat(enabled: Boolean) {
        _state.update { current ->
            val confirming = current.flashState as? FlashOperationState.ConfirmingFormat ?: return@update current
            current.copy(flashState = confirming.copy(ejectAfterFormat = enabled))
        }
    }

    override fun onDismissConfirmation() {
        _state.update { current ->
            when (current.flashState) {
                is FlashOperationState.Confirming,
                is FlashOperationState.ConfirmingWindows,
                is FlashOperationState.ConfirmingFormat,
                -> current.copy(flashState = FlashOperationState.Idle)
                else -> current
            }
        }
    }

    override fun onConfirmFlash() {
        val current = _state.value
        val image = current.inspectedImage ?: return
        val drive = current.selectedDrive ?: return
        if (!current.canFlash) return
        val confirming = current.flashState as? FlashOperationState.Confirming
        val windowsOptions = confirming?.windowsOptions
        if (image.format == ImageFormat.WINDOWS_ISO || windowsOptions != null) {
            launchWindowsInstallFlash(current, image, drive, confirming, windowsOptions)
        } else {
            launchRawImageFlash(current, image, drive, confirming)
        }
    }

    private fun launchRawImageFlash(
        current: FlasherUiState,
        image: ImageInfo,
        drive: UsbDrive,
        confirming: FlashOperationState.Confirming?,
    ) {
        val verifyAfterWrite = confirming?.verifyAfterWrite ?: true
        val ejectAfterWrite = confirming?.ejectAfterWrite ?: true
        flashJob?.cancel()
        _state.update {
            it.copy(
                flashState =
                    FlashOperationState.Flashing(
                        phase = FlashPhase.UNMOUNTING,
                        totalBytes = current.requiredSizeBytes ?: image.sizeBytes,
                        operationKind = ActiveOperationKind.FLASH,
                    ),
            )
        }
        val request = FlashRequest(image.path, drive.id, verifyAfterWrite, ejectAfterWrite)
        flashJob =
            scope.launch {
                runWorkerCollection(
                    stream = flashRepository.flashImage(request),
                    operationKind = ActiveOperationKind.FLASH,
                    summaryDetail = null,
                    unexpectedExitMessage = "Flash worker exited before reporting completion.",
                    unexpectedFailureMessage = "Unexpected flash failure.",
                )
            }
    }

    private fun launchWindowsInstallFlash(
        current: FlasherUiState,
        image: ImageInfo,
        drive: UsbDrive,
        confirming: FlashOperationState.Confirming?,
        windowsOptions: WindowsUserExperienceOptions?,
    ) {
        val ejectAfterWrite = confirming?.ejectAfterWrite ?: true
        val options = windowsOptions ?: WindowsUserExperienceOptions()
        val rawLabel = current.formatOptions.volumeLabel.ifBlank { DEFAULT_FORMAT_VOLUME_LABEL }
        val cleanLabel = sanitizeVolumeLabel(rawLabel, current.formatOptions.filesystem).ifBlank { DEFAULT_FORMAT_VOLUME_LABEL }
        val payloadBytes = image.windowsMetadata?.totalPayloadBytes ?: image.sizeBytes
        flashJob?.cancel()
        _state.update {
            it.copy(
                flashState =
                    FlashOperationState.Flashing(
                        phase = FlashPhase.UNMOUNTING,
                        totalBytes = payloadBytes,
                        operationKind = ActiveOperationKind.FLASH,
                    ),
            )
        }
        val request =
            WindowsFlashRequest(
                imagePath = image.path,
                deviceId = drive.id,
                partitionScheme = current.formatOptions.partitionScheme,
                filesystem = current.formatOptions.filesystem,
                volumeLabel = cleanLabel,
                clusterSizeBytes = current.formatOptions.clusterSizeBytes,
                quickFormat = current.formatOptions.quickFormat,
                ejectAfterWrite = ejectAfterWrite,
                userExperience = options,
            )
        val summary = FlasherStateReducer.buildFormatSummaryDetail(current.formatOptions.partitionScheme, current.formatOptions.filesystem, cleanLabel)
        flashJob =
            scope.launch {
                runWorkerCollection(
                    stream = flashRepository.flashWindowsIso(request),
                    operationKind = ActiveOperationKind.FLASH,
                    summaryDetail = summary,
                    unexpectedExitMessage = "Windows installer worker exited before reporting completion.",
                    unexpectedFailureMessage = "Unexpected Windows installer failure.",
                )
            }
    }

    private fun applyInspectedImageState(
        current: FlasherUiState,
        info: ImageInfo,
    ): FlasherUiState = FlasherStateReducer.applyInspectedImage(current, info)

    override fun onConfirmFormat() {
        val current = _state.value
        val drive = current.selectedDrive ?: return
        if (!current.canFormat) return
        val confirming = current.flashState as? FlashOperationState.ConfirmingFormat
        val ejectAfterFormat = confirming?.ejectAfterFormat ?: false
        val opts = current.formatOptions
        val sanitizedLabel = sanitizeVolumeLabel(opts.volumeLabel, opts.filesystem)

        flashJob?.cancel()
        _state.update {
            it.copy(
                flashState =
                    FlashOperationState.Flashing(
                        phase = FlashPhase.UNMOUNTING,
                        totalBytes = if (opts.quickFormat) 0L else drive.sizeBytes,
                        operationKind = ActiveOperationKind.FORMAT,
                    ),
            )
        }

        val request =
            FormatRequest(
                deviceId = drive.id,
                partitionScheme = opts.partitionScheme,
                filesystem = opts.filesystem,
                volumeLabel = sanitizedLabel,
                clusterSizeBytes = opts.clusterSizeBytes,
                quickFormat = opts.quickFormat,
                ejectAfterFormat = ejectAfterFormat,
            )
        val summary = FlasherStateReducer.buildFormatSummaryDetail(opts.partitionScheme, opts.filesystem, sanitizedLabel)
        flashJob =
            scope.launch {
                runWorkerCollection(
                    stream = formatRepository.formatDrive(request),
                    operationKind = ActiveOperationKind.FORMAT,
                    summaryDetail = summary,
                    unexpectedExitMessage = "Format worker exited before reporting completion.",
                    unexpectedFailureMessage = "Unexpected format failure.",
                )
            }
    }

    override fun onCancelFlash() {
        flashJob?.cancel()
        flashJob = null
        _state.update { current ->
            if (current.isFlashing) {
                current.copy(flashState = FlashOperationState.Idle)
            } else {
                current
            }
        }
    }

    override fun onDismissFlashResult() {
        _state.update { current ->
            if (current.flashState is FlashOperationState.Completed || current.flashState is FlashOperationState.Failed) {
                current.copy(flashState = FlashOperationState.Idle)
            } else {
                current
            }
        }
    }

    override fun onCheckForUpdates() {
        val currentUpdate = _state.value.updateState
        if (currentUpdate is AppUpdateState.Downloading || currentUpdate is AppUpdateState.Verifying) return
        checkForUpdatesInternal(silent = false)
    }

    override fun onToggleIncludePreReleaseUpdates(enabled: Boolean) {
        val currentUpdate = _state.value.updateState
        if (currentUpdate is AppUpdateState.Downloading || currentUpdate is AppUpdateState.Verifying) return
        appPreferencesRepository.setIncludePreReleases(enabled)
        _state.update { it.copy(includePreReleaseUpdates = enabled) }
        checkForUpdatesInternal(silent = false)
    }

    override fun onDownloadUpdate() {
        val available = _state.value.updateState as? AppUpdateState.Available ?: return
        val asset = available.recommendedAsset ?: return
        updateCheckJob?.cancel()
        updateDownloadJob?.cancel()
        _state.update {
            it.copy(
                updateState =
                    AppUpdateState.Downloading(
                        release = available.release,
                        asset = asset,
                        bytesDownloaded = 0L,
                        totalBytes = asset.sizeBytes,
                    ),
            )
        }
        updateDownloadJob =
            scope.launch {
                try {
                    updateRepository.downloadAndVerifyUpdate(available.release, asset).collect { progress ->
                        val nextState =
                            when (progress) {
                                is UpdateDownloadProgress.Downloading ->
                                    AppUpdateState.Downloading(
                                        release = available.release,
                                        asset = asset,
                                        bytesDownloaded = progress.bytesDownloaded,
                                        totalBytes = progress.totalBytes,
                                    )
                                UpdateDownloadProgress.VerifyingChecksum ->
                                    AppUpdateState.Verifying(release = available.release, asset = asset)
                                is UpdateDownloadProgress.ReadyToInstall ->
                                    AppUpdateState.ReadyToInstall(
                                        release = available.release,
                                        asset = asset,
                                        filePath = progress.filePath,
                                        sha256Verified = progress.sha256Verified,
                                    )
                                is UpdateDownloadProgress.Failed ->
                                    AppUpdateState.Error(progress.message)
                            }
                        _state.update { it.copy(updateState = nextState) }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (
                    @Suppress("TooGenericExceptionCaught") e: Exception,
                ) {
                    _state.update { it.copy(updateState = AppUpdateState.Error(e.message ?: "Update download failed.")) }
                }
            }
    }

    override fun onInstallDownloadedUpdate() {
        val current = _state.value
        if (current.isFlashing) return
        val ready = current.updateState as? AppUpdateState.ReadyToInstall ?: return
        if (ready.isLaunching) return
        _state.update { it.copy(updateState = ready.copy(isLaunching = true)) }
        val hostOs = current.hostOs
        scope.launch {
            updateRepository
                .launchUpdateArtifact(ready.filePath, hostOs)
                .onSuccess {
                    val shouldClose = shouldCloseAppAfterLaunchingUpdate(hostOs, ready.asset.name)
                    _state.update { latest ->
                        val currentReady = latest.updateState as? AppUpdateState.ReadyToInstall ?: return@update latest
                        latest.copy(
                            updateState =
                                currentReady.copy(
                                    isLaunching = false,
                                    closeAppRequested = shouldClose,
                                ),
                        )
                    }
                }.onFailure { error ->
                    _state.update {
                        it.copy(updateState = AppUpdateState.Error(error.message ?: "Failed to launch installer."))
                    }
                }
        }
    }

    override fun onCancelUpdateDownload() {
        val current = _state.value.updateState
        updateDownloadJob?.cancel()
        updateDownloadJob = null
        val restored =
            when (current) {
                is AppUpdateState.Downloading -> AppUpdateState.Available(current.release, current.asset)
                is AppUpdateState.Verifying -> AppUpdateState.Available(current.release, current.asset)
                else -> current
            }
        _state.update { it.copy(updateState = restored) }
    }

    override fun onOpenUpdateReleasePage() {
        val url =
            when (val current = _state.value.updateState) {
                is AppUpdateState.Available -> current.release.htmlUrl
                is AppUpdateState.Downloading -> current.release.htmlUrl
                is AppUpdateState.Verifying -> current.release.htmlUrl
                is AppUpdateState.ReadyToInstall -> current.release.htmlUrl
                is AppUpdateState.UpToDate -> current.fallbackStableRelease?.htmlUrl.orEmpty()
                else -> RELEASES_FALLBACK_URL
            }.ifBlank { RELEASES_FALLBACK_URL }
        scope.launch {
            updateRepository
                .openReleasePage(url)
                .onFailure { error ->
                    _state.update {
                        it.copy(updateState = AppUpdateState.Error(error.message ?: "Could not open release page."))
                    }
                }
        }
    }

    private fun checkForUpdatesInternal(silent: Boolean) {
        updateCheckJob?.cancel()
        if (!silent) {
            _state.update { it.copy(updateState = AppUpdateState.Checking) }
        }
        val includePreReleases = _state.value.includePreReleaseUpdates
        updateCheckJob =
            scope.launch {
                updateRepository
                    .checkForUpdates(currentAppVersion, _state.value.hostOs, includePreReleases)
                    .onSuccess { result ->
                        when (result) {
                            is UpdateCheckResult.UpToDate ->
                                if (!silent) {
                                    _state.update {
                                        it.copy(
                                            updateState =
                                                AppUpdateState.UpToDate(
                                                    currentVersion = result.currentVersion.normalized,
                                                    fallbackStableRelease = result.latestStableRelease,
                                                ),
                                        )
                                    }
                                }
                            is UpdateCheckResult.UpdateAvailable ->
                                _state.update {
                                    it.copy(
                                        updateState =
                                            AppUpdateState.Available(
                                                release = result.latestRelease,
                                                recommendedAsset = result.recommendedAsset,
                                            ),
                                    )
                                }
                        }
                    }.onFailure { error ->
                        if (!silent) {
                            _state.update {
                                it.copy(updateState = AppUpdateState.Error(error.message ?: "Failed to check for updates."))
                            }
                        }
                    }
            }
    }

    private suspend fun runWorkerCollection(
        stream: Flow<WorkerEvent>,
        operationKind: ActiveOperationKind,
        summaryDetail: String?,
        unexpectedExitMessage: String,
        unexpectedFailureMessage: String,
    ) {
        try {
            var completed = false
            stream.collect { event ->
                if (event is WorkerEvent.Completed || event is WorkerEvent.Error) {
                    completed = true
                }
                _state.update { current -> FlasherStateReducer.applyWorkerEvent(current, event, operationKind, summaryDetail) }
                if (event is WorkerEvent.Completed) {
                    onRefreshDrives()
                }
            }
            if (!completed && _state.value.isFlashing) {
                _state.update {
                    it.copy(flashState = FlashOperationState.Failed(unexpectedExitMessage))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Exception,
        ) {
            _state.update {
                it.copy(flashState = FlashOperationState.Failed(e.message ?: unexpectedFailureMessage))
            }
        }
    }

    private fun observeHotplugDrives() {
        watchJob?.cancel()
        watchJob =
            scope.launch {
                diskRepository.observeUsbDrives().collect { result ->
                    result.onSuccess(::applyDriveList)
                }
            }
    }

    private fun applyDriveList(drives: List<UsbDrive>) {
        _state.update { current -> FlasherStateReducer.applyDriveList(current, drives) }
    }
}
