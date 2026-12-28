package com.pocketmoe.app.core.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateParserTest {
    private val hash = "0d68002eaf841245dfd745ea08a56a6e69d6e59000724c61248823d613154c26"
    private val otherHash = "a".repeat(64)
    private val apkUrl = "https://github.com/hojhz/PocketAI/releases/download/v0.1.7/PocketAI-0.1.7.apk"
    private val sumsUrl = "https://github.com/hojhz/PocketAI/releases/download/v0.1.7/SHA256SUMS.txt"

    private fun releaseJson(
        tag: String = "v0.1.7",
        draft: Boolean = false,
        prerelease: Boolean = false,
        assets: String = """[{"name":"PocketAI-0.1.7.apk","browser_download_url":"$apkUrl","size":36000000,"digest":"sha256:$hash"}]""",
        notes: String = "更新说明\\n第二行",
    ): String = """
        {
          "tag_name": "$tag",
          "name": "PocketAI 0.1.7",
          "body": "$notes",
          "html_url": "https://github.com/hojhz/PocketAI/releases/tag/$tag",
          "published_at": "2026-12-28T00:00:00Z",
          "draft": $draft,
          "prerelease": $prerelease,
          "assets": $assets
        }
    """.trimIndent()

    @Test
    fun normalizesAndComparesVersions() {
        assertEquals("0.1.7", AppUpdateParser.normalizeVersion("v0.1.7"))
        assertEquals("0.1.7", AppUpdateParser.normalizeVersion("0.1.7-beta.1"))
        assertEquals("1.2.3.4", AppUpdateParser.normalizeVersion("1.2.3.4"))
        assertNull(AppUpdateParser.normalizeVersion("latest"))
        assertNull(AppUpdateParser.normalizeVersion("v0.1.x"))
        assertNull(AppUpdateParser.normalizeVersion(""))

        assertTrue(AppUpdateParser.isNewerVersion("0.1.6", "0.1.7"))
        assertTrue(AppUpdateParser.isNewerVersion("0.1.6", "v0.1.7"))
        assertTrue(AppUpdateParser.isNewerVersion("0.1.9", "0.1.10"))
        assertTrue(AppUpdateParser.isNewerVersion("0.9.9", "1.0"))
        assertFalse(AppUpdateParser.isNewerVersion("0.1.6", "0.1.6"))
        assertFalse(AppUpdateParser.isNewerVersion("0.1.7", "0.1.6"))
        assertFalse(AppUpdateParser.isNewerVersion("0.1.6", "not-a-version"))
    }

    @Test
    fun parsesSha256DigestFormats() {
        assertEquals(hash, AppUpdateParser.parseDigest("sha256:$hash"))
        assertEquals(hash, AppUpdateParser.parseDigest("SHA256:$hash"))
        assertEquals(hash, AppUpdateParser.parseDigest(hash.uppercase()))
        assertNull(AppUpdateParser.parseDigest("md5:abc"))
        assertNull(AppUpdateParser.parseDigest("sha256:1234"))
        assertNull(AppUpdateParser.parseDigest(null))
    }

    @Test
    fun parsesChecksumFileByFilename() {
        val text = "$otherHash  PocketAI-0.1.7.apk\n$hash  *PocketAI-0.1.8.apk\n"
        assertEquals(otherHash, AppUpdateParser.parseChecksum(text, "PocketAI-0.1.7.apk"))
        assertEquals(hash, AppUpdateParser.parseChecksum(text, "dir/PocketAI-0.1.8.apk"))
        assertNull(AppUpdateParser.parseChecksum(text, "other.apk"))
        assertEquals(hash, AppUpdateParser.parseChecksum("$hash\n", "anything.apk"))
        assertNull(AppUpdateParser.parseChecksum("not a checksum file", "PocketAI-0.1.7.apk"))
    }

    @Test
    fun onlyTrustsGithubHttpsUrls() {
        assertTrue(AppUpdateParser.isTrustedUrl(apkUrl))
        assertTrue(AppUpdateParser.isTrustedUrl("https://api.github.com/x"))
        assertTrue(AppUpdateParser.isTrustedUrl("https://objects.githubusercontent.com/x"))
        assertFalse(AppUpdateParser.isTrustedUrl("http://github.com/hojhz/PocketAI/releases/download/v0.1.7/PocketAI-0.1.7.apk"))
        assertFalse(AppUpdateParser.isTrustedUrl("https://evil.example/PocketAI.apk"))
        assertFalse(AppUpdateParser.isTrustedUrl("https://user@github.com/PocketAI.apk"))
        assertFalse(AppUpdateParser.isTrustedUrl("file:///sdcard/PocketAI.apk"))
        assertFalse(AppUpdateParser.isTrustedUrl(null))
    }

    @Test
    fun parsesReleaseAndResolvesUpdateFromAssetDigest() {
        val release = AppUpdateParser.parseRelease(releaseJson())
        assertNotNull(release)
        requireNotNull(release)
        assertEquals("v0.1.7", release.tagName)
        assertEquals("0.1.7", release.version)
        assertEquals("PocketAI 0.1.7", release.name)
        assertEquals("更新说明\n第二行", release.notes)
        assertEquals("https://github.com/hojhz/PocketAI/releases/tag/v0.1.7", release.htmlUrl)
        assertEquals(1, release.assets.size)
        assertEquals(hash, release.assets.single().sha256)

        val update = AppUpdateParser.resolveUpdate(release, "0.1.6")
        assertNotNull(update)
        requireNotNull(update)
        assertEquals("0.1.7", update.version)
        assertEquals("PocketAI-0.1.7.apk", update.apkName)
        assertEquals(apkUrl, update.apkUrl)
        assertEquals(36_000_000L, update.apkSize)
        assertEquals(hash, update.sha256)
        assertEquals("更新说明\n第二行", update.notes)
        assertNull(AppUpdateParser.resolveUpdate(release, "0.1.7"))
        assertNull(AppUpdateParser.resolveUpdate(release, "0.2.0"))
    }

    @Test
    fun resolvesUpdateWithChecksumFileWhenDigestMissing() {
        val assets = """[
          {"name":"PocketAI-0.1.7.apk","browser_download_url":"$apkUrl","size":36000000},
          {"name":"SHA256SUMS.txt","browser_download_url":"$sumsUrl","size":85}
        ]"""
        val release = AppUpdateParser.parseRelease(releaseJson(assets = assets))!!
        assertNull(release.assets.first().sha256)
        val update = AppUpdateParser.resolveUpdate(release, "0.1.6", "$hash  PocketAI-0.1.7.apk\n")
        assertNotNull(update)
        assertEquals(hash, update!!.sha256)
    }

    @Test
    fun rejectsUpdateWithoutValidChecksum() {
        val assets = """[{"name":"PocketAI-0.1.7.apk","browser_download_url":"$apkUrl","size":36000000}]"""
        val release = AppUpdateParser.parseRelease(releaseJson(assets = assets))!!
        assertNull(AppUpdateParser.resolveUpdate(release, "0.1.6"))
        assertNull(AppUpdateParser.resolveUpdate(release, "0.1.6", "$hash  SomethingElse.apk\n"))
    }

    @Test
    fun ignoresDraftPrereleaseAndNonNewerTags() {
        assertNull(AppUpdateParser.resolveUpdate(AppUpdateParser.parseRelease(releaseJson(draft = true))!!, "0.1.6"))
        assertNull(AppUpdateParser.resolveUpdate(AppUpdateParser.parseRelease(releaseJson(prerelease = true))!!, "0.1.6"))
        assertNull(AppUpdateParser.resolveUpdate(AppUpdateParser.parseRelease(releaseJson(tag = "v0.1.6"))!!, "0.1.6"))
    }

    @Test
    fun prefersExactVersionApkAndFallsBackToFirstApk() {
        val assets = """[
          {"name":"PocketAI-0.1.7-cpu.apk","browser_download_url":"https://github.com/hojhz/PocketAI/releases/download/v0.1.7/PocketAI-0.1.7-cpu.apk","size":100,"digest":"sha256:$otherHash"},
          {"name":"PocketAI-0.1.7.apk","browser_download_url":"$apkUrl","size":200,"digest":"sha256:$hash"},
          {"name":"SHA256SUMS.txt","browser_download_url":"$sumsUrl","size":85}
        ]"""
        val release = AppUpdateParser.parseRelease(releaseJson(assets = assets))!!
        val apk = AppUpdateParser.pickApkAsset(release, "0.1.7")
        assertEquals("PocketAI-0.1.7.apk", apk?.name)

        val onlyCpu = """[{"name":"PocketAI-0.1.7-cpu.apk","browser_download_url":"https://github.com/hojhz/PocketAI/releases/download/v0.1.7/PocketAI-0.1.7-cpu.apk","size":100,"digest":"sha256:$otherHash"}]"""
        val release2 = AppUpdateParser.parseRelease(releaseJson(assets = onlyCpu))!!
        assertEquals("PocketAI-0.1.7-cpu.apk", AppUpdateParser.pickApkAsset(release2, "0.1.7")?.name)
    }

    @Test
    fun rejectsUntrustedOrOversizedApkAssets() {
        val httpAssets = """[{"name":"PocketAI-0.1.7.apk","browser_download_url":"http://github.com/hojhz/PocketAI/releases/download/v0.1.7/PocketAI-0.1.7.apk","size":36000000,"digest":"sha256:$hash"}]"""
        val httpRelease = AppUpdateParser.parseRelease(releaseJson(assets = httpAssets))!!
        assertNull(AppUpdateParser.resolveUpdate(httpRelease, "0.1.6"))

        val evilAssets = """[{"name":"PocketAI-0.1.7.apk","browser_download_url":"https://evil.example/PocketAI-0.1.7.apk","size":36000000,"digest":"sha256:$hash"}]"""
        val evilRelease = AppUpdateParser.parseRelease(releaseJson(assets = evilAssets))!!
        assertNull(AppUpdateParser.resolveUpdate(evilRelease, "0.1.6"))

        val huge = AppUpdateParser.MAX_APK_BYTES + 1
        val hugeAssets = """[{"name":"PocketAI-0.1.7.apk","browser_download_url":"$apkUrl","size":$huge,"digest":"sha256:$hash"}]"""
        val hugeRelease = AppUpdateParser.parseRelease(releaseJson(assets = hugeAssets))!!
        assertNull(AppUpdateParser.resolveUpdate(hugeRelease, "0.1.6"))
    }

    @Test
    fun malformedReleaseJsonReturnsNull() {
        assertNull(AppUpdateParser.parseRelease("not json"))
        assertNull(AppUpdateParser.parseRelease("[]"))
        assertNull(AppUpdateParser.parseRelease("""{"assets":[]}"""))
        val noAssets = AppUpdateParser.parseRelease(releaseJson(assets = "[]"))!!
        assertTrue(noAssets.assets.isEmpty())
        assertNull(AppUpdateParser.resolveUpdate(noAssets, "0.1.6"))
    }
}
