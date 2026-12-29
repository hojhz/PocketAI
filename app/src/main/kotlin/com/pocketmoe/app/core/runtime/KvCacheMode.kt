package com.pocketmoe.app.core.runtime

/**
 * KV Cache 量化模式（下次加载模型生效）。
 *
 * - [AUTO]：保持原有行为，CPU 使用 Q8_0，Hexagon/OpenCL 使用 F16；
 * - [F16]：显式关闭量化；
 * - [Q8_0] / [Q4_0]：所有后端都尝试量化 KV cache（启用 Flash Attention）；
 *   若该后端初始化失败，原生层会回退 F16/AUTO 一次。
 */
enum class KvCacheMode(val key: String, val label: String, val nativeCode: Int) {
    AUTO("auto", "自动（CPU Q8_0 / 其它 F16）", 0),
    F16("f16", "F16（关闭量化）", 1),
    Q8_0("q8_0", "Q8_0", 2),
    Q4_0("q4_0", "Q4_0", 3);

    companion object {
        fun fromKey(key: String?): KvCacheMode {
            val normalized = key?.trim()?.lowercase().orEmpty()
            return entries.firstOrNull { it.key == normalized } ?: AUTO
        }

        fun fromNativeCode(code: Int): KvCacheMode =
            entries.firstOrNull { it.nativeCode == code } ?: AUTO
    }
}
