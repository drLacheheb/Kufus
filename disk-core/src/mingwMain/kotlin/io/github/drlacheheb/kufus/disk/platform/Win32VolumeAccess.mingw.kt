package io.github.drlacheheb.kufus.disk.platform

import io.github.drlacheheb.kufus.disk.io.FlashStepException
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UShortVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.plus
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import kotlinx.cinterop.wcstr
import platform.windows.CloseHandle
import platform.windows.CreateFileW
import platform.windows.DISK_EXTENT
import platform.windows.DRIVE_REMOVABLE
import platform.windows.DWORDVar
import platform.windows.DeleteVolumeMountPointW
import platform.windows.DeviceIoControl
import platform.windows.ERROR_ACCESS_DENIED
import platform.windows.ERROR_FILE_NOT_FOUND
import platform.windows.ERROR_INVALID_FUNCTION
import platform.windows.ERROR_INVALID_PARAMETER
import platform.windows.ERROR_PATH_NOT_FOUND
import platform.windows.ERROR_SHARING_VIOLATION
import platform.windows.ERROR_WRITE_PROTECT
import platform.windows.FILE_ATTRIBUTE_NORMAL
import platform.windows.FILE_FLAG_NO_BUFFERING
import platform.windows.FILE_FLAG_SEQUENTIAL_SCAN
import platform.windows.FILE_FLAG_WRITE_THROUGH
import platform.windows.FILE_SHARE_READ
import platform.windows.FILE_SHARE_WRITE
import platform.windows.FSCTL_ALLOW_EXTENDED_DASD_IO
import platform.windows.FSCTL_DISMOUNT_VOLUME
import platform.windows.FSCTL_LOCK_VOLUME
import platform.windows.FSCTL_UNLOCK_VOLUME
import platform.windows.FindFirstVolumeW
import platform.windows.FindNextVolumeW
import platform.windows.FindVolumeClose
import platform.windows.GENERIC_READ
import platform.windows.GENERIC_WRITE
import platform.windows.GetDriveTypeW
import platform.windows.GetLastError
import platform.windows.GetVolumePathNamesForVolumeNameW
import platform.windows.HANDLE
import platform.windows.INVALID_HANDLE_VALUE
import platform.windows.IOCTL_DISK_DELETE_DRIVE_LAYOUT
import platform.windows.IOCTL_DISK_IS_WRITABLE
import platform.windows.IOCTL_DISK_UPDATE_PROPERTIES
import platform.windows.IOCTL_STORAGE_GET_DEVICE_NUMBER
import platform.windows.IOCTL_STORAGE_QUERY_PROPERTY
import platform.windows.IOCTL_VOLUME_GET_VOLUME_DISK_EXTENTS
import platform.windows.MAX_PATH
import platform.windows.OPEN_EXISTING
import platform.windows.PropertyStandardQuery
import platform.windows.QueryDosDeviceW
import platform.windows.SHCNE_DRIVEREMOVED
import platform.windows.SHCNE_MEDIAINSERTED
import platform.windows.SHCNE_MEDIAREMOVED
import platform.windows.SHCNF_PATHW
import platform.windows.SHChangeNotify
import platform.windows.STORAGE_ADAPTER_DESCRIPTOR
import platform.windows.STORAGE_DEVICE_DESCRIPTOR
import platform.windows.STORAGE_DEVICE_NUMBER
import platform.windows.STORAGE_PROPERTY_QUERY
import platform.windows.Sleep
import platform.windows.StorageAdapterProperty
import platform.windows.StorageDeviceProperty
import platform.windows.VOLUME_DISK_EXTENTS

private const val MAX_PARTITION_PROBES = 32
private const val VOLUME_EXTENTS_BUFFER_BYTES = 512
private const val VOLUME_PATH_NAMES_CHARS = 512
private const val DOS_DEVICE_TARGET_CHARS = 512
private const val STORAGE_DESCRIPTOR_BUFFER_BYTES = 1024

