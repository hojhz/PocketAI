package com.pocketmoe.app.core.model

import java.net.URI
import java.security.MessageDigest

/**
 * A GGUF model that can be downloaded into app-private storage on explicit
 * user action. Nothing is downloaded or registered automatically.
 *
 * A model may bundle its vision projector (mmproj) as a second file; both are
 * verified and stored together.
 */
data class RemoteModel(
    val id: String,
    val displayName: String,
    val description: String,
    val quantization: String,
    val sizeBytes: Long,
    val url: String,
    val license: String = "许可与条款以原模型卡为准",
    val sha256: String? = null,
    val experimental: Boolean = false,
    val modelScopeUrl: String? = null,
    val mmprojFileName: String? = null,
    val mmprojUrl: String? = null,
    val mmprojModelScopeUrl: String? = null,
    val mmprojSizeBytes: Long = 0L,
    val mmprojSha256: String? = null,
    val uncensoredId: String? = null,
    val uncensored: Boolean = false,
) {
    val totalBytes: Long get() = sizeBytes + mmprojSizeBytes
    val hasVisionProjector: Boolean get() = !mmprojUrl.isNullOrBlank()
}

/**
 * Curated in-app catalog. Entries point at the upstream publisher's GGUF
 * repository; the model weights are never bundled with the APK.
 *
 * Mirror strategy follows MobiInfer: ModelScope is the primary domestic
 * source, Hugging Face / hf-mirror are fallbacks, and the order flips for
 * overseas/global users via the mirror preference setting.
 */
object RemoteModelCatalog {
    private const val HF = "https://huggingface.co"
    private const val MS = "https://www.modelscope.cn/models"
    private const val UNSLOTH_08B = "unsloth/Qwen3.5-0.8B-GGUF"
    private const val UNSLOTH_4B = "unsloth/Qwen3.5-4B-GGUF"
    private const val UNSLOTH_9B = "unsloth/Qwen3.5-9B-GGUF"

