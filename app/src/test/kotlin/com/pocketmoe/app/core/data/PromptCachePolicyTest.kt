package com.pocketmoe.app.core.data

import org.junit.Assert.assertEquals
import org.junit.Test

class PromptCachePolicyTest {
    @Test fun keepsCurrentConversationAndEnforcesCountAndByteLimits() {
        val files = listOf(
            CacheFileMeta("prompt-m-current.bin-b0-c2048.bin", 60, 300),
            CacheFileMeta("prompt-m-old1.bin-b0-c2048.bin", 50, 200),
            CacheFileMeta("prompt-m-old2.bin-b0-c2048.bin", 50, 100),
            CacheFileMeta("prompt-m-old3.bin-b0-c2048.bin", 10, 50),
        )
        val delete = PromptCachePolicy.filesToDelete(files, "prompt-m-current.bin", 2, 96)
        assertEquals(
            setOf("prompt-m-old1.bin-b0-c2048.bin", "prompt-m-old2.bin-b0-c2048.bin"),
            delete,
        )
    }

    @Test fun neverDeletesCurrentBasePrefixEvenWhenLarge() {
        val files = listOf(
            CacheFileMeta("prompt-m-current.bin-b1-c4096.bin", 200, 1),
        )
        val delete = PromptCachePolicy.filesToDelete(files, "prompt-m-current.bin", 3, 10)
        assertEquals(emptySet<String>(), delete)
    }
}