private const val VOLUME_LOCK_ATTEMPTS = 16
private const val VOLUME_LOCK_BASE_DELAY_MS = 100u
private const val VOLUME_LOCK_STEP_DELAY_MS = 50u
private const val VOLUME_LOCK_MAX_DELAY_MS = 500u

private const val VOLUME_OPEN_ATTEMPTS = 4
private const val VOLUME_OPEN_DELAY_MS = 100u
private const val EXCLUSIVE_OPEN_ATTEMPTS = 6
private const val EXCLUSIVE_OPEN_DELAY_MS = 150u
private const val LAYOUT_DELETE_ATTEMPTS = 3
private const val LAYOUT_DELETE_DELAY_MS = 100u
private const val LAYOUT_SETTLE_DELAY_MS = 50u
private const val BUFFERED_FALLBACK_DELAY_MS = 250u

internal const val DEFAULT_WIN_TRANSFER_CHUNK_BYTES = 1_048_576
private const val MIN_WIN_TRANSFER_CHUNK_BYTES = 65_536
private const val MAX_WIN_TRANSFER_CHUNK_BYTES = 1_048_576
private const val WIN_TRANSFER_ALIGN_FLOOR_BYTES = 4096

internal data class Win32DiskVolume(
    val openPath: String,
    val mountRoots: List<String>,
)

@OptIn(ExperimentalForeignApi::class)
internal data class Win32DrivePreparationResult(
    val lockedVolumeHandles: List<HANDLE>,
    val deleteLayoutError: UInt?,
)

@OptIn(ExperimentalForeignApi::class)
internal data class Win32OpenedWriteHandle(
    val handle: HANDLE,
    val bufferedIo: Boolean,
)

@OptIn(ExperimentalForeignApi::class)
internal fun lockVolumesForEject(diskIndex: Int): List<HANDLE> {
    val volumes = enumerateDiskVolumes(diskIndex)
    val lockedHandles = mutableListOf<HANDLE>()
    try {
        for (volume in volumes) {
            notifyShellPathEvent(SHCNE_MEDIAREMOVED, volume.mountRoots)
            openAndLockVolumeForRawAccess(volume)?.let { lockedHandles += it }
        }
        return lockedHandles
    } catch (error: Throwable) {
        releaseLockedVolumeHandles(lockedHandles)
        throw error
    }
}

@OptIn(ExperimentalForeignApi::class)
internal fun prepareAndLockVolumesForRawAccess(
    devicePath: String,
    diskIndex: Int,
): Win32DrivePreparationResult {
    val volumes = enumerateDiskVolumes(diskIndex)
    val isRemovable = queryDiskIsRemovable(devicePath, volumes)
    val keptHandles = mutableListOf<HANDLE>()
    try {
        for (volume in volumes) {
            notifyShellPathEvent(SHCNE_MEDIAREMOVED, volume.mountRoots)
            val handle = openAndLockVolumeForRawAccess(volume) ?: continue
            if (isRemovable) {
                deleteVolumeMountRoots(volume.mountRoots)
                issueSimpleControlCode(handle, FSCTL_UNLOCK_VOLUME.toUInt())
                CloseHandle(handle)
                notifyShellPathEvent(SHCNE_DRIVEREMOVED, volume.mountRoots)
            } else {
                keptHandles += handle
            }
        }
        val deleteLayoutError = verifyWritableAndClearLayout(devicePath)
        return Win32DrivePreparationResult(
            lockedVolumeHandles = keptHandles,
            deleteLayoutError = deleteLayoutError,
        )
    } catch (error: Throwable) {
        releaseLockedVolumeHandles(keptHandles)
        throw error
    }
}

@OptIn(ExperimentalForeignApi::class)
internal fun releaseLockedVolumeHandles(handles: MutableList<HANDLE>) {
    for (handle in handles) {
        issueSimpleControlCode(handle, FSCTL_UNLOCK_VOLUME.toUInt())
        CloseHandle(handle)
    }
    handles.clear()
}

