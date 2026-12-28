package com.pocketmoe.app.core.update

import com.pocketmoe.app.core.util.MiniJson
import java.net.URI
import java.util.Locale

/** GitHub Release 里的一个发布资产。 */
data class UpdateAsset(
    val name: String,
    val url: String,
    val size: Long = 0L,
    val sha256: String? = null,
)

/** 解析后的 GitHub Release 元数据（纯数据，便于单测）。 */
data class ReleaseInfo(
    val tagName: String,
    val version: String?,
    val name: String,
    val notes: String,
    val htmlUrl: String,
    val publishedAt: String,
    val prerelease: Boolean,
    val draft: Boolean,
    val assets: List<UpdateAsset>,
)

/** 可安装的更新信息：已选中 APK、已得到 SHA-256 校验值。 */
data class UpdateInfo(
    val version: String,
    val tagName: String,
    val notes: String,
    val releaseUrl: String,
    val apkName: String,
    val apkUrl: String,
    val apkSize: Long,
    val sha256: String,
)

/** 更新检查/下载/校验失败的异常，消息可直接展示。 */
class UpdateException(message: String) : Exception(message)

/**
 * 应用自更新解析工具（纯 Kotlin，不依赖 Android）：
 * - 从 GitHub `releases/latest` JSON 解析版本号、发布说明与资产；
 * - 仅接受比当前版本更新的正式 release（忽略 draft/prerelease）；
 * - 只接受 HTTPS 且托管在 GitHub 域名的 APK 资产；
 * - 必须能取得 APK 的 SHA-256（优先 GitHub 资产的 `digest`，否则用 `SHA256SUMS.txt`）。
 */
object AppUpdateParser {
    const val MAX_APK_BYTES: Long = 200L * 1024L * 1024L

    private val HEX64 = Regex("^[0-9a-fA-F]{64}$")
    private val TRUSTED_HOSTS = setOf(
        "github.com",
        "api.github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
    )

    /** 把 `v0.1.7` / `0.1.7` / `v0.1.7-beta.1` 归一化为数字核心版本 `0.1.7`；非法返回 null。 */
    fun normalizeVersion(raw: String?): String? {
        val cleaned = raw?.trim().orEmpty().removePrefix("v").removePrefix("V")
        if (cleaned.isEmpty()) return null
        val core = cleaned.substringBefore('-').substringBefore('+').trim()
        if (core.isEmpty()) return null
        val parts = core.split('.')
        if (parts.size > 4) return null
        if (parts.any { part -> part.isEmpty() || part.length > 6 || !part.all { it in '0'..'9' } }) return null
        return core
    }

    /** 数字逐段比较候选版本是否严格大于当前版本；任一版本非法时返回 false。 */
    fun isNewerVersion(currentVersion: String, candidateVersion: String): Boolean {
        val current = normalizeVersion(currentVersion) ?: return false
        val candidate = normalizeVersion(candidateVersion) ?: return false
        val currentParts = current.split('.').map { it.toInt() }
        val candidateParts = candidate.split('.').map { it.toInt() }
        val length = maxOf(currentParts.size, candidateParts.size)
        for (index in 0 until length) {
            val a = currentParts.getOrElse(index) { 0 }
            val b = candidateParts.getOrElse(index) { 0 }
            if (a != b) return b > a
        }
        return false
    }

    /** 解析 GitHub API 资产 `digest`（`sha256:<hex>`）或直接的 64 位十六进制 SHA-256。 */
    fun parseDigest(raw: String?): String? {
        var value = raw?.trim().orEmpty()
        if (value.isEmpty()) return null
        if (value.startsWith("sha256:", ignoreCase = true)) value = value.substring(7).trim()
        val lower = value.lowercase(Locale.ROOT)
        return lower.takeIf { HEX64.matches(it) }
    }

    /**
     * 从 `SHA256SUMS.txt` 内容中取指定文件名的校验值。
     * 支持 `hash  filename`、`hash *filename` 与只含一个裸 hash 的文本。
     */
    fun parseChecksum(text: String, fileName: String): String? {
        val target = baseName(fileName).lowercase(Locale.ROOT)
        val bare = text.trim()
        if (HEX64.matches(bare)) return bare.lowercase(Locale.ROOT)
        for (line in text.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val parts = trimmed.split(Regex("\\s+"), limit = 2)
            if (parts.size < 2) continue
            val hash = parseDigest(parts[0]) ?: continue
            val listed = baseName(parts[1].trim().trimStart('*')).lowercase(Locale.ROOT)
            if (listed == target) return hash
        }
        return null
    }

