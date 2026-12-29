//! Raw llama.cpp / ggml / bionic FFI declarations.
//!
//! Layouts come from the pinned source headers under
//! native/llama/llama.cpp (see LLAMA_PIN.json) and were verified on the host
//! with the NDK clang record-layout dump (tools/probe.cpp -> tools/layouts.txt):
//!
//!   llama_model_params (80 bytes)
//!     0 devices, 8 tensor_buft_overrides, 16 n_gpu_layers, 20 split_mode,
//!     24 load_mode, 28 lazy_mode, 32 main_gpu, 40 tensor_split,
//!     48 progress_callback, 56 progress_callback_user_data, 64 kv_overrides,
//!     72 vocab_only, 73 check_tensors, 74 use_extra_bufts, 75 no_host,
//!     76 no_alloc, 77 load_mtp
//!   llama_context_params (184 bytes)
//!     0 n_ctx, 4 n_batch, 8 n_ubatch, 12 n_seq_max, 16 n_rs_seq,
//!     20 n_outputs_max, 24 n_outputs_max_per_seq, 28 n_threads,
//!     32 n_threads_batch, 36 ctx_type, 40 rope_scaling_type,
//!     44 pooling_type, 48 attention_type, 52 flash_attn_type,
//!     56 rope_freq_base, 60 rope_freq_scale, 64 yarn_ext_factor,
//!     68 yarn_attn_factor, 72 yarn_beta_fast, 76 yarn_beta_slow,
//!     80 yarn_orig_ctx, 88 cb_eval, 96 cb_eval_user_data, 104 type_k,
//!     108 type_v, 112 moe_cache_size, 120 moe_cache_cpu_share,
//!     128 kv_offload_dir, 136 abort_callback, 144 abort_callback_data,
//!     152 embeddings, 153 offload_kqv, 154 no_perf, 155 op_offload,
//!     156 swa_full, 157 kv_unified, 160 samplers, 168 n_samplers,
//!     176 ctx_other
//!   llama_sampler_chain_params (1 byte)
//!     0 no_perf
//!   llama_chat_message (16 bytes)
//!     0 role, 8 content
//!
//! The const assertions at the bottom of this file lock those numbers in.

#![allow(non_camel_case_types)]
#![allow(non_snake_case)]

use core::ffi::{c_char, c_int, c_void};
use core::mem;
use core::ptr;
use std::ffi::CStr;
use std::sync::atomic::{AtomicPtr, Ordering};
use std::sync::{Once, OnceLock};

pub const BACKEND_CPU: i32 = 0;
pub const BACKEND_HEXAGON: i32 = 1;
pub const BACKEND_OPENCL: i32 = 2;

pub const GGML_BACKEND_DEVICE_TYPE_CPU: c_int = 0;
pub const GGML_TYPE_F16: c_int = 1;
pub const GGML_TYPE_Q4_0: c_int = 2;
pub const GGML_TYPE_Q8_0: c_int = 8;
pub const LLAMA_FLASH_ATTN_TYPE_AUTO: c_int = -1;
pub const LLAMA_FLASH_ATTN_TYPE_ENABLED: c_int = 1;

// pure.rs mirrors these ggml type ids for its FFI-free KV cache planner.
const _: () = {
    assert!(GGML_TYPE_F16 == crate::pure::KV_TYPE_F16);
    assert!(GGML_TYPE_Q4_0 == crate::pure::KV_TYPE_Q4_0);
    assert!(GGML_TYPE_Q8_0 == crate::pure::KV_TYPE_Q8_0);
};

/// llama.h: enum llama_process_type { LLAMA_PROCESS_TYPE_ENCODE, LLAMA_PROCESS_TYPE_DECODE }.
/// So DECODE is 1 in the pinned headers (not 0).
pub const LLAMA_PROCESS_TYPE_DECODE: c_int = 1;

/// llama.h: #define LLAMA_DEFAULT_SEED 0xFFFFFFFF (uint32_t seed).
pub const LLAMA_DEFAULT_SEED: u32 = 0xFFFF_FFFF;

// bionic dlfcn.h values for aarch64 (__LP64__ branch):
// RTLD_DEFAULT = (void*)0, RTLD_NOW = 0x2, RTLD_LOCAL = 0.
pub const RTLD_DEFAULT: *mut c_void = ptr::null_mut();
pub const RTLD_NOW: c_int = 0x0002;
pub const RTLD_LOCAL: c_int = 0;

