package com.pocketmoe.app.nativebridge

/**
 * Thin JNI surface. Keep this object free of business logic: everything
 * above it talks to RuntimePort instead.
 */
object LlamaJni {
    private val loadError: Throwable? = try {
        System.loadLibrary("pocketmoe_llama")
        null
    } catch (t: Throwable) {
        t
    }

    val isLoaded: Boolean get() = loadError == null

    external fun nativeVersion(): String

    /** Returns a native engine handle, or 0 on failure (see nativeLastError). */
    external fun nativeLoadModel(
        path: String,
        contextSize: Int,
        threads: Int,
        batchSize: Int,
        backend: Int,
        mtpEnabled: Boolean,
        mtpDraftMax: Int,
        kvCacheMode: Int,
        prefixCacheEnabled: Boolean,
    ): Long

    external fun nativeIsBackendAvailable(backend: Int): Boolean

    /** MTP acceptance counters "rounds=,drafts=,accepted=,plain=,paused=", or null if MTP is off. */
    external fun nativeMtpStats(handle: Long): String?

    /** Attaches an mmproj vision projector to an already loaded model. */
    external fun nativeSetMmproj(handle: Long, path: String, threads: Int): Boolean

    /** Formats role/content pairs with the model's chat template, or null on failure. */
    external fun nativeApplyChatTemplate(
        handle: Long,
        roles: Array<String>,
        contents: Array<String>,
        addAssistant: Boolean,
    ): String?

    /** Tokenizes and evaluates the prompt. Returns prompt token count, or negative on error. */
    external fun nativeStartPrompt(
        handle: Long,
        prompt: String,
        temperature: Float,
        topP: Float,
        repeatPenalty: Float,
        minP: Float,
    ): Int

    /** Tokenizes/evaluates a prompt containing the mtmd media marker plus RGB image bytes. */
    external fun nativeStartPromptWithImage(
        handle: Long,
        prompt: String,
        rgb: ByteArray,
        width: Int,
        height: Int,
        temperature: Float,
        topP: Float,
        repeatPenalty: Float,
        minP: Float,
    ): Int

    /** Tokenizes/evaluates a prompt with one mtmd media marker per RGB image. */
    external fun nativeStartPromptWithImages(
        handle: Long,
        prompt: String,
        rgbs: Array<ByteArray>,
        widths: IntArray,
        heights: IntArray,
        temperature: Float,
        topP: Float,
        repeatPenalty: Float,
        minP: Float,
    ): Int

    /** Counts tokens for a prompt (including special tokens) without evaluating it. */
    external fun nativeCountTokens(handle: Long, text: String): Int

    /** Sets the per-model KV prompt cache file; attempts to restore it on a fresh context. */
    external fun nativeSetPromptCachePath(handle: Long, path: String): Boolean

    /** Persists the current KV token prefix for fast restore after app restart. */
    external fun nativeSavePromptCache(handle: Long): Boolean

    /** Releases only the mmproj vision projector while keeping the text session alive. */
    external fun nativeClearMmproj(handle: Long): Boolean

    /**
     * Returns raw UTF-8 bytes for a token, or null for every terminal state.
     * statusOut[0] is 0=token, 1=EOG, 2=cancelled, 3=decode error, 4=closing/invalid.
     */
    external fun nativeNextToken(handle: Long, statusOut: IntArray): ByteArray?

    external fun nativeCancel(handle: Long)

    external fun nativeFree(handle: Long)

    external fun nativeLastError(): String
}