    val models: List<RemoteModel> = listOf(
        RemoteModel(
            id = "qwen35-08b-q4km",
            displayName = "Qwen3.5-0.8B Q4_K_M",
            description = "轻量档，适合先验证下载、加载与对话流程；含视觉投影。",
            quantization = "Q4_K_M",
            sizeBytes = 532_517_120L,
            url = "$HF/$UNSLOTH_08B/resolve/6ab461498e2023f6e3c1baea90a8f0fe38ab64d0/Qwen3.5-0.8B-Q4_K_M.gguf",
            license = "Apache-2.0（以模型卡为准）",
            sha256 = "bd258782e35f7f458f8aced1adc053e6e92e89bc735ba3be89d38a06121dc517",
            modelScopeUrl = "$MS/$UNSLOTH_08B/resolve/master/Qwen3.5-0.8B-Q4_K_M.gguf",
            mmprojFileName = "mmproj-F16.gguf",
            mmprojUrl = "$HF/$UNSLOTH_08B/resolve/6ab461498e2023f6e3c1baea90a8f0fe38ab64d0/mmproj-F16.gguf",
            mmprojModelScopeUrl = "$MS/$UNSLOTH_08B/resolve/master/mmproj-F16.gguf",
            mmprojSizeBytes = 204_987_232L,
            mmprojSha256 = "56e4c6cfe73b0c82e3e82bc518d7591997e61d81f723fc41a586f4fa69ea2453",
            uncensoredId = "qwen35-08b-q4km-uncensored",
        ),
        RemoteModel(
            id = "qwen35-4b-q4km",
            displayName = "Qwen3.5-4B Q4_K_M",
            description = "12GB 安全档，默认 4096 上下文，日常对话首推；含视觉投影。",
            quantization = "Q4_K_M",
            sizeBytes = 2740937888L,
            url = "$HF/$UNSLOTH_4B/resolve/e87f176479d0855a907a41277aca2f8ee7a09523/Qwen3.5-4B-Q4_K_M.gguf",
            license = "Apache-2.0（以模型卡为准）",
            sha256 = "00fe7986ff5f6b463e62455821146049db6f9313603938a70800d1fb69ef11a4",
            modelScopeUrl = "$MS/$UNSLOTH_4B/resolve/master/Qwen3.5-4B-Q4_K_M.gguf",
            mmprojFileName = "mmproj-F16.gguf",
            mmprojUrl = "$HF/$UNSLOTH_4B/resolve/e87f176479d0855a907a41277aca2f8ee7a09523/mmproj-F16.gguf",
            mmprojModelScopeUrl = "$MS/$UNSLOTH_4B/resolve/master/mmproj-F16.gguf",
            mmprojSizeBytes = 672_423_616L,
            mmprojSha256 = "cd88edcf8d031894960bb0c9c5b9b7e1fea6ebee02b9f7ce925a00d12891f864",
            uncensoredId = "qwen35-4b-q4km-uncensored",
        ),
        RemoteModel(
            id = "qwen35-9b-q4km",
            displayName = "Qwen3.5-9B Q4_K_M",
            description = "实验档；12GB 设备需限制上下文并验证 OOM 风险；含视觉投影。",
            quantization = "Q4_K_M",
            sizeBytes = 5680522464L,
            url = "$HF/$UNSLOTH_9B/resolve/3885219b6810b007914f3a7950a8d1b469d598a5/Qwen3.5-9B-Q4_K_M.gguf",
            license = "Apache-2.0（以模型卡为准）",
            sha256 = "03b74727a860a56338e042c4420bb3f04b2fec5734175f4cb9fa853daf52b7e8",
            modelScopeUrl = "$MS/$UNSLOTH_9B/resolve/master/Qwen3.5-9B-Q4_K_M.gguf",
            mmprojFileName = "mmproj-F16.gguf",
            mmprojUrl = "$HF/$UNSLOTH_9B/resolve/3885219b6810b007914f3a7950a8d1b469d598a5/mmproj-F16.gguf",
            mmprojModelScopeUrl = "$MS/$UNSLOTH_9B/resolve/master/mmproj-F16.gguf",
            mmprojSizeBytes = 918_166_080L,
            mmprojSha256 = "f70dc3509053962b0d0d3ee8a7eacebf5d60aa560cad78254ae8698516ae029f",
            experimental = true,
            uncensoredId = "qwen35-9b-q4km-uncensored",
        ),
    )

    /**
     * Optional MTP-enabled Qwen3.5 variants (experimental). They keep the
     * same tokenizer and can be paired with the "MTP 投机解码" switch.
     */
    val mtpModels: List<RemoteModel> = listOf(
        RemoteModel(
            id = "qwen35-4b-mtp-q4km",
            displayName = "Qwen3.5-4B MTP Q4_K_M",
            description = "带 MTP 头的 Qwen3.5-4B（unsloth MTP GGUF）；在「设置 → 投机解码」开启后可用。含视觉投影。",
            quantization = "Q4_K_M",
            sizeBytes = 2834975040L,
            url = "$HF/unsloth/Qwen3.5-4B-MTP-GGUF/resolve/86835bf9949e4d14d6860f7910b1340ad4f271a9/Qwen3.5-4B-Q4_K_M.gguf",
            license = "Apache-2.0（以模型卡为准）",
            sha256 = "3874209241c9a397e2f62cd3f70f80fd2dfbf0dfccb6838416bdb48a714e8630",
            mmprojFileName = "mmproj-F16.gguf",
            mmprojUrl = "$HF/unsloth/Qwen3.5-4B-MTP-GGUF/resolve/86835bf9949e4d14d6860f7910b1340ad4f271a9/mmproj-F16.gguf",
            mmprojSizeBytes = 672423488L,
            mmprojSha256 = "d63b1a847fe9cd52e8e1525008cd33703821299f5a9eae40b2865426208767e7",
            experimental = true,
        ),
    )

