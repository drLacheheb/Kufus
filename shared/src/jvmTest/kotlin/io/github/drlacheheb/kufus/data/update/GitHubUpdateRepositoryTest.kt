package io.github.drlacheheb.kufus.data.update

import io.github.drlacheheb.kufus.domain.update.AppRelease
import io.github.drlacheheb.kufus.domain.update.AppVersion
import io.github.drlacheheb.kufus.domain.update.ReleaseAsset
import io.github.drlacheheb.kufus.domain.update.UpdateDownloadProgress
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.Authenticator
import java.net.CookieHandler
import java.net.ProxySelector
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpHeaders
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.security.MessageDigest
import java.time.Duration
import java.util.Optional
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSession
import kotlin.test.Test

class GitHubUpdateRepositoryTest {
    @Test
    fun buildsPlatformLaunchCommandsSafelyWithSpacesInPaths() {
        val msi = File("/tmp/John Doe/Kufus-1.0.0-windows-x64.msi")
        val exe = File("/tmp/John Doe/Kufus-1.0.0-windows-x64-setup.exe")
        val zip = File("/tmp/John Doe/Kufus-1.0.0-windows-x64-portable.zip")
        val appImage = File("/tmp/John Doe/Kufus-1.0.0-linux-x86_64.AppImage")
        val tarball = File("/tmp/John Doe/Kufus-1.0.0-linux-x86_64-portable.tar.gz")
        val rpm = File("/tmp/John Doe/Kufus-1.0.0-linux-x86_64.rpm")

        buildWindowsLaunchCommand(msi) shouldBe listOf("msiexec", "/i", msi.absolutePath)
        buildWindowsLaunchCommand(exe) shouldBe listOf(exe.absolutePath)
        buildWindowsLaunchCommand(zip) shouldBe listOf("explorer.exe", "/select,", zip.absolutePath)

        buildLinuxLaunchCommand(appImage) shouldBe listOf("xdg-open", appImage.parentFile.absolutePath)
        buildLinuxLaunchCommand(tarball) shouldBe listOf("xdg-open", tarball.parentFile.absolutePath)
        buildLinuxLaunchCommand(rpm) shouldBe listOf("xdg-open", rpm.absolutePath)
    }

