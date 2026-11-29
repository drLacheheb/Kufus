import org.gradle.api.tasks.Exec
import org.gradle.api.tasks.JavaExec
import org.gradle.api.tasks.Sync
import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.zip.ZipInputStream

plugins {
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
}

data class TargetWorkerConfig(
    val hostModule: String,
    val kotlinNativeTarget: String,
    val linkDebugTask: String,
    val linkReleaseTask: String,
)

val osName = providers.systemProperty("os.name").get().lowercase()
val hostOs =
    when {
        osName.contains("win") -> "windows"
        osName.contains("mac") -> "macos"
        else -> "linux"
    }
val targetOs =
    providers
        .gradleProperty("kufus.targetOs")
        .orElse(hostOs)
        .get()
        .lowercase()

val targetWorker =
    when (targetOs) {
        "linux" ->
            TargetWorkerConfig(
                hostModule = ":host:linux",
                kotlinNativeTarget = "linuxX64",
                linkDebugTask = ":worker-cli:linkDebugExecutableLinuxX64",
                linkReleaseTask = ":worker-cli:linkReleaseExecutableLinuxX64",
            )
        "windows" ->
            TargetWorkerConfig(
                hostModule = ":host:windows",
                kotlinNativeTarget = "mingwX64",
                linkDebugTask = ":worker-cli:linkDebugExecutableMingwX64",
                linkReleaseTask = ":worker-cli:linkReleaseExecutableMingwX64",
            )
        "macos" ->
            TargetWorkerConfig(
                hostModule = ":host:macos",
                kotlinNativeTarget = "macosArm64",
                linkDebugTask = ":worker-cli:linkDebugExecutableMacosArm64",
                linkReleaseTask = ":worker-cli:linkReleaseExecutableMacosArm64",
            )
        else -> error("Unsupported kufus.targetOs='$targetOs'. Expected linux, windows, or macos.")
    }

kotlin {
    jvmToolchain(21)

    compilerOptions {
        allWarningsAsErrors.set(true)
    }
}

dependencies {
    implementation(project(":shared"))
    implementation(project(targetWorker.hostModule))

    implementation(compose.desktop.currentOs)
    implementation(libs.kotlinx.coroutinesSwing)

    implementation(libs.decompose.core)
    implementation(libs.decompose.compose)
    implementation(libs.koin.core)

    implementation(libs.compose.components.resources)
    implementation(libs.compose.uiToolingPreview)

    testImplementation(libs.kotlin.test)
}

val appVersion =
    libs.versions.app.version
        .get()
val releaseVersion =
    providers
        .gradleProperty("kufus.releaseVersion")
        .orElse(appVersion)
        .get()
val semver =
    providers
        .gradleProperty("kufus.packageVersion")
        .orElse(releaseVersion.substringBefore("-"))
        .get()
val linuxAppRelease = computeMonotonicLinuxRelease(releaseVersion)
val appResourcesDir = layout.buildDirectory.dir("appResources")

fun computeMonotonicLinuxRelease(version: String): String {
    val preRelease = version.substringAfter("-", "").lowercase()
    if (preRelease.isEmpty()) return "2"
    val trailingMatch = Regex("(\\d+)$").find(preRelease)
    val trailingNum = trailingMatch?.groupValues?.get(1)?.toIntOrNull() ?: 0
    return when {
        preRelease.startsWith("alpha") -> "1.0.$trailingNum"
        preRelease.startsWith("beta") -> "1.1.$trailingNum"
        preRelease.startsWith("rc") -> "1.2.$trailingNum"
        else -> "1.3.$trailingNum"
    }
}

