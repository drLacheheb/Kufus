package io.github.drlacheheb.kufus.ui.flasher

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.drlacheheb.kufus.AppBuildConfig
import io.github.drlacheheb.kufus.disk.format.core.filesystemDisplayName
import io.github.drlacheheb.kufus.disk.format.core.sanitizeVolumeLabel
import io.github.drlacheheb.kufus.disk.model.ImageFormat
import io.github.drlacheheb.kufus.disk.model.ImageInfo
import io.github.drlacheheb.kufus.disk.model.UsbDrive
import io.github.drlacheheb.kufus.disk.model.WindowsVersionFamily
import io.github.drlacheheb.kufus.disk.model.formatByteSize
import io.github.drlacheheb.kufus.domain.update.formatReleaseNotesSummary
import io.github.drlacheheb.kufus.domain.update.isArchiveOrPortableAsset
import io.github.drlacheheb.kufus.ui.components.KufusActionButton
import io.github.drlacheheb.kufus.ui.components.KufusCheckboxRow
import io.github.drlacheheb.kufus.ui.components.KufusControlGap
import io.github.drlacheheb.kufus.ui.components.KufusControlShape
import io.github.drlacheheb.kufus.ui.components.KufusFieldHeight
import io.github.drlacheheb.kufus.ui.components.KufusIcons
import io.github.drlacheheb.kufus.ui.components.KufusModalDialog
import io.github.drlacheheb.kufus.ui.theme.CaptionXs
import io.github.drlacheheb.kufus.ui.theme.KufusTheme
import io.github.drlacheheb.kufus.ui.theme.LabelSm
import io.github.drlacheheb.kufus.ui.theme.MonoCode
import io.github.drlacheheb.kufus.ui.theme.MonoDetail
import io.github.drlacheheb.kufus.ui.theme.UiLabelBold

@Composable
internal fun KufusDestructiveDriveDialog(
    title: String,
    confirmLabel: String,
    drive: UsbDrive,
    summaryLine: String,
    ejectLabel: String,
    ejectChecked: Boolean,
    onEjectToggle: (Boolean) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    extraToggleLabel: String? = null,
    extraToggleChecked: Boolean = false,
    onExtraToggle: ((Boolean) -> Unit)? = null,
) {
    val palette = KufusTheme.palette
    KufusModalDialog(
        title = title,
        icon = KufusIcons.Warning,
        iconTint = palette.destructiveAccent,
        onDismiss = onDismiss,
        modifier = modifier,
        footer = {
            KufusActionButton(
                text = "Cancel",
                enabled = true,
                onClick = onDismiss,
            )
            Button(
                onClick = onConfirm,
                shape = KufusControlShape,
                colors =
                    ButtonDefaults.buttonColors(
                        containerColor = palette.error,
                        contentColor = palette.onError,
                    ),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 0.dp),
                modifier =
                    Modifier
                        .widthIn(min = 84.dp)
                        .height(KufusFieldHeight)
                        .pointerHoverIcon(PointerIcon.Hand),
            ) {
                Text(
                    text = confirmLabel,
                    style = UiLabelBold.copy(fontSize = 13.sp, color = palette.onError),
                )
            }
        },
    ) {
        Text(
            text = "All data on this drive will be permanently erased.",
            style = LabelSm.copy(fontWeight = FontWeight.Normal, color = palette.onSurface),
        )
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = "${drive.model} (${formatByteSize(drive.sizeBytes)})",
                style = UiLabelBold.copy(fontSize = 13.sp, color = palette.onSurface),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = if (summaryLine.isNotBlank()) "${drive.id} • $summaryLine" else drive.id,
                style = MonoDetail.copy(color = palette.onSurfaceVariant),
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            if (extraToggleLabel != null && onExtraToggle != null) {
                KufusCheckboxRow(
                    label = extraToggleLabel,
                    checked = extraToggleChecked,
                    onCheckedChange = onExtraToggle,
                )
            }
            KufusCheckboxRow(
                label = ejectLabel,
                checked = ejectChecked,
                onCheckedChange = onEjectToggle,
            )
        }
    }
}

@Composable
internal fun ConfirmFormatDialog(
    drive: UsbDrive,
    formatOptions: FormatOptionsState,
    ejectAfterFormat: Boolean,
    onEjectToggle: (Boolean) -> Unit,
    onConfirmFormat: () -> Unit,
    onDismissConfirm: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cleanLabel = sanitizeVolumeLabel(formatOptions.volumeLabel, formatOptions.filesystem)
    val parts =
        buildList {
            add(formatOptions.partitionScheme.name)
            add(filesystemDisplayName(formatOptions.filesystem))
            if (cleanLabel.isNotEmpty()) add(cleanLabel)
            if (!formatOptions.quickFormat) add("Full zero wipe")
        }

    KufusDestructiveDriveDialog(
        title = "Format USB Drive",
        confirmLabel = "Format",
        drive = drive,
        summaryLine = parts.joinToString(" • "),
        ejectLabel = "Safe-eject after formatting",
        ejectChecked = ejectAfterFormat,
        onEjectToggle = onEjectToggle,
        onConfirm = onConfirmFormat,
        onDismiss = onDismissConfirm,
        modifier = modifier,
    )
}