    /** 仅接受 HTTPS 且无 userinfo、主机属于 GitHub 相关域名的 URL。 */
    fun isTrustedUrl(raw: String?): Boolean {
        val value = raw?.trim().orEmpty()
        if (!value.startsWith("https://", ignoreCase = true)) return false
        return try {
            val uri = URI(value)
            uri.scheme.equals("https", ignoreCase = true) &&
                uri.userInfo == null &&
                uri.host?.lowercase(Locale.ROOT) in TRUSTED_HOSTS
        } catch (_: Throwable) {
            false
        }
    }

    /** 解析 GitHub `releases/latest` JSON；结构不合法（非对象、缺 tag_name 等）返回 null。 */
    fun parseRelease(json: String): ReleaseInfo? {
        return try {
            val root = MiniJson.parse(json) as? Map<*, *> ?: return null
            val tag = (root["tag_name"] as? String)?.trim().orEmpty()
            if (tag.isEmpty()) return null
            val assets = (root["assets"] as? List<*>)?.mapNotNull { rawAsset ->
                val asset = rawAsset as? Map<*, *> ?: return@mapNotNull null
                val name = (asset["name"] as? String)?.trim().orEmpty()
                val url = (asset["browser_download_url"] as? String)?.trim().orEmpty()
                if (name.isEmpty() || url.isEmpty()) return@mapNotNull null
                UpdateAsset(
                    name = name,
                    url = url,
                    size = (asset["size"] as? Number)?.toLong() ?: 0L,
                    sha256 = parseDigest(asset["digest"] as? String),
                )
            } ?: emptyList()
            ReleaseInfo(
                tagName = tag,
                version = normalizeVersion(tag),
                name = (root["name"] as? String)?.trim().orEmpty(),
                notes = (root["body"] as? String).orEmpty(),
                htmlUrl = (root["html_url"] as? String)?.trim().orEmpty(),
                publishedAt = (root["published_at"] as? String)?.trim().orEmpty(),
                prerelease = root["prerelease"] as? Boolean ?: false,
                draft = root["draft"] as? Boolean ?: false,
                assets = assets,
            )
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 选择可下载的 APK 资产：优先 `PocketAI-<version>.apk`，其次名称包含该版本号的 .apk，最后第一个 .apk。
     * 仅接受可信 HTTPS 地址与 0..200 MB 的大小。
     */
    fun pickApkAsset(release: ReleaseInfo, version: String): UpdateAsset? {
        val candidates = release.assets.filter { asset ->
            asset.name.endsWith(".apk", ignoreCase = true) &&
                isTrustedUrl(asset.url) &&
                asset.size in 0L..MAX_APK_BYTES
        }
        if (candidates.isEmpty()) return null
        val preferred = "PocketAI-$version.apk"
        return candidates.firstOrNull { it.name.equals(preferred, ignoreCase = true) }
            ?: candidates.firstOrNull { it.name.contains(version) }
            ?: candidates.first()
    }

    /**
     * 生成可安装更新信息；若版本不新、是预发布/草稿、缺少可信 APK 或缺少有效 SHA-256 则返回 null。
     */
    fun resolveUpdate(
        release: ReleaseInfo,
        currentVersion: String,
        checksumText: String? = null,
    ): UpdateInfo? {
        if (release.draft || release.prerelease) return null
        val version = release.version ?: normalizeVersion(release.tagName) ?: return null
        if (!isNewerVersion(currentVersion, version)) return null
        val apk = pickApkAsset(release, version) ?: return null
        val sha256 = apk.sha256?.let(::parseDigest)
            ?: checksumText?.let { parseChecksum(it, apk.name) }
            ?: return null
        val releaseUrl = release.htmlUrl.trim().takeIf { it.startsWith("https://", ignoreCase = true) }.orEmpty()
        return UpdateInfo(
            version = version,
            tagName = release.tagName,
            notes = release.notes.trim(),
            releaseUrl = releaseUrl,
            apkName = apk.name,
            apkUrl = apk.url,
            apkSize = apk.size,
            sha256 = sha256,
        )
    }

    private fun baseName(path: String): String =
        path.trim().substringAfterLast('/').substringAfterLast('\\')
}
