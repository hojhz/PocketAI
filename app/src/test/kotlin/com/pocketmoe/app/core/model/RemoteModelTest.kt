package com.pocketmoe.app.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteModelTest {
    @Test
    fun catalogEntriesUseHttpsAndUniqueIds() {
        val models = RemoteModelCatalog.models
        assertTrue(models.isNotEmpty())
        assertEquals(models.size, models.map { it.id }.toSet().size)
        models.forEach { model ->
            assertTrue(model.url.startsWith("https://"))
            assertTrue(model.displayName.isNotBlank())
            assertTrue(model.sizeBytes > 0L)
            val sha = requireNotNull(model.sha256)
            assertEquals(64, sha.length)
            assertTrue(sha.all { it in "0123456789abcdef" })
        }
    }

    @Test
    fun baseModelsBundleVisionProjectorAndUncensoredVariants() {
        val models = RemoteModelCatalog.models
        models.forEach { model ->
            assertTrue(model.hasVisionProjector)
            assertTrue(model.mmprojSizeBytes > 0L)
            assertTrue(!model.mmprojSha256.isNullOrBlank())
            assertTrue(!model.modelScopeUrl.isNullOrBlank())
            val uncensoredId = requireNotNull(model.uncensoredId)
            val uncensored = RemoteModelCatalog.find(uncensoredId)
            requireNotNull(uncensored)
            assertTrue(uncensored.uncensored)
            assertTrue(uncensored.hasVisionProjector)
            assertTrue(uncensored.modelScopeUrl == null)
        }
        assertEquals(
            RemoteModelCatalog.models.size,
            RemoteModelCatalog.uncensoredModels.size,
        )
    }

    @Test
    fun mirrorCandidatesPreferMirrorOnlyForHuggingFace() {
        val source = "https://huggingface.co/unsloth/Qwen3.5-4B-GGUF/resolve/main/Qwen3.5-4B-Q4_K_M.gguf"

        val plain = RemoteModelUrls.candidates(source, useMirror = false)
        assertEquals(2, plain.size)
        assertEquals(source, plain[0])
        assertTrue(plain[1].startsWith("https://hf-mirror.com/"))

        val mirrored = RemoteModelUrls.candidates(source, useMirror = true)
        assertEquals(2, mirrored.size)
        assertTrue(mirrored[0].startsWith("https://hf-mirror.com/"))
        assertEquals(source, mirrored[1])

        val other = "https://example.com/model.gguf"
        assertEquals(listOf(other), RemoteModelUrls.candidates(other, useMirror = true))

        val github = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/model.tar.bz2"
        val githubMirrored = RemoteModelUrls.candidates(github, useMirror = true)
        assertEquals(4, githubMirrored.size)
        assertEquals("https://gh-proxy.com/$github", githubMirrored[0])
        assertTrue(githubMirrored[1].startsWith("https://ghfast.top/"))
        assertTrue(githubMirrored[2].startsWith("https://ghproxy.net/"))
        assertEquals(github, githubMirrored[3])
    }

    @Test
    fun modelScopeComesFirstForDomesticPreference() {
        val hf = "https://huggingface.co/unsloth/Qwen3.5-4B-GGUF/resolve/main/model.gguf"
        val ms = "https://www.modelscope.cn/models/unsloth/Qwen3.5-4B-GGUF/resolve/master/model.gguf"

        val domestic = RemoteModelUrls.candidatesFor(hf, ms, preferDomestic = true)
        assertEquals(3, domestic.size)
        assertEquals(ms, domestic[0])
        assertTrue(domestic[1].startsWith("https://hf-mirror.com/"))
        assertEquals(hf, domestic[2])

        val global = RemoteModelUrls.candidatesFor(hf, ms, preferDomestic = false)
        assertEquals(3, global.size)
        assertEquals(hf, global[0])
        assertEquals(ms, global[1])
    }

    @Test
    fun rejectsNonHttpsAndBlankLinks() {
        listOf(
            "",
            "   ",
            "http://example.com/model.gguf",
            "file:///sdcard/model.gguf",
            "https:///missing-host.gguf",
        ).forEach { raw ->
            var failed = false
            try {
                RemoteModelUrls.validateHttps(raw)
            } catch (_: IllegalArgumentException) {
                failed = true
            }
            assertTrue("should reject '$raw'", failed)
        }
    }

    @Test
    fun customModelDerivesNameIdAndValidatesSha() {
        val url = "https://example.com/models/My-Model.Q4_K_M.gguf?download=1"
        val model = RemoteModelUrls.customModel(url, null)
        assertEquals("My-Model.Q4_K_M", model.displayName)
        assertEquals("GGUF", model.quantization)
        assertTrue(model.id.startsWith("custom-"))
        assertEquals(16, model.id.removePrefix("custom-").length)
        assertNull(model.sha256)

        val digest = "a".repeat(64)
        val withSha = RemoteModelUrls.customModel(url, digest)
        assertEquals(digest, withSha.sha256)
        assertEquals(model.id, withSha.id)

        var failed = false
        try {
            RemoteModelUrls.customModel(url, "abc123")
        } catch (_: IllegalArgumentException) {
            failed = true
        }
        assertTrue(failed)
    }

    @Test
    fun fileNameFallsBackWhenUrlHasNoPath() {
        assertEquals("model.gguf", RemoteModelUrls.fileNameFromUrl("https://example.com"))
        assertEquals("Qwen3.5-4B-Q4_K_M.gguf", RemoteModelUrls.fileNameFromUrl(
            "https://huggingface.co/unsloth/Qwen3.5-4B-GGUF/resolve/main/Qwen3.5-4B-Q4_K_M.gguf",
        ))
    }
}
