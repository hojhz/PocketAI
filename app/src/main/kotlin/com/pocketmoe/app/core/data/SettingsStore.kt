package com.pocketmoe.app.core.data

import android.content.Context

/** Small SharedPreferences wrapper; v0.1 never syncs settings anywhere. */
class SettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("pocketmoe_settings", Context.MODE_PRIVATE)

    var contextSizeOverride: Int
        get() = prefs.getInt("context_size", 0)
        set(v) = prefs.edit().putInt("context_size", v).apply()

    var temperature: Float
        get() = prefs.getFloat("temperature", 0.7f)
        set(v) = prefs.edit().putFloat("temperature", v).apply()

    var repeatPenalty: Float
        get() = prefs.getFloat("repeat_penalty", 1.1f)
        set(v) = prefs.edit().putFloat("repeat_penalty", v).apply()

    var minP: Float
        get() = prefs.getFloat("min_p", 0.05f)
        set(v) = prefs.edit().putFloat("min_p", v).apply()

    /** One stop string per line; empty lines are ignored. */
    var stopStrings: String
        get() = prefs.getString("stop_strings", "") ?: ""
        set(v) = prefs.edit().putString("stop_strings", v).apply()

    /** Keyless web search is opt-in: no query leaves the device unless enabled. */
    var webSearchEnabled: Boolean
        get() = prefs.getBoolean("web_search_enabled", false)
        set(v) = prefs.edit().putBoolean("web_search_enabled", v).apply()

    var topP: Float
        get() = prefs.getFloat("top_p", 0.9f)
        set(v) = prefs.edit().putFloat("top_p", v).apply()

    var maxTokens: Int
        get() = prefs.getInt("max_tokens", 512)
        set(v) = prefs.edit().putInt("max_tokens", v).apply()

    var threadsOverride: Int
        get() = prefs.getInt("threads_override", 0)
        set(v) = prefs.edit().putInt("threads_override", v.coerceIn(0, 4)).apply()

    var systemPrompt: String
        get() = prefs.getString("system_prompt", "") ?: ""
        set(v) = prefs.edit().putString("system_prompt", v).apply()

    var backendPreference: String
        get() = prefs.getString("backend_preference", "auto") ?: "auto"
        set(v) = prefs.edit().putString("backend_preference", v).apply()

    var ttsAutoSpeak: Boolean
        get() = prefs.getBoolean("tts_auto_speak", true)
        set(v) = prefs.edit().putBoolean("tts_auto_speak", v).apply()

    /**
     * Prefer domestic mirrors (ModelScope, hf-mirror, gh-proxy) before the
     * upstream Hugging Face / GitHub host. On by default for faster downloads.
     */
    var downloadUseMirror: Boolean
        get() = prefs.getBoolean("download_use_mirror", true)
        set(v) = prefs.edit().putBoolean("download_use_mirror", v).apply()

    /** Per-model "无限制" (abliterated) variant switch, keyed by base model id. */
    fun isUncensoredEnabled(baseModelId: String): Boolean =
        prefs.getStringSet(KEY_UNCENSORED_MODELS, emptySet())?.contains(baseModelId) == true

    fun setUncensoredEnabled(baseModelId: String, enabled: Boolean) {
        val current = prefs.getStringSet(KEY_UNCENSORED_MODELS, emptySet()).orEmpty().toMutableSet()
        if (enabled) current.add(baseModelId) else current.remove(baseModelId)
        prefs.edit().putStringSet(KEY_UNCENSORED_MODELS, current).apply()
    }

    /** "auto" (follow device RAM tier) or one of DeviceGovernor.PRESET_TIERS. */
    var presetTier: String
        get() = prefs.getString("preset_tier", "auto") ?: "auto"
        set(v) = prefs.edit().putString("preset_tier", v).apply()

    /** Per-tool switches (web search keeps its own opt-in flag above). */
    var calculatorToolEnabled: Boolean
        get() = prefs.getBoolean("tool_calculator_enabled", true)
        set(v) = prefs.edit().putBoolean("tool_calculator_enabled", v).apply()

    var dateTimeToolEnabled: Boolean
        get() = prefs.getBoolean("tool_datetime_enabled", true)
        set(v) = prefs.edit().putBoolean("tool_datetime_enabled", v).apply()

    var knowledgeToolEnabled: Boolean
        get() = prefs.getBoolean("tool_knowledge_enabled", true)
        set(v) = prefs.edit().putBoolean("tool_knowledge_enabled", v).apply()

    /** Experimental MTP (multi-token prediction) speculative decoding. Off by default. */
    var mtpEnabled: Boolean
        get() = prefs.getBoolean("mtp_enabled", false)
        set(v) = prefs.edit().putBoolean("mtp_enabled", v).apply()

    /** Max draft tokens per MTP speculative round; clamped to 1..3. Takes effect on next model load. */
    var mtpDraftMax: Int
        get() = prefs.getInt("mtp_draft_max", 3).coerceIn(1, 3)
        set(v) = prefs.edit().putInt("mtp_draft_max", v.coerceIn(1, 3)).apply()

    /** KV Cache 量化：auto / f16 / q8_0 / q4_0。下次加载模型生效。 */
    var kvCacheMode: String
        get() = prefs.getString("kv_cache_mode", "auto")?.takeIf { it in KV_CACHE_MODES } ?: "auto"
        set(v) = prefs.edit().putString("kv_cache_mode", v.takeIf { it in KV_CACHE_MODES } ?: "auto").apply()

    /** 前缀缓存：同会话 KV 前缀复用 + 每会话磁盘 prompt cache。下次加载模型生效。 */
    var prefixCacheEnabled: Boolean
        get() = prefs.getBoolean("prefix_cache_enabled", true)
        set(v) = prefs.edit().putBoolean("prefix_cache_enabled", v).apply()

    /** 上下文压缩：超预算时把较早消息压缩为提取式摘要而不是直接丢弃。默认开启。 */
    var contextCompressionEnabled: Boolean
        get() = prefs.getBoolean("context_compression_enabled", true)
        set(v) = prefs.edit().putBoolean("context_compression_enabled", v).apply()

    /** Snapshot of all settings for backups; never contains credentials (the app has none). */
    fun exportMap(): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        for ((key, value) in prefs.all) {
            out[key] = when (value) {
                is Set<*> -> value.mapNotNull { it as? String }.sorted()
                is Boolean, is Int, is Long, is Float, is String -> value
                else -> value?.toString()
            }
        }
        return out
    }

    /**
     * Restores a backup settings map. [replace] clears every existing key first
     * (backup "replace" mode); otherwise incoming keys override existing ones.
     * Unknown keys are ignored for forward compatibility.
     */
    fun restoreMap(values: Map<String, Any?>, replace: Boolean) {
        val editor = prefs.edit()
        if (replace) editor.clear()
        for ((key, value) in values) {
            when (key) {
                "context_size", "max_tokens", "threads_override", "mtp_draft_max" -> {
                    val number = (value as? Number)?.toInt() ?: continue
                    editor.putInt(key, number)
                }
                "temperature", "repeat_penalty", "min_p", "top_p" -> {
                    val number = (value as? Number)?.toFloat() ?: continue
                    editor.putFloat(key, number)
                }
                "web_search_enabled", "tts_auto_speak", "download_use_mirror",
                "tool_calculator_enabled", "tool_datetime_enabled",
                "tool_knowledge_enabled", "mtp_enabled",
                "prefix_cache_enabled", "context_compression_enabled" -> {
                    val flag = value as? Boolean ?: continue
                    editor.putBoolean(key, flag)
                }
                "stop_strings", "system_prompt", "backend_preference", "preset_tier", "kv_cache_mode" -> {
                    val text = value as? String ?: continue
                    editor.putString(key, text)
                }
                KEY_UNCENSORED_MODELS -> {
                    val set = (value as? List<*>)?.mapNotNull { it as? String }?.toSet() ?: continue
                    editor.putStringSet(key, set)
                }
                else -> Unit
            }
        }
        editor.apply()
    }

    private companion object {
        const val KEY_UNCENSORED_MODELS = "uncensored_models"
        val KV_CACHE_MODES = setOf("auto", "f16", "q8_0", "q4_0")
    }
}
