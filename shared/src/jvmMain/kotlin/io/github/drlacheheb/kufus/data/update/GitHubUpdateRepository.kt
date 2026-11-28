package io.github.drlacheheb.kufus.data.update

import io.github.drlacheheb.kufus.AppBuildConfig
import io.github.drlacheheb.kufus.disk.model.HostOsKind
import io.github.drlacheheb.kufus.domain.repository.UpdateRepository
import io.github.drlacheheb.kufus.domain.update.AppRelease
import io.github.drlacheheb.kufus.domain.update.AppVersion
import io.github.drlacheheb.kufus.domain.update.ReleaseAsset
import io.github.drlacheheb.kufus.domain.update.UpdateCheckResult
import io.github.drlacheheb.kufus.domain.update.UpdateDownloadProgress
import io.github.drlacheheb.kufus.domain.update.UpdateInstallMode
import io.github.drlacheheb.kufus.domain.update.isTrustedGitHubDownloadUrl
import io.github.drlacheheb.kufus.domain.update.parseSha256Sums
import io.github.drlacheheb.kufus.domain.update.resolveInstallMode
import io.github.drlacheheb.kufus.domain.update.selectBestAsset
import io.github.drlacheheb.kufus.domain.update.selectBestRelease
import io.github.drlacheheb.kufus.domain.update.selectLatestStableRelease
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.awt.Desktop
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.time.Duration
import java.util.concurrent.CompletionException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val DEFAULT_RELEASES_API_URL = "https://api.github.com/repos/drlacheheb/Kufus/releases?per_page=50"
private const val HTTP_OK = 200
private const val CONNECT_TIMEOUT_SECONDS = 15L
private const val REQUEST_TIMEOUT_SECONDS = 20L
private const val DOWNLOAD_TIMEOUT_MINUTES = 10L
private const val DOWNLOAD_BUFFER_BYTES = 64 * 1024
private const val PROGRESS_EMIT_INTERVAL_MS = 100L
private val INNO_UNINSTALLER_REGEX = Regex("""^unins\d{3}\.exe$""", RegexOption.IGNORE_CASE)