// ---------------------------------------------------------------------------
// Opaque handle types
// ---------------------------------------------------------------------------

#[repr(C)]
pub struct llama_model {
    _private: [u8; 0],
}

#[repr(C)]
pub struct llama_context {
    _private: [u8; 0],
}

#[repr(C)]
pub struct llama_vocab {
    _private: [u8; 0],
}

#[repr(C)]
pub struct mtmd_context {
    _private: [u8; 0],
}

#[repr(C)]
pub struct mtmd_bitmap {
    _private: [u8; 0],
}

#[repr(C)]
pub struct mtmd_input_chunks {
    _private: [u8; 0],
}

#[repr(C)]
pub struct llama_sampler {
    _private: [u8; 0],
}

#[repr(C)]
pub struct llama_batch_ext {
    _private: [u8; 0],
}

#[repr(C)]
pub struct llama_memory_i {
    _private: [u8; 0],
}

#[repr(C)]
pub struct ggml_backend_device {
    _private: [u8; 0],
}

pub type llama_pos = i32;
pub type llama_token = i32;
pub type llama_seq_id = i32;
pub type llama_memory_t = *mut llama_memory_i;
pub type ggml_backend_dev_t = *mut ggml_backend_device;

// ---------------------------------------------------------------------------
// By-value C structs (layout verified against clang record dump)
// ---------------------------------------------------------------------------

pub type LlamaProgressCallback = Option<unsafe extern "C" fn(f32, *mut c_void) -> bool>;
pub type GgmlAbortCallback = Option<unsafe extern "C" fn(*mut c_void) -> bool>;

