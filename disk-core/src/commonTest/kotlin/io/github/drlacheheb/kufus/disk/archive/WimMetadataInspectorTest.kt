package io.github.drlacheheb.kufus.disk.archive

import io.github.drlacheheb.kufus.disk.io.SeekableByteReader
import io.github.drlacheheb.kufus.disk.io.writeLeInt
import io.github.drlacheheb.kufus.disk.io.writeLeLong
import io.github.drlacheheb.kufus.disk.model.WindowsArchitecture
import io.github.drlacheheb.kufus.disk.model.WindowsVersionFamily
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import kotlin.test.Test

class WimMetadataInspectorTest {
    @Test
    fun parsesUtf16LeWimXmlForWindows11Windows10AndArm64() {
        val win11Xml =
            "<WIM><IMAGE INDEX=\"1\"><WINDOWS><ARCH>9</ARCH>" +
                "<VERSION><MAJOR>10</MAJOR><MINOR>0</MINOR><BUILD>26100</BUILD></VERSION>" +
                "<LANGUAGES><LANGUAGE>en-US</LANGUAGE></LANGUAGES></WINDOWS></IMAGE></WIM>"
        val win11Wim = buildSyntheticWimWithXml(encodeUtf16LeWithBom(win11Xml))
        val win11Desc = WimMetadataInspector.inspect(TestBytesReader(win11Wim))
        win11Desc.versionFamily shouldBe WindowsVersionFamily.WINDOWS_11
        win11Desc.buildNumber shouldBe 26_100
        win11Desc.architecture shouldBe WindowsArchitecture.AMD64
        win11Desc.defaultLanguage shouldBe "en-US"

        val win10Xml =
            "<WIM><IMAGE INDEX=\"1\"><WINDOWS><ARCH>0</ARCH>" +
                "<VERSION><MAJOR>10</MAJOR><MINOR>0</MINOR><BUILD>19045</BUILD></VERSION>" +
                "<LANGUAGES><LANGUAGE>fr_FR</LANGUAGE></LANGUAGES></WINDOWS></IMAGE></WIM>"
        val win10Wim = buildSyntheticWimWithXml(encodeUtf16LeWithBom(win10Xml))
        val win10Desc = WimMetadataInspector.inspect(TestBytesReader(win10Wim))
        win10Desc.versionFamily shouldBe WindowsVersionFamily.WINDOWS_10
        win10Desc.buildNumber shouldBe 19_045
        win10Desc.architecture shouldBe WindowsArchitecture.X86
        win10Desc.defaultLanguage shouldBe "fr-FR"

        val arm64Xml =
            "<WIM><IMAGE INDEX=\"1\"><WINDOWS><ARCH>12</ARCH>" +
                "<VERSION><MAJOR>10</MAJOR><MINOR>0</MINOR><BUILD>26200</BUILD></VERSION></WINDOWS></IMAGE></WIM>"
        val arm64Desc = WimMetadataInspector.inspect(TestBytesReader(buildSyntheticWimWithXml(arm64Xml.encodeToByteArray())))
        arm64Desc.versionFamily shouldBe WindowsVersionFamily.WINDOWS_11
        arm64Desc.buildNumber shouldBe 26_200
        arm64Desc.architecture shouldBe WindowsArchitecture.ARM64
    }

    @Test
    fun infersArchitectureFromEfiBootloadersAndHandlesInvalidWimSafely() {
        val armEntries = listOf(ArchiveEntry("efi/boot/bootaa64.efi", isDirectory = false, sizeBytes = 100L, extents = emptyList()))
        val x86Entries = listOf(ArchiveEntry("efi/boot/bootia32.efi", isDirectory = false, sizeBytes = 100L, extents = emptyList()))
        val x64Entries = listOf(ArchiveEntry("efi/boot/bootx64.efi", isDirectory = false, sizeBytes = 100L, extents = emptyList()))

        WimMetadataInspector.inferArchitectureFromArchiveEntries(armEntries) shouldBe WindowsArchitecture.ARM64
        WimMetadataInspector.inferArchitectureFromArchiveEntries(x86Entries) shouldBe WindowsArchitecture.X86
        WimMetadataInspector.inferArchitectureFromArchiveEntries(x64Entries) shouldBe WindowsArchitecture.AMD64

        val corrupt = WimMetadataInspector.inspect(TestBytesReader("not-a-wim".encodeToByteArray()))
        corrupt.versionFamily shouldBe WindowsVersionFamily.UNKNOWN
        corrupt.buildNumber.shouldBeNull()
        corrupt.architecture.shouldBeNull()
    }

