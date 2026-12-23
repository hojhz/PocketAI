package com.pocketmoe.app.core.data

import android.content.Context
import com.pocketmoe.app.BuildConfig
import com.pocketmoe.app.core.model.ModelDescriptor
import com.pocketmoe.app.core.model.RemoteModel
import com.pocketmoe.app.core.model.RemoteModelUrls
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

sealed interface ModelDownloadState {
    data object Idle : ModelDownloadState

    data class Running(
        val remoteId: String,
        val displayName: String,
        val downloadedBytes: Long,
        val totalBytes: Long,
        val bytesPerSecond: Long,
    ) : ModelDownloadState

    data class Failed(
        val remoteId: String,
        val displayName: String,
        val message: String,
        val downloadedBytes: Long,
        val totalBytes: Long = 0L,
    ) : ModelDownloadState

    data class Completed(
        val remoteId: String,
        val displayName: String,
        val model: ModelDescriptor,
    ) : ModelDownloadState
}

/**
 * Downloads GGUF files on explicit user action, streaming SHA-256 while
 * writing into app-private storage. A model may carry an additional mmproj
 * vision-projector file; both are verified before registration.
 *
 * Domestic mirror ordering (ModelScope → hf-mirror → Hugging Face) follows
 * MobiInfer's dual-source approach; the order flips when the mirror preference
 * is disabled. Only one download runs at a time and partial files survive
 * cancellation/process death for HTTP Range resume.
 */
