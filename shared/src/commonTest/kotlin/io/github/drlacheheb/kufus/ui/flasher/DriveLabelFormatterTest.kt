package io.github.drlacheheb.kufus.ui.flasher

import io.github.drlacheheb.kufus.disk.model.UsbDrive
import io.kotest.matchers.shouldBe
import kotlin.test.Test

class DriveLabelFormatterTest {
    @Test
    fun formatsDropdownLabelWithModelAndSizeOnly() {
        val windowsDrive =
            UsbDrive(
                id = "\\\\.\\PhysicalDrive2",
                name = "PhysicalDrive2",
                model = "ADATA USB Flash Drive",
                sizeBytes = 7_700_000_000L,
            )
        val linuxDrive =
            UsbDrive(
                id = "/dev/sdb",
                name = "sdb",
                model = "SanDisk Cruzer Blade",
                sizeBytes = 32_000_000_000L,
            )

        formatDriveDropdownLabel(windowsDrive) shouldBe "ADATA USB Flash Drive [7.7 GB]"
        formatDriveDropdownLabel(linuxDrive) shouldBe "SanDisk Cruzer Blade [32.0 GB]"
    }

    @Test
    fun fallsBackToNameOrDefaultWhenModelIsBlank() {
        val namedFallback =
            UsbDrive(
                id = "/dev/sdc",
                name = "USB Storage",
                model = "   ",
                sizeBytes = 16_000_000_000L,
            )
        val genericFallback =
            UsbDrive(
                id = "/dev/sdd",
                name = "",
                model = "",
                sizeBytes = 8_000_000_000L,
            )

        formatDriveDropdownLabel(namedFallback) shouldBe "USB Storage [16.0 GB]"
        formatDriveDropdownLabel(genericFallback) shouldBe "USB Drive [8.0 GB]"
    }
}