class GitHubUpdateRepository(
    private val releasesApiUrl: String = DEFAULT_RELEASES_API_URL,
    private val downloadDirProvider: () -> File = ::defaultUpdateDownloadDir,
    private val installModeDetector: (HostOsKind) -> UpdateInstallMode? = ::detectCurrentInstallMode,
    private val httpClient: HttpClient = defaultHttpClient(),
) : UpdateRepository {
    override suspend fun checkForUpdates(
        currentVersion: String,
        hostOs: HostOsKind,
        includePreReleases: Boolean,
    ): Result<UpdateCheckResult> =
        withContext(Dispatchers.IO) {
            runCatching {
                val parsedCurrent =
                    AppVersion.parse(currentVersion)
                        ?: error("Unsupported local version format: '$currentVersion'")
                val response = sendGetString(releasesApiUrl, acceptHeader = "application/vnd.github+json")
                val releases = parseGitHubReleases(response)
                val bestRelease = selectBestRelease(parsedCurrent, releases, includePreReleases)
                if (bestRelease == null) {
                    val fallbackStable =
                        if (parsedCurrent.isPreRelease && !includePreReleases) {
                            selectLatestStableRelease(releases)?.takeIf { it.version < parsedCurrent }
                        } else {
                            null
                        }
                    UpdateCheckResult.UpToDate(
                        currentVersion = parsedCurrent,
                        latestStableRelease = fallbackStable,
                    )
                } else {
                    val mode = installModeDetector(hostOs)
                    val asset = selectBestAsset(bestRelease.assets, hostOs, mode)
                    UpdateCheckResult.UpdateAvailable(
                        currentVersion = parsedCurrent,
                        latestRelease = bestRelease,
                        recommendedAsset = asset,
                    )
                }
            }
        }

    override fun downloadAndVerifyUpdate(
        release: AppRelease,
        asset: ReleaseAsset,
    ): Flow<UpdateDownloadProgress> =
        flow {
            if (!isTrustedGitHubDownloadUrl(asset.downloadUrl)) {
                emit(UpdateDownloadProgress.Failed("Refused untrusted update URL: ${asset.downloadUrl}"))
                return@flow
            }

            val downloadDir = downloadDirProvider()
            downloadDir.mkdirs()
            val safeName = sanitizeAssetFileName(asset.name)
            val finalFile = File(downloadDir, safeName)
            var partFile: File? = null

            try {
                val tempPart = Files.createTempFile(downloadDir.toPath(), "$safeName.", ".part").toFile()
                partFile = tempPart
                val computedSha256 =
                    streamDownloadWithSha256(
                        url = asset.downloadUrl,
                        expectedSize = asset.sizeBytes,
                        destinationPart = tempPart,
                        onProgress = { downloaded, total ->
                            emit(UpdateDownloadProgress.Downloading(downloaded, total))
                        },
                    )

                emit(UpdateDownloadProgress.VerifyingChecksum)
                val verified = verifyAgainstChecksums(release, asset.name, computedSha256)
                Files.move(
                    tempPart.toPath(),
                    finalFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
                emit(UpdateDownloadProgress.ReadyToInstall(filePath = finalFile.absolutePath, sha256Verified = verified))
            } catch (e: CancellationException) {
                partFile?.let { Files.deleteIfExists(it.toPath()) }
                throw e
            } catch (e: Exception) {
                partFile?.let { Files.deleteIfExists(it.toPath()) }
                emit(UpdateDownloadProgress.Failed(e.message ?: "Failed to download update."))
            }
        }.flowOn(Dispatchers.IO)

    override suspend fun launchUpdateArtifact(
        filePath: String,
        hostOs: HostOsKind,
    ): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val file = File(filePath)
                require(file.isFile) { "Downloaded update file not found: $filePath" }
                when (hostOs) {
                    HostOsKind.WINDOWS -> startDetachedProcess(buildWindowsLaunchCommand(file))
                    HostOsKind.MACOS -> startDetachedProcess(listOf("open", file.absolutePath))
                    HostOsKind.LINUX -> launchLinuxArtifact(file)
                }
            }
        }

    override suspend fun openReleasePage(url: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                require(isTrustedGitHubDownloadUrl(url)) { "Refused untrusted release URL: $url" }
                val uri = URI(url)
                if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                    Desktop.getDesktop().browse(uri)
                } else {
                    val os = System.getProperty("os.name").orEmpty().lowercase()
                    when {
                        os.contains("win") -> startDetachedProcess(listOf("rundll32", "url.dll,FileProtocolHandler", url))
                        os.contains("mac") -> startDetachedProcess(listOf("open", url))
                        else -> startDetachedProcess(listOf("xdg-open", url))
                    }
                }
            }
        }

    private suspend fun streamDownloadWithSha256(
        url: String,
        expectedSize: Long,
        destinationPart: File,
        onProgress: suspend (Long, Long) -> Unit,
    ): String {
        val request =
            HttpRequest
                .newBuilder(URI.create(url))
                .header("User-Agent", "Kufus/${AppBuildConfig.VERSION}")
                .timeout(Duration.ofMinutes(DOWNLOAD_TIMEOUT_MINUTES))
                .GET()
                .build()
        val response = sendAsyncInputStream(request)
        if (response.statusCode() != HTTP_OK) {
            runCatching { response.body().close() }
            throw IOException("Download failed with HTTP ${response.statusCode()}.")
        }
        val contentLength = response.headers().firstValueAsLong("Content-Length").orElse(expectedSize)
        val digest = MessageDigest.getInstance("SHA-256")
        response.body().use { input ->
            streamInputWithCancelClose(
                input = input,
                destinationPart = destinationPart,
                digest = digest,
                contentLength = contentLength,
                onProgress = onProgress,
            )
        }
        return digest.digest().joinToString("") { byte -> "%02x".format(byte) }
    }

    private suspend fun streamInputWithCancelClose(
        input: InputStream,
        destinationPart: File,
        digest: MessageDigest,
        contentLength: Long,
        onProgress: suspend (Long, Long) -> Unit,
    ) {
        coroutineScope {
            val cancelWatcher =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        runCatching { input.close() }
                    }
                }
            try {
                destinationPart.outputStream().buffered().use { output ->
                    copyWithDigest(
                        input = input,
                        output = output,
                        digest = digest,
                        contentLength = contentLength,
                        onProgress = onProgress,
                    )
                }
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                throw e
            } finally {
                cancelWatcher.cancel()
            }
        }
    }

    private suspend fun copyWithDigest(
        input: InputStream,
        output: OutputStream,
        digest: MessageDigest,
        contentLength: Long,
        onProgress: suspend (Long, Long) -> Unit,
    ) {
        val buffer = ByteArray(DOWNLOAD_BUFFER_BYTES)
        var downloaded = 0L
        var lastEmitMs = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val read = input.read(buffer)
            if (read < 0) break
            output.write(buffer, 0, read)
            digest.update(buffer, 0, read)
            downloaded += read
            val now = System.currentTimeMillis()
            if (now - lastEmitMs >= PROGRESS_EMIT_INTERVAL_MS || (contentLength > 0 && downloaded >= contentLength)) {
                lastEmitMs = now
                onProgress(downloaded, contentLength)
            }
        }
    }

    private suspend fun verifyAgainstChecksums(
        release: AppRelease,
        assetName: String,
        actualSha256: String,
    ): Boolean {
        val checksumsUrl = release.checksumsUrl ?: return false
        require(isTrustedGitHubDownloadUrl(checksumsUrl)) { "Refused untrusted checksums URL: $checksumsUrl" }
        val body = sendGetString(checksumsUrl, acceptHeader = "text/plain")
        val checksumMap = parseSha256Sums(body)
        val expected =
            checksumMap[assetName]
                ?: throw IOException("SHA-256 checksum entry missing for $assetName in SHA256SUMS.txt.")
        if (!expected.equals(actualSha256, ignoreCase = true)) {
            throw IOException("SHA-256 verification failed for $assetName.")
        }
        return true
    }

    private suspend fun sendGetString(
        url: String,
        acceptHeader: String,
    ): String {
        val request =
            HttpRequest
                .newBuilder(URI.create(url))
                .header("User-Agent", "Kufus/${AppBuildConfig.VERSION}")
                .header("Accept", acceptHeader)
                .timeout(Duration.ofSeconds(REQUEST_TIMEOUT_SECONDS))
                .GET()
                .build()
        val response = sendAsyncString(request)
        if (response.statusCode() != HTTP_OK) {
            throw IOException("GitHub request failed with HTTP ${response.statusCode()}.")
        }
        return response.body()
    }

    private suspend fun sendAsyncString(request: HttpRequest): HttpResponse<String> =
        suspendCancellableCoroutine { continuation ->
            val future = httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString())
            continuation.invokeOnCancellation {
                future.cancel(true)
            }
            future.whenComplete { response, throwable ->
                if (!continuation.isActive) return@whenComplete
                if (throwable != null) {
                    val unwrapped = (throwable as? CompletionException)?.cause ?: throwable
                    continuation.resumeWithException(unwrapped)
                } else {
                    continuation.resume(response)
                }
            }
        }

    private suspend fun sendAsyncInputStream(request: HttpRequest): HttpResponse<InputStream> =
        suspendCancellableCoroutine { continuation ->
            val future = httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream())
            continuation.invokeOnCancellation {
                future.cancel(true)
            }
            future.whenComplete { response, throwable ->
                when {
                    !continuation.isActive -> {
                        runCatching { response?.body()?.close() }
                    }
                    throwable != null -> {
                        val unwrapped = (throwable as? CompletionException)?.cause ?: throwable
                        continuation.resumeWithException(unwrapped)
                    }
                    else -> continuation.resume(response)
                }
            }
        }
}