object MsiWxsPatcher {
    fun extractMainWxsFromJmod(javaHomeDir: File): String {
        val jmodFile = File(javaHomeDir, "jmods/jdk.jpackage.jmod")
        require(jmodFile.isFile) { "Expected jpackage jmod at ${jmodFile.absolutePath}" }
        jmodFile.inputStream().buffered().use { raw ->
            // JMOD files begin with a 4-byte magic/version header ("JM\x01\x00") before the ZIP stream.
            val header = ByteArray(4)
            require(raw.read(header) == 4 && header[0] == 'J'.code.toByte() && header[1] == 'M'.code.toByte()) {
                "Unexpected JMOD header in ${jmodFile.absolutePath}"
            }
            ZipInputStream(raw).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (entry.name.endsWith("/resources/main.wxs")) {
                        return zis.readBytes().toString(Charsets.UTF_8)
                    }
                }
            }
        }
        error("Could not find main.wxs inside ${jmodFile.absolutePath}")
    }

    fun patchWxsForSameVersionUpgrades(wxsContent: String): String {
        // Enable AllowSameVersionUpgrades="yes" on MajorUpgrade tags that do not already set AllowDowngrades="yes"
        // or Disallow="yes" (WiX v3 forbids incompatible combinations such as CNDL1136).
        val majorUpgradeRegex = Regex("<MajorUpgrade\\b([^>]*?)(/?)>")
        var patched =
            majorUpgradeRegex.replace(wxsContent) { match ->
                val attrs = match.groupValues[1]
                val slash = match.groupValues[2]
                val hasIncompatibleAttr =
                    attrs.contains(Regex("""AllowDowngrades\s*=\s*"yes"""", RegexOption.IGNORE_CASE)) ||
                        attrs.contains(Regex("""Disallow\s*=\s*"yes"""", RegexOption.IGNORE_CASE))
                if (hasIncompatibleAttr) {
                    match.value
                } else if (attrs.contains(Regex("""AllowSameVersionUpgrades\s*=""", RegexOption.IGNORE_CASE))) {
                    val updated =
                        attrs.replace(
                            Regex("""AllowSameVersionUpgrades\s*=\s*"[^"]*"""", RegexOption.IGNORE_CASE),
                            """AllowSameVersionUpgrades="yes"""",
                        )
                    "<MajorUpgrade$updated$slash>"
                } else {
                    val trimmed = attrs.trimEnd()
                    """<MajorUpgrade$trimmed AllowSameVersionUpgrades="yes" $slash>"""
                }
            }

        // Fallback for OpenJDK jpackage templates that use <Upgrade><UpgradeVersion .../></Upgrade>:
        // - JP_UPGRADABLE_FOUND (Maximum="$(var.JpAppVersion)"): set IncludeMaximum="yes" so same-version builds upgrade in-place.
        // - JP_DOWNGRADABLE_FOUND (Minimum="$(var.JpAppVersion)"): set IncludeMinimum="no" so same-version does not trigger JpDisallowDowngrade.
        if (patched == wxsContent) {
            val upgradeVersionTagRegex = Regex("<UpgradeVersion\\b([^>]*?)(/?)>")
            val versionVarPattern = """"\$\(var\.Jp(?:App|Product)Version\)""""
            val maximumRegex = Regex("""Maximum\s*=\s*$versionVarPattern""", RegexOption.IGNORE_CASE)
            val minimumRegex = Regex("""Minimum\s*=\s*$versionVarPattern""", RegexOption.IGNORE_CASE)
            patched =
                upgradeVersionTagRegex.replace(wxsContent) { match ->
                    val attrs = match.groupValues[1]
                    val slash = match.groupValues[2]
                    val updatedAttrs =
                        when {
                            attrs.contains(maximumRegex) -> replaceOrAppendWxsAttr(attrs, "IncludeMaximum", "yes")
                            attrs.contains(minimumRegex) -> replaceOrAppendWxsAttr(attrs, "IncludeMinimum", "no")
                            else -> attrs
                        }
                    "<UpgradeVersion$updatedAttrs$slash>"
                }
        }

        require(patched != wxsContent) {
            "Unable to patch main.wxs for same-version MSI upgrades; inspect JDK jpackage main.wxs template."
        }
        return patched
    }

    private fun replaceOrAppendWxsAttr(
        attrs: String,
        attrName: String,
        attrValue: String,
    ): String {
        val existingRegex = Regex("""$attrName\s*=\s*"[^"]*"""", RegexOption.IGNORE_CASE)
        return if (attrs.contains(existingRegex)) {
            attrs.replace(existingRegex, """$attrName="$attrValue"""")
        } else {
            """${attrs.trimEnd()} $attrName="$attrValue" """
        }
    }
}
val workerBinRoot = rootProject.layout.projectDirectory.dir("worker-cli/build/bin")
val workerDebugDir = workerBinRoot.dir("${targetWorker.kotlinNativeTarget}/debugExecutable")
val workerReleaseDir = workerBinRoot.dir("${targetWorker.kotlinNativeTarget}/releaseExecutable")
val linuxPolkitPolicy = rootProject.layout.projectDirectory.file("packaging/linux/io.github.drlacheheb.kufus.policy")
val uefiNtfsAsset = rootProject.layout.projectDirectory.file("packaging/uefi/uefi-ntfs.img")
val biosBootmgrAsset = rootProject.layout.projectDirectory.file("packaging/bios/bios-bootmgr.img")

val prepareWorkerAppResources by tasks.registering(Sync::class) {
    dependsOn(targetWorker.linkReleaseTask)
    from(workerReleaseDir) {
        if (targetOs != "windows") {
            rename("kufus-worker\\.kexe", "kufus-worker")
            filePermissions {
                unix("rwxr-xr-x")
            }
        }
    }
    if (targetOs == "linux") {
        from(linuxPolkitPolicy)
    }
    from(uefiNtfsAsset)
    from(biosBootmgrAsset)
    into(appResourcesDir.map { it.dir(targetOs) })
}

tasks.withType<JavaExec>().configureEach {
    dependsOn(targetWorker.linkDebugTask)
    systemProperty("kufus.worker.dir", workerDebugDir.asFile.absolutePath)
    systemProperty("kufus.uefiNtfs.path", uefiNtfsAsset.asFile.absolutePath)
    systemProperty("kufus.biosBootmgr.path", biosBootmgrAsset.asFile.absolutePath)
}

tasks.matching { it.name == "prepareAppResources" || it.name == "prepareReleaseAppResources" }.configureEach {
    dependsOn(prepareWorkerAppResources)
}

compose.desktop {
    application {
        mainClass = "io.github.drlacheheb.kufus.MainKt"

        buildTypes.release.proguard {
            version.set("7.10.0")
            isEnabled.set(true)
            obfuscate.set(false)
            optimize.set(true)
            configurationFiles.from(project.file("proguard-rules.pro"))
        }

        nativeDistributions {
            targetFormats(TargetFormat.Dmg, TargetFormat.Msi, TargetFormat.Deb, TargetFormat.Rpm)
            packageName = "Kufus"
            packageVersion = semver
            description = "Kufus - Cross-Platform Bootable USB Creator & Formatter"
            copyright = "Copyright (c) 2026 Kufus"
            vendor = "io.github.drlacheheb"
            appResourcesRootDir.set(appResourcesDir)

            modules(
                "java.base",
                "java.desktop",
                "java.net.http",
                "java.prefs",
                "jdk.crypto.ec",
                "jdk.unsupported",
            )

            windows {
                menuGroup = "Kufus"
                shortcut = true
                perUserInstall = true
                upgradeUuid = "9D3E6B4A-4C1F-4F2B-9A82-3D7E6E51A104"
                iconFile.set(rootProject.layout.projectDirectory.file("packaging/windows/kufus.ico"))
            }
            macOS {
                bundleID = "io.github.drlacheheb.kufus"
                dockName = "Kufus"
                iconFile.set(rootProject.layout.projectDirectory.file("packaging/macos/kufus.icns"))
            }
            linux {
                packageName = "kufus"
                appRelease = linuxAppRelease
                menuGroup = "Utility;"
                appCategory = "Utility"
                shortcut = true
                iconFile.set(rootProject.layout.projectDirectory.file("packaging/linux/kufus.png"))
            }
        }
    }
}

tasks.withType<AbstractJPackageTask>().configureEach {
    if (targetFormat == TargetFormat.AppImage && targetOs != "windows") {
        val appOutDir = destinationDir
        doLast {
            val executablePermissions = PosixFilePermissions.fromString("rwxr-xr-x")
            appOutDir
                .get()
                .asFile
                .walkTopDown()
                .filter { file ->
                    file.isFile && file.name == "kufus-worker"
                }.forEach { file ->
                    Files.setPosixFilePermissions(file.toPath(), executablePermissions)
                }
        }
    }
}

afterEvaluate {
    val linuxJpackageResourceDir =
        rootProject.layout.projectDirectory
            .dir("packaging/linux/jpackage")
            .asFile
    val linuxIconFile =
        rootProject.layout.projectDirectory
            .file("packaging/linux/kufus.png")
            .asFile
    val composeTmpDir =
        project.layout.buildDirectory
            .dir("compose/tmp")
            .get()
            .asFile

    tasks.withType<AbstractJPackageTask>().configureEach {
        if (targetFormat == TargetFormat.Deb || targetFormat == TargetFormat.Rpm) {
            val distributableName =
                if (name.contains("Release")) {
                    "createReleaseDistributable"
                } else {
                    "createDistributable"
                }
            val distributableTask = tasks.named<AbstractJPackageTask>(distributableName)
            dependsOn(distributableTask)
            appImage.set(distributableTask.flatMap { task -> task.destinationDir.dir(task.packageName) })

            inputs.dir(linuxJpackageResourceDir)
            inputs.file(linuxIconFile)
            val taskName = name
            val formatExtension =
                if (targetFormat == TargetFormat.Rpm) {
                    "rpm"
                } else {
                    "deb"
                }

            doLast {
                val argsFile = composeTmpDir.resolve("$taskName.args.txt")
                if (!argsFile.isFile) {
                    return@doLast
                }

                val customResourceDir = composeTmpDir.resolve("$taskName-custom-resources")
                customResourceDir.deleteRecursively()
                customResourceDir.mkdirs()
                linuxJpackageResourceDir.listFiles()?.forEach { file ->
                    if (file.isFile) {
                        file.copyTo(customResourceDir.resolve(file.name), overwrite = true)
                    }
                }
                if (linuxIconFile.isFile) {
                    linuxIconFile.copyTo(customResourceDir.resolve("Kufus.png"), overwrite = true)
                }

                val originalLines = argsFile.readLines()
                val patchedLines = mutableListOf<String>()
                val resourceDirArg = customResourceDir.absolutePath.replace('\\', '/')
                var replacedResourceDir = false
                var idx = 0
                while (idx < originalLines.size) {
                    val line = originalLines[idx]
                    if (line == "--resource-dir" && idx + 1 < originalLines.size) {
                        patchedLines += line
                        patchedLines += "\"$resourceDirArg\""
                        replacedResourceDir = true
                        idx += 2
                    } else if (line.startsWith("--resource-dir=")) {
                        patchedLines += "--resource-dir=\"$resourceDirArg\""
                        replacedResourceDir = true
                        idx += 1
                    } else {
                        patchedLines += line
                        idx += 1
                    }
                }
                if (!replacedResourceDir) {
                    patchedLines += "--resource-dir"
                    patchedLines += "\"$resourceDirArg\""
                }
                val patchedArgsFile = composeTmpDir.resolve("$taskName.custom.args.txt")
                patchedArgsFile.writeText(patchedLines.joinToString("\n"))

                val destDirFile = destinationDir.get().asFile
                destDirFile.listFiles()?.filter { it.extension == formatExtension }?.forEach { file ->
                    file.delete()
                }

                val jpackageBin = File(javaHome.get(), "bin/jpackage")
                val process =
                    ProcessBuilder(
                        jpackageBin.absolutePath,
                        "@${patchedArgsFile.absolutePath}",
                    ).inheritIO().start()
                val exitCode = process.waitFor()
                if (exitCode != 0) {
                    error("Custom jpackage execution failed with exit code $exitCode for $taskName")
                }
            }
        } else if (targetFormat == TargetFormat.Msi) {
            val distributableName =
                if (name.contains("Release")) {
                    "createReleaseDistributable"
                } else {
                    "createDistributable"
                }
            val distributableTask = tasks.named<AbstractJPackageTask>(distributableName)
            dependsOn(distributableTask)
            appImage.set(distributableTask.flatMap { task -> task.destinationDir.dir(task.packageName) })

            val taskName = name
            doLast {
                val argsFile = composeTmpDir.resolve("$taskName.args.txt")
                if (!argsFile.isFile) {
                    return@doLast
                }

                val customResourceDir = composeTmpDir.resolve("$taskName-custom-resources")
                customResourceDir.deleteRecursively()
                customResourceDir.mkdirs()

                val originalLines = argsFile.readLines()
                val existingResourceDirPath =
                    originalLines.indices.firstNotNullOfOrNull { lineIdx ->
                        val line = originalLines[lineIdx]
                        when {
                            line == "--resource-dir" && lineIdx + 1 < originalLines.size ->
                                originalLines[lineIdx + 1].trim('"').replace("\\\\", "\\")
                            line.startsWith("--resource-dir=") ->
                                line.removePrefix("--resource-dir=").trim('"').replace("\\\\", "\\")
                            else -> null
                        }
                    }
                val existingResourceDir = existingResourceDirPath?.let(::File)
                if (existingResourceDir != null && existingResourceDir.isDirectory) {
                    existingResourceDir.copyRecursively(customResourceDir, overwrite = true)
                }

                val jdkHomeDir = File(javaHome.get())
                val rawMainWxs = MsiWxsPatcher.extractMainWxsFromJmod(jdkHomeDir)
                val patchedMainWxs = MsiWxsPatcher.patchWxsForSameVersionUpgrades(rawMainWxs)
                customResourceDir.resolve("main.wxs").writeText(patchedMainWxs, Charsets.UTF_8)

                val patchedLines = mutableListOf<String>()
                val resourceDirArg = customResourceDir.absolutePath.replace('\\', '/')
                var replacedResourceDir = false
                var idx = 0
                while (idx < originalLines.size) {
                    val line = originalLines[idx]
                    if (line == "--resource-dir" && idx + 1 < originalLines.size) {
                        patchedLines += line
                        patchedLines += "\"$resourceDirArg\""
                        replacedResourceDir = true
                        idx += 2
                    } else if (line.startsWith("--resource-dir=")) {
                        patchedLines += "--resource-dir=\"$resourceDirArg\""
                        replacedResourceDir = true
                        idx += 1
                    } else {
                        patchedLines += line
                        idx += 1
                    }
                }
                if (!replacedResourceDir) {
                    patchedLines += "--resource-dir"
                    patchedLines += "\"$resourceDirArg\""
                }
                val patchedArgsFile = composeTmpDir.resolve("$taskName.custom.args.txt")
                patchedArgsFile.writeText(patchedLines.joinToString("\n"))

                val destDirFile = destinationDir.get().asFile
                destDirFile.listFiles()?.filter { it.extension.equals("msi", ignoreCase = true) }?.forEach { file ->
                    file.delete()
                }

                val jpackageExe =
                    File(jdkHomeDir, "bin/jpackage.exe").takeIf { it.isFile }
                        ?: File(jdkHomeDir, "bin/jpackage")
                val process =
                    ProcessBuilder(
                        jpackageExe.absolutePath,
                        "@${patchedArgsFile.absolutePath}",
                    ).redirectErrorStream(true).start()
                val toolOutput = process.inputStream.bufferedReader().readText()
                val exitCode = process.waitFor()
                if (exitCode != 0) {
                    error("Custom jpackage MSI execution failed with exit code $exitCode for $taskName:\n$toolOutput")
                }
            }
        }
    }
}

tasks.register<Exec>("packageInnoSetup") {
    dependsOn(tasks.named("createReleaseDistributable"))
    group = "compose desktop"
    description = "Compiles Modern Dark Windows Setup Wizard using Inno Setup 6"

    val isccCandidates =
        listOfNotNull(
            System.getenv("LOCALAPPDATA")?.let { "$it\\Programs\\Inno Setup 6\\ISCC.exe" },
            "C:\\Program Files (x86)\\Inno Setup 6\\ISCC.exe",
            "C:\\Program Files\\Inno Setup 6\\ISCC.exe",
        )
    val isccPath = isccCandidates.firstOrNull { File(it).exists() } ?: "ISCC.exe"
    val setupScript =
        rootProject.layout.projectDirectory
            .file("packaging/windows/setup.iss")
            .asFile
            .absolutePath

    commandLine(isccPath, "/DMyAppVersion=$releaseVersion", setupScript)
}

tasks.matching { it.name.startsWith("hotRun") }.configureEach {
    dependsOn(tasks.named("classes"))
    notCompatibleWithConfigurationCache("Compose Hot Reload runs an interactive agent with dynamic classpath mutation")
}