class ModelDownloadManager(
    private val context: Context,
    private val modelStore: ModelStore,
    private val settings: SettingsStore,
    private val scope: CoroutineScope,
) {
    private val downloadsDir: File = File(context.filesDir, "downloads").also { it.mkdirs() }
    private val _state = MutableStateFlow<ModelDownloadState>(ModelDownloadState.Idle)
    val state: StateFlow<ModelDownloadState> = _state.asStateFlow()
    private var downloadJob: Job? = null
    private var lastRemote: RemoteModel? = null

    fun partialBytes(remote: RemoteModel): Long {
        var total = partFile(remote.id, "gguf").takeIf { it.exists() }?.length() ?: 0L
        if (remote.hasVisionProjector) {
            total += partFile(remote.id, "mmproj.gguf").takeIf { it.exists() }?.length() ?: 0L
        }
        return total
    }

    fun partialBytes(remoteId: String): Long =
        partFile(remoteId, "gguf").takeIf { it.exists() }?.length() ?: 0L

    @Synchronized
    fun start(remote: RemoteModel) {
        if (downloadJob?.isActive == true) return
        val url = try {
            RemoteModelUrls.validateHttps(remote.url)
        } catch (e: IllegalArgumentException) {
            _state.value = ModelDownloadState.Failed(
                remote.id,
                remote.displayName,
                e.message ?: "链接无效",
                0L,
                remote.totalBytes,
            )
            return
        }
        val safeRemote = if (url == remote.url) remote else remote.copy(url = url)
        lastRemote = safeRemote
        _state.value = ModelDownloadState.Running(
            safeRemote.id,
            safeRemote.displayName,
            partialBytes(safeRemote),
            safeRemote.totalBytes,
            0L,
        )
        val newJob = scope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext[Job]
            try {
                val descriptor = download(safeRemote)
                synchronized(this@ModelDownloadManager) {
                    if (downloadJob === self) {
                        _state.value = ModelDownloadState.Completed(
                            safeRemote.id,
                            safeRemote.displayName,
                            descriptor,
                        )
                    }
                }
            } catch (cancel: CancellationException) {
                synchronized(this@ModelDownloadManager) {
                    if (downloadJob === self) _state.value = ModelDownloadState.Idle
                }
                throw cancel
            } catch (t: Throwable) {
                val message = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
                val partial = partialBytes(safeRemote)
                synchronized(this@ModelDownloadManager) {
                    if (downloadJob === self) {
                        _state.value = ModelDownloadState.Failed(
                            safeRemote.id,
                            safeRemote.displayName,
                            message,
                            partial,
                            safeRemote.totalBytes,
                        )
                    }
                }
            } finally {
                synchronized(this@ModelDownloadManager) {
                    if (downloadJob === self) downloadJob = null
                }
            }
        }
        downloadJob = newJob
        newJob.start()
    }

    fun cancel() {
        downloadJob?.cancel()
    }

    fun retry() {
        lastRemote?.let { start(it) }
    }

    /** Moves a completed download to Idle after the UI has consumed it. */
    fun clearTerminalState() {
        if (_state.value is ModelDownloadState.Completed) {
            _state.value = ModelDownloadState.Idle
        }
    }

    private fun partFile(remoteId: String, suffix: String): File =
        File(downloadsDir, "$remoteId.$suffix.part")

    private suspend fun download(remote: RemoteModel): ModelDescriptor {
        val mainPart = partFile(remote.id, "gguf")
        val mainSha = downloadFile(
            remote = remote,
            upstreamUrl = remote.url,
            modelScopeUrl = remote.modelScopeUrl,
            part = mainPart,
            expectedSize = remote.sizeBytes,
            expectedSha256 = remote.sha256,
            completedBefore = 0L,
            overallTotal = remote.totalBytes,
            label = "模型",
        )
        var mmprojPart: File? = null
        var mmprojSha: String? = null
        if (remote.hasVisionProjector && !remote.mmprojUrl.isNullOrBlank()) {
            val part = partFile(remote.id, "mmproj.gguf")
            mmprojPart = part
            mmprojSha = downloadFile(
                remote = remote,
                upstreamUrl = remote.mmprojUrl,
                modelScopeUrl = remote.mmprojModelScopeUrl,
                part = part,
                expectedSize = remote.mmprojSizeBytes,
                expectedSha256 = remote.mmprojSha256,
                completedBefore = remote.sizeBytes,
                overallTotal = remote.totalBytes,
                label = "视觉投影",
            )
        }
        return modelStore.importDownloadedFile(
            mainPart,
            remote.displayName,
            mainSha,
            mmprojPart,
            mmprojSha,
        )
    }

    private suspend fun downloadFile(
        remote: RemoteModel,
        upstreamUrl: String,
        modelScopeUrl: String?,
        part: File,
        expectedSize: Long,
        expectedSha256: String?,
        completedBefore: Long,
        overallTotal: Long,
        label: String,
    ): String {
        var existing = if (part.exists()) part.length() else 0L
        if (expectedSize > 0L && existing == expectedSize && !expectedSha256.isNullOrBlank()) {
            val existingSha = sha256Of(part)
            if (existingSha.equals(expectedSha256, ignoreCase = true)) {
                emitProgress(
                    remote,
                    completedBefore + expectedSize,
                    overallTotalOr(overallTotal, completedBefore + expectedSize),
                    0L,
                )
                return existingSha
            }
            part.delete()
            existing = 0L
        }
        if (expectedSize > 0L && existing > expectedSize) {
            part.delete()
            existing = 0L
        }
        val candidates = RemoteModelUrls.candidatesFor(
            upstreamUrl,
            modelScopeUrl,
            settings.downloadUseMirror,
        )
        var lastError: Throwable? = null
        for (candidate in candidates) {
            try {
                return downloadFrom(
                    candidate = candidate,
                    remote = remote,
                    part = part,
                    existing = existing,
                    expectedSize = expectedSize,
                    expectedSha256 = expectedSha256,
                    completedBefore = completedBefore,
                    overallTotal = overallTotal,
                    label = label,
                )
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (t: Throwable) {
                lastError = t
                existing = if (part.exists()) part.length() else 0L
                if (expectedSize > 0L && existing > expectedSize) {
                    part.delete()
                    existing = 0L
                }
            }
        }
        throw lastError ?: IOException("无法下载$label")
    }

    private suspend fun downloadFrom(
        candidate: String,
        remote: RemoteModel,
        part: File,
        existing: Long,
        expectedSize: Long,
        expectedSha256: String?,
        completedBefore: Long,
        overallTotal: Long,
        label: String,
    ): String {
        var conn: HttpURLConnection? = null
        try {
            var startExisting = existing
            conn = openConnection(candidate, startExisting)
            var code = conn.responseCode
            if (code == HTTP_RANGE_NOT_SATISFIABLE && startExisting > 0L) {
                conn.disconnect()
                part.delete()
                startExisting = 0L
                conn = openConnection(candidate, 0L)
                code = conn.responseCode
            }
            if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
                throw IOException("服务器返回 HTTP $code")
            }
            if (!conn.url.protocol.equals("https", ignoreCase = true)) {
                throw IOException("下载被重定向到非 HTTPS 地址")
            }
            val contentType = conn.contentType.orEmpty()
            if (contentType.startsWith("text/html", ignoreCase = true)) {
                throw IOException("下载地址返回网页而不是模型文件")
            }
            val append = code == HttpURLConnection.HTTP_PARTIAL && startExisting > 0L
            val startOffset = if (append) startExisting else 0L
            val contentLength = conn.contentLengthLong
            if (expectedSize > 0L && expectedSha256 != null && contentLength > 0L &&
                startOffset + contentLength != expectedSize
            ) {
                throw IOException("$label 文件大小与固定清单不一致")
            }
            val totalForUi = when {
                overallTotal > 0L -> overallTotal
                expectedSize > 0L -> completedBefore + expectedSize
                contentLength > 0L -> completedBefore + startOffset + contentLength
                else -> 0L
            }
            ensureStorage(part, startOffset, contentLength, expectedSize)

            val digest = MessageDigest.getInstance("SHA-256")
            if (startOffset > 0L) {
                part.inputStream().use { input ->
                    val buf = ByteArray(BUFFER_SIZE)
                    var remaining = startOffset
                    while (remaining > 0L) {
                        val read = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                        if (read < 0) break
                        digest.update(buf, 0, read)
                        remaining -= read
                    }
                    if (remaining != 0L) throw IOException("临时文件不完整，请重试")
                }
            }

            var downloaded = startOffset
            var sampleTime = System.nanoTime()
            var sampleBytes = downloaded
            var lastEmit = 0L
            conn.inputStream.use { input ->
                FileOutputStream(part, append).use { output ->
                    val buf = ByteArray(BUFFER_SIZE)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buf)
                        if (read < 0) break
                        output.write(buf, 0, read)
                        digest.update(buf, 0, read)
                        downloaded += read
                        if (expectedSize > 0L && downloaded > expectedSize) {
                            throw IOException("$label 下载内容超过固定文件大小")
                        }
                        val now = System.nanoTime()
                        if (now - lastEmit >= UI_UPDATE_INTERVAL_NS) {
                            val elapsed = (now - sampleTime).coerceAtLeast(1L)
                            val speed = ((downloaded - sampleBytes) * 1_000_000_000L / elapsed)
                                .coerceAtLeast(0L)
                            emitProgress(
                                remote,
                                completedBefore + downloaded,
                                totalForUi,
                                speed,
                            )
                            lastEmit = now
                            sampleTime = now
                            sampleBytes = downloaded
                        }
                    }
                }
            }
            if (expectedSize > 0L && downloaded != expectedSize) {
                throw IOException("$label 下载中断，已保留进度，可重试续传")
            }
            if (expectedSize <= 0L && contentLength > 0L &&
                downloaded - startOffset != contentLength
            ) {
                throw IOException("$label 下载中断，已保留进度，可重试续传")
            }
            val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
            if (!expectedSha256.isNullOrBlank() &&
                !expectedSha256.equals(sha256, ignoreCase = true)
            ) {
                part.delete()
                throw IOException("$label SHA-256 校验失败")
            }
            emitProgress(
                remote,
                completedBefore + downloaded,
                totalForUi,
                0L,
            )
            return sha256
        } finally {
            conn?.disconnect()
        }
    }

    private fun overallTotalOr(overallTotal: Long, fallback: Long): Long =
        if (overallTotal > 0L) overallTotal else fallback

    private fun emitProgress(
        remote: RemoteModel,
        downloaded: Long,
        total: Long,
        speed: Long,
    ) {
        _state.value = ModelDownloadState.Running(
            remote.id,
            remote.displayName,
            downloaded,
            total,
            speed,
        )
    }

    private fun ensureStorage(
        part: File,
        startOffset: Long,
        contentLength: Long,
        expectedSize: Long,
    ) {
        val remaining = when {
            expectedSize > 0L -> (expectedSize - startOffset).coerceAtLeast(0L)
            contentLength > 0L -> contentLength
            else -> return
        }
        val needed = remaining + STORAGE_RESERVE_BYTES
        val usable = part.parentFile?.usableSpace ?: return
        if (usable < needed) {
            throw IOException(
                String.format(
                    Locale.US,
                    "存储空间不足：需要至少 %.2f GB，可用 %.2f GB",
                    needed / GIB,
                    usable / GIB,
                ),
            )
        }
    }

    private fun openConnection(url: String, existingBytes: Long): HttpURLConnection =
        com.pocketmoe.app.core.net.DownloadHttp.open(
            url,
            rangeStart = existingBytes.takeIf { it > 0L },
        )

    private fun sha256Of(file: File): String =
        com.pocketmoe.app.core.net.DownloadHttp.sha256Of(file)

    private companion object {
        const val BUFFER_SIZE = 256 * 1024
        const val CONNECT_TIMEOUT_MS = 20_000
        const val READ_TIMEOUT_MS = 30_000
        const val UI_UPDATE_INTERVAL_NS = 250_000_000L
        const val STORAGE_RESERVE_BYTES = 512L * 1024 * 1024
        const val HTTP_RANGE_NOT_SATISFIABLE = 416
        const val GIB = 1024.0 * 1024.0 * 1024.0
    }
}
