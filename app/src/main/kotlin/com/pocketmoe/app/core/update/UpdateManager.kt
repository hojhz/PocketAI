package com.pocketmoe.app.core.update

import android.content.Context
import com.pocketmoe.app.BuildConfig
import com.pocketmoe.app.core.net.DownloadHttp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.security.MessageDigest

/**
 * 应用在线更新：从 GitHub Releases 检查新版本，并把已校验的 APK 下载到
 * `cacheDir/updates/`（FileProvider 通过 `<cache-path name="updates" path="updates/" />` 共享）。
 *
 * - 检查失败（离线、限流、无新版本、发布信息不完整）一律返回 null，不打断启动；
 * - 下载只接受 AppUpdateParser 认可的 GitHub HTTPS 地址，并在流式写入的同时计算 SHA-256，
 *   校验失败或大小超限会删除临时文件并抛出 [UpdateException]；
 * - 不自动安装：安装由 MainActivity 在检查 `REQUEST_INSTALL_PACKAGES` 权限后交给系统安装器。
 */
class UpdateManager(context: Context) {
    private val appContext: Context = context.applicationContext ?: context
    private val updatesDir = File(appContext.cacheDir, "updates")

    /**
     * 检查是否有比 [currentVersion] 更新的正式版本。
     * 优先用 GitHub API 资产 `digest` 作为 SHA-256；缺失时再读取发布中的 `SHA256SUMS.txt`。
     */
    suspend fun checkForUpdate(currentVersion: String = BuildConfig.VERSION_NAME): UpdateInfo? =
        withContext(Dispatchers.IO) {
            try {
                val json = fetchText(API_URL, "application/vnd.github+json", MAX_JSON_BYTES)
                val release = AppUpdateParser.parseRelease(json) ?: return@withContext null
                if (release.draft || release.prerelease) return@withContext null
                val version = release.version ?: return@withContext null
                if (!AppUpdateParser.isNewerVersion(currentVersion, version)) return@withContext null
                val apk = AppUpdateParser.pickApkAsset(release, version) ?: return@withContext null
                var checksumText: String? = null
                if (apk.sha256 == null) {
                    val checksumAsset = release.assets.firstOrNull {
                        it.name.equals("SHA256SUMS.txt", ignoreCase = true) &&
                            AppUpdateParser.isTrustedUrl(it.url)
                    } ?: return@withContext null
                    checksumText = fetchText(checksumAsset.url, "text/plain", MAX_CHECKSUM_BYTES)
                }
                AppUpdateParser.resolveUpdate(release, currentVersion, checksumText)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                null
            }
        }

