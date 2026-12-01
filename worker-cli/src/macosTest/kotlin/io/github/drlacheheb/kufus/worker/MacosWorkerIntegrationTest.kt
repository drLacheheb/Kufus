package io.github.drlacheheb.kufus.worker

import io.github.drlacheheb.kufus.disk.model.DiskJson
import io.github.drlacheheb.kufus.disk.model.ImageFormat
import io.github.drlacheheb.kufus.disk.model.WorkerEvent
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.errno
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fwrite
import platform.posix.getenv
import platform.posix.getpid
import platform.posix.mkdir
import platform.posix.rmdir
import platform.posix.unlink
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private const val MACOS_SYNTHETIC_IMAGE_BYTES = 2048
private const val MACOS_WORKER_DIR_MODE = 0x1ED

@OptIn(ExperimentalForeignApi::class)
class MacosWorkerIntegrationTest {
    @Test
    fun listsUsbDrivesAndInspectsSyntheticRawImageThroughMacosWorker() {
        val dir = createWorkerTempDir("kufus-macos-worker")
        val imgPath = "$dir/synthetic.img"
        try {
            writeWorkerFileBytes(imgPath, createSyntheticMacosGptRawBytes())

            val listLines = mutableListOf<String>()
            val listApp = WorkerCliApplication(driver = PlatformNativeDiskDriver(), printer = listLines::add)
            val listCode = listApp.run(arrayOf("--list"))
            assertEquals(0, listCode)
            assertEquals(1, listLines.size)
            assertIs<WorkerEvent.DrivesListed>(DiskJson.decodeEvent(listLines.single()))

            val inspectLines = mutableListOf<String>()
            val inspectApp = WorkerCliApplication(driver = PlatformNativeDiskDriver(), printer = inspectLines::add)
            val inspectCode = inspectApp.run(arrayOf("--inspect", imgPath))
            assertEquals(0, inspectCode)
            val inspected = assertIs<WorkerEvent.ImageInspected>(DiskJson.decodeEvent(inspectLines.single()))
            assertEquals(ImageFormat.RAW_IMAGE, inspected.info.format)
            assertEquals(MACOS_SYNTHETIC_IMAGE_BYTES.toLong(), inspected.info.sizeBytes)

            val flashLines = mutableListOf<String>()
            val flashApp = WorkerCliApplication(driver = PlatformNativeDiskDriver(), printer = flashLines::add)
            val flashCode =
                flashApp.run(
                    arrayOf("--flash", "--image", imgPath, "--device", "/dev/disk999"),
                )
            assertEquals(1, flashCode)
            val errorEvent = flashLines.map(DiskJson::decodeEvent).filterIsInstance<WorkerEvent.Error>().last()
            assertTrue(errorEvent.code == "UNSAFE_DEVICE" || errorEvent.code == "FLASH_FAILED")
        } finally {
            unlink(imgPath)
            rmdir(dir)
        }
    }
}

private fun createSyntheticMacosGptRawBytes(): ByteArray {
    val bytes = ByteArray(MACOS_SYNTHETIC_IMAGE_BYTES)
    bytes[510] = 0x55
    bytes[511] = 0xAA.toByte()
    "EFI PART".encodeToByteArray().copyInto(bytes, destinationOffset = 512)
    return bytes
}

@OptIn(ExperimentalForeignApi::class)
private fun createWorkerTempDir(prefix: String): String {
    val base = getenv("TMPDIR")?.toKString()?.trimEnd('/') ?: "/tmp"
    val dir = "$base/$prefix-${getpid()}"
    mkdir(dir, MACOS_WORKER_DIR_MODE.toUShort())
    return dir
}

@OptIn(ExperimentalForeignApi::class)
private fun writeWorkerFileBytes(
    path: String,
    bytes: ByteArray,
) {
    val file = fopen(path, "wb")
    assertNotNull(file, "Unable to create '$path' (errno=$errno)")
    try {
        bytes.usePinned { pinned ->
            val written = fwrite(pinned.addressOf(0), 1uL, bytes.size.toULong(), file)
            assertEquals(bytes.size.toULong(), written, "Short write creating '$path'")
        }
    } finally {
        fclose(file)
    }
}
