//! Pure helpers kept free of llama/JNI FFI so they can be unit-tested on a host.

pub fn common_prefix_len(a: &[i32], b: &[i32]) -> usize {
    a.iter()
        .zip(b.iter())
        .take_while(|(left, right)| left == right)
        .count()
}

pub fn effective_cache_name(base_name: &str, backend: i32, n_ctx: u32) -> String {
    format!("{}-b{}-c{}.bin", base_name, backend, n_ctx)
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
    fn cache_name_includes_backend_and_context() {
        assert_eq!(
            effective_cache_name("prompt-m-c.bin", 1, 4096),
            "prompt-m-c.bin-b1-c4096.bin"
        );
    }
}