private fun defaultHttpClient(): HttpClient =
    HttpClient
        .newBuilder()
        .followRedirects(HttpClient.Redirect.NORMAL)
        .connectTimeout(Duration.ofSeconds(CONNECT_TIMEOUT_SECONDS))
        .build()

private fun defaultUpdateDownloadDir(): File {
    val home = System.getProperty("user.home").orEmpty()
    val downloads = if (home.isNotBlank()) File(home, "Downloads") else null
    if (downloads != null && downloads.isDirectory && downloads.canWrite()) {
        return downloads
    }
    return Path.of(System.getProperty("java.io.tmpdir", "/tmp"), "kufus-updates").toFile()
}

private fun sanitizeAssetFileName(name: String): String {
    val base = name.substringAfterLast('/').substringAfterLast('\\')
    val clean = base.replace(Regex("""[^A-Za-z0-9._-]"""), "_")
    require(clean.isNotBlank() && clean != "." && clean != "..") { "Invalid update asset filename: '$name'" }
    return clean
}

internal fun buildWindowsLaunchCommand(file: File): List<String> {
    val lower = file.name.lowercase()
    return when {
        lower.endsWith(".msi") -> listOf("msiexec", "/i", file.absolutePath)
        lower.endsWith(".exe") -> listOf(file.absolutePath)
        else -> listOf("explorer.exe", "/select,", file.absolutePath)
    }
}

internal fun buildLinuxLaunchCommand(file: File): List<String> {
    val lower = file.name.lowercase()
    val target =
        if (lower.endsWith(".appimage") || lower.endsWith(".tar.gz")) {
            file.parentFile?.absolutePath ?: file.absolutePath
        } else {
            file.absolutePath
        }
    return listOf("xdg-open", target)
}

private fun launchLinuxArtifact(file: File) {
    if (file.name.lowercase().endsWith(".appimage")) {
        runCatching {
            Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rwxr-xr-x"))
        }
    }
    startDetachedProcess(buildLinuxLaunchCommand(file))
}

private fun startDetachedProcess(command: List<String>) {
    ProcessBuilder(command)
        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
        .redirectError(ProcessBuilder.Redirect.DISCARD)
        .start()
}

internal fun hasInnoSetupUninstaller(appDir: File?): Boolean =
    appDir?.listFiles()?.any { file -> file.isFile && INNO_UNINSTALLER_REGEX.matches(file.name) } == true

internal fun detectCurrentInstallMode(hostOs: HostOsKind): UpdateInstallMode {
    val appPath = System.getProperty("jpackage.app-path").orEmpty()
    val appDir = appPath.takeIf { it.isNotBlank() }?.let { File(it).parentFile }
    val hasInnoUninstaller = hasInnoSetupUninstaller(appDir)
    val isAppImage = !System.getenv("APPIMAGE").isNullOrBlank()
    val isRpmDistro = File("/etc/redhat-release").isFile || File("/etc/fedora-release").isFile
    val isDebDistro = File("/etc/debian_version").isFile
    return resolveInstallMode(
        hostOs = hostOs,
        appPath = appPath,
        hasInnoUninstaller = hasInnoUninstaller,
        isAppImage = isAppImage,
        isRpmDistro = isRpmDistro,
        isDebDistro = isDebDistro,
    )
}
