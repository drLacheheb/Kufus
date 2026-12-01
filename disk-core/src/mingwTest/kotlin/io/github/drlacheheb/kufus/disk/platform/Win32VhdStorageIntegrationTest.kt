package io.github.drlacheheb.kufus.disk.platform

import io.github.drlacheheb.kufus.disk.flash.FlashEngine
import io.github.drlacheheb.kufus.disk.format.FormatEngine
import io.github.drlacheheb.kufus.disk.model.CompressionFormat
import io.github.drlacheheb.kufus.disk.model.FilesystemType
import io.github.drlacheheb.kufus.disk.model.FormatRequest
import io.github.drlacheheb.kufus.disk.model.HostOsKind
import io.github.drlacheheb.kufus.disk.model.ImageFormat
import io.github.drlacheheb.kufus.disk.model.ImageInfo
import io.github.drlacheheb.kufus.disk.model.PartitionScheme
import io.github.drlacheheb.kufus.disk.model.UsbDrive
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UShortVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.cinterop.wcstr
import platform.windows.CREATE_ALWAYS
import platform.windows.CloseHandle
import platform.windows.CreateDirectoryW
import platform.windows.CreateFileW
import platform.windows.DWORDVar
import platform.windows.DeleteFileW
import platform.windows.DeviceIoControl
import platform.windows.FILE_ATTRIBUTE_NORMAL
import platform.windows.FILE_SHARE_READ
import platform.windows.FILE_SHARE_WRITE
import platform.windows.GENERIC_WRITE
import platform.windows.GetCurrentProcessId
import platform.windows.GetEnvironmentVariableW
import platform.windows.GetLastError
import platform.windows.GetTempPathW
import platform.windows.INVALID_HANDLE_VALUE
import platform.windows.IOCTL_STORAGE_QUERY_PROPERTY
import platform.windows.MAX_PATH
import platform.windows.PropertyStandardQuery
import platform.windows.ReadFile
import platform.windows.RemoveDirectoryW
import platform.windows.STORAGE_DEVICE_DESCRIPTOR
import platform.windows.STORAGE_PROPERTY_QUERY
import platform.windows.StorageDeviceProperty
import platform.windows.WriteFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

private const val ENV_BUFFER_CHARS = 512
private const val SECTOR_SIZE_512 = 512
private const val FLASH_TEST_IMAGE_BYTES = 5 * 1024 * 1024
private const val MIN_TEST_VHD_BYTES = 16L * 1024L * 1024L
private const val MAX_TEST_VHD_BYTES = 256L * 1024L * 1024L
private const val WIN_BUS_TYPE_VIRTUAL = 0x0E
private const val WIN_BUS_TYPE_FILE_BACKED_VIRTUAL = 0x0F
private const val DESCRIPTOR_BUF_BYTES = 1024

@OptIn(ExperimentalForeignApi::class)
class Win32VhdStorageIntegrationTest {
    @Test
    fun reportsWindowsHostOsAndEnumeratesUsbSafely() {
        assertEquals(HostOsKind.WINDOWS, currentNativeHostOs())
        val drives = listPlatformUsbDrives()
        assertTrue(drives.none { it.isSystemDisk && !it.isRemovable })
    }

    @Test
    fun watchPlatformUsbDrivesInitializesMessageWindowAndStopsCleanly() {
        val snapshots = mutableListOf<List<UsbDrive>>()
        var checks = 0

        watchPlatformUsbDrives(
            onDrivesUpdated = { drives -> snapshots += drives },
            shouldContinue = {
                checks++
                false
            },
        )

        assertEquals(1, snapshots.size)
        assertEquals(1, checks)
    }

    @Test
    fun openPlatformReadableFileReadsWrittenWin32FileAndRejectsInvalidInputs() {
        val dir = createWin32TempDir("kufus-win32-read")
        try {
            val filePath = "$dir\\sample.bin"
            val expected = ByteArray(16_384) { index -> ((index * 31 + 7) and 0xFF).toByte() }
            writeWin32FileBytes(filePath, expected)

            val stream = openPlatformReadableFile(filePath).getOrThrow()
            val actual = readExactStreamBytes(stream, expected.size)
            assertTrue(actual.contentEquals(expected))
            assertTrue(openPlatformReadableFile("").isFailure)
            assertTrue(openPlatformReadableFile("$dir\\does-not-exist.bin").isFailure)
        } finally {
            deleteWin32FileIfPresent("$dir\\sample.bin")
            removeWin32DirIfPresent(dir)
        }
    }

