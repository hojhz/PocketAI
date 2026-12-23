package com.pocketmoe.app.core.tts

data class ZipVoiceModelDescriptor(
    val id: String,
    val displayName: String,
    val modelDir: String,
    val encoderPath: String,
    val decoderPath: String,
    val vocoderPath: String,
    val tokensPath: String,
    val lexiconPath: String,
    val referenceAudioPath: String,
    val referenceText: String,
    val sizeBytes: Long,
    val quantization: String,
    val importedAtEpochMs: Long,
)
