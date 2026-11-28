package io.github.drlacheheb.kufus.disk.archive

import io.github.drlacheheb.kufus.disk.io.SeekableByteReader
import io.github.drlacheheb.kufus.disk.io.readUInt32LeInt
import io.github.drlacheheb.kufus.disk.io.readUInt64LeLong
import io.github.drlacheheb.kufus.disk.io.startsWithBytes
import io.github.drlacheheb.kufus.disk.model.WindowsArchitecture
import io.github.drlacheheb.kufus.disk.model.WindowsVersionFamily

private const val WIM_HEADER_BYTES = 208
private const val WIM_XML_HEADER_OFFSET = 0x48
private const val WIM_MAX_XML_BYTES = 2L * 1024L * 1024L
private const val WIM_SIZE_MASK = 0x00FF_FFFF_FFFF_FFFFL
private const val WIM_ARCH_X86 = 0
private const val WIM_ARCH_AMD64 = 9
private const val WIM_ARCH_ARM64 = 12
private const val WIN10_MIN_BUILD = 10_240
private const val WIN11_MIN_BUILD = 22_000
private const val LEGACY_MIN_MAJOR = 6
private const val LEGACY_MAX_MAJOR = 9
private const val BYTE_MASK = 0xFF
private const val UTF16LE_BOM_0 = 0xFF
private const val UTF16LE_BOM_1 = 0xFE

private val wimFileMagic = byteArrayOf('M'.code.toByte(), 'S'.code.toByte(), 'W'.code.toByte(), 'I'.code.toByte(), 'M'.code.toByte(), 0, 0, 0)
private val archRegex = Regex("""<ARCH>\s*(\d+)\s*</ARCH>""", RegexOption.IGNORE_CASE)
private val majorRegex = Regex("""<MAJOR>\s*(\d+)\s*</MAJOR>""", RegexOption.IGNORE_CASE)
private val minorRegex = Regex("""<MINOR>\s*(\d+)\s*</MINOR>""", RegexOption.IGNORE_CASE)
private val buildRegex = Regex("""<BUILD>\s*(\d+)\s*</BUILD>""", RegexOption.IGNORE_CASE)
private val languageRegex = Regex("""<LANGUAGE>\s*([A-Za-z0-9_-]+)\s*</LANGUAGE>""", RegexOption.IGNORE_CASE)

data class WimImageDescriptor(
    val versionFamily: WindowsVersionFamily = WindowsVersionFamily.UNKNOWN,
    val minorVersion: Int? = null,
    val buildNumber: Int? = null,
    val architecture: WindowsArchitecture? = null,
    val defaultLanguage: String? = null,
)

/**
 * Pure-Kotlin reader for the uncompressed XML metadata block embedded in MS-WIM/ESD archives
 * (`install.wim` / `install.esd`) to detect Windows 10 vs. Windows 11, build number, architecture, and language.
 */
object WimMetadataInspector {
    fun inspect(
        reader: SeekableByteReader,
        wimBaseOffset: Long = 0L,
        wimTotalSize: Long = reader.sizeBytes(),
    ): WimImageDescriptor {
        val xmlText = readXmlText(reader, wimBaseOffset, wimTotalSize) ?: return WimImageDescriptor()
        return parseWimXml(xmlText)
    }

    fun inferArchitectureFromArchiveEntries(entries: List<ArchiveEntry>): WindowsArchitecture {
        val filePaths =
            entries
                .asSequence()
                .filterNot { it.isDirectory }
                .map { it.relativePath.lowercase() }
                .toSet()
        return when {
            "efi/boot/bootaa64.efi" in filePaths -> WindowsArchitecture.ARM64
            "efi/boot/bootx64.efi" in filePaths -> WindowsArchitecture.AMD64
            "efi/boot/bootia32.efi" in filePaths -> WindowsArchitecture.X86
            else -> WindowsArchitecture.AMD64
        }
    }