    @Test
    fun flashesVerifiesFormatsAndMountsPrePartitionedVhdWithUnletteredVolume() {
        val devicePath = readWin32EnvVar("KUFUS_TEST_VHD_DEVICE")
        if (devicePath.isNullOrBlank()) {
            if (readWin32EnvVar("KUFUS_REQUIRE_VHD_TESTS") == "1") {
                fail("KUFUS_REQUIRE_VHD_TESTS=1 is set, but KUFUS_TEST_VHD_DEVICE is unset.")
            }
            println("[SKIP] Set KUFUS_TEST_VHD_DEVICE=\\\\.\\PhysicalDriveN to run live Windows VHD storage integration tests.")
            return
        }

        val diskIndex = parsePhysicalDriveIndex(devicePath)
        assertNotNull(diskIndex, "KUFUS_TEST_VHD_DEVICE must match PhysicalDriveN: $devicePath")
        val capacityBytes = assertVirtualTestDiskAndReadCapacity(devicePath)

        val initialVolumes = enumerateDiskVolumes(diskIndex)
        assertTrue(initialVolumes.size >= 2, "Expected pre-partitioned VHD with >=2 volumes, got ${initialVolumes.size}")
        assertTrue(initialVolumes.any { it.mountRoots.isNotEmpty() }, "Expected at least one lettered volume before flash")
        assertTrue(initialVolumes.any { it.mountRoots.isEmpty() }, "Expected an unlettered hidden volume before flash")

        val tempDir = createWin32TempDir("kufus-vhd-it")
        val imagePath = "$tempDir\\synthetic-raw.img"
        try {
            val imageBytes = buildDeterministicTestImage()
            writeWin32FileBytes(imagePath, imageBytes)

            executeAndVerifyRawFlash(devicePath, capacityBytes, imagePath, imageBytes)
            executeFormatAndVerifyMount(devicePath, diskIndex, capacityBytes)
            executeAndVerifyRawFlash(devicePath, capacityBytes, imagePath, imageBytes)
        } finally {
            deleteWin32FileIfPresent(imagePath)
            removeWin32DirIfPresent(tempDir)
        }
    }

    @Test
    fun openPlatformFlashTargetRejectsInvalidDevicePaths() {
        assertFailsWith<Exception> {
            openPlatformFlashTarget("invalid-device", 1024L).getOrThrow()
        }
    }

    private fun executeAndVerifyRawFlash(
        devicePath: String,
        capacityBytes: Long,
        imagePath: String,
        expectedBytes: ByteArray,
    ) {
        val imageInfo =
            ImageInfo(
                path = imagePath,
                sizeBytes = expectedBytes.size.toLong(),
                format = ImageFormat.RAW_IMAGE,
                compression = CompressionFormat.NONE,
            )
        val source = openFlashImageSource(imagePath, imageInfo)
        val target = openPlatformFlashTarget(devicePath, capacityBytes, rescanPartitionsOnClose = true).getOrThrow()
        val completed =
            FlashEngine.execute(
                source = source,
                target = target,
                verifyAfterWrite = true,
                progressIntervalMs = 0L,
                clockMs = { 10L },
                onEvent = {},
            )
        assertTrue(completed.verified, "Expected FlashEngine SHA-256 verification to succeed on $devicePath")

        val diskSector = readPhysicalDriveFirstSector(devicePath)
        assertTrue(
            diskSector.contentEquals(expectedBytes.copyOfRange(0, SECTOR_SIZE_512)),
            "Sector 0 on $devicePath did not match flashed image bytes",
        )
    }

