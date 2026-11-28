package io.github.drlacheheb.kufus.disk.windows

import io.github.drlacheheb.kufus.disk.model.WindowsArchitecture
import io.github.drlacheheb.kufus.disk.model.WindowsUserExperienceOptions

private const val MAX_WINDOWS_USERNAME_LEN = 20
private val disallowedWindowsUserChars = setOf('"', '/', '\\', '[', ']', ':', ';', '|', '=', ',', '+', '*', '?', '<', '>', '@')
private const val UNATTEND_PUBLIC_KEY_TOKEN = "31bf3856ad364e35"

enum class UnattendTargetLocation(
    val relativePath: String,
) {
    /**
     * Root `autounattend.xml` is required whenever WinPE (`windowsPE`) hardware-check bypasses are requested.
     */
    ROOT_AUTOUNATTEND("autounattend.xml"),

    /**
     * Matches Rufus (`src/wue.c`): when no `windowsPE` pass is needed (Windows 10 or compliant Windows 11),
     * writing `sources/$OEM$/$$/Panther/unattend.xml` keeps WinPE completely untouched while Windows Setup
     * automatically copies the file to `C:\Windows\Panther\unattend.xml` for `specialize` and `oobeSystem`.
     */
    OEM_PANTHER_UNATTEND("sources/\$OEM\$/\$\$/Panther/unattend.xml"),
}

/**
 * Generates Rufus-aligned Windows Setup answer files (`autounattend.xml` or `$OEM$` `unattend.xml`)
 * supporting Windows 10 and Windows 11 across `amd64`, `x86`, and `arm64`.
 */
object UnattendXmlBuilder {
    fun shouldGenerate(options: WindowsUserExperienceOptions): Boolean =
        options.bypassSystemRequirements ||
            options.bypassMicrosoftAccount ||
            options.disableDataCollection ||
            options.disableBitLocker ||
            !sanitizeLocalUsername(options.localAccountUsername).isNullOrEmpty() ||
            !sanitizeLocaleTag(options.regionalLocaleTag).isNullOrEmpty()

    fun resolveTargetLocation(options: WindowsUserExperienceOptions): UnattendTargetLocation =
        if (options.bypassSystemRequirements) {
            UnattendTargetLocation.ROOT_AUTOUNATTEND
        } else {
            UnattendTargetLocation.OEM_PANTHER_UNATTEND
        }

    fun sanitizeLocalUsername(raw: String?): String? {
        if (raw == null) return null
        val filtered =
            raw
                .trim()
                .filter { ch -> ch.code in 0x20..0x7E && ch !in disallowedWindowsUserChars }
                .trimEnd('.')
                .take(MAX_WINDOWS_USERNAME_LEN)
                .trim()
        return filtered.ifEmpty { null }
    }

    fun sanitizeLocaleTag(raw: String?): String? {
        if (raw == null) return null
        val normalized = raw.trim().replace('_', '-')
        val valid = normalized.isNotEmpty() && normalized.length <= 24 && normalized.all { it.isLetterOrDigit() || it == '-' }
        return normalized.takeIf { valid }
    }