@OptIn(ExperimentalForeignApi::class)
internal fun openWin32PhysicalDriveForWriteWithFallback(devicePath: String): Win32OpenedWriteHandle {
    val unbufferedFlags = FILE_FLAG_NO_BUFFERING.toUInt() or FILE_FLAG_WRITE_THROUGH
    val unbufferedResult = tryOpenDriveWithRetries(devicePath, unbufferedFlags, FILE_SHARE_READ.toUInt(), EXCLUSIVE_OPEN_ATTEMPTS)
    if (unbufferedResult.handle != null) {
        return finalizeOpenedWriteHandle(unbufferedResult.handle, bufferedIo = false)
    }
    if (unbufferedResult.errorCode == ERROR_SHARING_VIOLATION.toUInt() ||
        unbufferedResult.errorCode == ERROR_ACCESS_DENIED.toUInt()
    ) {
        val sharedFlags = (FILE_SHARE_READ or FILE_SHARE_WRITE).toUInt()
        val sharedUnbuffered = tryOpenDriveWithRetries(devicePath, unbufferedFlags, sharedFlags, attempts = 1)
        if (sharedUnbuffered.handle != null) {
            return finalizeOpenedWriteHandle(sharedUnbuffered.handle, bufferedIo = false)
        }
    }
    val bufferedHandle = tryOpenBufferedPhysicalDrive(devicePath)
    if (bufferedHandle.handle != null) {
        return finalizeOpenedWriteHandle(bufferedHandle.handle, bufferedIo = true)
    }
    val finalErr = bufferedHandle.errorCode
    val code =
        when (finalErr) {
            ERROR_WRITE_PROTECT.toUInt() -> "WRITE_PROTECTED"
            ERROR_ACCESS_DENIED.toUInt(), ERROR_SHARING_VIOLATION.toUInt() -> "PERMISSION_DENIED"
            else -> "DEVICE_OPEN_FAILED"
        }
    throw FlashStepException(code, "Unable to open '$devicePath' for raw write (error $finalErr)")
}

@OptIn(ExperimentalForeignApi::class)
internal fun openWin32PhysicalDriveBufferedForWrite(devicePath: String): Win32OpenedWriteHandle? {
    Sleep(BUFFERED_FALLBACK_DELAY_MS)
    val opened = tryOpenBufferedPhysicalDrive(devicePath)
    return opened.handle?.let { finalizeOpenedWriteHandle(it, bufferedIo = true) }
}

@OptIn(ExperimentalForeignApi::class)
internal fun queryAdapterMaxTransferBytes(
    handle: HANDLE,
    sectorSizeBytes: Int,
): Int =
    memScoped {
        val query = alloc<STORAGE_PROPERTY_QUERY>()
        query.PropertyId = StorageAdapterProperty
        query.QueryType = PropertyStandardQuery
        val descriptorBuffer = allocArray<ByteVar>(STORAGE_DESCRIPTOR_BUFFER_BYTES)
        val returned = alloc<DWORDVar>()
        val ok =
            DeviceIoControl(
                hDevice = handle,
                dwIoControlCode = IOCTL_STORAGE_QUERY_PROPERTY.toUInt(),
                lpInBuffer = query.ptr,
                nInBufferSize = sizeOf<STORAGE_PROPERTY_QUERY>().toUInt(),
                lpOutBuffer = descriptorBuffer,
                nOutBufferSize = STORAGE_DESCRIPTOR_BUFFER_BYTES.toUInt(),
                lpBytesReturned = returned.ptr,
                lpOverlapped = null,
            )
        if (ok == 0 || returned.value < sizeOf<STORAGE_ADAPTER_DESCRIPTOR>().toUInt()) {
            return@memScoped DEFAULT_WIN_TRANSFER_CHUNK_BYTES
        }
        val descriptor = descriptorBuffer.reinterpret<STORAGE_ADAPTER_DESCRIPTOR>().pointed
        val rawMax = descriptor.MaximumTransferLength
        if (rawMax == 0u) return@memScoped DEFAULT_WIN_TRANSFER_CHUNK_BYTES
        val clamped = rawMax.coerceIn(MIN_WIN_TRANSFER_CHUNK_BYTES.toUInt(), MAX_WIN_TRANSFER_CHUNK_BYTES.toUInt()).toInt()
        val alignUnit = maxOf(WIN_TRANSFER_ALIGN_FLOOR_BYTES, sectorSizeBytes)
        val aligned = (clamped / alignUnit) * alignUnit
        maxOf(alignUnit, aligned)
    }