    internal fun parseWimXml(xmlText: String): WimImageDescriptor {
        val major = firstGroupValue(majorRegex, xmlText)?.toIntOrNull()
        val minor = firstGroupValue(minorRegex, xmlText)?.toIntOrNull()
        val build = firstGroupValue(buildRegex, xmlText)?.toIntOrNull()
        val archCode = firstGroupValue(archRegex, xmlText)?.toIntOrNull()
        val language = firstGroupValue(languageRegex, xmlText)?.replace('_', '-')
        val architecture =
            when (archCode) {
                WIM_ARCH_X86 -> WindowsArchitecture.X86
                WIM_ARCH_AMD64 -> WindowsArchitecture.AMD64
                WIM_ARCH_ARM64 -> WindowsArchitecture.ARM64
                else -> null
            }
        val family = classifyVersionFamily(major, build)
        return WimImageDescriptor(
            versionFamily = family,
            minorVersion = minor,
            buildNumber = build,
            architecture = architecture,
            defaultLanguage = language,
        )
    }

    fun formatDisplayName(
        versionFamily: WindowsVersionFamily,
        minorVersion: Int?,
    ): String? =
        when (versionFamily) {
            WindowsVersionFamily.WINDOWS_11 -> "Windows 11"
            WindowsVersionFamily.WINDOWS_10 -> "Windows 10"
            WindowsVersionFamily.WINDOWS_LEGACY ->
                when (minorVersion) {
                    0 -> "Windows Vista"
                    1 -> "Windows 7"
                    2 -> "Windows 8"
                    3 -> "Windows 8.1"
                    else -> "Windows (Legacy)"
                }
            WindowsVersionFamily.UNKNOWN -> null
        }

    private fun firstGroupValue(
        regex: Regex,
        text: String,
    ): String? {
        val match = regex.find(text) ?: return null
        return match.groupValues.getOrNull(1)
    }

    internal fun classifyVersionFamily(
        major: Int?,
        build: Int?,
    ): WindowsVersionFamily =
        when {
            major == null || build == null -> WindowsVersionFamily.UNKNOWN
            major > 10 || (major == 10 && build >= WIN11_MIN_BUILD) -> WindowsVersionFamily.WINDOWS_11
            major == 10 && build >= WIN10_MIN_BUILD -> WindowsVersionFamily.WINDOWS_10
            major in LEGACY_MIN_MAJOR..LEGACY_MAX_MAJOR -> WindowsVersionFamily.WINDOWS_LEGACY
            else -> WindowsVersionFamily.UNKNOWN
        }

    private fun readXmlText(
        reader: SeekableByteReader,
        baseOffset: Long,
        wimSize: Long,
    ): String? {
        if (wimSize < WIM_HEADER_BYTES) return null
        val header = reader.readAt(baseOffset, WIM_HEADER_BYTES)
        if (header.size < WIM_HEADER_BYTES || !startsWithBytes(header, wimFileMagic)) return null
        if (readUInt32LeInt(header, 8) != WIM_HEADER_BYTES) return null

        val rawSizeAndFlags = readUInt64LeLong(header, WIM_XML_HEADER_OFFSET)
        val xmlSize = rawSizeAndFlags and WIM_SIZE_MASK
        val xmlOffset = readUInt64LeLong(header, WIM_XML_HEADER_OFFSET + 8)
        val invalidSize = xmlSize <= 0L || xmlSize > WIM_MAX_XML_BYTES
        val outOfBounds = xmlOffset < WIM_HEADER_BYTES || xmlOffset + xmlSize > wimSize
        if (invalidSize || outOfBounds) {
            return null
        }
        val rawBytes = reader.readAt(baseOffset + xmlOffset, xmlSize.toInt())
        if (rawBytes.isEmpty()) return null
        return decodeWimXmlBytes(rawBytes)
    }

    internal fun decodeWimXmlBytes(bytes: ByteArray): String {
        val hasUtf16LeBom =
            bytes.size >= 2 &&
                (bytes[0].toInt() and BYTE_MASK) == UTF16LE_BOM_0 &&
                (bytes[1].toInt() and BYTE_MASK) == UTF16LE_BOM_1
        val looksUtf16Le =
            hasUtf16LeBom ||
                (bytes.size >= 4 && bytes[0] == '<'.code.toByte() && bytes[1] == 0.toByte())
        if (!looksUtf16Le) {
            return bytes.decodeToString()
        }
        val start = if (hasUtf16LeBom) 2 else 0
        val charCount = (bytes.size - start) / 2
        val chars = CharArray(charCount)
        for (idx in 0 until charCount) {
            val lo = bytes[start + idx * 2].toInt() and BYTE_MASK
            val hi = bytes[start + idx * 2 + 1].toInt() and BYTE_MASK
            chars[idx] = ((hi shl 8) or lo).toChar()
        }
        return chars.concatToString()
    }
}