    @Test
    fun classifiesLegacyWindowsVersionsAndFormatsDisplayNames() {
        val cases =
            listOf(
                Triple(0, 6002, "Windows Vista"),
                Triple(1, 7601, "Windows 7"),
                Triple(2, 9200, "Windows 8"),
                Triple(3, 9600, "Windows 8.1"),
            )
        cases.forEach { (minor, build, expectedLabel) ->
            val xml =
                "<WIM><IMAGE INDEX=\"1\"><WINDOWS><ARCH>9</ARCH>" +
                    "<VERSION><MAJOR>6</MAJOR><MINOR>$minor</MINOR><BUILD>$build</BUILD></VERSION>" +
                    "</WINDOWS></IMAGE></WIM>"
            val desc = WimMetadataInspector.inspect(TestBytesReader(buildSyntheticWimWithXml(encodeUtf16LeWithBom(xml))))
            desc.versionFamily shouldBe WindowsVersionFamily.WINDOWS_LEGACY
            desc.minorVersion shouldBe minor
            desc.buildNumber shouldBe build
            WimMetadataInspector.formatDisplayName(desc.versionFamily, desc.minorVersion) shouldBe expectedLabel
        }
        WimMetadataInspector.formatDisplayName(WindowsVersionFamily.WINDOWS_10, 0) shouldBe "Windows 10"
        WimMetadataInspector.formatDisplayName(WindowsVersionFamily.WINDOWS_11, 0) shouldBe "Windows 11"
        WimMetadataInspector.formatDisplayName(WindowsVersionFamily.WINDOWS_LEGACY, null) shouldBe "Windows (Legacy)"
        WimMetadataInspector.formatDisplayName(WindowsVersionFamily.UNKNOWN, null).shouldBeNull()
    }

    private fun buildSyntheticWimWithXml(xmlBytes: ByteArray): ByteArray {
        val headerSize = 208
        val out = ByteArray(headerSize + xmlBytes.size)
        "MSWIM\u0000\u0000\u0000".encodeToByteArray().copyInto(out)
        writeLeInt(out, 8, headerSize)
        writeLeLong(out, 0x48, xmlBytes.size.toLong())
        writeLeLong(out, 0x50, headerSize.toLong())
        writeLeLong(out, 0x58, xmlBytes.size.toLong())
        xmlBytes.copyInto(out, destinationOffset = headerSize)
        return out
    }

    private fun encodeUtf16LeWithBom(text: String): ByteArray {
        val out = ByteArray(2 + text.length * 2)
        out[0] = 0xFF.toByte()
        out[1] = 0xFE.toByte()
        for (idx in text.indices) {
            val code = text[idx].code
            out[2 + idx * 2] = (code and 0xFF).toByte()
            out[2 + idx * 2 + 1] = ((code ushr 8) and 0xFF).toByte()
        }
        return out
    }

    private class TestBytesReader(
        private val bytes: ByteArray,
    ) : SeekableByteReader {
        override fun sizeBytes(): Long = bytes.size.toLong()

        override fun readAt(
            offset: Long,
            length: Int,
        ): ByteArray {
            if (offset < 0L || offset >= bytes.size.toLong() || length <= 0) return ByteArray(0)
            val start = offset.toInt()
            val end = minOf(bytes.size, start + length)
            return bytes.copyOfRange(start, end)
        }
    }
}
