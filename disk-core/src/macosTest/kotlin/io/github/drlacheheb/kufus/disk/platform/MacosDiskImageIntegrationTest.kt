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
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.CoreFoundation.CFDictionaryGetValue
import platform.CoreFoundation.CFDictionaryRef
import platform.CoreFoundation.CFGetTypeID
import platform.CoreFoundation.CFNumberGetTypeID
import platform.CoreFoundation.CFNumberGetValue
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFStringGetTypeID
import platform.CoreFoundation.CFStringRef
import platform.CoreFoundation.CFTypeRef
import platform.CoreFoundation.kCFAllocatorDefault
import platform.CoreFoundation.kCFNumberSInt64Type
import platform.DiskArbitration.DADiskCopyDescription
import platform.DiskArbitration.DADiskCopyIOMedia
import platform.DiskArbitration.DADiskCreateFromBSDName
import platform.DiskArbitration.DADiskRef
import platform.DiskArbitration.DASessionCreate
import platform.DiskArbitration.kDADiskDescriptionDeviceProtocolKey
import platform.DiskArbitration.kDADiskDescriptionMediaSizeKey
import platform.IOKit.IOObjectConformsTo
import platform.IOKit.IOObjectRelease
import platform.IOKit.IOObjectRetain
import platform.IOKit.IORegistryEntryGetParentEntry
import platform.IOKit.kIOServicePlane
import platform.darwin.KERN_SUCCESS
import platform.posix.EINTR
import platform.posix.O_RDONLY
import platform.posix.close
import platform.posix.errno
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fwrite
import platform.posix.getenv
import platform.posix.getpid
import platform.posix.mkdir
import platform.posix.open
import platform.posix.pread
import platform.posix.rmdir
import platform.posix.unlink
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

private const val MACOS_VERIFY_SECTOR_512 = 512
private const val MACOS_FLASH_TEST_IMAGE_BYTES = 5 * 1024 * 1024
private const val MIN_TEST_DISK_BYTES = 16L * 1024L * 1024L
private const val MAX_TEST_DISK_BYTES = 512L * 1024L * 1024L
private const val MAX_IOREG_ANCESTOR_DEPTH = 16
private const val MACOS_DIR_MODE = 0x1ED

@OptIn(ExperimentalForeignApi::class)
class MacosDiskImageIntegrationTest {
    @Test
    fun reportsMacosHostOsAndEnumeratesUsbDrivesSafely() {
        assertEquals(HostOsKind.MACOS, currentNativeHostOs())
        val drives = listPlatformUsbDrives()
        assertTrue(drives.none { it.isSystemDisk && !it.isRemovable })
    }