    @Test
    fun detectsInnoSetupUninstallerIncludingIncrementedNumbers() {
        val tempDir = Files.createTempDirectory("kufus-inno-test").toFile()
        try {
            hasInnoSetupUninstaller(tempDir).shouldBeFalse()
            File(tempDir, "UNINS001.EXE").writeText("")
            hasInnoSetupUninstaller(tempDir).shouldBeTrue()
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun verifiesSha256AndRejectsMissingOrMismatchedEntries() {
        runBlocking {
            val payload = "kufus-installer-payload".toByteArray()
            val validDigest = sha256Hex(payload)
            val assetName = "Kufus-1.0.0-windows-x64.msi"
            val assetUrl = "https://github.com/drlacheheb/Kufus/releases/download/v1.0.0/$assetName"
            val sumsUrl = "https://github.com/drlacheheb/Kufus/releases/download/v1.0.0/SHA256SUMS.txt"
            val asset = ReleaseAsset(assetName, assetUrl, payload.size.toLong())
            val release =
                AppRelease(
                    tagName = "v1.0.0",
                    version = requireNotNull(AppVersion.parse("1.0.0")),
                    title = "Kufus v1.0.0",
                    notes = "",
                    htmlUrl = "https://github.com/drlacheheb/Kufus/releases/tag/v1.0.0",
                    isPreRelease = false,
                    assets = listOf(asset),
                    checksumsUrl = sumsUrl,
                )

            val downloadDir = Files.createTempDirectory("kufus-dl-test").toFile()
            try {
                // 1. Valid SHA-256 passes and leaves no .part files behind
                val okRepo =
                    GitHubUpdateRepository(
                        downloadDirProvider = { downloadDir },
                        httpClient =
                            FakeHttpClient(
                                stringResponses = mapOf(sumsUrl to "$validDigest  $assetName\n"),
                                streamResponses = mapOf(assetUrl to { ByteArrayInputStream(payload) }),
                            ),
                    )
                val okEvents = okRepo.downloadAndVerifyUpdate(release, asset).toList()
                val ready = okEvents.last().shouldBeInstanceOf<UpdateDownloadProgress.ReadyToInstall>()
                ready.sha256Verified.shouldBeTrue()
                File(ready.filePath).readBytes() shouldBe payload
                assertNoPartFiles(downloadDir)

                // 2. Published SHA256SUMS.txt missing the asset entry fails strictly
                val missingEntryRepo =
                    GitHubUpdateRepository(
                        downloadDirProvider = { downloadDir },
                        httpClient =
                            FakeHttpClient(
                                stringResponses = mapOf(sumsUrl to "$validDigest  other-file.msi\n"),
                                streamResponses = mapOf(assetUrl to { ByteArrayInputStream(payload) }),
                            ),
                    )
                val missingEvents = missingEntryRepo.downloadAndVerifyUpdate(release, asset).toList()
                val missingFailure = missingEvents.last().shouldBeInstanceOf<UpdateDownloadProgress.Failed>()
                missingFailure.message shouldContain "missing"
                assertNoPartFiles(downloadDir)

                // 3. Mismatched SHA-256 fails and deletes temporary .part file
                val badDigest = "0".repeat(64)
                val mismatchRepo =
                    GitHubUpdateRepository(
                        downloadDirProvider = { downloadDir },
                        httpClient =
                            FakeHttpClient(
                                stringResponses = mapOf(sumsUrl to "$badDigest  $assetName\n"),
                                streamResponses = mapOf(assetUrl to { ByteArrayInputStream(payload) }),
                            ),
                    )
                val mismatchEvents = mismatchRepo.downloadAndVerifyUpdate(release, asset).toList()
                val mismatchFailure = mismatchEvents.last().shouldBeInstanceOf<UpdateDownloadProgress.Failed>()
                mismatchFailure.message shouldContain "SHA-256 verification failed"
                assertNoPartFiles(downloadDir)
            } finally {
                downloadDir.deleteRecursively()
            }
        }
    }

    @Test
    fun cancellingBlockedDownloadUnblocksImmediatelyAndDeletesPartFile() {
        runBlocking {
            val assetName = "Kufus-1.0.0-windows-x64.msi"
            val assetUrl = "https://github.com/drlacheheb/Kufus/releases/download/v1.0.0/$assetName"
            val asset = ReleaseAsset(assetName, assetUrl, 10_000L)
            val release =
                AppRelease(
                    tagName = "v1.0.0",
                    version = requireNotNull(AppVersion.parse("1.0.0")),
                    title = "Kufus v1.0.0",
                    notes = "",
                    htmlUrl = "https://github.com/drlacheheb/Kufus/releases/tag/v1.0.0",
                    isPreRelease = false,
                    assets = listOf(asset),
                    checksumsUrl = null,
                )

            val readStarted = CountDownLatch(1)
            val streamClosed = CountDownLatch(1)
            val blockingStream =
                object : InputStream() {
                    @Volatile
                    private var closed = false

                    override fun read(): Int = throw UnsupportedOperationException()

                    override fun read(
                        b: ByteArray,
                        off: Int,
                        len: Int,
                    ): Int {
                        readStarted.countDown()
                        streamClosed.await(5, TimeUnit.SECONDS)
                        if (closed) throw IOException("Stream closed")
                        return -1
                    }

                    override fun close() {
                        closed = true
                        streamClosed.countDown()
                    }
                }

            val downloadDir = Files.createTempDirectory("kufus-cancel-test").toFile()
            try {
                val repo =
                    GitHubUpdateRepository(
                        downloadDirProvider = { downloadDir },
                        httpClient =
                            FakeHttpClient(
                                stringResponses = emptyMap(),
                                streamResponses = mapOf(assetUrl to { blockingStream }),
                            ),
                    )

                withTimeout(5_000L) {
                    val job =
                        launch(Dispatchers.Default) {
                            repo.downloadAndVerifyUpdate(release, asset).collect {}
                        }
                    readStarted.await(3, TimeUnit.SECONDS).shouldBeTrue()
                    job.cancel()
                    job.join()
                }
                assertNoPartFiles(downloadDir)
            } finally {
                downloadDir.deleteRecursively()
            }
        }
    }

    private fun assertNoPartFiles(dir: File) {
        val files = dir.listFiles().orEmpty()
        files.none { it.name.endsWith(".part") }.shouldBeTrue()
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { byte -> "%02x".format(byte) }

    private class FakeHttpClient(
        private val stringResponses: Map<String, String>,
        private val streamResponses: Map<String, () -> InputStream>,
    ) : HttpClient() {
        override fun cookieHandler(): Optional<CookieHandler> = Optional.empty()

        override fun connectTimeout(): Optional<Duration> = Optional.empty()

        override fun followRedirects(): Redirect = Redirect.NORMAL

        override fun proxy(): Optional<ProxySelector> = Optional.empty()

        override fun sslContext(): SSLContext = SSLContext.getDefault()

        override fun sslParameters(): SSLParameters = SSLParameters()

        override fun authenticator(): Optional<Authenticator> = Optional.empty()

        override fun version(): Version = Version.HTTP_1_1

        override fun executor(): Optional<Executor> = Optional.empty()

        override fun <T> send(
            request: HttpRequest,
            responseBodyHandler: HttpResponse.BodyHandler<T>,
        ): HttpResponse<T> = sendAsync(request, responseBodyHandler).join()

        @Suppress("UNCHECKED_CAST")
        override fun <T> sendAsync(
            request: HttpRequest,
            responseBodyHandler: HttpResponse.BodyHandler<T>,
        ): CompletableFuture<HttpResponse<T>> {
            val url = request.uri().toString()
            val streamFactory = streamResponses[url]
            if (streamFactory != null) {
                return CompletableFuture.completedFuture(FakeHttpResponse(request, 200, streamFactory() as T))
            }
            val text = stringResponses[url]
            if (text != null) {
                return CompletableFuture.completedFuture(FakeHttpResponse(request, 200, text as T))
            }
            return CompletableFuture.completedFuture(FakeHttpResponse(request, 404, "" as T))
        }

        override fun <T> sendAsync(
            request: HttpRequest,
            responseBodyHandler: HttpResponse.BodyHandler<T>,
            pushPromiseHandler: HttpResponse.PushPromiseHandler<T>?,
        ): CompletableFuture<HttpResponse<T>> = sendAsync(request, responseBodyHandler)
    }

    private class FakeHttpResponse<T>(
        private val req: HttpRequest,
        private val status: Int,
        private val payload: T,
    ) : HttpResponse<T> {
        override fun statusCode(): Int = status

        override fun request(): HttpRequest = req

        override fun previousResponse(): Optional<HttpResponse<T>> = Optional.empty()

        override fun headers(): HttpHeaders = HttpHeaders.of(emptyMap()) { _, _ -> true }

        override fun body(): T = payload

        override fun sslSession(): Optional<SSLSession> = Optional.empty()

        override fun uri(): URI = req.uri()

        override fun version(): HttpClient.Version = HttpClient.Version.HTTP_1_1
    }
}