@OptIn(ExperimentalForeignApi::class)
internal fun rescanWin32DiskPropertiesAndNotify(
    devicePath: String,
    diskIndex: Int,
) {
    val handle = openWin32PhysicalDriveOptional(devicePath, (FILE_SHARE_READ or FILE_SHARE_WRITE).toUInt(), flags = 0u).handle
    if (handle != null) {
        try {
            issueSimpleControlCode(handle, IOCTL_DISK_UPDATE_PROPERTIES.toUInt())
        } finally {
            CloseHandle(handle)
        }
    }
    val updatedRoots = enumerateDiskVolumes(diskIndex).flatMap { it.mountRoots }
    notifyShellPathEvent(SHCNE_MEDIAINSERTED, updatedRoots)
}

internal fun enumerateDiskVolumes(diskIndex: Int): List<Win32DiskVolume> {
    val seenTargets = linkedSetOf<String>()
    val volumes = collectVolumeGuidEntries(diskIndex, seenTargets)
    appendFallbackLetterVolumes(diskIndex, volumes, seenTargets)
    appendPartitionDeviceVolumes(diskIndex, volumes, seenTargets)
    return volumes
}

@OptIn(ExperimentalForeignApi::class)
private fun collectVolumeGuidEntries(
    diskIndex: Int,
    seenTargets: MutableSet<String>,
): MutableList<Win32DiskVolume> =
    memScoped {
        val volumes = mutableListOf<Win32DiskVolume>()
        val buffer = allocArray<UShortVar>(MAX_PATH)
        val findHandle = FindFirstVolumeW(buffer, MAX_PATH.toUInt())
        if (findHandle == null || findHandle == INVALID_HANDLE_VALUE) return volumes
        try {
            do {
                val volumeRoot = buffer.toKString()
                val openPath = volumeRoot.trimEnd('\\')
                if (openPath.isNotEmpty() && doesVolumeBelongToDisk(openPath, diskIndex)) {
                    resolveDosDeviceTarget(openPath.removePrefix("\\\\?\\"))?.let { seenTargets += it }
                    volumes += Win32DiskVolume(openPath = openPath, mountRoots = queryVolumeMountRoots(volumeRoot))
                }
            } while (FindNextVolumeW(findHandle, buffer, MAX_PATH.toUInt()) != 0)
        } finally {
            FindVolumeClose(findHandle)
        }
        volumes
    }

private fun appendFallbackLetterVolumes(
    diskIndex: Int,
    volumes: MutableList<Win32DiskVolume>,
    seenTargets: MutableSet<String>,
) {
    val knownLetters =
        volumes
            .flatMap { it.mountRoots }
            .map { it.trimEnd('\\').uppercase() }
            .toSet()
    val driveLetters = mapVolumeLettersToDiskNumbers()[diskIndex].orEmpty()
    for (letter in driveLetters) {
        val target = resolveDosDeviceTarget(letter)
        val targetIsNew = target == null || seenTargets.add(target)
        if (letter.uppercase() !in knownLetters && targetIsNew) {
            volumes += Win32DiskVolume(openPath = "\\\\.\\$letter", mountRoots = listOf("$letter\\"))
        }
    }
}

