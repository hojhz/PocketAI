package com.pocketmoe.app.core.net

import com.pocketmoe.app.BuildConfig
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** Shared HTTP/SHA helpers for model and voice-model downloads. */
object DownloadHttp {
    const val CONNECT_TIMEOUT_MS = 20_000
    const val READ_TIMEOUT_MS = 30_000
    const val BUFFER_SIZE = 256 * 1024

    fun open(
        url: String,
        rangeStart: Long? = null,
        rangeEnd: Long? = null,
        connectTimeout: Int = CONNECT_TIMEOUT_MS,
        readTimeout: Int = READ_TIMEOUT_MS,
    ): HttpURLConnection = (URL(url).openConnection() as HttpURLConnection).apply {
        this.connectTimeout = connectTimeout
        this.readTimeout = readTimeout
        instanceFollowRedirects = true
        requestMethod = "GET"
        setRequestProperty("User-Agent", "PocketMoE/${BuildConfig.VERSION_NAME}")
        setRequestProperty("Accept", "application/octet-stream")
        when {
            rangeStart != null && rangeStart > 0L && rangeEnd != null ->
                setRequestProperty("Range", "bytes=$rangeStart-$rangeEnd")
            rangeStart != null && rangeStart > 0L ->
                setRequestProperty("Range", "bytes=$rangeStart-")
            rangeEnd != null ->
                setRequestProperty("Range", "bytes=0-$rangeEnd")
        }
    }

    fun sha256Of(file: File, bufferSize: Int = BUFFER_SIZE): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(bufferSize)
            while (true) {
                val read = input.read(buf)
                if (read < 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
