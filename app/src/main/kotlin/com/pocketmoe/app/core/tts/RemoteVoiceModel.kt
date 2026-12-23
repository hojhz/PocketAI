package com.pocketmoe.app.core.tts

data class VoiceModelFile(
    val fileName: String,
    val url: String,
    val sizeBytes: Long,
    val sha256: String,
)

/**
 * A downloadable ZipVoice bundle. It is intentionally limited to the pinned
 * upstream files that the desktop fetch script already verifies.
 */
data class RemoteVoiceModel(
    val id: String,
    val displayName: String,
    val description: String,
    val licenseNote: String,
    val archiveFileName: String,
    val vocoderFileName: String,
    val files: List<VoiceModelFile>,
) {
    val totalBytes: Long get() = files.sumOf { it.sizeBytes }
}

object VoiceModelCatalog {
    private const val GITHUB = "https://github.com/k2-fsa/sherpa-onnx/releases/download"
    private const val ARCHIVE_NAME = "sherpa-onnx-zipvoice-distill-fp32-zh-en-emilia.tar.bz2"
    private const val VOCODER_NAME = "vocos_24khz.onnx"

    val zipVoice: RemoteVoiceModel = RemoteVoiceModel(
        id = "zipvoice-distill-fp32-zh-en-emilia",
        displayName = "ZipVoice-Distill FP32（中/英）",
        description = "离线语音合成模型，含 24 kHz vocoder 与示例参考音频；使用 CPU / ONNX Runtime。",
        licenseNote = "ZipVoice Apache-2.0；模型包与 eSpeak NG 数据许可见原发布页",
        archiveFileName = ARCHIVE_NAME,
        vocoderFileName = VOCODER_NAME,
        files = listOf(
            VoiceModelFile(
                fileName = ARCHIVE_NAME,
                url = "$GITHUB/tts-models/$ARCHIVE_NAME",
                sizeBytes = 477_800_463L,
                sha256 = "3b6729d03bf4ba64deeec113048bdbbe55dbc30580b609be76342e0099fd23a8",
            ),
            VoiceModelFile(
                fileName = VOCODER_NAME,
                url = "$GITHUB/vocoder-models/$VOCODER_NAME",
                sizeBytes = 54_157_409L,
                sha256 = "bcb3b970e384161c4d634f0bb9e999ff1c471b34c9bc0b1049a5014065ed3cc0",
            ),
        ),
    )
}