private fun appendPartitionDeviceVolumes(
    diskIndex: Int,
    volumes: MutableList<Win32DiskVolume>,
    seenTargets: MutableSet<String>,
) {
    for (partIndex in 1..MAX_PARTITION_PROBES) {
        val dosName = "Harddisk${diskIndex}Partition$partIndex"
        val ntTarget = resolveDosDeviceTarget(dosName) ?: continue
        if (seenTargets.add(ntTarget)) {
            volumes += Win32DiskVolume(openPath = "\\\\.\\$dosName", mountRoots = emptyList())
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun doesVolumeBelongToDisk(
    volumeDevicePath: String,
    diskIndex: Int,
): Boolean {
    val handle = openReadMetadataHandle(volumeDevicePath) ?: return false
    try {
        matchesVolumeDiskExtents(handle, diskIndex)?.let { return it }
        return matchesVolumeDeviceNumber(handle, diskIndex)
    } finally {
        CloseHandle(handle)
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun matchesVolumeDiskExtents(
    handle: HANDLE,
    diskIndex: Int,
): Boolean? =
    memScoped {
        val buffer = allocArray<ByteVar>(VOLUME_EXTENTS_BUFFER_BYTES)
        val returned = alloc<DWORDVar>()
        val ok =
            DeviceIoControl(
                hDevice = handle,
                dwIoControlCode = IOCTL_VOLUME_GET_VOLUME_DISK_EXTENTS,
                lpInBuffer = null,
                nInBufferSize = 0u,
                lpOutBuffer = buffer,
                nOutBufferSize = VOLUME_EXTENTS_BUFFER_BYTES.toUInt(),
                lpBytesReturned = returned.ptr,
                lpOverlapped = null,
            )
        if (ok == 0 || returned.value < sizeOf<VOLUME_DISK_EXTENTS>().toUInt()) return@memScoped null
        val extents = buffer.reinterpret<VOLUME_DISK_EXTENTS>().pointed
        val extentStride = sizeOf<DISK_EXTENT>()
        val headerBytes = sizeOf<VOLUME_DISK_EXTENTS>() - extentStride
        val maxFit = ((returned.value.toLong() - headerBytes) / extentStride).toInt()
        val count = minOf(extents.NumberOfDiskExtents.toInt(), maxFit)
        for (index in 0 until count) {
            if (extents.Extents[index].DiskNumber.toInt() == diskIndex) {
                return@memScoped true
            }
        }
        false
    }

@OptIn(ExperimentalForeignApi::class)
private fun matchesVolumeDeviceNumber(
    handle: HANDLE,
    diskIndex: Int,
): Boolean =
    memScoped {
        val numberInfo = alloc<STORAGE_DEVICE_NUMBER>()
        val returned = alloc<DWORDVar>()
        val ok =
            DeviceIoControl(
                hDevice = handle,
                dwIoControlCode = IOCTL_STORAGE_GET_DEVICE_NUMBER.toUInt(),
                lpInBuffer = null,
                nInBufferSize = 0u,
                lpOutBuffer = numberInfo.ptr,
                nOutBufferSize = sizeOf<STORAGE_DEVICE_NUMBER>().toUInt(),
                lpBytesReturned = returned.ptr,
                lpOverlapped = null,
            )
        ok != 0 && numberInfo.DeviceNumber.toInt() == diskIndex
    }

@OptIn(ExperimentalForeignApi::class)
private fun queryVolumeMountRoots(volumeGuidWithSlash: String): List<String> =
    memScoped {
        val buffer = allocArray<UShortVar>(VOLUME_PATH_NAMES_CHARS)
        val returned = alloc<DWORDVar>()
        val ok =
            GetVolumePathNamesForVolumeNameW(
                lpszVolumeName = volumeGuidWithSlash.wcstr.ptr,
                lpszVolumePathNames = buffer,
                cchBufferLength = VOLUME_PATH_NAMES_CHARS.toUInt(),
                lpcchReturnLength = returned.ptr,
            )
        if (ok == 0) return@memScoped emptyList()
        val roots = mutableListOf<String>()
        var offset = 0
        while (offset < VOLUME_PATH_NAMES_CHARS && buffer[offset] != 0.toUShort()) {
            val entryPtr = buffer + offset
            val entry = entryPtr?.toKString().orEmpty()
            if (entry.isEmpty()) break
            roots += entry
            offset += entry.length + 1
        }
        roots
    }

@OptIn(ExperimentalForeignApi::class)
private fun resolveDosDeviceTarget(dosName: String): String? =
    memScoped {
        val buffer = allocArray<UShortVar>(DOS_DEVICE_TARGET_CHARS)
        val len = QueryDosDeviceW(dosName.wcstr.ptr, buffer, DOS_DEVICE_TARGET_CHARS.toUInt())
        if (len == 0u) return@memScoped null
        buffer.toKString().lowercase().takeIf { it.isNotEmpty() }
    }

@OptIn(ExperimentalForeignApi::class)
private fun queryDiskIsRemovable(
    devicePath: String,
    volumes: List<Win32DiskVolume>,
): Boolean {
    val handle = openReadMetadataHandle(devicePath)
    if (handle != null) {
        try {
            memScoped {
                val query = alloc<STORAGE_PROPERTY_QUERY>()
                query.PropertyId = StorageDeviceProperty
                query.QueryType = PropertyStandardQuery
                val buffer = allocArray<ByteVar>(STORAGE_DESCRIPTOR_BUFFER_BYTES)
                val returned = alloc<DWORDVar>()
                val ok =
                    DeviceIoControl(
                        hDevice = handle,
                        dwIoControlCode = IOCTL_STORAGE_QUERY_PROPERTY.toUInt(),
                        lpInBuffer = query.ptr,
                        nInBufferSize = sizeOf<STORAGE_PROPERTY_QUERY>().toUInt(),
                        lpOutBuffer = buffer,
                        nOutBufferSize = STORAGE_DESCRIPTOR_BUFFER_BYTES.toUInt(),
                        lpBytesReturned = returned.ptr,
                        lpOverlapped = null,
                    )
                if (ok != 0 && returned.value >= sizeOf<STORAGE_DEVICE_DESCRIPTOR>().toUInt()) {
                    val descriptor = buffer.reinterpret<STORAGE_DEVICE_DESCRIPTOR>().pointed
                    return descriptor.RemovableMedia.toInt() != 0
                }
            }
        } finally {
            CloseHandle(handle)
        }
    }
    return memScoped {
        volumes
            .flatMap { it.mountRoots }
            .any { root -> GetDriveTypeW(root.wcstr.ptr) == DRIVE_REMOVABLE.toUInt() }
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun openAndLockVolumeForRawAccess(volume: Win32DiskVolume): HANDLE? {
    val handle = openVolumeRwHandleWithRetries(volume) ?: return null
    return try {
        lockAndDismountVolumeHandle(handle, volume)
        handle
    } catch (error: Throwable) {
        CloseHandle(handle)
        throw error
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun openVolumeRwHandleWithRetries(volume: Win32DiskVolume): HANDLE? {
    var lastError = 0u
    for (attempt in 0 until VOLUME_OPEN_ATTEMPTS) {
        val opened = openWin32PhysicalDriveOptional(volume.openPath, (FILE_SHARE_READ or FILE_SHARE_WRITE).toUInt(), flags = 0u)
        if (opened.handle != null) return opened.handle
        lastError = opened.errorCode
        if (isNotFoundError(lastError) && volume.mountRoots.isEmpty()) return null
        if (lastError != ERROR_SHARING_VIOLATION.toUInt()) break
        if (attempt + 1 < VOLUME_OPEN_ATTEMPTS) Sleep(VOLUME_OPEN_DELAY_MS)
    }
    throw FlashStepException(
        "UNMOUNT_FAILED",
        "Unable to open volume '${describeVolume(volume)}' for locking (error $lastError)",
    )
}

@OptIn(ExperimentalForeignApi::class)
private fun lockAndDismountVolumeHandle(
    handle: HANDLE,
    volume: Win32DiskVolume,
) {
    val lockError = tryAcquireVolumeLockWithRetries(handle)
    if (lockError == 0u) {
        val dismounted = issueSimpleControlCode(handle, FSCTL_DISMOUNT_VOLUME.toUInt())
        if (!dismounted) {
            val dismountErr = GetLastError()
            val ignorableRaw = volume.mountRoots.isEmpty() && dismountErr == ERROR_INVALID_FUNCTION.toUInt()
            if (!ignorableRaw) {
                throw FlashStepException(
                    "UNMOUNT_FAILED",
                    "Failed dismounting volume '${describeVolume(volume)}' (error $dismountErr)",
                )
            }
        }
        return
    }
    if (issueSimpleControlCode(handle, FSCTL_DISMOUNT_VOLUME.toUInt())) {
        issueSimpleControlCode(handle, FSCTL_LOCK_VOLUME.toUInt())
        return
    }
    val dismountErr = GetLastError()
    val ignorableUnmounted =
        volume.mountRoots.isEmpty() &&
            (dismountErr == ERROR_INVALID_FUNCTION.toUInt() || isNotFoundError(dismountErr))
    if (ignorableUnmounted) return
    throw FlashStepException(
        "UNMOUNT_FAILED",
        "Volume '${describeVolume(volume)}' is in use by another application " +
            "(close File Explorer, terminals, or tools using it) (lock error $lockError, dismount error $dismountErr)",
    )
}

@OptIn(ExperimentalForeignApi::class)
private fun tryAcquireVolumeLockWithRetries(handle: HANDLE): UInt {
    var lastError = 0u
    for (attempt in 0 until VOLUME_LOCK_ATTEMPTS) {
        if (issueSimpleControlCode(handle, FSCTL_LOCK_VOLUME.toUInt())) return 0u
        lastError = GetLastError()
        if (lastError == ERROR_INVALID_FUNCTION.toUInt() || isNotFoundError(lastError)) return lastError
        if (attempt + 1 < VOLUME_LOCK_ATTEMPTS) {
            val delay = minOf(VOLUME_LOCK_BASE_DELAY_MS + attempt.toUInt() * VOLUME_LOCK_STEP_DELAY_MS, VOLUME_LOCK_MAX_DELAY_MS)
            Sleep(delay)
        }
    }
    return lastError
}

@OptIn(ExperimentalForeignApi::class)
private fun verifyWritableAndClearLayout(devicePath: String): UInt? {
    val share = (FILE_SHARE_READ or FILE_SHARE_WRITE).toUInt()
    val handle = openWin32PhysicalDriveOptional(devicePath, share, flags = 0u).handle ?: return null
    try {
        if (!issueSimpleControlCode(handle, IOCTL_DISK_IS_WRITABLE.toUInt())) {
            val err = GetLastError()
            if (err == ERROR_WRITE_PROTECT.toUInt()) {
                throw FlashStepException(
                    "WRITE_PROTECTED",
                    "Target drive '$devicePath' is write-protected (check physical write-protect switch or Windows policy).",
                )
            }
        }
        issueSimpleControlCode(handle, FSCTL_ALLOW_EXTENDED_DASD_IO.toUInt())
        val deleteError = deleteDriveLayoutWithRetries(handle)
        if (deleteError == null) {
            issueSimpleControlCode(handle, IOCTL_DISK_UPDATE_PROPERTIES.toUInt())
            Sleep(LAYOUT_SETTLE_DELAY_MS)
        }
        return deleteError
    } finally {
        CloseHandle(handle)
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun deleteDriveLayoutWithRetries(handle: HANDLE): UInt? {
    var lastError: UInt? = null
    for (attempt in 0 until LAYOUT_DELETE_ATTEMPTS) {
        if (issueSimpleControlCode(handle, IOCTL_DISK_DELETE_DRIVE_LAYOUT.toUInt())) return null
        val err = GetLastError()
        if (err == ERROR_WRITE_PROTECT.toUInt()) {
            throw FlashStepException(
                "WRITE_PROTECTED",
                "Target drive is write-protected (IOCTL_DISK_DELETE_DRIVE_LAYOUT returned error $err).",
            )
        }
        lastError = err
        val transient = err == ERROR_SHARING_VIOLATION.toUInt() || err == ERROR_ACCESS_DENIED.toUInt()
        if (!transient || attempt + 1 >= LAYOUT_DELETE_ATTEMPTS) break
        Sleep(LAYOUT_DELETE_DELAY_MS)
    }
    return lastError
}

@OptIn(ExperimentalForeignApi::class)
private fun tryOpenBufferedPhysicalDrive(devicePath: String): Win32OpenAttempt {
    val bufferedFlags = (FILE_ATTRIBUTE_NORMAL or FILE_FLAG_SEQUENTIAL_SCAN).toUInt()
    val exclusive = tryOpenDriveWithRetries(devicePath, bufferedFlags, FILE_SHARE_READ.toUInt(), EXCLUSIVE_OPEN_ATTEMPTS)
    if (exclusive.handle != null) return exclusive
    if (exclusive.errorCode != ERROR_SHARING_VIOLATION.toUInt() &&
        exclusive.errorCode != ERROR_ACCESS_DENIED.toUInt()
    ) {
        return exclusive
    }
    return tryOpenDriveWithRetries(devicePath, bufferedFlags, (FILE_SHARE_READ or FILE_SHARE_WRITE).toUInt(), attempts = 1)
}

@OptIn(ExperimentalForeignApi::class)
private fun finalizeOpenedWriteHandle(
    handle: HANDLE,
    bufferedIo: Boolean,
): Win32OpenedWriteHandle {
    issueSimpleControlCode(handle, FSCTL_ALLOW_EXTENDED_DASD_IO.toUInt())
    return Win32OpenedWriteHandle(handle = handle, bufferedIo = bufferedIo)
}

@OptIn(ExperimentalForeignApi::class)
private data class Win32OpenAttempt(
    val handle: HANDLE?,
    val errorCode: UInt,
)

@OptIn(ExperimentalForeignApi::class)
private fun tryOpenDriveWithRetries(
    devicePath: String,
    flags: UInt,
    shareMode: UInt,
    attempts: Int,
): Win32OpenAttempt {
    var lastResult = Win32OpenAttempt(handle = null, errorCode = 0u)
    for (attempt in 0 until attempts) {
        lastResult = openWin32PhysicalDriveOptional(devicePath, shareMode, flags)
        if (lastResult.handle != null) return lastResult
        val transient =
            lastResult.errorCode == ERROR_SHARING_VIOLATION.toUInt() ||
                lastResult.errorCode == ERROR_ACCESS_DENIED.toUInt()
        if (!transient || attempt + 1 >= attempts) break
        Sleep(EXCLUSIVE_OPEN_DELAY_MS)
    }
    return lastResult
}

@OptIn(ExperimentalForeignApi::class)
private fun openWin32PhysicalDriveOptional(
    devicePath: String,
    shareMode: UInt,
    flags: UInt,
): Win32OpenAttempt =
    memScoped {
        val access = GENERIC_READ or GENERIC_WRITE.toUInt()
        val handle = CreateFileW(devicePath.wcstr.ptr, access, shareMode, null, OPEN_EXISTING.toUInt(), flags, null)
        if (handle != null && handle != INVALID_HANDLE_VALUE) {
            Win32OpenAttempt(handle = handle, errorCode = 0u)
        } else {
            Win32OpenAttempt(handle = null, errorCode = GetLastError())
        }
    }

@OptIn(ExperimentalForeignApi::class)
private fun deleteVolumeMountRoots(mountRoots: List<String>) {
    memScoped {
        for (root in mountRoots) {
            DeleteVolumeMountPointW(root.wcstr.ptr)
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun notifyShellPathEvent(
    eventId: Int,
    mountRoots: List<String>,
) {
    memScoped {
        for (root in mountRoots) {
            SHChangeNotify(eventId, SHCNF_PATHW.toUInt(), root.wcstr.ptr, null)
        }
    }
}

private fun isNotFoundError(err: UInt): Boolean =
    err == ERROR_FILE_NOT_FOUND.toUInt() || err == ERROR_PATH_NOT_FOUND.toUInt() || err == ERROR_INVALID_PARAMETER.toUInt()

private fun describeVolume(volume: Win32DiskVolume): String = volume.mountRoots.firstOrNull()?.trimEnd('\\') ?: volume.openPath
