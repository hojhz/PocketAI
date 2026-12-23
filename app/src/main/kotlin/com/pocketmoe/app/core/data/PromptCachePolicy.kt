package com.pocketmoe.app.core.data

data class CacheFileMeta(
    val name: String,
    val sizeBytes: Long,
    val lastModified: Long,
)

/** Chooses which prompt-cache files to retain; the current conversation is always kept. */
object PromptCachePolicy {
    fun filesToDelete(
        files: List<CacheFileMeta>,
        keepBasePrefix: String,
        maxFiles: Int,
        maxBytes: Long,
    ): Set<String> {
        val sorted = files.sortedByDescending { it.lastModified }
        val kept = mutableSetOf<String>()
        var count = 0
        var bytes = 0L
        for (file in sorted) {
            val current = file.name.startsWith(keepBasePrefix)
            if (current || (count < maxFiles && bytes + file.sizeBytes <= maxBytes)) {
                kept += file.name
                count += 1
                bytes += file.sizeBytes
            }
        }
        return files.map { it.name }.filterNot { it in kept }.toSet()
    }
}
