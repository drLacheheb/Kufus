package io.github.drlacheheb.kufus.data.update

import io.kotest.matchers.shouldBe
import kotlin.test.Test

class GitHubReleaseParserTest {
    @Test
    fun parsesGitHubReleasesFilteringDraftsAndCapturingChecksumsUrl() {
        val json =
            """
            [
              {
                "tag_name": "v1.0.0-alpha.6",
                "name": "Draft Release",
                "body": "WIP",
                "html_url": "https://github.com/drlacheheb/Kufus/releases/tag/v1.0.0-alpha.6",
                "draft": true,
                "prerelease": true,
                "assets": []
              },
              {
                "tag_name": "v1.0.0-alpha.5",
                "name": "Kufus v1.0.0-alpha.5",
                "body": "## Fixes\n- Seamless MSI upgrade",
                "html_url": "https://github.com/drlacheheb/Kufus/releases/tag/v1.0.0-alpha.5",
                "draft": false,
                "prerelease": true,
                "assets": [
                  {
                    "name": "Kufus-1.0.0-alpha.5-windows-x64.msi",
                    "browser_download_url": "https://github.com/drlacheheb/Kufus/releases/download/v1.0.0-alpha.5/Kufus-1.0.0-alpha.5-windows-x64.msi",
                    "size": 42000000
                  },
                  {
                    "name": "SHA256SUMS.txt",
                    "browser_download_url": "https://github.com/drlacheheb/Kufus/releases/download/v1.0.0-alpha.5/SHA256SUMS.txt",
                    "size": 768
                  }
                ]
              },
              {
                "tag_name": "not-a-semver-tag",
                "draft": false,
                "prerelease": false,
                "assets": []
              }
            ]
            """.trimIndent()

        val releases = parseGitHubReleases(json)

        releases.size shouldBe 1
        val release = releases.first()
        release.tagName shouldBe "v1.0.0-alpha.5"
        release.version.normalized shouldBe "1.0.0-alpha.5"
        release.isPreRelease shouldBe true
        release.checksumsUrl shouldBe
            "https://github.com/drlacheheb/Kufus/releases/download/v1.0.0-alpha.5/SHA256SUMS.txt"
        release.assets.size shouldBe 2
    }
}