    private fun executeFormatAndVerifyMount(
        devicePath: String,
        diskIndex: Int,
        capacityBytes: Long,
    ) {
        val formatTarget = openPlatformFlashTarget(devicePath, capacityBytes, rescanPartitionsOnClose = true).getOrThrow()
        val completed =
            FormatEngine.execute(
                request =
                    FormatRequest(
                        deviceId = devicePath,
                        partitionScheme = PartitionScheme.GPT,
                        filesystem = FilesystemType.FAT32,
                        volumeLabel = "KUFUSOK",
                        quickFormat = true,
                    ),
                target = formatTarget,
                progressIntervalMs = 0L,
                clockMs = { 25L },
                onEvent = {},
            )
        assertEquals(false, completed.verified)

        val expectedPayload = "Kufus Windows VHD GPT FAT32 verification payload".encodeToByteArray()
        val mounted = mountPlatformFormattedPartition(devicePath, partitionIndex = 1, filesystem = FilesystemType.FAT32).getOrThrow()
        try {
            mounted.ensureDirectory("EFI/BOOT")
            val writable = mounted.openFileForWrite("EFI/BOOT/PROBE.TXT")
            try {
                writable.write(expectedPayload, expectedPayload.size)
            } finally {
                writable.close()
            }
            mounted.sync()
        } finally {
            mounted.unmountAndClose()
        }

        val volumeRoot = waitForWin32PartitionVolumeRoot(diskIndex, partitionNumber = 1)
        val probePath = "${volumeRoot}EFI\\BOOT\\PROBE.TXT"
        val reader = openPlatformReadableFile(probePath).getOrThrow()
        val readBack = readExactStreamBytes(reader, expectedPayload.size)
        assertTrue(readBack.contentEquals(expectedPayload), "Formatted FAT32 volume file contents did not match")
    }
}

private fun readExactStreamBytes(
    stream: NativeStreamHandle,
    expectedSize: Int,
): ByteArray =
    try {
        val out = ByteArray(expectedSize)
        var readTotal = 0
        while (readTotal < out.size) {
            val n = stream.readBytes(out, readTotal, out.size - readTotal)
            if (n <= 0) break
            readTotal += n
        }
        assertEquals(expectedSize, readTotal)
        out
    } finally {
        stream.close()
    }