    private const val HUIHUI_08B = "mradermacher/Huihui-Qwen3.5-0.8B-abliterated-GGUF"
    private const val HUIHUI_4B = "mradermacher/Huihui-Qwen3.5-4B-abliterated-GGUF"
    private const val HUIHUI_9B = "mradermacher/Huihui-Qwen3.5-9B-abliterated-GGUF"

    /** Optional "无限制" (abliterated) variants toggled per base model card. */
    val uncensoredModels: List<RemoteModel> = listOf(
        RemoteModel(
            id = "qwen35-08b-q4km-uncensored",
            displayName = "Qwen3.5-0.8B Q4_K_M · 无限制",
            description = "Huihui-Qwen3.5-0.8B-abliterated 的 GGUF（mradermacher），去限制版本；含视觉投影。",
            quantization = "Q4_K_M",
            sizeBytes = 527_503_840L,
            url = "$HF/$HUIHUI_08B/resolve/main/Huihui-Qwen3.5-0.8B-abliterated.Q4_K_M.gguf",
            license = "Apache-2.0（以模型卡为准）",
            sha256 = "411e0f945a5d57c63f33bcb5bfa4d5c2711d1ce28cb7635201ac0c311a7dfdf0",
            mmprojFileName = "Huihui-Qwen3.5-0.8B-abliterated.mmproj-f16.gguf",
            mmprojUrl = "$HF/$HUIHUI_08B/resolve/main/Huihui-Qwen3.5-0.8B-abliterated.mmproj-f16.gguf",
            mmprojSizeBytes = 204_987_168L,
            mmprojSha256 = "97f83d38af8508f8ea48b6fe10f120773b5a8760616a5c43f0f2d049ed4b3c90",
            uncensored = true,
        ),
        RemoteModel(
            id = "qwen35-4b-q4km-uncensored",
            displayName = "Qwen3.5-4B Q4_K_M · 无限制",
            description = "Huihui-Qwen3.5-4B-abliterated 的 GGUF（mradermacher），去限制版本；含视觉投影。",
            quantization = "Q4_K_M",
            sizeBytes = 2707514688L,
            url = "$HF/$HUIHUI_4B/resolve/main/Huihui-Qwen3.5-4B-abliterated.Q4_K_M.gguf",
            license = "Apache-2.0（以模型卡为准）",
            sha256 = "423f10b6ec2d99c3378143d7cd3b80eb4887b3ed92103103ac59173b404f4f7c",
            mmprojFileName = "Huihui-Qwen3.5-4B-abliterated.mmproj-f16.gguf",
            mmprojUrl = "$HF/$HUIHUI_4B/resolve/main/Huihui-Qwen3.5-4B-abliterated.mmproj-f16.gguf",
            mmprojSizeBytes = 672_423_552L,
            mmprojSha256 = "f14643c11f1e8244c59bca670e2a4c843be4234aa6bb88d0647dae7297798686",
            uncensored = true,
        ),
        RemoteModel(
            id = "qwen35-9b-q4km-uncensored",
            displayName = "Qwen3.5-9B Q4_K_M · 无限制",
            description = "Huihui-Qwen3.5-9B-abliterated 的 GGUF（mradermacher），去限制版本；含视觉投影。",
            quantization = "Q4_K_M",
            sizeBytes = 5627045248L,
            url = "$HF/$HUIHUI_9B/resolve/main/Huihui-Qwen3.5-9B-abliterated.Q4_K_M.gguf",
            license = "Apache-2.0（以模型卡为准）",
            sha256 = "ea1858ef4dc4b648b8dbb44612962a0333e945060dd0545ac0f28d7c4416e4b3",
            mmprojFileName = "Huihui-Qwen3.5-9B-abliterated.mmproj-f16.gguf",
            mmprojUrl = "$HF/$HUIHUI_9B/resolve/main/Huihui-Qwen3.5-9B-abliterated.mmproj-f16.gguf",
            mmprojSizeBytes = 918_166_016L,
            mmprojSha256 = "56f07ff42fc9ab24fc06a93dce5a48fb2dbe08bff1a1c6e519d50af450820148",
            experimental = true,
            uncensored = true,
        ),
    )