    @Test
    fun watchPlatformUsbDrivesInitializesDiskArbitrationAndStopsCleanly() {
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
    fun openPlatformReadableFileReadsPosixTempFileAndRejectsInvalidInputs() {
        val dir = createMacosTempDir("kufus-macos-read")
        val filePath = "$dir/sample.bin"
        try {
            val expected = ByteArray(16_384) { index -> ((index * 29 + 13) and 0xFF).toByte() }
            writeMacosFileBytes(filePath, expected)

            val stream = openPlatformReadableFile(filePath).getOrThrow()
            val actual = readExactMacosStreamBytes(stream, expected.size)
            assertTrue(actual.contentEquals(expected))
            assertTrue(openPlatformReadableFile("").isFailure)
            assertTrue(openPlatformReadableFile("$dir/missing.bin").isFailure)
        } finally {
            unlink(filePath)
            rmdir(dir)
        }
    }

    @Test
    fun flashesVerifiesFormatsAndMountsVirtualDiskImageViaRawDeviceAndDiskArbitration() {
        val devicePath = readMacosEnv("KUFUS_TEST_MACOS_DISK")
        if (devicePath.isNullOrBlank()) {
            if (readMacosEnv("KUFUS_REQUIRE_MACOS_DISK_TESTS") == "1") {
                fail("KUFUS_REQUIRE_MACOS_DISK_TESTS=1 is set, but KUFUS_TEST_MACOS_DISK is unset.")
            }
            println("[SKIP] Set KUFUS_TEST_MACOS_DISK=/dev/diskN to run live macOS virtual disk integration tests.")
            return
        }

        val bsdName = devicePath.removePrefix("/dev/").removePrefix("r")
        val capacityBytes = assertVirtualMacosImageDiskAndReadCapacity(bsdName)

        val tempDir = createMacosTempDir("kufus-macos-it")
        val imagePath = "$tempDir/synthetic-raw.img"
        try {
            val imageBytes = buildDeterministicMacosTestImage()
            writeMacosFileBytes(imagePath, imageBytes)

            executeAndVerifyRawMacosFlash(devicePath, bsdName, capacityBytes, imagePath, imageBytes)
            executeFormatAndVerifyMacosMount(devicePath, bsdName, capacityBytes, tempDir)
            executeAndVerifyRawMacosFlash(devicePath, bsdName, capacityBytes, imagePath, imageBytes)
        } finally {
            unlink(imagePath)
            rmdir(tempDir)
        }
    }

    @Test
    fun openPlatformFlashTargetRejectsInvalidDevicePaths() {
        assertFailsWith<Exception> {
            openPlatformFlashTarget("/tmp/not-a-bsd-disk", 1024L).getOrThrow()
        }
    }

    private fun executeAndVerifyRawMacosFlash(
        devicePath: String,
        bsdName: String,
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
        assertTrue(completed.verified, "Expected FlashEngine SHA-256 verification to pass on $devicePath")

        val verifyBlockBytes = maxOf(MACOS_VERIFY_SECTOR_512, target.sectorSizeBytes)
        val diskSector = readRawMacosFirstBlock("/dev/r$bsdName", verifyBlockBytes)
        assertTrue(
            diskSector.contentEquals(expectedBytes.copyOfRange(0, verifyBlockBytes)),
            "First $verifyBlockBytes-byte block on /dev/r$bsdName did not match flashed image bytes",
        )
    }

    private fun executeFormatAndVerifyMacosMount(
        devicePath: String,
        bsdName: String,
        capacityBytes: Long,
        tempDir: String,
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

        val expectedPayload = "Kufus macOS virtual disk GPT FAT32 verification payload".encodeToByteArray()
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

        val verifyMountDir = "$tempDir/verify-mnt"
        mkdir(verifyMountDir, MACOS_DIR_MODE.toUShort())
        runCatching { unmountWholeMacosDisk(bsdName) }
        val sliceDev = "/dev/${bsdName}s1"
        val mountRes = runMacosCommandNoShell(listOf("/sbin/mount_msdos", sliceDev, verifyMountDir))
        assertEquals(0, mountRes.exitCode, "Failed remounting $sliceDev: ${mountRes.output}")
        try {
            val reader = openPlatformReadableFile("$verifyMountDir/EFI/BOOT/PROBE.TXT").getOrThrow()
            val readBack = readExactMacosStreamBytes(reader, expectedPayload.size)
            assertTrue(readBack.contentEquals(expectedPayload), "Persisted FAT32 file contents differed on macOS")
        } finally {
            runMacosCommandNoShell(listOf("/usr/sbin/diskutil", "unmount", verifyMountDir))
            rmdir(verifyMountDir)
        }
    }
}

private fun readExactMacosStreamBytes(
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
private fun assertVirtualMacosImageDiskAndReadCapacity(bsdName: String): Long {
    assertTrue(
        bsdName.startsWith("disk") && bsdName != "disk0" && bsdName != "disk1",
        "Safety guard: refusing non-virtual BSD disk '$bsdName'",
    )
    val session = DASessionCreate(kCFAllocatorDefault)
    assertNotNull(session, "Failed creating DiskArbitration session")
    try {
        val disk = DADiskCreateFromBSDName(kCFAllocatorDefault, session, bsdName)
        assertNotNull(disk, "Failed locating BSD disk '$bsdName'")
        try {
            return inspectDiskCapacityIfVirtual(disk, bsdName)
        } finally {
            CFRelease(disk)
        }
    } finally {
        CFRelease(session)
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun inspectDiskCapacityIfVirtual(
    disk: DADiskRef,
    bsdName: String,
): Long {
    val description = DADiskCopyDescription(disk)
    assertNotNull(description, "Missing DADisk description for '$bsdName'")
    try {
        val media = DADiskCopyIOMedia(disk)
        val isVirtualHdi = media != 0u && hasVirtualDiskAncestor(media)
        if (media != 0u) IOObjectRelease(media)
        val protocol = readCfDictString(description, kDADiskDescriptionDeviceProtocolKey).orEmpty()
        assertTrue(
            isVirtualHdi || protocol.equals("Disk Image", ignoreCase = true),
            "Safety guard: refusing non-disk-image target '/dev/$bsdName' (protocol='$protocol')",
        )
        val sizeBytes = readCfDictLong(description, kDADiskDescriptionMediaSizeKey)
        assertNotNull(sizeBytes, "Unable to read media size for '/dev/$bsdName'")
        assertTrue(
            sizeBytes in MIN_TEST_DISK_BYTES..MAX_TEST_DISK_BYTES,
            "Safety guard: test disk outside 16..256 MiB range (sizeBytes=$sizeBytes)",
        )
        return sizeBytes
    } finally {
        CFRelease(description)
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun hasVirtualDiskAncestor(startEntry: UInt): Boolean =
    memScoped {
        var current = startEntry
        IOObjectRetain(current)
        var depth = 0
        while (current != 0u && depth < MAX_IOREG_ANCESTOR_DEPTH) {
            if (IOObjectConformsTo(current, "IOHDIXHDDrive".cstr.ptr) != 0) {
                IOObjectRelease(current)
                return@memScoped true
            }
            val parentVar = alloc<UIntVar>()
            val status = IORegistryEntryGetParentEntry(current, kIOServicePlane.cstr.ptr, parentVar.ptr)
            IOObjectRelease(current)
            current = if (status == KERN_SUCCESS) parentVar.value else 0u
            depth++
        }
        if (current != 0u) {
            IOObjectRelease(current)
        }
        false
    }

@OptIn(ExperimentalForeignApi::class)
private fun readCfDictString(
    dictionary: CFDictionaryRef,
    key: CFStringRef?,
): String? {
    val value: CFTypeRef = CFDictionaryGetValue(dictionary, key) ?: return null
    if (CFGetTypeID(value) != CFStringGetTypeID()) return null
    return cfStringToKotlin(value.reinterpret())
}

@OptIn(ExperimentalForeignApi::class)
private fun readCfDictLong(
    dictionary: CFDictionaryRef,
    key: CFStringRef?,
): Long? {
    val value: CFTypeRef = CFDictionaryGetValue(dictionary, key) ?: return null
    if (CFGetTypeID(value) != CFNumberGetTypeID()) return null
    return memScoped {
        val out = alloc<LongVar>()
        if (CFNumberGetValue(value.reinterpret(), kCFNumberSInt64Type, out.ptr)) out.value else null
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun readRawMacosFirstBlock(
    rawPath: String,
    blockBytes: Int,
): ByteArray {
    val fd = open(rawPath, O_RDONLY)
    assertTrue(fd >= 0, "Unable to open '$rawPath' for verification readback (errno=$errno)")
    try {
        val out = ByteArray(blockBytes)
        var readTotal = 0
        var done = false
        out.usePinned { pinned ->
            while (readTotal < out.size && !done) {
                val n = pread(fd, pinned.addressOf(readTotal), (out.size - readTotal).toULong(), readTotal.toLong())
                when {
                    n > 0L -> readTotal += n.toInt()
                    n == 0L || errno != EINTR -> done = true
                }
            }
        }
        assertEquals(blockBytes, readTotal, "Incomplete verification readback from '$rawPath'")
        return out
    } finally {
        close(fd)
    }
}

private fun buildDeterministicMacosTestImage(): ByteArray {
    val data = ByteArray(MACOS_FLASH_TEST_IMAGE_BYTES) { index -> ((index * 23 + 11) and 0xFF).toByte() }
    "KUFUSRAW".encodeToByteArray().copyInto(data, destinationOffset = 0)
    data[510] = 0
    data[511] = 0
    return data
}

@OptIn(ExperimentalForeignApi::class)
private fun readMacosEnv(name: String): String? = getenv(name)?.toKString()?.trim()?.takeIf { it.isNotEmpty() }

@OptIn(ExperimentalForeignApi::class)
private fun createMacosTempDir(prefix: String): String {
    val base = readMacosEnv("TMPDIR")?.trimEnd('/') ?: "/tmp"
    val dir = "$base/$prefix-${getpid()}"
    mkdir(dir, MACOS_DIR_MODE.toUShort())
    return dir
}

@OptIn(ExperimentalForeignApi::class)
private fun writeMacosFileBytes(
    path: String,
    bytes: ByteArray,
) {
    val file = fopen(path, "wb")
    assertNotNull(file, "Unable to create temp file '$path' (errno=$errno)")
    try {
        bytes.usePinned { pinned ->
            val written = fwrite(pinned.addressOf(0), 1uL, bytes.size.toULong(), file)
            assertEquals(bytes.size.toULong(), written, "Short write creating '$path'")
        }
    } finally {
        fclose(file)
    }
}