@OptIn(ExperimentalForeignApi::class)
private fun assertVirtualTestDiskAndReadCapacity(devicePath: String): Long {
    val handle = openReadMetadataHandle(devicePath)
    assertNotNull(handle, "Unable to open metadata handle for $devicePath")
    try {
        val busType =
            memScoped {
                val query = alloc<STORAGE_PROPERTY_QUERY>()
                query.PropertyId = StorageDeviceProperty
                query.QueryType = PropertyStandardQuery
                val buffer = allocArray<ByteVar>(DESCRIPTOR_BUF_BYTES)
                val returned = alloc<DWORDVar>()
                val ok =
                    DeviceIoControl(
                        hDevice = handle,
                        dwIoControlCode = IOCTL_STORAGE_QUERY_PROPERTY.toUInt(),
                        lpInBuffer = query.ptr,
                        nInBufferSize = sizeOf<STORAGE_PROPERTY_QUERY>().toUInt(),
                        lpOutBuffer = buffer,
                        nOutBufferSize = DESCRIPTOR_BUF_BYTES.toUInt(),
                        lpBytesReturned = returned.ptr,
                        lpOverlapped = null,
                    )
                assertTrue(ok != 0, "StorageDeviceProperty query failed on $devicePath")
                val descriptor = buffer.reinterpret<STORAGE_DEVICE_DESCRIPTOR>().pointed
                descriptor.BusType.toInt()
            }
        assertTrue(
            busType == WIN_BUS_TYPE_VIRTUAL || busType == WIN_BUS_TYPE_FILE_BACKED_VIRTUAL,
            "Safety guard: refusing non-virtual disk '$devicePath' (BusType=$busType)",
        )
        val capacity = queryDiskLength(handle)
        assertNotNull(capacity, "Failed querying capacity of $devicePath")
        assertTrue(
            capacity in MIN_TEST_VHD_BYTES..MAX_TEST_VHD_BYTES,
            "Safety guard: refusing VHD outside 16..256 MiB test range (capacity=$capacity)",
        )
        return capacity
    } finally {
        CloseHandle(handle)
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun readPhysicalDriveFirstSector(devicePath: String): ByteArray {
    val handle = openWin32PhysicalDrive(devicePath, flags = 0u)
    try {
        val out = ByteArray(SECTOR_SIZE_512)
        memScoped {
            val readVar = alloc<DWORDVar>()
            val ok =
                out.usePinned { pinned ->
                    ReadFile(
                        hFile = handle,
                        lpBuffer = pinned.addressOf(0),
                        nNumberOfBytesToRead = SECTOR_SIZE_512.toUInt(),
                        lpNumberOfBytesRead = readVar.ptr,
                        lpOverlapped = null,
                    )
                }
            assertTrue(ok != 0 && readVar.value == SECTOR_SIZE_512.toUInt(), "ReadFile on $devicePath failed (error ${GetLastError()})")
        }
        return out
    } finally {
        CloseHandle(handle)
    }
}

private fun buildDeterministicTestImage(): ByteArray {
    val data = ByteArray(FLASH_TEST_IMAGE_BYTES) { index -> ((index * 19 + 5) and 0xFF).toByte() }
    val header = "KUFUSRAW".encodeToByteArray()
    header.copyInto(data, destinationOffset = 0)
    // Ensure offset 510..511 has no 0x55AA MBR signature so Windows leaves raw test pattern unmounted.
    data[510] = 0
    data[511] = 0
    return data
}

@OptIn(ExperimentalForeignApi::class)
private fun readWin32EnvVar(name: String): String? =
    memScoped {
        val buf = allocArray<UShortVar>(ENV_BUFFER_CHARS)
        val len = GetEnvironmentVariableW(name.wcstr.ptr, buf, ENV_BUFFER_CHARS.toUInt())
        if (len == 0u || len >= ENV_BUFFER_CHARS.toUInt()) null else buf.toKString().trim().takeIf { it.isNotEmpty() }
    }

@OptIn(ExperimentalForeignApi::class)
private fun createWin32TempDir(prefix: String): String =
    memScoped {
        val buf = allocArray<UShortVar>(MAX_PATH)
        val len = GetTempPathW(MAX_PATH.toUInt(), buf)
        assertTrue(len > 0u, "GetTempPathW failed (error ${GetLastError()})")
        val base = buf.toKString().trimEnd('\\')
        val dir = "$base\\$prefix-${GetCurrentProcessId()}"
        CreateDirectoryW(dir.wcstr.ptr, null)
        dir
    }

@OptIn(ExperimentalForeignApi::class)
private fun writeWin32FileBytes(
    path: String,
    bytes: ByteArray,
) {
    memScoped {
        val handle =
            CreateFileW(
                lpFileName = path.wcstr.ptr,
                dwDesiredAccess = GENERIC_WRITE.toUInt(),
                dwShareMode = (FILE_SHARE_READ or FILE_SHARE_WRITE).toUInt(),
                lpSecurityAttributes = null,
                dwCreationDisposition = CREATE_ALWAYS.toUInt(),
                dwFlagsAndAttributes = FILE_ATTRIBUTE_NORMAL.toUInt(),
                hTemplateFile = null,
            )
        assertTrue(handle != null && handle != INVALID_HANDLE_VALUE, "CreateFileW failed for '$path' (error ${GetLastError()})")
        val validHandle = requireNotNull(handle)
        try {
            val writtenVar = alloc<DWORDVar>()
            val ok =
                bytes.usePinned { pinned ->
                    WriteFile(
                        hFile = validHandle,
                        lpBuffer = pinned.addressOf(0),
                        nNumberOfBytesToWrite = bytes.size.toUInt(),
                        lpNumberOfBytesWritten = writtenVar.ptr,
                        lpOverlapped = null,
                    )
                }
            assertTrue(ok != 0 && writtenVar.value == bytes.size.toUInt(), "WriteFile failed for '$path' (error ${GetLastError()})")
        } finally {
            CloseHandle(validHandle)
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun deleteWin32FileIfPresent(path: String) {
    memScoped {
        DeleteFileW(path.wcstr.ptr)
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun removeWin32DirIfPresent(path: String) {
    memScoped {
        RemoveDirectoryW(path.wcstr.ptr)
    }
}
