package io.github.drlacheheb.kufus.worker

import io.github.drlacheheb.kufus.disk.platform.openPlatformSeekableReader
import io.github.drlacheheb.kufus.disk.windows.WindowsInstallerEngine
import kotlin.test.Test
import kotlin.test.assertEquals

class LinuxUefiNtfsVerificationTest {
    @Test
    fun packagedUefiNtfsImageMatchesExpectedSha256() {
        val candidates =
            listOf(
                "packaging/uefi/uefi-ntfs.img",
                "../packaging/uefi/uefi-ntfs.img",
            )
        val opened =
            candidates.firstNotNullOfOrNull { path ->
                openPlatformSeekableReader(path).getOrNull()
            } ?: error("Missing packaged uefi-ntfs.img")
        try {
            assertEquals(1_048_576L, opened.sizeBytes())
            val bytes = opened.readAt(0L, opened.sizeBytes().toInt())
            WindowsInstallerEngine.verifyUefiNtfsBytes(bytes)
        } finally {
            opened.close()
        }
    }

    @Test
    fun packagedBiosBootmgrImageMatchesExpectedSha256() {
        val candidates =
            listOf(
                "packaging/bios/bios-bootmgr.img",
                "../packaging/bios/bios-bootmgr.img",
            )
        val opened =
            candidates.firstNotNullOfOrNull { path ->
                openPlatformSeekableReader(path).getOrNull()
            } ?: error("Missing packaged bios-bootmgr.img")
        try {
            assertEquals(150_528L, opened.sizeBytes())
            val bytes = opened.readAt(0L, opened.sizeBytes().toInt())
            WindowsInstallerEngine.verifyBiosBootmgrBytes(bytes)
            assertEquals(1, bytes[0x5C].toInt() and 0xFF)
            assertEquals(0xFF, bytes[0x64].toInt() and 0xFF)
            assertEquals(2, bytes[512 + 0x1F4].toInt() and 0xFF)
            val diskbootSectors =
                (bytes[512 + 0x1FC].toInt() and 0xFF) or ((bytes[512 + 0x1FD].toInt() and 0xFF) shl 8)
            assertEquals(292, diskbootSectors)
            val loadSegment =
                (bytes[512 + 0x1FE].toInt() and 0xFF) or ((bytes[512 + 0x1FF].toInt() and 0xFF) shl 8)
            assertEquals(0x0820, loadSegment)
        } finally {
            opened.close()
        }
    }
}
