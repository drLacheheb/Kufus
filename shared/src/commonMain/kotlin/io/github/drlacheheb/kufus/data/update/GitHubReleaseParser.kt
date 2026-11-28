package io.github.drlacheheb.kufus.data.update

import io.github.drlacheheb.kufus.domain.update.AppRelease
import io.github.drlacheheb.kufus.domain.update.AppVersion
import io.github.drlacheheb.kufus.domain.update.ReleaseAsset
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class GitHubReleaseDto(
    @SerialName("tag_name") val tagName: String = "",
    val name: String? = null,
    val body: String? = null,
    @SerialName("html_url") val htmlUrl: String = "",
    val draft: Boolean = false,
    val prerelease: Boolean = false,
    val assets: List<GitHubAssetDto> = emptyList(),
)

@Serializable
data class GitHubAssetDto(
    val name: String = "",
    @SerialName("browser_download_url") val browserDownloadUrl: String = "",
    val size: Long = 0L,
)

private val releaseJson =
    Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

fun parseGitHubReleases(jsonBody: String): List<AppRelease> {
    val dtos = releaseJson.decodeFromString<List<GitHubReleaseDto>>(jsonBody)
    return dtos.mapNotNull(::toDomainRelease)
}

private fun toDomainRelease(dto: GitHubReleaseDto): AppRelease? {
    if (dto.draft) return null
    val parsedVersion = AppVersion.parse(dto.tagName) ?: return null
    val mappedAssets =
        dto.assets.mapNotNull { asset ->
            if (asset.name.isBlank() || asset.browserDownloadUrl.isBlank()) {
                null
            } else {
                ReleaseAsset(
                    name = asset.name,
                    downloadUrl = asset.browserDownloadUrl,
                    sizeBytes = asset.size.coerceAtLeast(0L),
                )
            }
        }
    val checksumsUrl =
        mappedAssets
            .firstOrNull { it.name.equals("SHA256SUMS.txt", ignoreCase = true) }
            ?.downloadUrl

    return AppRelease(
        tagName = dto.tagName,
        version = parsedVersion,
        title = dto.name?.takeIf { it.isNotBlank() } ?: dto.tagName,
        notes = dto.body.orEmpty(),
        htmlUrl = dto.htmlUrl,
        isPreRelease = dto.prerelease || parsedVersion.isPreRelease,
        assets = mappedAssets,
        checksumsUrl = checksumsUrl,
    )
}