    /**
     * 下载并校验 APK，返回应用私有缓存目录中的文件。
     *
     * @param onProgress 下载进度回调，可能在 IO 线程调用，参数为 (已下载字节, 总字节或 0)
     * @throws UpdateException 地址/校验信息不合法、HTTP 失败、大小异常或 SHA-256 不匹配
     */
    suspend fun download(
        info: UpdateInfo,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): File = withContext(Dispatchers.IO) {
        val expected = AppUpdateParser.parseDigest(info.sha256)
            ?: throw UpdateException("更新包缺少有效的 SHA-256 校验值")
        if (!AppUpdateParser.isTrustedUrl(info.apkUrl)) throw UpdateException("更新包地址不可信")
        if (info.apkSize < 0L || info.apkSize > AppUpdateParser.MAX_APK_BYTES) {
            throw UpdateException("更新包大小异常")
        }
        val safeName = sanitizeApkName(info.apkName, info.version)
        val target = File(updatesDir, safeName)
        val temp = File(updatesDir, "$safeName.part")
        try {
            if (!updatesDir.isDirectory && !updatesDir.mkdirs() && !updatesDir.isDirectory) {
                throw UpdateException("无法创建更新缓存目录")
            }
            // 只保留本次更新的目标/临时文件，避免缓存目录堆积历史 APK。
            updatesDir.listFiles()?.forEach { file ->
                if (file.isFile && file.name != target.name && file.name != temp.name) {
                    runCatching { file.delete() }
                }
            }
            val conn = DownloadHttp.open(
                info.apkUrl,
                connectTimeout = 15_000,
                readTimeout = 30_000,
            ).apply {
                setRequestProperty("Accept", "application/octet-stream")
            }
            try {
                val code = conn.responseCode
                if (code != HttpURLConnection.HTTP_OK) {
                    throw UpdateException("下载更新失败：HTTP $code")
                }
                if (!AppUpdateParser.isTrustedUrl(conn.url?.toString())) {
                    throw UpdateException("更新下载被重定向到不可信地址")
                }
                val total = if (conn.contentLengthLong > 0L) conn.contentLengthLong else info.apkSize
                if (info.apkSize > 0L && total > 0L && total != info.apkSize) {
                    throw UpdateException("更新包大小与发布信息不一致")
                }
                val digest = MessageDigest.getInstance("SHA-256")
                var downloaded = 0L
                var lastReportAt = 0L
                onProgress(0L, total)
                conn.inputStream.use { input ->
                    FileOutputStream(temp).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            downloaded += read
                            if (downloaded > AppUpdateParser.MAX_APK_BYTES ||
                                (info.apkSize > 0L && downloaded > info.apkSize)
                            ) {
                                throw UpdateException("更新包超过预期大小")
                            }
                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            val now = System.currentTimeMillis()
                            if (now - lastReportAt >= 200L) {
                                lastReportAt = now
                                onProgress(downloaded, total)
                            }
                        }
                        output.flush()
                        output.fd.sync()
                    }
                }
                val actual = digest.digest().joinToString("") { "%02x".format(it) }
                if (actual != expected) {
                    throw UpdateException("更新包校验失败（SHA-256 不匹配），已删除下载文件")
                }
                if (info.apkSize > 0L && downloaded != info.apkSize) {
                    throw UpdateException("更新包大小与发布信息不一致")
                }
                onProgress(downloaded, total.takeIf { it > 0L } ?: downloaded)
                if (target.exists()) target.delete()
                if (!temp.renameTo(target)) {
                    temp.copyTo(target, overwrite = true)
                    temp.delete()
                }
                target
            } finally {
                runCatching { conn.disconnect() }
            }
        } catch (cancelled: CancellationException) {
            runCatching { temp.delete() }
            throw cancelled
        } catch (error: UpdateException) {
            runCatching { temp.delete() }
            throw error
        } catch (error: IOException) {
            runCatching { temp.delete() }
            throw UpdateException("下载更新失败：${error.message ?: error.javaClass.simpleName}")
        } catch (error: Throwable) {
            runCatching { temp.delete() }
            throw UpdateException("下载更新失败：${error.message ?: error.javaClass.simpleName}")
        }
    }

    private fun sanitizeApkName(name: String, version: String): String {
        val cleaned = name.trim().replace(Regex("[^A-Za-z0-9._-]"), "_")
        if (cleaned.endsWith(".apk", ignoreCase = true) && cleaned.isNotEmpty()) return cleaned
        val safeVersion = version.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return "PocketAI-$safeVersion.apk"
    }

    private suspend fun fetchText(url: String, accept: String, maxBytes: Int): String {
        if (url != API_URL && !AppUpdateParser.isTrustedUrl(url)) {
            throw UpdateException("更新地址不可信")
        }
        val conn = DownloadHttp.open(url, connectTimeout = 10_000, readTimeout = 15_000).apply {
            setRequestProperty("Accept", accept)
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        }
        try {
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) throw UpdateException("HTTP $code")
            if (!AppUpdateParser.isTrustedUrl(conn.url?.toString())) {
                throw UpdateException("更新检查被重定向到不可信地址")
            }
            conn.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > maxBytes) throw UpdateException("更新响应过大")
                    out.write(buffer, 0, read)
                }
                return out.toByteArray().toString(Charsets.UTF_8)
            }
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    private companion object {
        const val API_URL = "https://api.github.com/repos/hojhz/PocketAI/releases/latest"
        const val MAX_JSON_BYTES = 512 * 1024
        const val MAX_CHECKSUM_BYTES = 64 * 1024
    }
}