@Composable
internal fun RufusImageInfoDialog(
    image: ImageInfo,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val fileName = fileDisplayName(image.path)
    val formatLabel =
        when (image.format) {
            ImageFormat.HYBRID_ISO -> "Bootable ISO"
            ImageFormat.WINDOWS_ISO -> "Windows ISO"
            ImageFormat.RAW_IMAGE -> "Raw Disk Image"
            ImageFormat.COMPRESSED_IMAGE -> "Compressed (${image.compression.name})"
            ImageFormat.UNKNOWN -> "Unrecognized Image"
        }
    val sizeText =
        image.uncompressedSizeHintBytes?.let { hint ->
            "${formatByteSize(image.sizeBytes)} (~${formatByteSize(hint)} uncompressed)"
        } ?: formatByteSize(image.sizeBytes)

    KufusModalDialog(
        title = "Image Details",
        onDismiss = onDismiss,
        modifier = modifier,
        footer = {
            KufusActionButton(text = "OK", enabled = true, emphasized = true, onClick = onDismiss)
        },
    ) {
        SelectionContainer {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DialogKeyValueRow(label = "File", value = fileName)
                DialogKeyValueRow(label = "Format", value = formatLabel)
                DialogKeyValueRow(label = "Size", value = sizeText)
                image.windowsMetadata?.let { meta ->
                    val familyLabel =
                        when (meta.versionFamily) {
                            WindowsVersionFamily.WINDOWS_11 -> "Windows 11"
                            WindowsVersionFamily.WINDOWS_10 -> "Windows 10"
                            WindowsVersionFamily.UNKNOWN -> null
                        }
                    val osSummary =
                        buildList {
                            if (familyLabel != null) add(familyLabel)
                            meta.buildNumber?.let { add("Build $it") }
                            add(meta.architecture.unattendValue)
                            meta.defaultLanguage?.let { add(it) }
                        }.joinToString(" • ")
                    if (osSummary.isNotBlank()) {
                        DialogKeyValueRow(label = "System", value = osSummary)
                    }
                    if (meta.volumeLabel.isNotBlank()) {
                        DialogKeyValueRow(label = "Label", value = meta.volumeLabel)
                    }
                    if (meta.installImagePath.isNotBlank()) {
                        DialogKeyValueRow(
                            label = "Install",
                            value = "${meta.installImagePath} (${formatByteSize(meta.installImageSizeBytes)})",
                        )
                    }
                }
                DialogKeyValueRow(label = "Path", value = image.path, mono = true)
            }
        }
    }
}

@Composable
private fun DialogKeyValueRow(
    label: String,
    value: String,
    mono: Boolean = false,
) {
    val palette = KufusTheme.palette
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = label,
            style = LabelSm.copy(fontWeight = FontWeight.Medium, color = palette.onSurfaceVariant),
            modifier = Modifier.width(56.dp),
        )
        Text(
            text = value,
            style =
                if (mono) {
                    MonoDetail.copy(color = palette.onSurfaceVariant)
                } else {
                    LabelSm.copy(fontWeight = FontWeight.Normal, color = palette.onSurface)
                },
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
internal fun RufusLogDialog(
    entries: List<String>,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = KufusTheme.palette
    KufusModalDialog(
        title = "Operation Log",
        onDismiss = onDismiss,
        modifier = modifier,
        footer = {
            KufusActionButton(text = "Close", enabled = true, onClick = onDismiss)
        },
    ) {
        Surface(
            color = palette.inputBackground,
            shape = KufusControlShape,
            border = BorderStroke(1.dp, palette.border),
            modifier =
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 140.dp, max = 280.dp),
        ) {
            val logText =
                if (entries.isEmpty()) {
                    "No operations recorded in this session yet."
                } else {
                    entries.joinToString("\n")
                }
            Box(
                modifier =
                    Modifier
                        .verticalScroll(rememberScrollState())
                        .padding(10.dp),
            ) {
                SelectionContainer {
                    Text(
                        text = logText,
                        style = MonoCode.copy(fontSize = 11.sp, lineHeight = 16.sp, color = palette.onSurface),
                    )
                }
            }
        }
    }
}