#[repr(C)]
#[derive(Clone, Copy)]
pub struct llama_model_params {
    pub devices: *mut ggml_backend_dev_t,
    pub tensor_buft_overrides: *const c_void,
    pub n_gpu_layers: i32,
    pub split_mode: c_int,
    pub load_mode: c_int,
    pub lazy_mode: c_int,
    pub main_gpu: i32,
    pub tensor_split: *const f32,
    pub progress_callback: LlamaProgressCallback,
    pub progress_callback_user_data: *mut c_void,
    pub kv_overrides: *const c_void,
    pub vocab_only: bool,
    pub check_tensors: bool,
    pub use_extra_bufts: bool,
    pub no_host: bool,
    pub no_alloc: bool,
    pub load_mtp: bool,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct llama_context_params {
    pub n_ctx: u32,
    pub n_batch: u32,
    pub n_ubatch: u32,
    pub n_seq_max: u32,
    pub n_rs_seq: u32,
    pub n_outputs_max: u32,
    pub n_outputs_max_per_seq: u32,
    pub n_threads: i32,
    pub n_threads_batch: i32,
    pub ctx_type: c_int,
    pub rope_scaling_type: c_int,
    pub pooling_type: c_int,
    pub attention_type: c_int,
    pub flash_attn_type: c_int,
    pub rope_freq_base: f32,
    pub rope_freq_scale: f32,
    pub yarn_ext_factor: f32,
    pub yarn_attn_factor: f32,
    pub yarn_beta_fast: f32,
    pub yarn_beta_slow: f32,
    pub yarn_orig_ctx: u32,
    pub cb_eval: *const c_void,
    pub cb_eval_user_data: *mut c_void,
    pub type_k: c_int,
    pub type_v: c_int,
    pub moe_cache_size: usize,
    pub moe_cache_cpu_share: f32,
    pub kv_offload_dir: *const c_char,
    pub abort_callback: GgmlAbortCallback,
    pub abort_callback_data: *mut c_void,
    pub embeddings: bool,
    pub offload_kqv: bool,
    pub no_perf: bool,
    pub op_offload: bool,
    pub swa_full: bool,
    pub kv_unified: bool,
    pub samplers: *mut c_void,
    pub n_samplers: usize,
    pub ctx_other: *mut llama_context,
}

/// A non-owning view of one or more contiguous embedding rows; mirrors
/// `struct llama_embd` from llama.h.
#[repr(C)]
#[derive(Clone, Copy)]
pub struct llama_embd {
    pub data: *const f32,
    pub n_rows: usize,
    pub n_embd: usize,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct llama_sampler_chain_params {
    pub no_perf: bool,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct llama_chat_message {
    pub role: *const c_char,
    pub content: *const c_char,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct mtmd_context_params {
    pub use_gpu: bool,
    pub device: ggml_backend_dev_t,
    pub print_timings: bool,
    pub n_threads: c_int,
    pub image_marker: *const c_char,
    pub media_marker: *const c_char,
    pub flash_attn_type: c_int,
    pub warmup: bool,
    pub image_min_tokens: c_int,
    pub image_max_tokens: c_int,
    pub cb_eval: *const c_void,
    pub cb_eval_user_data: *mut c_void,
    pub batch_max_tokens: i32,
    pub progress_callback: *const c_void,
    pub progress_callback_user_data: *mut c_void,
}

#[repr(C)]
pub struct mtmd_input_text {
    pub text: *const c_char,
    pub text_len: usize,
    pub add_special: bool,
    pub parse_special: bool,
}

const _: () = {
    assert!(mem::size_of::<llama_model_params>() == 80);
    assert!(mem::offset_of!(llama_model_params, devices) == 0);
    assert!(mem::offset_of!(llama_model_params, tensor_buft_overrides) == 8);
    assert!(mem::offset_of!(llama_model_params, n_gpu_layers) == 16);
    assert!(mem::offset_of!(llama_model_params, split_mode) == 20);
    assert!(mem::offset_of!(llama_model_params, load_mode) == 24);
    assert!(mem::offset_of!(llama_model_params, lazy_mode) == 28);
    assert!(mem::offset_of!(llama_model_params, main_gpu) == 32);
    assert!(mem::offset_of!(llama_model_params, tensor_split) == 40);
    assert!(mem::offset_of!(llama_model_params, progress_callback) == 48);
    assert!(mem::offset_of!(llama_model_params, progress_callback_user_data) == 56);
    assert!(mem::offset_of!(llama_model_params, kv_overrides) == 64);
    assert!(mem::offset_of!(llama_model_params, vocab_only) == 72);
    assert!(mem::offset_of!(llama_model_params, check_tensors) == 73);
    assert!(mem::offset_of!(llama_model_params, use_extra_bufts) == 74);
    assert!(mem::offset_of!(llama_model_params, no_host) == 75);
    assert!(mem::offset_of!(llama_model_params, no_alloc) == 76);
    assert!(mem::offset_of!(llama_model_params, load_mtp) == 77);
};

const _: () = {
    assert!(mem::size_of::<mtmd_context_params>() == 96);
    assert!(mem::offset_of!(mtmd_context_params, use_gpu) == 0);
    assert!(mem::offset_of!(mtmd_context_params, device) == 8);
    assert!(mem::offset_of!(mtmd_context_params, print_timings) == 16);
    assert!(mem::offset_of!(mtmd_context_params, n_threads) == 20);
    assert!(mem::offset_of!(mtmd_context_params, image_marker) == 24);
    assert!(mem::offset_of!(mtmd_context_params, media_marker) == 32);
    assert!(mem::offset_of!(mtmd_context_params, flash_attn_type) == 40);
    assert!(mem::offset_of!(mtmd_context_params, warmup) == 44);
    assert!(mem::offset_of!(mtmd_context_params, image_min_tokens) == 48);
    assert!(mem::offset_of!(mtmd_context_params, image_max_tokens) == 52);
    assert!(mem::offset_of!(mtmd_context_params, cb_eval) == 56);
    assert!(mem::offset_of!(mtmd_context_params, cb_eval_user_data) == 64);
    assert!(mem::offset_of!(mtmd_context_params, batch_max_tokens) == 72);
    assert!(mem::offset_of!(mtmd_context_params, progress_callback) == 80);
    assert!(mem::offset_of!(mtmd_context_params, progress_callback_user_data) == 88);
    assert!(mem::size_of::<mtmd_input_text>() == 24);
    assert!(mem::offset_of!(mtmd_input_text, text) == 0);
    assert!(mem::offset_of!(mtmd_input_text, text_len) == 8);
    assert!(mem::offset_of!(mtmd_input_text, add_special) == 16);
    assert!(mem::offset_of!(mtmd_input_text, parse_special) == 17);
};

const _: () = {
    assert!(mem::size_of::<llama_context_params>() == 184);
    assert!(mem::offset_of!(llama_context_params, n_ctx) == 0);
    assert!(mem::offset_of!(llama_context_params, n_batch) == 4);
    assert!(mem::offset_of!(llama_context_params, n_ubatch) == 8);
    assert!(mem::offset_of!(llama_context_params, n_seq_max) == 12);
    assert!(mem::offset_of!(llama_context_params, n_rs_seq) == 16);
    assert!(mem::offset_of!(llama_context_params, n_outputs_max) == 20);
    assert!(mem::offset_of!(llama_context_params, n_outputs_max_per_seq) == 24);
    assert!(mem::offset_of!(llama_context_params, n_threads) == 28);
    assert!(mem::offset_of!(llama_context_params, n_threads_batch) == 32);
    assert!(mem::offset_of!(llama_context_params, ctx_type) == 36);
    assert!(mem::offset_of!(llama_context_params, rope_scaling_type) == 40);
    assert!(mem::offset_of!(llama_context_params, pooling_type) == 44);
    assert!(mem::offset_of!(llama_context_params, attention_type) == 48);
    assert!(mem::offset_of!(llama_context_params, flash_attn_type) == 52);
    assert!(mem::offset_of!(llama_context_params, rope_freq_base) == 56);
    assert!(mem::offset_of!(llama_context_params, rope_freq_scale) == 60);
    assert!(mem::offset_of!(llama_context_params, yarn_ext_factor) == 64);
    assert!(mem::offset_of!(llama_context_params, yarn_attn_factor) == 68);
    assert!(mem::offset_of!(llama_context_params, yarn_beta_fast) == 72);
    assert!(mem::offset_of!(llama_context_params, yarn_beta_slow) == 76);
    assert!(mem::offset_of!(llama_context_params, yarn_orig_ctx) == 80);
    assert!(mem::offset_of!(llama_context_params, cb_eval) == 88);
    assert!(mem::offset_of!(llama_context_params, cb_eval_user_data) == 96);
    assert!(mem::offset_of!(llama_context_params, type_k) == 104);
    assert!(mem::offset_of!(llama_context_params, type_v) == 108);
    assert!(mem::offset_of!(llama_context_params, moe_cache_size) == 112);
    assert!(mem::offset_of!(llama_context_params, moe_cache_cpu_share) == 120);
    assert!(mem::offset_of!(llama_context_params, kv_offload_dir) == 128);
    assert!(mem::offset_of!(llama_context_params, abort_callback) == 136);
    assert!(mem::offset_of!(llama_context_params, abort_callback_data) == 144);
    assert!(mem::offset_of!(llama_context_params, embeddings) == 152);
    assert!(mem::offset_of!(llama_context_params, offload_kqv) == 153);
    assert!(mem::offset_of!(llama_context_params, no_perf) == 154);
    assert!(mem::offset_of!(llama_context_params, op_offload) == 155);
    assert!(mem::offset_of!(llama_context_params, swa_full) == 156);
    assert!(mem::offset_of!(llama_context_params, kv_unified) == 157);
    assert!(mem::offset_of!(llama_context_params, samplers) == 160);
    assert!(mem::offset_of!(llama_context_params, n_samplers) == 168);
    assert!(mem::offset_of!(llama_context_params, ctx_other) == 176);
};

const _: () = {
    assert!(mem::size_of::<llama_sampler_chain_params>() == 1);
    assert!(mem::offset_of!(llama_sampler_chain_params, no_perf) == 0);
    assert!(mem::size_of::<llama_chat_message>() == 16);
    assert!(mem::offset_of!(llama_chat_message, role) == 0);
    assert!(mem::offset_of!(llama_chat_message, content) == 8);
};

// ---------------------------------------------------------------------------
// bionic dlfcn / libc declarations
// ---------------------------------------------------------------------------

#[repr(C)]
pub struct Dl_info {
    pub dli_fname: *const c_char,
    pub dli_fbase: *mut c_void,
    pub dli_sname: *const c_char,
    pub dli_saddr: *mut c_void,
}

#[link(name = "dl")]
extern "C" {
    pub fn dlopen(filename: *const c_char, flag: c_int) -> *mut c_void;
    pub fn dlsym(handle: *mut c_void, symbol: *const c_char) -> *mut c_void;
    pub fn dladdr(addr: *const c_void, info: *mut Dl_info) -> c_int;
}

extern "C" {
    pub fn setenv(name: *const c_char, value: *const c_char, overwrite: c_int) -> c_int;
    pub fn getenv(name: *const c_char) -> *mut c_char;
}

// ---------------------------------------------------------------------------
// llama.cpp API (linked against libllama.so)
// ---------------------------------------------------------------------------

#[link(name = "llama")]
extern "C" {
    pub fn llama_backend_init();
    pub fn llama_version() -> *const c_char;

    pub fn llama_model_default_params() -> llama_model_params;
    pub fn llama_context_default_params() -> llama_context_params;
    pub fn llama_sampler_chain_default_params() -> llama_sampler_chain_params;

    pub fn llama_model_load_from_file(
        path_model: *const c_char,
        params: llama_model_params,
    ) -> *mut llama_model;
    pub fn llama_init_from_model(
        model: *mut llama_model,
        params: llama_context_params,
    ) -> *mut llama_context;
    pub fn llama_model_free(model: *mut llama_model);
    pub fn llama_free(ctx: *mut llama_context);

    pub fn llama_model_get_vocab(model: *const llama_model) -> *const llama_vocab;
    pub fn llama_model_chat_template(
        model: *const llama_model,
        name: *const c_char,
    ) -> *const c_char;
    pub fn llama_chat_apply_template(
        tmpl: *const c_char,
        chat: *const llama_chat_message,
        n_msg: usize,
        add_ass: bool,
        buf: *mut c_char,
        length: i32,
    ) -> i32;

    pub fn llama_n_ctx(ctx: *const llama_context) -> u32;
    pub fn llama_n_batch(ctx: *const llama_context) -> u32;
    pub fn llama_model_n_layer_nextn(model: *const llama_model) -> i32;
    pub fn llama_model_n_embd_nextn(model: *const llama_model) -> i32;
    pub fn llama_set_embeddings_nextn(ctx: *mut llama_context, value: bool, masked: bool);
    pub fn llama_get_embeddings_nextn_ith(ctx: *mut llama_context, i: i32) -> *mut f32;
    pub fn llama_get_logits_ith(ctx: *mut llama_context, i: i32) -> *mut f32;
    pub fn llama_tokenize(
        vocab: *const llama_vocab,
        text: *const c_char,
        text_len: i32,
        tokens: *mut llama_token,
        n_tokens_max: i32,
        add_special: bool,
        parse_special: bool,
    ) -> i32;
    pub fn llama_token_to_piece(
        vocab: *const llama_vocab,
        token: llama_token,
        buf: *mut c_char,
        length: i32,
        lstrip: i32,
        special: bool,
    ) -> i32;
    pub fn llama_vocab_is_eog(vocab: *const llama_vocab, token: llama_token) -> bool;
    pub fn llama_vocab_n_tokens(vocab: *const llama_vocab) -> i32;

    pub fn llama_batch_ext_init(ctx: *mut llama_context) -> *mut llama_batch_ext;
    pub fn llama_batch_ext_add_token(
        batch: *mut llama_batch_ext,
        seq_id: llama_seq_id,
        id: llama_token,
    ) -> i32;
    pub fn llama_batch_ext_set_pos(
        batch: *mut llama_batch_ext,
        idx: i32,
        pos: *const llama_pos,
    ) -> bool;
    pub fn llama_batch_ext_set_output_logits(
        batch: *mut llama_batch_ext,
        idx: i32,
        value: bool,
    ) -> bool;
    pub fn llama_batch_ext_set_embd_state(
        batch: *mut llama_batch_ext,
        idx: i32,
        embd: llama_embd,
    ) -> bool;
    pub fn llama_batch_ext_clear(batch: *mut llama_batch_ext);
    pub fn llama_batch_ext_free(batch: *mut llama_batch_ext);
    pub fn llama_process(
        ctx: *mut llama_context,
        process_type: c_int,
        batch: *mut llama_batch_ext,
    ) -> i32;

    pub fn llama_sampler_chain_init(params: llama_sampler_chain_params) -> *mut llama_sampler;
    pub fn llama_sampler_chain_add(chain: *mut llama_sampler, smpl: *mut llama_sampler);
    pub fn llama_sampler_init_greedy() -> *mut llama_sampler;
    pub fn llama_sampler_init_top_p(p: f32, min_keep: usize) -> *mut llama_sampler;
    pub fn llama_sampler_init_min_p(p: f32, min_keep: usize) -> *mut llama_sampler;
    pub fn llama_sampler_init_penalties(
        n_vocab: i32,
        penalty_last_n: i32,
        penalty_repeat: f32,
        penalty_freq: f32,
        penalty_present: f32,
    ) -> *mut llama_sampler;
    pub fn llama_sampler_init_temp(t: f32) -> *mut llama_sampler;
    pub fn llama_sampler_init_dist(seed: u32) -> *mut llama_sampler;
    pub fn llama_sampler_sample(
        smpl: *mut llama_sampler,
        ctx: *mut llama_context,
        idx: i32,
    ) -> llama_token;
    pub fn llama_sampler_free(smpl: *mut llama_sampler);

    pub fn llama_get_memory(ctx: *const llama_context) -> llama_memory_t;
    pub fn llama_memory_clear(mem: llama_memory_t, data: bool);
    pub fn llama_state_seq_save_file(
        ctx: *mut llama_context,
        filepath: *const c_char,
        seq_id: llama_seq_id,
        tokens: *const llama_token,
        n_token_count: usize,
    ) -> usize;
    pub fn llama_state_seq_load_file(
        ctx: *mut llama_context,
        filepath: *const c_char,
        dest_seq_id: llama_seq_id,
        tokens_out: *mut llama_token,
        n_token_capacity: usize,
        n_token_count_out: *mut usize,
    ) -> usize;
    pub fn llama_memory_seq_rm(
        mem: llama_memory_t,
        seq_id: llama_seq_id,
        p0: llama_pos,
        p1: llama_pos,
    ) -> bool;
}

// ---------------------------------------------------------------------------
// libmtmd API (multimodal projector / OCR, linked against libmtmd.so)
// ---------------------------------------------------------------------------

#[link(name = "mtmd")]
extern "C" {
    pub fn mtmd_context_params_default() -> mtmd_context_params;
    pub fn mtmd_init_from_file(
        mmproj_fname: *const c_char,
        text_model: *const llama_model,
        ctx_params: mtmd_context_params,
    ) -> *mut mtmd_context;
    pub fn mtmd_free(ctx: *mut mtmd_context);
    pub fn mtmd_get_marker(ctx: *const mtmd_context) -> *const c_char;
    pub fn mtmd_support_vision(ctx: *const mtmd_context) -> bool;
    pub fn mtmd_bitmap_init(
        nx: u32,
        ny: u32,
        data: *const u8,
    ) -> *mut mtmd_bitmap;
    pub fn mtmd_bitmap_free(bitmap: *mut mtmd_bitmap);
    pub fn mtmd_input_chunks_init() -> *mut mtmd_input_chunks;
    pub fn mtmd_input_chunks_free(chunks: *mut mtmd_input_chunks);
    pub fn mtmd_tokenize(
        ctx: *const mtmd_context,
        output: *mut mtmd_input_chunks,
        text: *const mtmd_input_text,
        bitmaps: *const *const mtmd_bitmap,
        n_bitmaps: usize,
    ) -> i32;
    pub fn mtmd_helper_eval_chunks(
        ctx: *mut mtmd_context,
        lctx: *mut llama_context,
        chunks: *const mtmd_input_chunks,
        n_past: llama_pos,
        seq_id: llama_seq_id,
        n_batch: i32,
        logits_last: bool,
        new_n_past: *mut llama_pos,
    ) -> i32;
    pub fn mtmd_helper_get_n_tokens(chunks: *const mtmd_input_chunks) -> usize;
}

// ---------------------------------------------------------------------------
// Backend device inspection (resolved through dlsym, like the C++ bridge)
// ---------------------------------------------------------------------------

type BackendDevCountFn = unsafe extern "C" fn() -> usize;
type BackendDevGetFn = unsafe extern "C" fn(usize) -> ggml_backend_dev_t;
type BackendDevNameFn = unsafe extern "C" fn(ggml_backend_dev_t) -> *const c_char;
type BackendDevDescriptionFn = unsafe extern "C" fn(ggml_backend_dev_t) -> *const c_char;
type BackendDevTypeFn = unsafe extern "C" fn(ggml_backend_dev_t) -> c_int;

#[derive(Clone, Copy)]
struct BackendInspectionApi {
    dev_count: Option<BackendDevCountFn>,
    dev_get: Option<BackendDevGetFn>,
    dev_name: Option<BackendDevNameFn>,
    dev_description: Option<BackendDevDescriptionFn>,
    dev_type: Option<BackendDevTypeFn>,
}

impl BackendInspectionApi {
    fn complete(&self) -> bool {
        self.dev_count.is_some()
            && self.dev_get.is_some()
            && self.dev_name.is_some()
            && self.dev_description.is_some()
            && self.dev_type.is_some()
    }
}

static BACKEND_ONCE: Once = Once::new();
static BACKEND_API: OnceLock<BackendInspectionApi> = OnceLock::new();

static G_GGML_HANDLE: AtomicPtr<c_void> = AtomicPtr::new(ptr::null_mut());
static G_GGML_BASE_HANDLE: AtomicPtr<c_void> = AtomicPtr::new(ptr::null_mut());
static G_LLAMA_HANDLE: AtomicPtr<c_void> = AtomicPtr::new(ptr::null_mut());

unsafe fn resolve_symbol_as<T: Copy>(symbol: &[u8]) -> Option<T> {
    let resolved = resolve_platform_symbol(symbol.as_ptr() as *const c_char);
    if resolved.is_null() {
        None
    } else {
        debug_assert_eq!(mem::size_of::<T>(), mem::size_of::<*mut c_void>());
        Some(mem::transmute_copy::<*mut c_void, T>(&resolved))
    }
}

unsafe fn resolve_platform_symbol(symbol: *const c_char) -> *mut c_void {
    let resolved = dlsym(RTLD_DEFAULT, symbol);
    if !resolved.is_null() {
        return resolved;
    }

    let candidates: [(*const c_char, &AtomicPtr<c_void>); 3] = [
        (b"libggml.so\0".as_ptr() as *const c_char, &G_GGML_HANDLE),
        (
            b"libggml-base.so\0".as_ptr() as *const c_char,
            &G_GGML_BASE_HANDLE,
        ),
        (b"libllama.so\0".as_ptr() as *const c_char, &G_LLAMA_HANDLE),
    ];
    for (library, handle_slot) in candidates {
        let mut handle = handle_slot.load(Ordering::Acquire);
        if handle.is_null() {
            handle = dlopen(library, RTLD_NOW | RTLD_LOCAL);
            if !handle.is_null() {
                handle_slot.store(handle, Ordering::Release);
            }
        }
        if !handle.is_null() {
            let resolved = dlsym(handle, symbol);
            if !resolved.is_null() {
                return resolved;
            }
        }
    }
    ptr::null_mut()
}

unsafe fn backend_inspection_api() -> BackendInspectionApi {
    *BACKEND_API.get_or_init(|| BackendInspectionApi {
        dev_count: resolve_symbol_as::<BackendDevCountFn>(b"ggml_backend_dev_count\0"),
        dev_get: resolve_symbol_as::<BackendDevGetFn>(b"ggml_backend_dev_get\0"),
        dev_name: resolve_symbol_as::<BackendDevNameFn>(b"ggml_backend_dev_name\0"),
        dev_description: resolve_symbol_as::<BackendDevDescriptionFn>(
            b"ggml_backend_dev_description\0",
        ),
        dev_type: resolve_symbol_as::<BackendDevTypeFn>(b"ggml_backend_dev_type\0"),
    })
}

pub unsafe fn ensure_backends_initialized() {
    BACKEND_ONCE.call_once(|| {
        llama_backend_init();
    });
}

/// Mirrors C++ `starts_with(const char *, const char *)` (prefix is a literal).
unsafe fn cstr_bytes<'a>(value: *const c_char) -> Option<&'a [u8]> {
    if value.is_null() {
        None
    } else {
        Some(CStr::from_ptr(value).to_bytes())
    }
}

unsafe fn cstr_starts_with(value: *const c_char, prefix: &[u8]) -> bool {
    match cstr_bytes(value) {
        Some(bytes) => bytes.starts_with(prefix),
        None => false,
    }
}

unsafe fn cstr_equals(value: *const c_char, expected: &[u8]) -> bool {
    match cstr_bytes(value) {
        Some(bytes) => bytes == expected,
        None => false,
    }
}

unsafe fn is_hexagon_device(api: &BackendInspectionApi, device: ggml_backend_dev_t) -> bool {
    if device.is_null() {
        return false;
    }
    let name = (api.dev_name.unwrap())(device);
    let description = (api.dev_description.unwrap())(device);
    cstr_bytes(name).is_some()
        && cstr_bytes(description).is_some()
        && cstr_starts_with(name, b"HTP")
        && cstr_equals(description, b"Hexagon")
}

unsafe fn find_hexagon_device(api: &BackendInspectionApi) -> ggml_backend_dev_t {
    let mut prefixed: ggml_backend_dev_t = ptr::null_mut();
    let device_count = (api.dev_count.unwrap())();
    for i in 0..device_count {
        let device = (api.dev_get.unwrap())(i);
        if !is_hexagon_device(api, device) {
            continue;
        }
        let name = (api.dev_name.unwrap())(device);
        if cstr_equals(name, b"HTP0") {
            return device;
        }
        if prefixed.is_null() && cstr_starts_with(name, b"HTP0:") {
            prefixed = device;
        }
    }
    prefixed
}

pub unsafe fn find_backend_device(backend: i32, error: &mut String) -> ggml_backend_dev_t {
    ensure_backends_initialized();
    let api = backend_inspection_api();
    if !api.complete() {
        *error = "failed to resolve ggml backend inspection API".to_string();
        return ptr::null_mut();
    }

    if backend == BACKEND_CPU {
        let device_count = (api.dev_count.unwrap())();
        for i in 0..device_count {
            let device = (api.dev_get.unwrap())(i);
            if device.is_null() {
                continue;
            }
            let name = (api.dev_name.unwrap())(device);
            if (api.dev_type.unwrap())(device) == GGML_BACKEND_DEVICE_TYPE_CPU
                && cstr_equals(name, b"CPU")
            {
                return device;
            }
        }
        *error = "CPU backend is unavailable".to_string();
        return ptr::null_mut();
    }

    if backend == BACKEND_HEXAGON {
        let device = find_hexagon_device(&api);
        if device.is_null() {
            *error = "Hexagon HTP0 backend is unavailable".to_string();
        }
        return device;
    }

    if backend == BACKEND_OPENCL {
        let device_count = (api.dev_count.unwrap())();
        for i in 0..device_count {
            let device = (api.dev_get.unwrap())(i);
            if device.is_null() {
                continue;
            }
            let name = (api.dev_name.unwrap())(device);
            if cstr_equals(name, b"GPUOpenCL") {
                return device;
            }
        }
        *error = "OpenCL GPUOpenCL backend is unavailable".to_string();
        return ptr::null_mut();
    }

    *error = format!(
        "unsupported backend id {} (expected 0=CPU, 1=Hexagon, 2=OpenCL)",
        backend
    );
    ptr::null_mut()
}

/// Mirrors C++ `configure_native_environment`.
pub unsafe fn configure_native_environment() {
    let mut info: Dl_info = mem::zeroed();
    let addr = configure_native_environment as *const () as *const c_void;
    if dladdr(addr, &mut info) == 0 || info.dli_fname.is_null() {
        return;
    }

    let module_path = CStr::from_ptr(info.dli_fname).to_bytes();
    let separator = match module_path.iter().rposition(|&b| b == b'/') {
        Some(index) => index,
        None => return,
    };
    let module_dir: &[u8] = if separator == 0 {
        b"/"
    } else {
        &module_path[..separator]
    };

    let mut module_dir_c = Vec::with_capacity(module_dir.len() + 1);
    module_dir_c.extend_from_slice(module_dir);
    module_dir_c.push(0);
    let dir_ptr = module_dir_c.as_ptr() as *const c_char;

    setenv(
        b"ADSP_LIBRARY_PATH\0".as_ptr() as *const c_char,
        dir_ptr,
        1,
    );
    setenv(
        b"CDSP_LIBRARY_PATH\0".as_ptr() as *const c_char,
        dir_ptr,
        1,
    );
    setenv(
        b"GGML_HEXAGON_LIBHTP_DIR\0".as_ptr() as *const c_char,
        dir_ptr,
        1,
    );

    let power_mode = getenv(b"GGML_HEXAGON_POWER_MODE\0".as_ptr() as *const c_char);
    if power_mode.is_null() || *power_mode == 0 {
        setenv(
            b"GGML_HEXAGON_POWER_MODE\0".as_ptr() as *const c_char,
            b"balanced\0".as_ptr() as *const c_char,
            1,
        );
    }
}
