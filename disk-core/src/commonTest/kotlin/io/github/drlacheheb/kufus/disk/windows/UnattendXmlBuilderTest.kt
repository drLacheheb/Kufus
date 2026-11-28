package io.github.drlacheheb.kufus.disk.windows

import io.github.drlacheheb.kufus.disk.model.WindowsArchitecture
import io.github.drlacheheb.kufus.disk.model.WindowsUserExperienceOptions
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlin.test.Test

class UnattendXmlBuilderTest {
    @Test
    fun buildsValidAutounattendXmlWithBypassFlagsBitLockerAndEscapedUsername() {
        val options =
            WindowsUserExperienceOptions(
                bypassSystemRequirements = true,
                bypassMicrosoftAccount = true,
                disableDataCollection = true,
                disableBitLocker = true,
                localAccountUsername = "Alex&<Win>",
                regionalLocaleTag = "fr_FR",
            )

        UnattendXmlBuilder.shouldGenerate(options) shouldBe true
        UnattendXmlBuilder.resolveTargetLocation(options) shouldBe UnattendTargetLocation.ROOT_AUTOUNATTEND
        val xml = UnattendXmlBuilder.buildXml(options, WindowsArchitecture.ARM64)
        xml shouldContain "xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\""
        xml shouldContain "processorArchitecture=\"arm64\""
        xml shouldContain "<settings pass=\"windowsPE\">"
        xml shouldContain "<UserData>"
        xml shouldContain "<AcceptEula>true</AcceptEula>"
        xml shouldContain "<ProductKey>"
        xml shouldContain "<Key />"
        xml shouldContain "<WillShowUI>OnError</WillShowUI>"
        xml shouldContain "BypassTPMCheck"
        xml shouldContain "BypassSecureBootCheck"
        xml shouldContain "BypassRAMCheck"
        xml shouldContain "BypassNRO"
        xml shouldContain "PreventDeviceEncryption /t REG_DWORD /d 1 /f"
        xml shouldContain "net accounts /maxpwage:unlimited"
        xml shouldContain "Microsoft-Windows-SecureStartup-FilterDriver"
        xml shouldContain "<PreventDeviceEncryption>true</PreventDeviceEncryption>"
        xml shouldContain "<ProtectYourPC>3</ProtectYourPC>"
        xml shouldContain "<Name>Alex&amp;Win</Name>"
        xml shouldContain "<InputLocale>fr-FR</InputLocale>"
        xml shouldContain "<SystemLocale>fr-FR</SystemLocale>"
        xml shouldContain "<UserLocale>fr-FR</UserLocale>"
        // Never override SetupUILanguage or UILanguage to avoid WinPE/OOBE crashes when host locale != ISO language
        xml shouldNotContain "<SetupUILanguage>"
        xml shouldNotContain "<UILanguage>"
        xml shouldNotContain "<Name>Alex&<Win></Name>"
        UnattendXmlBuilder.escapeXml("a&b<c>\"d'e") shouldBe "a&amp;b&lt;c&gt;&quot;d&apos;e"
    }

    @Test
    fun targetsOemPantherAndOmitsWindowsPePassWhenSystemRequirementsNotBypassed() {
        val oobeOnly =
            WindowsUserExperienceOptions(
                bypassSystemRequirements = false,
                bypassMicrosoftAccount = true,
                disableDataCollection = false,
                disableBitLocker = true,
            )

        UnattendXmlBuilder.shouldGenerate(oobeOnly) shouldBe true
        UnattendXmlBuilder.resolveTargetLocation(oobeOnly) shouldBe UnattendTargetLocation.OEM_PANTHER_UNATTEND
        val xml = UnattendXmlBuilder.buildXml(oobeOnly, WindowsArchitecture.X86)
        xml shouldContain "processorArchitecture=\"x86\""
        xml shouldNotContain "<settings pass=\"windowsPE\">"
        xml shouldNotContain "<ProductKey>"
        xml shouldNotContain "BypassTPMCheck"
        xml shouldContain "BypassNRO"
        xml shouldContain "<PreventDeviceEncryption>true</PreventDeviceEncryption>"
    }

    @Test
    fun skipsGenerationWhenAllOptionsDisabled() {
        val disabled =
            WindowsUserExperienceOptions(
                bypassSystemRequirements = false,
                bypassMicrosoftAccount = false,
                disableDataCollection = false,
                disableBitLocker = false,
                localAccountUsername = "   ",
                regionalLocaleTag = null,
            )
        UnattendXmlBuilder.shouldGenerate(disabled) shouldBe false
        UnattendXmlBuilder.shouldGenerate(disabled.copy(disableBitLocker = true)) shouldBe true
        UnattendXmlBuilder.sanitizeLocalUsername("///...") shouldBe null
        UnattendXmlBuilder.sanitizeLocaleTag("en_GB") shouldBe "en-GB"
    }
}
