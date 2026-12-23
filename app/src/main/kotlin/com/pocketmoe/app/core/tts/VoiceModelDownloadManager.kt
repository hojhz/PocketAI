package com.pocketmoe.app.core.tts

import android.content.Context
import com.pocketmoe.app.BuildConfig
import com.pocketmoe.app.core.data.SettingsStore
import com.pocketmoe.app.core.model.RemoteModelUrls
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

sealed interface VoiceDownloadState {
    data object Idle : VoiceDownloadState

    data class Running(
        val displayName: String,
        val stage: String,
        val downloadedBytes: Long,
        val totalBytes: Long,
        val bytesPerSecond: Long,
    ) : VoiceDownloadState

    data class Failed(
        val displayName: String,
        val message: String,
        val downloadedBytes: Long,
    ) : VoiceDownloadState

    data class Completed(
        val model: ZipVoiceModelDescriptor,
    ) : VoiceDownloadState
}

/**
 * Downloads the pinned ZipVoice model files on explicit user action, verifies
 * their size/SHA-256, safely unpacks the archive with commons-compress and
 * imports the result through [TtsModelStore]. Only one job runs at a time.
 */
class VoiceModelDownloadManager(
    private val context: Context,
    private val ttsModelStore: TtsModelStore,
    private val settings: SettingsStore,
    private val scope: CoroutineScope,
) {
    private val voiceDir: File = File(context.filesDir, "downloads/voice").also { it.mkdirs() }
    private val _state = MutableStateFlow<VoiceDownloadState>(VoiceDownloadState.Idle)
    val state: StateFlow<VoiceDownloadState> = _state.asStateFlow()
    private var downloadJob: Job? = null
    private var lastModel: RemoteVoiceModel? = null

    fun downloadedBytes(model: RemoteVoiceModel): Long = model.files.sumOf { file ->
        val finalFile = File(voiceDir, file.fileName)
        val part = partialFile(file)
        when {
            finalFile.isFile -> finalFile.length()
            segmentFiles(file).any { it.isFile } ->
                segmentFiles(file).sumOf { it.takeIf(File::isFile)?.length() ?: 0L }
            part.isFile -> part.length()
            else -> 0L
        }
    }

    @Synchronized
    fun start(model: RemoteVoiceModel = lastModel ?: VoiceModelCatalog.zipVoice) {
        if (downloadJob?.isActive == true) return
        lastModel = model
        try {
            ensureSpace(model)
        } catch (e: IOException) {
            _state.value = VoiceDownloadState.Failed(
                model.displayName,
                e.message ?: "存储空间不足",
                downloadedBytes(model),
            )
            return
        }
        _state.value = VoiceDownloadState.Running(
            displayName = model.displayName,
            stage = "准备下载声音模型…",
            downloadedBytes = downloadedBytes(model),
            totalBytes = model.totalBytes,
            bytesPerSecond = 0L,
        )
        val newJob = scope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext[Job]
            try {
                val descriptor = downloadAndImport(model) { stage, downloaded, total, speed ->
                    synchronized(this@VoiceModelDownloadManager) {
                        if (downloadJob === self) {
                            _state.value = VoiceDownloadState.Running(
                                model.displayName,
                                stage,
                                downloaded,
                                total,
                                speed,
                            )
                        }
                    }
                }
                synchronized(this@VoiceModelDownloadManager) {
                    if (downloadJob === self) _state.value = VoiceDownloadState.Completed(descriptor)
                }
            } catch (cancel: CancellationException) {
                synchronized(this@VoiceModelDownloadManager) {
                    if (downloadJob === self) _state.value = VoiceDownloadState.Idle
                }
                throw cancel
            } catch (t: Throwable) {
                val message = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
                val partial = downloadedBytes(model)
                synchronized(this@VoiceModelDownloadManager) {
                    if (downloadJob === self) {
                        _state.value = VoiceDownloadState.Failed(model.displayName, message, partial)
                    }
                }
            } finally {
                synchronized(this@VoiceModelDownloadManager) {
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
        lastModel?.let { start(it) }
    }

    fun clearTerminalState() {
        if (_state.value is VoiceDownloadState.Completed) {
            _state.value = VoiceDownloadState.Idle
        }
    }

    private fun partialFile(file: VoiceModelFile): File =
        File(voiceDir, "${file.fileName}.part")

    private fun ensureSpace(model: RemoteVoiceModel) {
        val needed = model.totalBytes + STORAGE_RESERVE_BYTES
        val usable = voiceDir.usableSpace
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

    private suspend fun downloadAndImport(
        model: RemoteVoiceModel,
        progress: suspend (String, Long, Long, Long) -> Unit,
    ): ZipVoiceModelDescriptor {
        var completedBytes = 0L
        for (file in model.files) {
            currentCoroutineContext().ensureActive()
            val destination = File(voiceDir, file.fileName)
            downloadFile(file, destination, completedBytes, model, progress)
            completedBytes += file.sizeBytes
            progress("正在下载声音模型…", completedBytes, model.totalBytes, 0L)
        }
        val archive = File(voiceDir, model.archiveFileName)
        val vocoder = File(voiceDir, model.vocoderFileName)
        val workDir = File(voiceDir, "extract-${UUID.randomUUID()}")
        try {
            progress("正在解压声音模型…", model.totalBytes, model.totalBytes, 0L)
            ZipVoiceArchive.extract(archive, workDir)
            currentCoroutineContext().ensureActive()
            val destVocoder = File(workDir, model.vocoderFileName)
            if (!destVocoder.exists()) vocoder.copyTo(destVocoder, overwrite = true)
            progress("正在导入声音模型…", model.totalBytes, model.totalBytes, 0L)
            val descriptor = ttsModelStore.importDirectory(workDir, model.displayName)
            archive.delete()
            vocoder.delete()
            return descriptor
        } catch (t: Throwable) {
            workDir.deleteRecursively()
            throw t
        }
    }

    private suspend fun downloadFile(
        file: VoiceModelFile,
        destination: File,
        completedBefore: Long,
        model: RemoteVoiceModel,
        progress: suspend (String, Long, Long, Long) -> Unit,
    ) {
        if (destination.isFile) {
            val valid = destination.length() == file.sizeBytes &&
                sha256Of(destination).equals(file.sha256, ignoreCase = true)
            if (valid) {
                progress(
                    "正在下载声音模型…",
                    completedBefore + file.sizeBytes,
                    model.totalBytes,
                    0L,
                )
                return
            }
            destination.delete()
        }
        val part = partialFile(file)
        var existing = if (part.isFile) part.length() else 0L
        if (existing == file.sizeBytes && existing > 0L) {
            if (sha256Of(part).equals(file.sha256, ignoreCase = true)) {
                if (!part.renameTo(destination)) {
                    part.copyTo(destination, overwrite = true)
                    part.delete()
                }
                progress(
                    "正在下载声音模型…",
                    completedBefore + file.sizeBytes,
                    model.totalBytes,
                    0L,
                )
                return
            }
            part.delete()
            existing = 0L
        }
        if (existing > file.sizeBytes) {
            part.delete()
            existing = 0L
        }
        val urls = RemoteModelUrls.candidates(file.url, settings.downloadUseMirror)
        val ranges = segmentRanges(file.sizeBytes)
        val segments = segmentFiles(file, ranges.size)
        // Migrate a legacy single-stream .part prefix into deterministic
        // segment files so parallel downloads resume instead of restarting.
        if (part.isFile && part.length() > 0L && segments.none { it.isFile }) {
            try {
                splitPartIntoSegments(part, segments, ranges)
            } catch (_: Throwable) {
                segments.forEach { it.delete() }
                part.delete()
            }
        }
        val ordered = orderByFastestSource(urls, file)
        var lastError: Throwable? = null
        for (url in ordered) {
            try {
                downloadSegments(
                    url,
                    file,
                    ranges,
                    segments,
                    destination,
                    completedBefore,
                    model,
                    progress,
                )
                return
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (t: Throwable) {
                lastError = t
            }
        }
        // Servers without Range support fall back to the legacy single stream.
        if (segments.none { it.isFile && it.length() > 0L }) {
            try {
                val legacyExisting = if (part.isFile) part.length() else 0L
                downloadFrom(
                    ordered.first(),
                    file,
                    part,
                    destination,
                    legacyExisting,
                    completedBefore,
                    model,
                    progress,
                )
                return
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (t: Throwable) {
                lastError = t
            }
        }
        throw lastError ?: IOException("无法下载声音模型文件：${file.fileName}")
    }

    private fun segmentRanges(fileSize: Long): List<LongRange> {
        val count = when {
            fileSize >= 128L * 1024 * 1024 -> 6
            fileSize >= 32L * 1024 * 1024 -> 4
            else -> 2
        }
        val segSize = (fileSize + count - 1) / count
        return buildList {
            var start = 0L
            while (start < fileSize) {
                val end = minOf(fileSize - 1, start + segSize - 1)
                add(start..end)
                start = end + 1
            }
        }
    }

    private fun segmentFiles(file: VoiceModelFile): List<File> =
        segmentFiles(file, segmentRanges(file.sizeBytes).size)

    private fun segmentFiles(file: VoiceModelFile, count: Int): List<File> =
        (0 until count).map { File(voiceDir, "${file.fileName}.seg$it") }

    private fun splitPartIntoSegments(
        part: File,
        segments: List<File>,
        ranges: List<LongRange>,
    ) {
        val totalAvailable = part.length()
        if (totalAvailable <= 0L) {
            part.delete()
            return
        }
        part.inputStream().use { input ->
            var remainingFile = totalAvailable
            ranges.forEachIndexed { index, range ->
                val length = range.last - range.first + 1
                val copyBytes = minOf(length, remainingFile)
                if (copyBytes <= 0L) return@forEachIndexed
                FileOutputStream(segments[index], false).use { output ->
                    val buf = ByteArray(BUFFER_SIZE)
                    var left = copyBytes
                    while (left > 0L) {
                        val read = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                        if (read < 0) throw IOException("旧下载分片不完整")
                        output.write(buf, 0, read)
                        left -= read
                    }
                }
                remainingFile -= copyBytes
            }
        }
        part.delete()
    }

    private suspend fun orderByFastestSource(
        urls: List<String>,
        file: VoiceModelFile,
    ): List<String> {
        if (urls.size <= 1) return urls
        val probed = withTimeoutOrNull(PROBE_TIMEOUT_MS) {
            coroutineScope {
                urls.map { url ->
                    async(Dispatchers.IO) {
                        val started = System.nanoTime()
                        val ok = runCatching { probeRange(url, file) }.getOrDefault(false)
                        if (ok) url to ((System.nanoTime() - started) / 1_000_000L) else null
                    }
                }.awaitAll().filterNotNull()
            }
        }.orEmpty()
        val fastest = probed.minByOrNull { it.second }?.first
        return if (fastest == null) urls else listOf(fastest) + urls.filter { it != fastest }
    }

    private fun probeRange(url: String, file: VoiceModelFile): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            conn = com.pocketmoe.app.core.net.DownloadHttp.open(
                url,
                rangeStart = 0L,
                rangeEnd = 1023L,
                connectTimeout = PROBE_CONNECT_TIMEOUT_MS,
                readTimeout = PROBE_READ_TIMEOUT_MS,
            )
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_PARTIAL) return false
            if (!conn.url.protocol.equals("https", ignoreCase = true)) return false
            if (conn.contentType.orEmpty().startsWith("text/html", ignoreCase = true)) return false
            val contentRange = conn.getHeaderField("Content-Range").orEmpty()
            val total = contentRange.substringAfterLast('/', "").trim().toLongOrNull()
            if (total != null && total != file.sizeBytes) return false
            val read = conn.inputStream.use { input ->
                val buf = ByteArray(1024)
                var count = 0
                while (count < buf.size) {
                    val n = input.read(buf, count, buf.size - count)
                    if (n < 0) break
                    count += n
                }
                count
            }
            read > 0
        } catch (_: Throwable) {
            false
        } finally {
            conn?.disconnect()
        }
    }

    private suspend fun downloadSegments(
        url: String,
        file: VoiceModelFile,
        ranges: List<LongRange>,
        segments: List<File>,
        destination: File,
        completedBefore: Long,
        model: RemoteVoiceModel,
        progress: suspend (String, Long, Long, Long) -> Unit,
    ) {
        val initial = ranges.indices.sumOf { index ->
            val expected = ranges[index].last - ranges[index].first + 1
            val length = segments[index].takeIf { it.isFile }?.length() ?: 0L
            if (length in 1..expected) length else 0L
        }
        val tracker = SegmentTracker(completedBefore, model.totalBytes, progress, initial)
        coroutineScope {
            ranges.forEachIndexed { index, range ->
                val segment = segments[index]
                val expected = range.last - range.first + 1
                if (segment.isFile && segment.length() == expected) {
                    return@forEachIndexed
                }
                launch(Dispatchers.IO) {
                    downloadSegment(url, file, range, segment, tracker)
                }
            }
        }
        val part = partialFile(file)
        val digest = MessageDigest.getInstance("SHA-256")
        var totalWritten = 0L
        FileOutputStream(part, false).use { output ->
            ranges.forEachIndexed { index, range ->
                currentCoroutineContext().ensureActive()
                val segment = segments[index]
                val expected = range.last - range.first + 1
                if (!segment.isFile || segment.length() != expected) {
                    throw IOException("分段下载不完整，可重试续传")
                }
                segment.inputStream().use { input ->
                    val buf = ByteArray(BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buf)
                        if (read < 0) break
                        output.write(buf, 0, read)
                        digest.update(buf, 0, read)
                        totalWritten += read
                    }
                }
            }
        }
        if (totalWritten != file.sizeBytes) {
            part.delete()
            throw IOException("下载文件大小与固定清单不一致：${file.fileName}")
        }
        val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
        if (!sha256.equals(file.sha256, ignoreCase = true)) {
            part.delete()
            segments.forEach { it.delete() }
            throw IOException("SHA-256 校验失败：${file.fileName}")
        }
        if (!part.renameTo(destination)) {
            try {
                part.copyTo(destination, overwrite = true)
            } catch (t: Throwable) {
                destination.delete()
                throw IOException("无法保存声音模型文件：${file.fileName}", t)
            }
            part.delete()
        }
        segments.forEach { it.delete() }
        progress(
            "正在下载声音模型…",
            completedBefore + file.sizeBytes,
            model.totalBytes,
            0L,
        )
    }

    private suspend fun downloadSegment(
        url: String,
        file: VoiceModelFile,
        range: LongRange,
        segment: File,
        tracker: SegmentTracker,
    ) {
        val expected = range.last - range.first + 1
        var existing = if (segment.isFile) segment.length() else 0L
        if (existing > expected) {
            segment.delete()
            existing = 0L
        }
        if (existing == expected) return
        var conn: HttpURLConnection? = null
        try {
            conn = openConnection(url, 0L).apply {
                setRequestProperty("Range", "bytes=${range.first + existing}-${range.last}")
            }
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_OK) {
                throw RangeUnsupportedException()
            }
            if (code != HttpURLConnection.HTTP_PARTIAL) {
                throw IOException("服务器返回 HTTP $code")
            }
            if (!conn.url.protocol.equals("https", ignoreCase = true)) {
                throw IOException("下载被重定向到非 HTTPS 地址")
            }
            if (conn.contentType.orEmpty().startsWith("text/html", ignoreCase = true)) {
                throw IOException("下载地址返回网页而不是模型文件")
            }
            val expectedRemaining = expected - existing
            val contentLength = conn.contentLengthLong
            if (contentLength > 0L && contentLength != expectedRemaining) {
                throw IOException("分段长度与固定清单不一致：${file.fileName}")
            }
            conn.inputStream.use { input ->
                FileOutputStream(segment, true).use { output ->
                    val buf = ByteArray(BUFFER_SIZE)
                    var remaining = expectedRemaining
                    while (remaining > 0L) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                        if (read < 0) break
                        output.write(buf, 0, read)
                        remaining -= read
                        tracker.add(read)
                    }
                    if (remaining != 0L) {
                        throw IOException("分段下载中断，已保留进度，可重试续传")
                    }
                }
            }
        } finally {
            conn?.disconnect()
        }
    }

    private class SegmentTracker(
        private val completedBefore: Long,
        private val overallTotal: Long,
        private val progress: suspend (String, Long, Long, Long) -> Unit,
        initial: Long,
    ) {
        private val downloaded = AtomicLong(initial)
        private var lastEmit = 0L
        private var lastBytes = initial
        private var lastTime = System.nanoTime()

        suspend fun add(bytes: Int) {
            val total = downloaded.addAndGet(bytes.toLong())
            var emitted = -1L
            var speed = 0L
            synchronized(this) {
                val now = System.nanoTime()
                if (now - lastEmit >= UI_UPDATE_INTERVAL_NS) {
                    val elapsed = (now - lastTime).coerceAtLeast(1L)
                    speed = ((total - lastBytes) * 1_000_000_000L / elapsed).coerceAtLeast(0L)
                    lastEmit = now
                    lastBytes = total
                    lastTime = now
                    emitted = total
                }
            }
            if (emitted >= 0L) {
                progress("正在下载声音模型…", completedBefore + emitted, overallTotal, speed)
            }
        }
    }

    private class RangeUnsupportedException : IOException("服务器不支持分段下载")

    private suspend fun downloadFrom(
        url: String,
        file: VoiceModelFile,
        part: File,
        destination: File,
        existing: Long,
        completedBefore: Long,
        model: RemoteVoiceModel,
        progress: suspend (String, Long, Long, Long) -> Unit,
    ) {
        var conn: HttpURLConnection? = null
        try {
            var startExisting = existing
            conn = openConnection(url, startExisting)
            var code = conn.responseCode
            if (code == HTTP_RANGE_NOT_SATISFIABLE && startExisting > 0L) {
                conn.disconnect()
                part.delete()
                startExisting = 0L
                conn = openConnection(url, 0L)
                code = conn.responseCode
            }
            if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
                throw IOException("服务器返回 HTTP $code")
            }
            if (!conn.url.protocol.equals("https", ignoreCase = true)) {
                throw IOException("下载被重定向到非 HTTPS 地址")
            }
            if (conn.contentType.orEmpty().startsWith("text/html", ignoreCase = true)) {
                throw IOException("下载地址返回网页而不是模型文件")
            }
            val append = code == HttpURLConnection.HTTP_PARTIAL && startExisting > 0L
            val startOffset = if (append) startExisting else 0L
            val contentLength = conn.contentLengthLong
            if (contentLength > 0L && startOffset + contentLength != file.sizeBytes) {
                throw IOException("文件大小与固定清单不一致：${file.fileName}")
            }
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
                        if (downloaded > file.sizeBytes) {
                            throw IOException("下载内容超过固定文件大小：${file.fileName}")
                        }
                        val now = System.nanoTime()
                        if (now - lastEmit >= UI_UPDATE_INTERVAL_NS) {
                            val elapsed = (now - sampleTime).coerceAtLeast(1L)
                            val speed = ((downloaded - sampleBytes) * 1_000_000_000L / elapsed)
                                .coerceAtLeast(0L)
                            progress(
                                "正在下载声音模型…",
                                completedBefore + downloaded,
                                model.totalBytes,
                                speed,
                            )
                            lastEmit = now
                            sampleTime = now
                            sampleBytes = downloaded
                        }
                    }
                }
            }
            if (downloaded != file.sizeBytes) {
                throw IOException("下载中断，已保留进度，可重试续传")
            }
            val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
            if (!sha256.equals(file.sha256, ignoreCase = true)) {
                part.delete()
                throw IOException("SHA-256 校验失败：${file.fileName}")
            }
            if (!part.renameTo(destination)) {
                try {
                    part.copyTo(destination, overwrite = true)
                } catch (t: Throwable) {
                    destination.delete()
                    throw IOException("无法保存声音模型文件：${file.fileName}", t)
                }
                part.delete()
            }
        } finally {
            conn?.disconnect()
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
        const val PROBE_TIMEOUT_MS = 12_000L
        const val PROBE_CONNECT_TIMEOUT_MS = 6_000
        const val PROBE_READ_TIMEOUT_MS = 8_000
        const val UI_UPDATE_INTERVAL_NS = 250_000_000L
        const val STORAGE_RESERVE_BYTES = 1024L * 1024 * 1024
        const val HTTP_RANGE_NOT_SATISFIABLE = 416
        const val GIB = 1024.0 * 1024.0 * 1024.0
    }
}