    fun buildXml(
        options: WindowsUserExperienceOptions,
        architecture: WindowsArchitecture = WindowsArchitecture.AMD64,
    ): String {
        val username = sanitizeLocalUsername(options.localAccountUsername)
        val localeTag = sanitizeLocaleTag(options.regionalLocaleTag)
        val archValue = architecture.unattendValue

        return buildString {
            appendLine("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
            appendLine("<unattend xmlns=\"urn:schemas-microsoft-com:unattend\">")
            if (options.bypassSystemRequirements) {
                appendWindowsPePass(this, archValue)
            }
            appendSpecializePass(this, options, username, localeTag, archValue)
            appendOobeSystemPass(this, options, username, localeTag, archValue)
            appendLine("</unattend>")
        }
    }

    private fun appendWindowsPePass(
        sb: StringBuilder,
        archValue: String,
    ) {
        sb.appendLine("  <settings pass=\"windowsPE\">")
        appendComponentOpen(sb, "Microsoft-Windows-Setup", archValue)
        // Windows 10 2004+ / Windows 11 WinPE requires an explicit <ProductKey> node whenever
        // Microsoft-Windows-Setup is present; WillShowUI=OnError keeps multi-edition retail ISOs working.
        sb.appendLine("      <UserData>")
        sb.appendLine("        <AcceptEula>true</AcceptEula>")
        sb.appendLine("        <ProductKey>")
        sb.appendLine("          <Key />")
        sb.appendLine("          <WillShowUI>OnError</WillShowUI>")
        sb.appendLine("        </ProductKey>")
        sb.appendLine("      </UserData>")
        sb.appendLine("      <RunSynchronous>")
        val regKeys = listOf("BypassTPMCheck", "BypassSecureBootCheck", "BypassRAMCheck", "BypassCPUCheck", "BypassStorageCheck")
        regKeys.forEachIndexed { idx, keyName ->
            val order = idx + 1
            sb.appendLine("        <RunSynchronousCommand wcm:action=\"add\">")
            sb.appendLine("          <Order>$order</Order>")
            sb.appendLine("          <Path>reg add HKLM\\SYSTEM\\Setup\\LabConfig /v $keyName /t REG_DWORD /d 1 /f</Path>")
            sb.appendLine("        </RunSynchronousCommand>")
        }
        sb.appendLine("      </RunSynchronous>")
        sb.appendLine("    </component>")
        sb.appendLine("  </settings>")
    }

    private fun appendSpecializePass(
        sb: StringBuilder,
        options: WindowsUserExperienceOptions,
        username: String?,
        localeTag: String?,
        archValue: String,
    ) {
        val commands = buildSpecializeCommands(options, username)
        if (commands.isEmpty() && localeTag == null) return
        sb.appendLine("  <settings pass=\"specialize\">")
        if (commands.isNotEmpty()) {
            appendComponentOpen(sb, "Microsoft-Windows-Deployment", archValue)
            sb.appendLine("      <RunSynchronous>")
            commands.forEachIndexed { idx, command ->
                val order = idx + 1
                sb.appendLine("        <RunSynchronousCommand wcm:action=\"add\">")
                sb.appendLine("          <Order>$order</Order>")
                sb.appendLine("          <Path>$command</Path>")
                sb.appendLine("        </RunSynchronousCommand>")
            }
            sb.appendLine("      </RunSynchronous>")
            sb.appendLine("    </component>")
        }
        if (localeTag != null) {
            appendComponentOpen(sb, "Microsoft-Windows-International-Core", archValue)
            appendRegionalLocaleElements(sb, escapeXml(localeTag))
            sb.appendLine("    </component>")
        }
        sb.appendLine("  </settings>")
    }

    private fun buildSpecializeCommands(
        options: WindowsUserExperienceOptions,
        username: String?,
    ): List<String> =
        buildList {
            if (options.bypassMicrosoftAccount) {
                add("reg add HKLM\\SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\OOBE /v BypassNRO /t REG_DWORD /d 1 /f")
            }
            if (options.disableBitLocker) {
                add(
                    "reg add HKLM\\SYSTEM\\CurrentControlSet\\Control\\BitLocker " +
                        "/v PreventDeviceEncryption /t REG_DWORD /d 1 /f",
                )
            }
            if (username != null) {
                add("net accounts /maxpwage:unlimited")
            }
        }

    private fun shouldEmitOobePass(
        options: WindowsUserExperienceOptions,
        username: String?,
        localeTag: String?,
    ): Boolean =
        options.bypassMicrosoftAccount ||
            options.disableDataCollection ||
            options.disableBitLocker ||
            username != null ||
            localeTag != null

    private fun appendOobeSystemPass(
        sb: StringBuilder,
        options: WindowsUserExperienceOptions,
        username: String?,
        localeTag: String?,
        archValue: String,
    ) {
        if (!shouldEmitOobePass(options, username, localeTag)) return
        sb.appendLine("  <settings pass=\"oobeSystem\">")
        if (options.disableBitLocker) {
            appendComponentOpen(sb, "Microsoft-Windows-SecureStartup-FilterDriver", archValue)
            sb.appendLine("      <PreventDeviceEncryption>true</PreventDeviceEncryption>")
            sb.appendLine("    </component>")
        }
        if (localeTag != null) {
            appendComponentOpen(sb, "Microsoft-Windows-International-Core", archValue)
            appendRegionalLocaleElements(sb, escapeXml(localeTag))
            sb.appendLine("    </component>")
        }
        val needsShellSetup = options.bypassMicrosoftAccount || options.disableDataCollection || username != null
        if (needsShellSetup) {
            appendShellSetupComponent(sb, options, username, archValue)
        }
        sb.appendLine("  </settings>")
    }

    private fun appendShellSetupComponent(
        sb: StringBuilder,
        options: WindowsUserExperienceOptions,
        username: String?,
        archValue: String,
    ) {
        appendComponentOpen(sb, "Microsoft-Windows-Shell-Setup", archValue)
        sb.appendLine("      <OOBE>")
        sb.appendLine("        <HideEULAPage>true</HideEULAPage>")
        if (options.bypassMicrosoftAccount) {
            sb.appendLine("        <HideOnlineAccountScreens>true</HideOnlineAccountScreens>")
            sb.appendLine("        <HideWirelessSetupInOOBE>true</HideWirelessSetupInOOBE>")
        }
        if (options.disableDataCollection) {
            sb.appendLine("        <ProtectYourPC>3</ProtectYourPC>")
        }
        sb.appendLine("      </OOBE>")
        if (username != null) {
            val escapedUser = escapeXml(username)
            sb.appendLine("      <UserAccounts>")
            sb.appendLine("        <LocalAccounts>")
            sb.appendLine("          <LocalAccount wcm:action=\"add\">")
            sb.appendLine("            <Name>$escapedUser</Name>")
            sb.appendLine("            <DisplayName>$escapedUser</DisplayName>")
            sb.appendLine("            <Group>Administrators</Group>")
            sb.appendLine("            <Password><Value></Value><PlainText>true</PlainText></Password>")
            sb.appendLine("          </LocalAccount>")
            sb.appendLine("        </LocalAccounts>")
            sb.appendLine("      </UserAccounts>")
        }
        sb.appendLine("    </component>")
    }

    private fun appendComponentOpen(
        sb: StringBuilder,
        componentName: String,
        archValue: String,
    ) {
        sb.append("    <component name=\"")
        sb.append(componentName)
        sb.append("\" processorArchitecture=\"")
        sb.append(archValue)
        sb.append("\" publicKeyToken=\"")
        sb.append(UNATTEND_PUBLIC_KEY_TOKEN)
        sb.appendLine(
            "\" language=\"neutral\" versionScope=\"nonSxS\" " +
                "xmlns:wcm=\"http://schemas.microsoft.com/WMIConfig/2002/State\" " +
                "xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\">",
        )
    }

    private fun appendRegionalLocaleElements(
        sb: StringBuilder,
        escapedLocale: String,
    ) {
        // Apply keyboard, system, and user regional formats without forcing UILanguage,
        // so flashing an en-US ISO from a non-en-US host never fails on missing UI language packs.
        sb.appendLine("      <InputLocale>$escapedLocale</InputLocale>")
        sb.appendLine("      <SystemLocale>$escapedLocale</SystemLocale>")
        sb.appendLine("      <UserLocale>$escapedLocale</UserLocale>")
    }

    internal fun escapeXml(input: String): String =
        buildString(input.length) {
            for (ch in input) {
                when (ch) {
                    '&' -> append("&amp;")
                    '<' -> append("&lt;")
                    '>' -> append("&gt;")
                    '"' -> append("&quot;")
                    '\'' -> append("&apos;")
                    else -> append(ch)
                }
            }
        }
}
