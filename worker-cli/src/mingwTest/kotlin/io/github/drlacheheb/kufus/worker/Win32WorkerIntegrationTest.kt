package io.github.drlacheheb.kufus.worker

import io.github.drlacheheb.kufus.disk.model.DiskJson
import io.github.drlacheheb.kufus.disk.model.ImageFormat
import io.github.drlacheheb.kufus.disk.model.WorkerEvent
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UShortVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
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
import platform.windows.FILE_ATTRIBUTE_NORMAL
import platform.windows.FILE_SHARE_READ
import platform.windows.FILE_SHARE_WRITE
import platform.windows.GENERIC_WRITE
import platform.windows.GetCurrentProcessId
import platform.windows.GetLastError
import platform.windows.GetTempPathW
import platform.windows.INVALID_HANDLE_VALUE
import platform.windows.MAX_PATH
import platform.windows.RemoveDirectoryW
import platform.windows.WriteFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private const val SYNTHETIC_RAW_IMAGE_BYTES = 2048

@OptIn(ExperimentalForeignApi::class)
class Win32WorkerIntegrationTest {
    @Test
    fun listsUsbDrivesAndInspectsRealWindowsImageViaWorkerCli() {
        val tempDir = createTempDirectory("kufus-win32-worker")
        val imgPath = "$tempDir\\synthetic.img"
        try {
            val rawBytes = createSyntheticGptRawImageBytes()
            writeAllBytes(imgPath, rawBytes)

            val listLines = mutableListOf<String>()
            val app = WorkerCliApplication(driver = PlatformNativeDiskDriver(), printer = listLines::add)

            val listCode = app.run(arrayOf("--list"))
            assertEquals(0, listCode)
            assertEquals(1, listLines.size)
            val listedEvent = DiskJson.decodeEvent(listLines.single())
            assertIs<WorkerEvent.DrivesListed>(listedEvent)

            val inspectLines = mutableListOf<String>()
            val inspectApp = WorkerCliApplication(driver = PlatformNativeDiskDriver(), printer = inspectLines::add)
            val inspectCode = inspectApp.run(arrayOf("--inspect", imgPath))
            assertEquals(0, inspectCode)
            val inspectEvent = DiskJson.decodeEvent(inspectLines.single())
            val inspected = assertIs<WorkerEvent.ImageInspected>(inspectEvent)
            assertEquals(ImageFormat.RAW_IMAGE, inspected.info.format)
            assertEquals(SYNTHETIC_RAW_IMAGE_BYTES.toLong(), inspected.info.sizeBytes)

            val flashLines = mutableListOf<String>()
            val flashApp = WorkerCliApplication(driver = PlatformNativeDiskDriver(), printer = flashLines::add)
            val flashCode =
                flashApp.run(
                    arrayOf("--flash", "--image", imgPath, "--device", "\\\\.\\PhysicalDrive999"),
                )
            assertEquals(1, flashCode)
            val errorEvent = flashLines.map(DiskJson::decodeEvent).filterIsInstance<WorkerEvent.Error>().last()
            assertTrue(errorEvent.code == "UNSAFE_DEVICE" || errorEvent.code == "FLASH_FAILED")
        } finally {
            deleteFileIfExists(imgPath)
            removeDirIfExists(tempDir)
        }
    }
}

private fun createSyntheticGptRawImageBytes(): ByteArray {
    val bytes = ByteArray(SYNTHETIC_RAW_IMAGE_BYTES)
    bytes[510] = 0x55
    bytes[511] = 0xAA.toByte()
    "EFI PART".encodeToByteArray().copyInto(bytes, destinationOffset = 512)
    return bytes
}

@OptIn(ExperimentalForeignApi::class)
private fun createTempDirectory(prefix: String): String =
    memScoped {
        val buf = allocArray<UShortVar>(MAX_PATH)
        val len = GetTempPathW(MAX_PATH.toUInt(), buf)
        assertTrue(len > 0u, "GetTempPathW failed (error ${GetLastError()})")
        val dir = "${buf.toKString().trimEnd('\\')}\\$prefix-${GetCurrentProcessId()}"
        CreateDirectoryW(dir.wcstr.ptr, null)
        dir
    }

@OptIn(ExperimentalForeignApi::class)
private fun writeAllBytes(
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
            val written = alloc<DWORDVar>()
            val ok =
                bytes.usePinned { pinned ->
                    WriteFile(
                        hFile = validHandle,
                        lpBuffer = pinned.addressOf(0),
                        nNumberOfBytesToWrite = bytes.size.toUInt(),
                        lpNumberOfBytesWritten = written.ptr,
                        lpOverlapped = null,
                    )
                }
            assertTrue(ok != 0 && written.value == bytes.size.toUInt(), "WriteFile failed for '$path' (error ${GetLastError()})")
        } finally {
            CloseHandle(validHandle)
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun deleteFileIfExists(path: String) {
    memScoped {
        DeleteFileW(path.wcstr.ptr)
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun removeDirIfExists(path: String) {
    memScoped {
        RemoveDirectoryW(path.wcstr.ptr)
    }
}
