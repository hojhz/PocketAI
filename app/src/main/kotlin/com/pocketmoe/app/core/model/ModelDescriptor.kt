package com.pocketmoe.app.core.model

/** A user-imported GGUF model. The file stays in app-private storage after SAF import. */
data class ModelDescriptor(
    val id: String,
    val displayName: String,
    val filePath: String,
    val sizeBytes: Long,
    val sha256: String,
    val importedAtEpochMs: Long,
    val architecture: String = "unknown",
    val contextLength: Int = 4096,
    val quantization: String = "unknown",
    val tensorCount: Long = 0,
    /** Optional mmproj vision projector stored next to the model. */
    val mmProjPath: String? = null,
) {
    val sizeMb: Long get() = sizeBytes / (1024 * 1024)
}