    fun find(id: String): RemoteModel? =
        models.firstOrNull { it.id == id }
            ?: uncensoredModels.firstOrNull { it.id == id }
            ?: mtpModels.firstOrNull { it.id == id }
}

object RemoteModelUrls {
    private const val HF_HOST = "huggingface.co"
    private const val MIRROR_HOST = "hf-mirror.com"
    private const val GITHUB_HOST = "github.com"
    private val GITHUB_MIRROR_PREFIXES = listOf(
        "https://gh-proxy.com/",
        "https://ghfast.top/",
        "https://ghproxy.net/",
    )

    fun validateHttps(raw: String): String {
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty()) { "链接不能为空" }
        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            throw IllegalArgumentException("链接格式不正确")
        }
        require(uri.scheme.equals("https", ignoreCase = true)) { "仅支持 HTTPS 链接" }
        require(!uri.host.isNullOrBlank()) { "链接缺少主机名" }
        return uri.toString()
    }

    fun fileNameFromUrl(raw: String): String {
        val uri = try {
            URI(raw.trim())
        } catch (_: Exception) {
            return "model.gguf"
        }
        return uri.path.orEmpty().substringAfterLast('/').substringBefore('?').takeIf { it.isNotBlank() }
            ?: "model.gguf"
    }

    /** Returns the generic mirror URL for Hugging Face or GitHub, if any. */
    fun mirrorOf(raw: String): String? {
        val url = validateHttps(raw)
        val uri = URI(url)
        if (uri.host.equals(GITHUB_HOST, ignoreCase = true)) {
            return GITHUB_MIRROR_PREFIXES.first() + url
        }
        if (!uri.host.equals(HF_HOST, ignoreCase = true)) return null
        return URI(
            uri.scheme,
            uri.userInfo,
            MIRROR_HOST,
            uri.port,
            uri.path,
            uri.query,
            uri.fragment,
        ).toString()
    }

    /**
     * Ordered download candidates: domestic users try ModelScope first, then
     * hf-mirror/gh-proxy, then the upstream URL. Global users try the upstream
     * URL first and keep mirrors as fallbacks.
     */
    fun candidatesFor(
        raw: String,
        modelScopeUrl: String?,
        preferDomestic: Boolean,
    ): List<String> {
        val upstream = validateHttps(raw)
        val mirrors = mutableListOf<String>()
        if (!modelScopeUrl.isNullOrBlank()) {
            runCatching { validateHttps(modelScopeUrl) }.getOrNull()?.let { mirrors += it }
        }
        val upstreamUri = URI(upstream)
        if (upstreamUri.host.equals(GITHUB_HOST, ignoreCase = true)) {
            mirrors += GITHUB_MIRROR_PREFIXES.map { it + upstream }
        } else {
            mirrorOf(upstream)?.let { if (it != upstream) mirrors += it }
        }
        val ordered = if (preferDomestic) mirrors + upstream else listOf(upstream) + mirrors
        return ordered.distinct()
    }

    /** Backward-compatible helper for tests and custom callers. */
    fun candidates(raw: String, useMirror: Boolean): List<String> =
        candidatesFor(raw, modelScopeUrl = null, preferDomestic = useMirror)

    fun customModel(rawUrl: String, sha256: String? = null): RemoteModel {
        val url = validateHttps(rawUrl)
        val expected = sha256?.trim()?.takeIf { it.isNotEmpty() }
        if (expected != null) {
            require(expected.length == 64 && expected.all { it in "0123456789abcdefABCDEF" }) {
                "SHA-256 需为 64 位十六进制"
            }
        }
        val fileName = fileNameFromUrl(url)
        val displayName = fileName.removeSuffix(".gguf").ifBlank { "自定义模型" }
        return RemoteModel(
            id = "custom-" + sha256Hex(url).take(16),
            displayName = displayName,
            description = "从自定义 HTTPS 链接下载的 GGUF。",
            quantization = "GGUF",
            sizeBytes = 0L,
            url = url,
            sha256 = expected,
        )
    }

    fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