@Composable
internal fun RufusAboutDialog(
    updateState: AppUpdateState,
    includePreReleases: Boolean,
    isFlashing: Boolean,
    onToggleIncludePreReleases: (Boolean) -> Unit,
    onCheckForUpdates: () -> Unit,
    onDownloadUpdate: () -> Unit,
    onInstallUpdate: () -> Unit,
    onCancelDownload: () -> Unit,
    onOpenReleasePage: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = KufusTheme.palette
    val isDownloadingOrVerifying = updateState is AppUpdateState.Downloading || updateState is AppUpdateState.Verifying
    val canRecheck =
        updateState is AppUpdateState.Idle ||
            updateState is AppUpdateState.UpToDate ||
            updateState is AppUpdateState.Error ||
            updateState is AppUpdateState.Available
    KufusModalDialog(
        title = "About Kufus",
        onDismiss = onDismiss,
        modifier = modifier,
        footer = {
            if (canRecheck) {
                KufusActionButton(
                    text = if (updateState is AppUpdateState.Error) "Retry Check" else "Check for Updates",
                    enabled = true,
                    onClick = onCheckForUpdates,
                )
            }
            KufusActionButton(
                text = "Close",
                enabled = true,
                emphasized = updateState !is AppUpdateState.Available && updateState !is AppUpdateState.ReadyToInstall,
                onClick = onDismiss,
            )
        },
    ) {
        Text(
            text = "Kufus v${AppBuildConfig.VERSION}",
            style = UiLabelBold.copy(fontSize = 14.sp, color = palette.onSurface),
        )
        Text(
            text = "USB image flasher, Windows ISO preparer, and drive formatter.",
            style = LabelSm.copy(fontWeight = FontWeight.Normal, lineHeight = 18.sp, color = palette.onSurfaceVariant),
        )
        HorizontalDivider(thickness = 1.dp, color = palette.outlineVariant)
        KufusCheckboxRow(
            label = "Include pre-releases (alpha, beta, rc)",
            checked = includePreReleases,
            enabled = !isDownloadingOrVerifying,
            onCheckedChange = onToggleIncludePreReleases,
        )
        AboutUpdateSection(
            updateState = updateState,
            isFlashing = isFlashing,
            onDownloadUpdate = onDownloadUpdate,
            onInstallUpdate = onInstallUpdate,
            onCancelDownload = onCancelDownload,
            onOpenReleasePage = onOpenReleasePage,
        )
    }
}

