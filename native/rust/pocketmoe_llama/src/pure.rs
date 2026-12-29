//! Pure helpers kept free of llama/JNI FFI so they can be unit-tested on a host.

// Requested kvCacheMode values exposed over JNI.
pub const KV_MODE_AUTO: i32 = 0;
pub const KV_MODE_F16: i32 = 1;
pub const KV_MODE_Q8_0: i32 = 2;
pub const KV_MODE_Q4_0: i32 = 3;

// ggml tensor type ids for KV cache (mirrors ggml.h).
pub const KV_TYPE_F16: i32 = 1;
pub const KV_TYPE_Q4_0: i32 = 2;
pub const KV_TYPE_Q8_0: i32 = 8;

const CACHE_BACKEND_CPU: i32 = 0;

pub fn common_prefix_len(a: &[i32], b: &[i32]) -> usize {
    a.iter()
        .zip(b.iter())
        .take_while(|(left, right)| left == right)
        .count()
}

/// Picks the ggml KV cache type to try first for a requested mode.
///
/// auto (and any unknown mode) keeps the historical defaults: Q8_0 on CPU and
/// F16 on accelerators. Explicit modes apply to every backend.
pub fn select_kv_type(mode: i32, backend: i32) -> i32 {
    match mode {
        KV_MODE_F16 => KV_TYPE_F16,
        KV_MODE_Q8_0 => KV_TYPE_Q8_0,
        KV_MODE_Q4_0 => KV_TYPE_Q4_0,
        KV_MODE_AUTO => default_kv_type(backend),
        // Unknown modes are treated like auto.
        _ if backend != CACHE_BACKEND_CPU => KV_TYPE_F16,
        _ => KV_TYPE_Q8_0,
    }
}

fn default_kv_type(backend: i32) -> i32 {
    if backend == CACHE_BACKEND_CPU {
        KV_TYPE_Q8_0
    } else {
        KV_TYPE_F16
    }
}

/// Quantized KV caches require flash attention and KQV offload; F16 keeps the
/// llama.cpp defaults.
pub fn kv_type_is_quantized(kv_type: i32) -> bool {
    kv_type == KV_TYPE_Q8_0 || kv_type == KV_TYPE_Q4_0
}

pub fn effective_cache_name(base_name: &str, backend: i32, n_ctx: u32, kv_type: i32) -> String {
    format!("{}-b{}-c{}-k{}.bin", base_name, backend, n_ctx, kv_type)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn common_prefix_stops_at_first_difference() {
        assert_eq!(common_prefix_len(&[1, 2, 3], &[1, 2, 4]), 2);
        assert_eq!(common_prefix_len(&[], &[1]), 0);
        assert_eq!(common_prefix_len(&[1, 2], &[1, 2]), 2);
    }

    #[test]
    fn kv_type_selection_covers_auto_and_explicit_modes() {
        // auto: CPU -> Q8_0, accelerators -> F16.
        assert_eq!(select_kv_type(KV_MODE_AUTO, 0), KV_TYPE_Q8_0);
        assert_eq!(select_kv_type(KV_MODE_AUTO, 1), KV_TYPE_F16);
        assert_eq!(select_kv_type(KV_MODE_AUTO, 2), KV_TYPE_F16);
        // f16: always F16.
        assert_eq!(select_kv_type(KV_MODE_F16, 0), KV_TYPE_F16);
        assert_eq!(select_kv_type(KV_MODE_F16, 1), KV_TYPE_F16);
        assert_eq!(select_kv_type(KV_MODE_F16, 2), KV_TYPE_F16);
        // q8_0: attempted on every backend.
        assert_eq!(select_kv_type(KV_MODE_Q8_0, 0), KV_TYPE_Q8_0);
        assert_eq!(select_kv_type(KV_MODE_Q8_0, 1), KV_TYPE_Q8_0);
        assert_eq!(select_kv_type(KV_MODE_Q8_0, 2), KV_TYPE_Q8_0);
        // q4_0: attempted on every backend.
        assert_eq!(select_kv_type(KV_MODE_Q4_0, 0), KV_TYPE_Q4_0);
        assert_eq!(select_kv_type(KV_MODE_Q4_0, 1), KV_TYPE_Q4_0);
        assert_eq!(select_kv_type(KV_MODE_Q4_0, 2), KV_TYPE_Q4_0);
        // Unknown modes behave like auto.
        assert_eq!(select_kv_type(99, 0), KV_TYPE_Q8_0);
        assert_eq!(select_kv_type(-1, 1), KV_TYPE_F16);
        assert_eq!(select_kv_type(7, 2), KV_TYPE_F16);
    }

    #[test]
    fn only_q8_and_q4_need_flash_attention_override() {
        assert!(!kv_type_is_quantized(KV_TYPE_F16));
        assert!(kv_type_is_quantized(KV_TYPE_Q8_0));
        assert!(kv_type_is_quantized(KV_TYPE_Q4_0));
    }

    #[test]
    fn cache_name_includes_backend_context_and_kv_type() {
        assert_eq!(
            effective_cache_name("prompt-m-c.bin", 1, 4096, KV_TYPE_Q8_0),
            "prompt-m-c.bin-b1-c4096-k8.bin"
        );
        assert_eq!(
            effective_cache_name("prompt-m-c.bin", 0, 2048, KV_TYPE_F16),
            "prompt-m-c.bin-b0-c2048-k1.bin"
        );
        assert_eq!(
            effective_cache_name("prompt-m-c.bin", 2, 4096, KV_TYPE_Q4_0),
            "prompt-m-c.bin-b2-c4096-k2.bin"
        );
        // Same base/backend/context but different KV type -> distinct files.
        assert_ne!(
            effective_cache_name("prompt", 0, 4096, KV_TYPE_Q8_0),
            effective_cache_name("prompt", 0, 4096, KV_TYPE_Q4_0)
        );
    }
}