@Composable
private fun AboutUpdateSection(
    updateState: AppUpdateState,
    isFlashing: Boolean,
    onDownloadUpdate: () -> Unit,
    onInstallUpdate: () -> Unit,
    onCancelDownload: () -> Unit,
    onOpenReleasePage: () -> Unit,
) {
    val palette = KufusTheme.palette
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        when (updateState) {
            AppUpdateState.Idle -> {
                Text(
                    text = "Check GitHub Releases to download and verify the latest installer.",
                    style = CaptionXs.copy(color = palette.outline),
                )
            }
            AppUpdateState.Checking -> {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(
                        color = palette.primary,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(14.dp),
                    )
                    Text(
                        text = "Checking GitHub Releases...",
                        style = LabelSm.copy(fontWeight = FontWeight.Normal, color = palette.onSurfaceVariant),
                    )
                }
            }
            is AppUpdateState.UpToDate -> {
                val fallbackStable = updateState.fallbackStableRelease
                if (fallbackStable != null) {
                    Text(
                        text = "You're on pre-release v${updateState.currentVersion}. You'll get the next stable release automatically.",
                        style = LabelSm.copy(fontWeight = FontWeight.Normal, color = palette.onSurface),
                    )
                    Text(
                        text = "Want to switch back now? Latest stable is ${fallbackStable.tagName}.",
                        style = CaptionXs.copy(color = palette.onSurfaceVariant),
                    )
                    KufusActionButton(
                        text = "Open ${fallbackStable.tagName}",
                        enabled = true,
                        onClick = onOpenReleasePage,
                    )
                } else {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = KufusIcons.CheckCircle,
                            contentDescription = null,
                            tint = palette.secondary,
                            modifier = Modifier.size(15.dp),
                        )
                        Text(
                            text = "You're up to date (v${updateState.currentVersion}).",
                            style = LabelSm.copy(fontWeight = FontWeight.Normal, color = palette.onSurface),
                        )
                    }
                }
            }
            is AppUpdateState.Available -> {
                AboutUpdateAvailableCard(
                    state = updateState,
                    onDownloadUpdate = onDownloadUpdate,
                    onOpenReleasePage = onOpenReleasePage,
                )
            }
            is AppUpdateState.Downloading -> {
                val fraction = calculateProgressFraction(updateState.bytesDownloaded, updateState.totalBytes)
                val progressText =
                    if (updateState.totalBytes > 0L) {
                        "${formatByteSize(updateState.bytesDownloaded)} / ${formatByteSize(updateState.totalBytes)}"
                    } else {
                        formatByteSize(updateState.bytesDownloaded)
                    }
                Text(
                    text = "Downloading ${updateState.asset.name}",
                    style = LabelSm.copy(color = palette.onSurface),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (fraction != null) {
                    LinearProgressIndicator(
                        progress = { fraction.coerceIn(0f, 1f) },
                        color = palette.secondaryContainer,
                        trackColor = palette.surfaceContainerLowest,
                        modifier = Modifier.fillMaxWidth().height(6.dp),
                    )
                } else {
                    LinearProgressIndicator(
                        color = palette.secondaryContainer,
                        trackColor = palette.surfaceContainerLowest,
                        modifier = Modifier.fillMaxWidth().height(6.dp),
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(text = progressText, style = CaptionXs.copy(color = palette.onSurfaceVariant))
                    KufusActionButton(text = "Cancel", enabled = true, onClick = onCancelDownload)
                }
            }
            is AppUpdateState.Verifying -> {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(
                        color = palette.secondary,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(14.dp),
                    )
                    Text(
                        text = "Verifying SHA-256 checksum for ${updateState.asset.name}...",
                        style = LabelSm.copy(fontWeight = FontWeight.Normal, color = palette.onSurfaceVariant),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            is AppUpdateState.ReadyToInstall -> {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = KufusIcons.CheckCircle,
                        contentDescription = null,
                        tint = palette.secondary,
                        modifier = Modifier.size(15.dp),
                    )
                    val verifiedLabel = if (updateState.sha256Verified) "SHA-256 verified" else "Downloaded"
                    Text(
                        text = "v${updateState.release.version.normalized} ready ($verifiedLabel)",
                        style = LabelSm.copy(color = palette.onSurface),
                    )
                }
                Text(
                    text = updateState.filePath,
                    style = MonoDetail.copy(fontSize = 11.sp, color = palette.outline),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                val actionLabel = if (isArchiveOrPortableAsset(updateState.asset.name)) "Open Download" else "Install Update"
                val canLaunchUpdate = !isFlashing && !updateState.isLaunching
                if (isFlashing) {
                    Text(
                        text = "Finish or cancel the active drive operation before installing.",
                        style = CaptionXs.copy(color = palette.onSurfaceVariant),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(KufusControlGap)) {
                    KufusActionButton(
                        text = if (updateState.isLaunching) "Opening..." else actionLabel,
                        enabled = canLaunchUpdate,
                        emphasized = canLaunchUpdate,
                        onClick = onInstallUpdate,
                    )
                    KufusActionButton(
                        text = "Release Page",
                        enabled = true,
                        onClick = onOpenReleasePage,
                    )
                }
            }
            is AppUpdateState.Error -> {
                Text(
                    text = updateState.message,
                    style = LabelSm.copy(fontWeight = FontWeight.Normal, color = palette.error),
                )
                KufusActionButton(
                    text = "Open Releases",
                    enabled = true,
                    onClick = onOpenReleasePage,
                )
            }
        }
    }
}

@Composable
private fun AboutUpdateAvailableCard(
    state: AppUpdateState.Available,
    onDownloadUpdate: () -> Unit,
    onOpenReleasePage: () -> Unit,
) {
    val palette = KufusTheme.palette
    val release = state.release
    val asset = state.recommendedAsset
    val summary = formatReleaseNotesSummary(release.notes)

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val sizeSuffix = asset?.takeIf { it.sizeBytes > 0L }?.let { " • ${formatByteSize(it.sizeBytes)}" }.orEmpty()
        Text(
            text = "Update available: ${release.tagName}$sizeSuffix",
            style = UiLabelBold.copy(fontSize = 13.sp, color = palette.onSurface),
        )
        if (summary.isNotBlank()) {
            Surface(
                color = palette.inputBackground,
                shape = KufusControlShape,
                border = BorderStroke(1.dp, palette.border),
                modifier = Modifier.fillMaxWidth().heightIn(max = 110.dp),
            ) {
                Box(
                    modifier =
                        Modifier
                            .verticalScroll(rememberScrollState())
                            .padding(8.dp),
                ) {
                    Text(
                        text = summary,
                        style = CaptionXs.copy(lineHeight = 16.sp, color = palette.onSurfaceVariant),
                    )
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(KufusControlGap)) {
            if (asset != null) {
                KufusActionButton(
                    text = "Download Update",
                    enabled = true,
                    emphasized = true,
                    onClick = onDownloadUpdate,
                )
            }
            KufusActionButton(
                text = "Release Page",
                enabled = true,
                emphasized = asset == null,
                onClick = onOpenReleasePage,
            )
        }
    }
}
