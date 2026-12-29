//! Pure-Rust port of native/llama/src/pocketmoe_llama.cpp.
//!
//! Exports the same JNI symbols for com.pocketmoe.app.nativebridge.LlamaJni.
//! No external crates are used; all JNI / llama.cpp / bionic bindings are
//! hand-written in jni.rs and ffi.rs.

#![allow(non_snake_case)]

mod ffi;
mod jni;
mod pure;

use core::any::Any;
use core::ffi::{c_char, c_void};
use core::ptr;
use std::collections::{HashMap, VecDeque};
use std::ffi::{CStr, CString};
use std::path::{Path, PathBuf};
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::atomic::{AtomicBool, AtomicI64, Ordering};
use std::sync::{Arc, LazyLock, Mutex, MutexGuard, PoisonError};

use ffi::{
    ggml_backend_dev_t, llama_batch_ext, llama_chat_message, llama_context, llama_model, llama_pos,
    llama_sampler, llama_token, llama_vocab, BACKEND_CPU, BACKEND_HEXAGON, BACKEND_OPENCL,
    LLAMA_DEFAULT_SEED, LLAMA_PROCESS_TYPE_DECODE,
};
use jni::{
    jboolean, jbyte, jbyteArray, jchar, jfloat, jint, jintArray, jlong, jobject, jobjectArray,
    jsize, jstring, JniEnvPtr, JNI_FALSE, JNI_TRUE, JNI_VERSION_1_6,
};

// ---------------------------------------------------------------------------
// Constants (mirrors pocketmoe_llama.cpp)
// ---------------------------------------------------------------------------

const TOKEN_STATUS_OK: jint = 0;
const TOKEN_STATUS_EOG: jint = 1;
const TOKEN_STATUS_CANCELLED: jint = 2;
const TOKEN_STATUS_ERROR: jint = 3;
const TOKEN_STATUS_CLOSING_OR_INVALID: jint = 4;

const PROMPT_ERROR: jint = -1;
const PROMPT_CANCELLED: jint = -5;

const MAX_CONTEXT_SIZE: i32 = 262144;
const MAX_BATCH_SIZE: i32 = 65536;
const MAX_THREADS: i32 = 256;
const MAX_TOKEN_BYTES: usize = 1 << 20;
const MAX_TEMPLATE_BYTES: usize = 64 << 20;
/// Upper bound for the configurable MTP draft length (tokens per round).
const MTP_DRAFT_MAX_LIMIT: i32 = 3;
/// Draft rounds kept in the rolling acceptance window before judging.
const MTP_ACCEPT_WINDOW: usize = 16;
/// Pause drafting when the window's mean accepted drafts per round drops below this.
const MTP_MIN_ACCEPT_PER_ROUND: f32 = 1.0;
/// Plain single-step decode rounds to run before retrying a draft round.
const MTP_PAUSE_ROUNDS: u32 = 64;

// ---------------------------------------------------------------------------
// Last error
// ---------------------------------------------------------------------------

static G_LAST_ERROR: Mutex<String> = Mutex::new(String::new());

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}

fn set_error(message: &str) {
    let mut guard = lock(&G_LAST_ERROR);
    guard.clear();
    guard.push_str(message);
}

fn clear_error() {
    lock(&G_LAST_ERROR).clear();
}

fn get_error() -> String {
    lock(&G_LAST_ERROR).clone()
}

/// C++ catch (const std::exception &e) -> "<fn> failed: <what>",
/// catch (...) -> "<fn> failed". A Rust panic payload with a message maps to
/// the first form, otherwise the second.
fn set_error_from_panic(base: &str, payload: &(dyn Any + Send)) {
    let message = if let Some(text) = payload.downcast_ref::<&'static str>() {
        format!("{} failed: {}", base, text)
    } else if let Some(text) = payload.downcast_ref::<String>() {
        format!("{} failed: {}", base, text)
    } else {
        format!("{} failed", base)
    };
    set_error(&message);
}

// ---------------------------------------------------------------------------
// Engine
// ---------------------------------------------------------------------------

/// Adaptive fallback bookkeeping for MTP drafting: pauses drafting when the
/// recent acceptance rate shows it is a net loss (pure logic, unit tested).
#[derive(Default)]
struct MtpAdaptive {
    /// Plain decode rounds left before drafting is tried again.
    pause_left: u32,
    /// Accepted drafts per round for the most recent draft rounds.
    window: VecDeque<u32>,
    /// The next draft round is a probe after a pause; zero accepts re-pauses.
    probe_pending: bool,
    stat_rounds: u64,
    stat_drafts: u64,
    stat_accepted: u64,
    stat_plain: u64,
}

impl MtpAdaptive {
    fn is_paused(&self) -> bool {
        self.pause_left > 0
    }

    /// True when the window is full and its mean is below MTP_MIN_ACCEPT_PER_ROUND.
    fn window_suggests_pause(window: &VecDeque<u32>) -> bool {
        if window.len() < MTP_ACCEPT_WINDOW {
            return false;
        }
        let sum: u64 = window.iter().map(|&v| v as u64).sum();
        (sum as f32 / window.len() as f32) < MTP_MIN_ACCEPT_PER_ROUND
    }

    fn reset(&mut self) {
        self.pause_left = 0;
        self.window.clear();
        self.probe_pending = false;
    }

    /// Record one completed draft round that accepted `n_accepted` of `n_draft` tokens.
    fn note_draft_round(&mut self, n_draft: usize, n_accepted: usize) {
        self.stat_rounds += 1;
        self.stat_drafts += n_draft as u64;
        self.stat_accepted += n_accepted as u64;
        let probe = std::mem::take(&mut self.probe_pending);
        self.window.push_back(n_accepted as u32);
        if self.window.len() > MTP_ACCEPT_WINDOW {
            self.window.pop_front();
        }
        if MtpAdaptive::window_suggests_pause(&self.window)
            || (probe && n_accepted == 0)
        {
            self.pause_left = MTP_PAUSE_ROUNDS;
            self.window.clear();
        }
    }

    /// Record one plain single-step decode round. Returns true while still paused.
    fn note_plain_round(&mut self) -> bool {
        self.stat_plain += 1;
        if self.pause_left > 0 {
            self.pause_left -= 1;
            if self.pause_left == 0 {
                self.probe_pending = true;
            }
        }
        self.pause_left > 0
    }
}

/// Experimental MTP (multi-token prediction) speculative decoding state.
/// Enabled only for models that ship `nextn_predict_layers` metadata.
struct MtpState {
    /// Separate llama_context created with LLAMA_CONTEXT_TYPE_MTP and
    /// ctx_other = the target context. Runs the model's trained MTP block.
    ctx: *mut llama_context,
    n_embd: i32,
    n_max: i32,
    /// h_nextn row of the last target token (fed as state to the MTP block).
    pending_h: Vec<f32>,
    /// h_nextn rows of the most recent target verification batch.
    verify_h: Vec<f32>,
    verify_rows: i32,
    /// Current draft tokens produced by the MTP block.
    draft: Vec<llama_token>,
    /// Accepted tokens not yet handed to the caller.
    queue: VecDeque<llama_token>,
    id_last: llama_token,
    session_active: bool,
    adaptive: MtpAdaptive,
}

struct NativeState {
    prompt_tokens: i32,
    generated_tokens: i32,
    model: *mut llama_model,
    context: *mut llama_context,
    mtmd: *mut ffi::mtmd_context,
    vocab: *const llama_vocab,
    sampler: *mut llama_sampler,
    next_pos: llama_pos,
    // Token sequence currently present in the KV cache for sequence 0.
    cached_tokens: Vec<llama_token>,
    prefix_cache_valid: bool,
    prompt_cache_path: Option<PathBuf>,
    cache_backend: i32,
    cache_n_ctx: u32,
    cache_kv_type: i32,
    cache_dirty: bool,
    prefix_cache_enabled: bool,
    last_prompt_bytes: Vec<u8>,
    last_prompt_tokens: Vec<llama_token>,
    mtp: Option<MtpState>,
}

impl NativeState {
    fn new() -> Self {
        Self {
            prompt_tokens: 0,
            generated_tokens: 0,
            model: ptr::null_mut(),
            context: ptr::null_mut(),
            mtmd: ptr::null_mut(),
            vocab: ptr::null(),
            sampler: ptr::null_mut(),
            next_pos: 0,
            cached_tokens: Vec::new(),
            prefix_cache_valid: false,
            prompt_cache_path: None,
            cache_backend: -1,
            cache_n_ctx: 0,
            cache_kv_type: -1,
            cache_dirty: false,
            prefix_cache_enabled: true,
            last_prompt_bytes: Vec::new(),
            last_prompt_tokens: Vec::new(),
            mtp: None,
        }
    }
}

// The C++ Engine is manually synchronized (command_mutex + cancel_state_mutex).
// The raw llama pointers are only touched while the command mutex is held.
unsafe impl Send for NativeState {}

struct CancelState {
    generation_active: bool,
    pending_cancel: bool,
}

struct Engine {
    command_mutex: Mutex<NativeState>,
    cancel_state_mutex: Mutex<CancelState>,
    closing: AtomicBool,
    abort_requested: AtomicBool,
    // Plain bool in C++, effectively command-mutex protected; atomic here so
    // reset_generation_state_locked does not need to re-lock command_mutex.
    has_logits: AtomicBool,
}

impl Engine {
    fn new() -> Self {
        Self {
            command_mutex: Mutex::new(NativeState::new()),
            cancel_state_mutex: Mutex::new(CancelState {
                generation_active: false,
                pending_cancel: false,
            }),
            closing: AtomicBool::new(false),
            abort_requested: AtomicBool::new(false),
            has_logits: AtomicBool::new(false),
        }
    }

    fn reset_generation_state_locked(&self, state: &mut CancelState) {
        state.generation_active = false;
        self.abort_requested.store(false, Ordering::Release);
        self.has_logits.store(false, Ordering::Relaxed);
    }

    fn begin_generation(&self) -> bool {
        let mut state = lock(&self.cancel_state_mutex);
        if self.closing.load(Ordering::Acquire) {
            state.pending_cancel = false;
            self.reset_generation_state_locked(&mut state);
            return false;
        }
        if state.pending_cancel {
            state.pending_cancel = false;
            self.reset_generation_state_locked(&mut state);
            return false;
        }
        self.reset_generation_state_locked(&mut state);
        state.generation_active = true;
        true
    }

    fn request_cancel(&self) {
        let mut state = lock(&self.cancel_state_mutex);
        if self.closing.load(Ordering::Acquire) {
            return;
        }
        if state.generation_active {
            self.abort_requested.store(true, Ordering::Release);
        } else {
            state.pending_cancel = true;
        }
    }

    fn end_generation(&self) {
        let mut state = lock(&self.cancel_state_mutex);
        self.reset_generation_state_locked(&mut state);
    }

    fn begin_close(&self) {
        let mut state = lock(&self.cancel_state_mutex);
        self.closing.store(true, Ordering::Release);
        state.pending_cancel = false;
        state.generation_active = false;
        self.abort_requested.store(true, Ordering::Release);
    }

    fn generation_abort_requested(&self) -> bool {
        self.abort_requested.load(Ordering::Acquire)
    }
}

fn release_native_resources(state: &mut NativeState, has_logits: &AtomicBool) {
    if !state.mtmd.is_null() {
        unsafe {
            ffi::mtmd_free(state.mtmd);
        }
        state.mtmd = ptr::null_mut();
    }
    if !state.sampler.is_null() {
        unsafe {
            ffi::llama_sampler_free(state.sampler);
        }
        state.sampler = ptr::null_mut();
    }
    if let Some(mtp) = state.mtp.as_mut() {
        if !mtp.ctx.is_null() {
            unsafe {
                ffi::llama_free(mtp.ctx);
            }
            mtp.ctx = ptr::null_mut();
        }
    }
    state.mtp = None;
    if !state.context.is_null() {
        unsafe {
            ffi::llama_free(state.context);
        }
        state.context = ptr::null_mut();
    }
    if !state.model.is_null() {
        unsafe {
            ffi::llama_model_free(state.model);
        }
        state.model = ptr::null_mut();
    }
    state.vocab = ptr::null();
    has_logits.store(false, Ordering::Relaxed);
    state.next_pos = 0;
    state.cached_tokens.clear();
    state.prefix_cache_valid = false;
    state.cache_backend = -1;
    state.cache_n_ctx = 0;
    state.cache_kv_type = -1;
    state.cache_dirty = false;
    state.prefix_cache_enabled = true;
    state.last_prompt_bytes.clear();
    state.last_prompt_tokens.clear();
}

impl Drop for Engine {
    fn drop(&mut self) {
        let state = self
            .command_mutex
            .get_mut()
            .unwrap_or_else(PoisonError::into_inner);
        release_native_resources(state, &self.has_logits);
    }
}

struct ActiveGenerationGuard<'a> {
    engine: &'a Engine,
    keep_active: bool,
}

impl<'a> ActiveGenerationGuard<'a> {
    fn new(engine: &'a Engine) -> Self {
        Self {
            engine,
            keep_active: false,
        }
    }
}

impl Drop for ActiveGenerationGuard<'_> {
    fn drop(&mut self) {
        if !self.keep_active {
            self.engine.end_generation();
        }
    }
}

unsafe extern "C" fn engine_abort_callback(data: *mut c_void) -> bool {
    if data.is_null() {
        return false;
    }
    let engine = &*(data as *const Engine);
    engine.closing.load(Ordering::Acquire) || engine.generation_abort_requested()
}

// ---------------------------------------------------------------------------
// Registry
// ---------------------------------------------------------------------------

static G_ENGINES: LazyLock<Mutex<HashMap<jlong, Arc<Engine>>>> =
    LazyLock::new(|| Mutex::new(HashMap::new()));
static G_NEXT_HANDLE: AtomicI64 = AtomicI64::new(1);

fn lookup_engine(handle: jlong) -> Option<Arc<Engine>> {
    if handle == 0 {
        return None;
    }
    let engines = lock(&G_ENGINES);
    engines.get(&handle).cloned()
}

fn take_engine(handle: jlong) -> Option<Arc<Engine>> {
    if handle == 0 {
        return None;
    }
    let mut engines = lock(&G_ENGINES);
    engines.remove(&handle)
}

fn register_engine(engine: &Arc<Engine>) -> jlong {
    let mut handle = G_NEXT_HANDLE.fetch_add(1, Ordering::Relaxed);
    if handle <= 0 {
        handle = G_NEXT_HANDLE.swap(2, Ordering::Relaxed);
        if handle <= 0 {
            handle = 1;
        }
    }
    let mut engines = lock(&G_ENGINES);
    // C++ uses emplace(), which keeps an existing entry on collision.
    engines
        .entry(handle)
        .or_insert_with(|| Arc::clone(engine));
    handle
}

// ---------------------------------------------------------------------------
// UTF-8 / UTF-16 conversion (mirrors the C++ helpers byte for byte)
// ---------------------------------------------------------------------------

fn append_utf8(out: &mut Vec<u8>, cp: u32) {
    if cp <= 0x7F {
        out.push(cp as u8);
    } else if cp <= 0x7FF {
        out.push((0xC0 | (cp >> 6)) as u8);
        out.push((0x80 | (cp & 0x3F)) as u8);
    } else if cp <= 0xFFFF {
        out.push((0xE0 | (cp >> 12)) as u8);
        out.push((0x80 | ((cp >> 6) & 0x3F)) as u8);
        out.push((0x80 | (cp & 0x3F)) as u8);
    } else {
        out.push((0xF0 | (cp >> 18)) as u8);
        out.push((0x80 | ((cp >> 12) & 0x3F)) as u8);
        out.push((0x80 | ((cp >> 6) & 0x3F)) as u8);
        out.push((0x80 | (cp & 0x3F)) as u8);
    }
}

/// JNI's GetStringUTFChars returns modified UTF-8. Convert the UTF-16 string
/// directly so supplementary-plane characters reach llama.cpp as standard UTF-8.
fn jstring_to_utf8(env: JniEnvPtr, value: jstring) -> Option<Vec<u8>> {
    if value.is_null() {
        return None;
    }
    let length = unsafe { jni::get_string_length(env, value) };
    if unsafe { jni::exception_check(env) } {
        return None;
    }
    let chars = unsafe { jni::get_string_chars(env, value) };
    if chars.is_null() {
        return None;
    }

    let mut out: Vec<u8> = Vec::new();
    out.reserve(length.max(0) as usize);
    let mut i: jsize = 0;
    unsafe {
        while i < length {
            let mut cp: u32 = *chars.offset(i as isize) as u32;
            if (0xD800..=0xDBFF).contains(&cp) {
                if i + 1 < length {
                    let low = *chars.offset((i + 1) as isize) as u32;
                    if (0xDC00..=0xDFFF).contains(&low) {
                        cp = 0x10000 + ((cp - 0xD800) << 10) + (low - 0xDC00);
                        i += 1;
                    } else {
                        cp = 0xFFFD;
                    }
                } else {
                    cp = 0xFFFD;
                }
            } else if (0xDC00..=0xDFFF).contains(&cp) {
                cp = 0xFFFD;
            }
            append_utf8(&mut out, cp);
            i += 1;
        }
        jni::release_string_chars(env, value, chars);
    }
    if unsafe { jni::exception_check(env) } {
        None
    } else {
        Some(out)
    }
}

fn append_utf16(out: &mut Vec<u16>, cp: u32) {
    if cp <= 0xFFFF {
        out.push(cp as u16);
    } else {
        let cp = cp - 0x10000;
        out.push((0xD800 + (cp >> 10)) as u16);
        out.push((0xDC00 + (cp & 0x3FF)) as u16);
    }
}

fn utf8_to_utf16(bytes: &[u8]) -> Vec<u16> {
    let mut out: Vec<u16> = Vec::with_capacity(bytes.len());
    let mut i: usize = 0;
    while i < bytes.len() {
        let b0 = bytes[i];
        let mut cp: u32;
        let mut extra: usize = 0;
        let mut minimum: u32 = 0;

        if b0 < 0x80 {
            cp = b0 as u32;
        } else if (b0 & 0xE0) == 0xC0 {
            cp = (b0 & 0x1F) as u32;
            extra = 1;
            minimum = 0x80;
        } else if (b0 & 0xF0) == 0xE0 {
            cp = (b0 & 0x0F) as u32;
            extra = 2;
            minimum = 0x800;
        } else if (b0 & 0xF8) == 0xF0 {
            cp = (b0 & 0x07) as u32;
            extra = 3;
            minimum = 0x10000;
        } else {
            i += 1;
            append_utf16(&mut out, 0xFFFD);
            continue;
        }

        let mut valid = i + extra < bytes.len();
        if valid {
            let mut j: usize = 1;
            while j <= extra {
                let b = bytes[i + j];
                if (b & 0xC0) != 0x80 {
                    valid = false;
                    break;
                }
                cp = (cp << 6) | (b & 0x3F) as u32;
                j += 1;
            }
        }
        if valid {
            valid = cp >= minimum && cp <= 0x10FFFF && !(0xD800..=0xDFFF).contains(&cp);
        }

        if !valid {
            i += 1;
            append_utf16(&mut out, 0xFFFD);
            continue;
        }

        i += extra + 1;
        append_utf16(&mut out, cp);
    }
    out
}

fn jstring_from_utf8(env: JniEnvPtr, bytes: &[u8]) -> jstring {
    let utf16 = utf8_to_utf16(bytes);
    let empty: jchar = 0;
    let ptr = if utf16.is_empty() {
        &empty as *const jchar
    } else {
        utf16.as_ptr()
    };
    unsafe { jni::new_string(env, ptr, utf16.len() as jsize) }
}

fn byte_array_from_bytes(env: JniEnvPtr, bytes: &[u8]) -> jbyteArray {
    if bytes.len() > jsize::MAX as usize {
        set_error("token byte sequence is too large");
        return ptr::null_mut();
    }
    let result = unsafe { jni::new_byte_array(env, bytes.len() as jsize) };
    if result.is_null() {
        set_error("failed to allocate token byte array");
        return ptr::null_mut();
    }
    if !bytes.is_empty() {
        unsafe {
            jni::set_byte_array_region(
                env,
                result,
                0,
                bytes.len() as jsize,
                bytes.as_ptr() as *const jbyte,
            );
        }
    }
    if unsafe { jni::exception_check(env) } {
        unsafe {
            jni::delete_local_ref(env, result);
        }
        set_error("failed to copy token byte array");
        return ptr::null_mut();
    }
    result
}

fn write_token_status(env: JniEnvPtr, status_out: jintArray, status: jint) -> bool {
    if status_out.is_null() {
        set_error("statusOut is null");
        return false;
    }
    if unsafe { jni::get_array_length(env, status_out) } < 1 {
        set_error("statusOut must contain at least one element");
        return false;
    }
    let value: jint = status;
    unsafe {
        jni::set_int_array_region(env, status_out, 0, 1, &value);
    }
    if unsafe { jni::exception_check(env) } {
        set_error("failed to write statusOut");
        return false;
    }
    true
}

fn return_token_status(env: JniEnvPtr, status_out: jintArray, status: jint) -> jbyteArray {
    let _ = write_token_status(env, status_out, status);
    ptr::null_mut()
}

// ---------------------------------------------------------------------------
// Decode / sampler / chat template helpers
// ---------------------------------------------------------------------------

#[derive(Clone, Copy, PartialEq, Eq)]
enum DecodeOutcome {
    Success,
    Aborted,
    Error,
}

fn decode_token_span(
    context: *mut llama_context,
    tokens: &[llama_token],
    start_pos: llama_pos,
    output_last: bool,
    error: &mut String,
) -> DecodeOutcome {
    if tokens.is_empty() {
        *error = "cannot decode an empty token batch".to_string();
        return DecodeOutcome::Error;
    }

    let batch = unsafe { ffi::llama_batch_ext_init(context) };
    if batch.is_null() {
        *error = "failed to allocate extended batch".to_string();
        return DecodeOutcome::Error;
    }

    let outcome = decode_token_span_fill(batch, context, tokens, start_pos, output_last, error);
    unsafe {
        ffi::llama_batch_ext_free(batch);
    }
    outcome
}

fn decode_token_span_fill(
    batch: *mut llama_batch_ext,
    context: *mut llama_context,
    tokens: &[llama_token],
    start_pos: llama_pos,
    output_last: bool,
    error: &mut String,
) -> DecodeOutcome {
    for (i, &token) in tokens.iter().enumerate() {
        let index = unsafe { ffi::llama_batch_ext_add_token(batch, 0, token) };
        if index < 0 {
            *error = "llama_batch_ext_add_token failed".to_string();
            return DecodeOutcome::Error;
        }
        let position = start_pos.wrapping_add(i as llama_pos);
        let single_position: llama_pos = position;
        if !unsafe { ffi::llama_batch_ext_set_pos(batch, index, &single_position) } {
            *error = "llama_batch_ext_set_pos failed".to_string();
            return DecodeOutcome::Error;
        }
        if output_last && i + 1 == tokens.len()
            && !unsafe { ffi::llama_batch_ext_set_output_logits(batch, index, true) }
        {
            *error = "llama_batch_ext_set_output_logits failed".to_string();
            return DecodeOutcome::Error;
        }
    }

    let status = unsafe { ffi::llama_process(context, LLAMA_PROCESS_TYPE_DECODE, batch) };
    if status == 0 {
        return DecodeOutcome::Success;
    }
    if status == 2 {
        return DecodeOutcome::Aborted;
    }
    *error = format!("llama_process(decode) failed with code {}", status);
    DecodeOutcome::Error
}

// ---------------------------------------------------------------------------
// MTP (multi-token prediction) speculative decoding helpers
// ---------------------------------------------------------------------------

/// Feed a just-decoded target batch to the MTP draft context and record its
/// h_nextn rows. Mirrors common_speculative_impl_draft_mtp::process for the
/// non-memory-shared single-head case (qwen35 dense).
unsafe fn mtp_after_target_decode(
    state: &mut NativeState,
    tokens: &[llama_token],
    start_pos: llama_pos,
    error: &mut String,
) -> DecodeOutcome {
    let (ctx_dft, n_embd) = match state.mtp.as_ref() {
        Some(m) => (m.ctx, m.n_embd),
        None => return DecodeOutcome::Success,
    };
    let n = tokens.len();
    if n == 0 {
        return DecodeOutcome::Success;
    }
    let ctx = state.context;
    let batch = ffi::llama_batch_ext_init(ctx_dft);
    if batch.is_null() {
        *error = "failed to allocate MTP draft batch".to_string();
        return DecodeOutcome::Error;
    }
    let mut outcome = DecodeOutcome::Success;
    for k in 0..n {
        let idx = ffi::llama_batch_ext_add_token(batch, 0, tokens[k]);
        if idx < 0 {
            *error = "MTP draft batch add_token failed".to_string();
            outcome = DecodeOutcome::Error;
            break;
        }
        let pos = start_pos + k as llama_pos;
        if !ffi::llama_batch_ext_set_pos(batch, idx, &pos) {
            *error = "MTP draft batch set_pos failed".to_string();
            outcome = DecodeOutcome::Error;
            break;
        }
        let state_ptr: *const f32 = if k == 0 {
            state.mtp.as_ref().unwrap().pending_h.as_ptr()
        } else {
            ffi::llama_get_embeddings_nextn_ith(ctx, (k - 1) as i32)
        };
        if state_ptr.is_null() {
            *error = "MTP h_nextn row is null".to_string();
            outcome = DecodeOutcome::Error;
            break;
        }
        let embd = ffi::llama_embd {
            data: state_ptr,
            n_rows: 1,
            n_embd: n_embd as usize,
        };
        if !ffi::llama_batch_ext_set_embd_state(batch, idx, embd) {
            *error = "MTP draft batch set_embd_state failed".to_string();
            outcome = DecodeOutcome::Error;
            break;
        }
    }
    if outcome == DecodeOutcome::Success {
        let status = ffi::llama_process(ctx_dft, LLAMA_PROCESS_TYPE_DECODE, batch);
        if status == 2 {
            outcome = DecodeOutcome::Aborted;
        } else if status != 0 {
            *error = format!("MTP draft process failed with code {}", status);
            outcome = DecodeOutcome::Error;
        }
    }
    ffi::llama_batch_ext_free(batch);
    if outcome != DecodeOutcome::Success {
        return outcome;
    }

    let total = n * n_embd as usize;
    let m = state.mtp.as_mut().unwrap();
    m.verify_h.resize(total, 0.0);
    for i in 0..n {
        let p = ffi::llama_get_embeddings_nextn_ith(ctx, i as i32);
        if p.is_null() {
            *error = "MTP h_nextn row is null".to_string();
            return DecodeOutcome::Error;
        }
        std::ptr::copy_nonoverlapping(p, m.verify_h.as_mut_ptr().add(i * n_embd as usize), n_embd as usize);
    }
    m.verify_rows = n as i32;
    m.pending_h.copy_from_slice(&m.verify_h[total - n_embd as usize..total]);
    DecodeOutcome::Success
}

/// Run one MTP draft loop: feed id_last + pending_h through the MTP block,
/// then autoregressively draft up to n_max tokens (greedy argmax candidates).
unsafe fn mtp_draft(state: &mut NativeState, error: &mut String) -> DecodeOutcome {
    let (ctx_dft, n_embd, n_max) = match state.mtp.as_ref() {
        Some(m) => (m.ctx, m.n_embd, m.n_max),
        None => return DecodeOutcome::Success,
    };
    let vocab = state.vocab;
    let n_vocab = ffi::llama_vocab_n_tokens(vocab);
    let mut cur_h = state.mtp.as_ref().unwrap().pending_h.clone();
    let mut cur_token = state.mtp.as_ref().unwrap().id_last;
    let base_pos = state.next_pos;
    let cap = ffi::llama_n_ctx(state.context) as i32;
    let n_max = n_max.min((cap - base_pos - 1).max(0));
    if n_max <= 0 {
        *error = "context capacity reached".to_string();
        return DecodeOutcome::Error;
    }
    let mut draft: Vec<llama_token> = Vec::with_capacity(n_max as usize);

    let batch = ffi::llama_batch_ext_init(ctx_dft);
    if batch.is_null() {
        *error = "failed to allocate MTP draft batch".to_string();
        return DecodeOutcome::Error;
    }
    let mut outcome = DecodeOutcome::Success;
    for step in 0..n_max {
        ffi::llama_batch_ext_clear(batch);
        let idx = ffi::llama_batch_ext_add_token(batch, 0, cur_token);
        if idx < 0 {
            *error = "MTP draft batch add_token failed".to_string();
            outcome = DecodeOutcome::Error;
            break;
        }
        let pos = base_pos + step as llama_pos;
        if !ffi::llama_batch_ext_set_pos(batch, idx, &pos)
            || !ffi::llama_batch_ext_set_output_logits(batch, idx, true)
        {
            *error = "MTP draft batch position/logits setup failed".to_string();
            outcome = DecodeOutcome::Error;
            break;
        }
        let embd = ffi::llama_embd {
            data: cur_h.as_ptr(),
            n_rows: 1,
            n_embd: n_embd as usize,
        };
        if !ffi::llama_batch_ext_set_embd_state(batch, idx, embd) {
            *error = "MTP draft batch set_embd_state failed".to_string();
            outcome = DecodeOutcome::Error;
            break;
        }
        let status = ffi::llama_process(ctx_dft, LLAMA_PROCESS_TYPE_DECODE, batch);
        if status == 2 {
            outcome = DecodeOutcome::Aborted;
            break;
        }
        if status != 0 {
            *error = format!("MTP draft process failed with code {}", status);
            outcome = DecodeOutcome::Error;
            break;
        }
        let logits = ffi::llama_get_logits_ith(ctx_dft, idx);
        if logits.is_null() {
            *error = "MTP draft logits are null".to_string();
            outcome = DecodeOutcome::Error;
            break;
        }
        let mut best: llama_token = 0;
        let mut best_logit = f32::NEG_INFINITY;
        for t in 0..n_vocab {
            let v = *logits.add(t as usize);
            if v > best_logit {
                best_logit = v;
                best = t;
            }
        }
        draft.push(best);
        let hp = ffi::llama_get_embeddings_nextn_ith(ctx_dft, idx);
        if hp.is_null() {
            *error = "MTP draft h_nextn row is null".to_string();
            outcome = DecodeOutcome::Error;
            break;
        }
        cur_h.clear();
        cur_h.extend_from_slice(std::slice::from_raw_parts(hp, n_embd as usize));
        cur_token = best;
    }
    ffi::llama_batch_ext_free(batch);
    if outcome == DecodeOutcome::Success {
        // Drop KV produced by the speculative chain so the verification pass can
        // rebuild the accepted prefix cleanly (mirrors common_speculative's
        // seq_rm after draft before the target verify).
        let trimmed = ffi::llama_memory_seq_rm(ffi::llama_get_memory(ctx_dft), 0, base_pos, -1);
        if !trimmed {
            *error = "MTP draft context rollback failed".to_string();
            return DecodeOutcome::Error;
        }
        state.mtp.as_mut().unwrap().draft = draft;
    }
    outcome
}

/// Verify the current draft with one target batch, sample accepted tokens,
/// and queue all tokens produced by the round for nativeNextToken callers.
unsafe fn mtp_verify_round(state: &mut NativeState, error: &mut String) -> DecodeOutcome {
    let (ctx_dft, n_embd) = match state.mtp.as_ref() {
        Some(m) => (m.ctx, m.n_embd),
        None => return DecodeOutcome::Success,
    };
    let draft = state.mtp.as_ref().unwrap().draft.clone();
    let id_last = state.mtp.as_ref().unwrap().id_last;
    let base = state.next_pos;
    let n_draft = draft.len();
    // n_draft == 0 is the plain single-step path: only id_last is decoded.

    let batch = ffi::llama_batch_ext_init(state.context);
    if batch.is_null() {
        *error = "failed to allocate MTP verification batch".to_string();
        return DecodeOutcome::Error;
    }
    let mut outcome = DecodeOutcome::Success;
    let mut all = Vec::with_capacity(n_draft + 1);
    all.push(id_last);
    all.extend_from_slice(&draft);
    for (i, &tok) in all.iter().enumerate() {
        let idx = ffi::llama_batch_ext_add_token(batch, 0, tok);
        if idx < 0 {
            *error = "MTP verification batch add_token failed".to_string();
            outcome = DecodeOutcome::Error;
            break;
        }
        let pos = base + i as llama_pos;
        if !ffi::llama_batch_ext_set_pos(batch, idx, &pos)
            || !ffi::llama_batch_ext_set_output_logits(batch, idx, true)
        {
            *error = "MTP verification batch setup failed".to_string();
            outcome = DecodeOutcome::Error;
            break;
        }
    }
    if outcome == DecodeOutcome::Success {
        let status = ffi::llama_process(state.context, LLAMA_PROCESS_TYPE_DECODE, batch);
        if status == 2 {
            outcome = DecodeOutcome::Aborted;
        } else if status != 0 {
            *error = format!("MTP verification process failed with code {}", status);
            outcome = DecodeOutcome::Error;
        }
    }
    ffi::llama_batch_ext_free(batch);
    if outcome != DecodeOutcome::Success {
        return outcome;
    }

    let processed = mtp_after_target_decode(state, &all, base, error);
    if processed != DecodeOutcome::Success {
        return processed;
    }

    let mut ids: Vec<llama_token> = Vec::with_capacity(n_draft + 1);
    let mut i = 0usize;
    while i < n_draft {
        let id = ffi::llama_sampler_sample(state.sampler, state.context, i as i32);
        ids.push(id);
        if id != draft[i] || (ffi::llama_vocab_is_eog(state.vocab, id) && i + 1 < n_draft) {
            break;
        }
        i += 1;
    }
    if i == n_draft {
        let id = ffi::llama_sampler_sample(state.sampler, state.context, n_draft as i32);
        ids.push(id);
    }
    let n_accepted = ids.len() - 1;
    let new_next = base + ids.len() as llama_pos;

    {
        let m = state.mtp.as_mut().unwrap();
        let off = n_accepted * n_embd as usize;
        m.pending_h.copy_from_slice(&m.verify_h[off..off + n_embd as usize]);
        m.queue.extend(ids.iter().copied());
        m.id_last = *ids.last().unwrap();
        m.draft.clear();
    }
    let trimmed = ffi::llama_memory_seq_rm(ffi::llama_get_memory(state.context), 0, new_next, -1);
    if !trimmed {
        *error = "MTP verification could not roll back rejected draft tokens".to_string();
        return DecodeOutcome::Error;
    }
    let _ = ffi::llama_memory_seq_rm(ffi::llama_get_memory(ctx_dft), 0, new_next, -1);
    state.next_pos = new_next;
    DecodeOutcome::Success
}

const PENALTY_LAST_N: i32 = 128;

fn build_sampler(
    vocab: *const llama_vocab,
    temperature: f32,
    top_p: f32,
    repeat_penalty: f32,
    min_p: f32,
    error: &mut String,
) -> *mut llama_sampler {
    if !temperature.is_finite() {
        *error = "temperature must be finite".to_string();
        return ptr::null_mut();
    }
    let greedy = temperature <= 0.0;
    if !greedy && (!top_p.is_finite() || top_p <= 0.0 || top_p > 1.0) {
        *error = "topP must be in (0, 1] when temperature > 0".to_string();
        return ptr::null_mut();
    }
    if !repeat_penalty.is_finite() || repeat_penalty <= 0.0 {
        *error = "repeatPenalty must be a positive finite number".to_string();
        return ptr::null_mut();
    }
    if !min_p.is_finite() || min_p < 0.0 || min_p > 1.0 {
        *error = "minP must be in [0, 1]".to_string();
        return ptr::null_mut();
    }

    let params = unsafe { ffi::llama_sampler_chain_default_params() };
    let chain = unsafe { ffi::llama_sampler_chain_init(params) };
    if chain.is_null() {
        *error = "failed to create sampler chain".to_string();
        return ptr::null_mut();
    }

    if (repeat_penalty - 1.0).abs() > 1e-6 {
        let n_vocab = unsafe { ffi::llama_vocab_n_tokens(vocab) };
        let sampler = unsafe {
            ffi::llama_sampler_init_penalties(n_vocab, PENALTY_LAST_N, repeat_penalty, 0.0, 0.0)
        };
        if sampler.is_null() {
            unsafe {
                ffi::llama_sampler_free(chain);
            }
            *error = "failed to create penalties sampler".to_string();
            return ptr::null_mut();
        }
        unsafe {
            ffi::llama_sampler_chain_add(chain, sampler);
        }
    }

    if greedy {
        let sampler = unsafe { ffi::llama_sampler_init_greedy() };
        if sampler.is_null() {
            unsafe {
                ffi::llama_sampler_free(chain);
            }
            *error = "failed to create greedy sampler".to_string();
            return ptr::null_mut();
        }
        unsafe {
            ffi::llama_sampler_chain_add(chain, sampler);
        }
        return chain;
    }

    if top_p < 1.0 {
        let sampler = unsafe { ffi::llama_sampler_init_top_p(top_p, 1) };
        if sampler.is_null() {
            unsafe {
                ffi::llama_sampler_free(chain);
            }
            *error = "failed to create top-p sampler".to_string();
            return ptr::null_mut();
        }
        unsafe {
            ffi::llama_sampler_chain_add(chain, sampler);
        }
    }

    if min_p > 0.0 {
        let sampler = unsafe { ffi::llama_sampler_init_min_p(min_p, 1) };
        if sampler.is_null() {
            unsafe {
                ffi::llama_sampler_free(chain);
            }
            *error = "failed to create min-p sampler".to_string();
            return ptr::null_mut();
        }
        unsafe {
            ffi::llama_sampler_chain_add(chain, sampler);
        }
    }

    let sampler = unsafe { ffi::llama_sampler_init_temp(temperature) };
    if sampler.is_null() {
        unsafe {
            ffi::llama_sampler_free(chain);
        }
        *error = "failed to create temperature sampler".to_string();
        return ptr::null_mut();
    }
    unsafe {
        ffi::llama_sampler_chain_add(chain, sampler);
    }

    let sampler = unsafe { ffi::llama_sampler_init_dist(LLAMA_DEFAULT_SEED) };
    if sampler.is_null() {
        unsafe {
            ffi::llama_sampler_free(chain);
        }
        *error = "failed to create distribution sampler".to_string();
        return ptr::null_mut();
    }
    unsafe {
        ffi::llama_sampler_chain_add(chain, sampler);
    }
    chain
}

fn token_piece_utf8(
    vocab: *const llama_vocab,
    token: llama_token,
    piece: &mut Vec<u8>,
    error: &mut String,
) -> bool {
    let mut buf = [0u8; 256];
    let mut needed = unsafe {
        ffi::llama_token_to_piece(
            vocab,
            token,
            buf.as_mut_ptr() as *mut c_char,
            buf.len() as i32,
            0,
            true,
        )
    };
    if needed >= 0 {
        piece.clear();
        piece.extend_from_slice(&buf[..needed as usize]);
        return true;
    }
    if needed == i32::MIN {
        *error = "token piece size overflow".to_string();
        return false;
    }

    let size = needed.unsigned_abs() as usize;
    if size > MAX_TOKEN_BYTES {
        *error = "token piece exceeds safety limit".to_string();
        return false;
    }
    let mut large = vec![0u8; size];
    needed = unsafe {
        ffi::llama_token_to_piece(
            vocab,
            token,
            large.as_mut_ptr() as *mut c_char,
            large.len() as i32,
            0,
            true,
        )
    };
    if needed < 0 {
        *error = "failed to decode token piece".to_string();
        return false;
    }
    let produced = needed as usize;
    if produced > large.len() {
        *error = "failed to decode token piece".to_string();
        return false;
    }
    piece.clear();
    piece.extend_from_slice(&large[..produced]);
    true
}

fn apply_chat_template_once(
    template_text: *const c_char,
    messages: &[llama_chat_message],
    add_assistant: bool,
    result: &mut Vec<u8>,
    error: &mut String,
) -> i32 {
    let call = |buffer: *mut c_char, length: i32| -> i32 {
        let chat_ptr = if messages.is_empty() {
            ptr::null()
        } else {
            messages.as_ptr()
        };
        unsafe {
            ffi::llama_chat_apply_template(
                template_text,
                chat_ptr,
                messages.len(),
                add_assistant,
                buffer,
                length,
            )
        }
    };

    let needed = call(ptr::null_mut(), 0);
    if needed < 0 {
        *error = "chat template is not supported by llama_chat_apply_template".to_string();
        return -1;
    }
    if needed as usize > MAX_TEMPLATE_BYTES {
        *error = "formatted chat prompt exceeds safety limit".to_string();
        return -2;
    }

    let mut buffer: Vec<u8> = vec![0u8; needed as usize];
    let mut written = call(
        if buffer.is_empty() {
            ptr::null_mut()
        } else {
            buffer.as_mut_ptr() as *mut c_char
        },
        buffer.len() as i32,
    );
    if written < 0 {
        *error = "llama_chat_apply_template failed".to_string();
        return -1;
    }
    if written > needed {
        if written as usize > MAX_TEMPLATE_BYTES {
            *error = "formatted chat prompt exceeds safety limit".to_string();
            return -2;
        }
        buffer.resize(written as usize, 0);
        written = call(buffer.as_mut_ptr() as *mut c_char, written);
        if written < 0 {
            *error = "llama_chat_apply_template failed on retry".to_string();
            return -1;
        }
    }
    if written > buffer.len() as i32 {
        *error = "llama_chat_apply_template returned an inconsistent size".to_string();
        return -1;
    }

    result.clear();
    if written > 0 {
        result.extend_from_slice(&buffer[..written as usize]);
    }
    0
}

fn template_contains(text: &[u8], needle: &[u8]) -> bool {
    if needle.is_empty() {
        return true;
    }
    text.windows(needle.len()).any(|window| window == needle)
}

fn is_ascii_whitespace(ch: u8) -> bool {
    matches!(ch, b' ' | b'\t' | b'\n' | b'\r' | 0x0B | 0x0C)
}

fn trim_ascii_whitespace(text: &[u8]) -> &[u8] {
    let mut begin: usize = 0;
    let mut end: usize = text.len();
    while begin < end && is_ascii_whitespace(text[begin]) {
        begin += 1;
    }
    while end > begin && is_ascii_whitespace(text[end - 1]) {
        end -= 1;
    }
    &text[begin..end]
}

unsafe fn cstr_bytes<'a>(value: *const c_char) -> &'a [u8] {
    CStr::from_ptr(value).to_bytes()
}

fn is_qwen35_chat_template(template_text: *const c_char) -> bool {
    if template_text.is_null() {
        return false;
    }
    let text = unsafe { cstr_bytes(template_text) };
    if text.is_empty() {
        return false;
    }
    let has_chatml_markers =
        template_contains(text, b"<|im_start|>") && template_contains(text, b"<|im_end|>");
    let has_enable_thinking = template_contains(text, b"enable_thinking");
    // The C++ literals use "\\n": a backslash followed by 'n' (template source).
    let has_closed_thinking_marker = template_contains(text, b"<think>\\n\\n</think>\\n\\n");
    let has_qwen35_branches =
        template_contains(text, b"render_content") || template_contains(text, b"<think>\\n' }}");
    has_chatml_markers && has_enable_thinking && has_closed_thinking_marker && has_qwen35_branches
}

fn apply_qwen35_chat_template(
    messages: &[llama_chat_message],
    add_assistant: bool,
    result: &mut Vec<u8>,
    error: &mut String,
) -> bool {
    if messages.is_empty() {
        *error = "chat messages must not be empty".to_string();
        return false;
    }

    let mut last_user_index: usize = 0;
    let mut has_user_message = false;
    for (i, message) in messages.iter().enumerate() {
        let role = unsafe { cstr_bytes(message.role) };
        if role == b"system" {
            if i != 0 {
                *error = "Qwen3.5 chat template requires system to be first".to_string();
                return false;
            }
        } else if role == b"user" {
            last_user_index = i;
            has_user_message = true;
        } else if role != b"assistant" {
            *error = "Qwen3.5 chat template only supports system/user/assistant".to_string();
            return false;
        }
    }
    if !has_user_message {
        *error = "Qwen3.5 chat template requires at least one user message".to_string();
        return false;
    }

    result.clear();
    for (i, message) in messages.iter().enumerate() {
        let role = unsafe { cstr_bytes(message.role) };
        let raw_content: &[u8] = if message.content.is_null() {
            b""
        } else {
            unsafe { cstr_bytes(message.content) }
        };
        let content = trim_ascii_whitespace(raw_content);
        result.extend_from_slice(b"<|im_start|>");
        result.extend_from_slice(role);
        result.push(b'\n');
        if role == b"assistant" && i > last_user_index {
            result.extend_from_slice(b"<think>\n\n</think>\n\n");
        }
        if !content.is_empty() {
            result.extend_from_slice(content);
        }
        result.extend_from_slice(b"<|im_end|>\n");
        if result.len() > MAX_TEMPLATE_BYTES {
            *error = "formatted chat prompt exceeds safety limit".to_string();
            return false;
        }
    }
    if add_assistant {
        result.extend_from_slice(b"<|im_start|>assistant\n<think>\n\n</think>\n\n");
    }
    if result.len() > MAX_TEMPLATE_BYTES {
        *error = "formatted chat prompt exceeds safety limit".to_string();
        return false;
    }
    true
}

// ---------------------------------------------------------------------------
// JNI implementations
// ---------------------------------------------------------------------------

unsafe fn native_version_impl(env: JniEnvPtr) -> jstring {
    let version_ptr = ffi::llama_version();
    let mut bytes: Vec<u8> = Vec::with_capacity(64);
    bytes.extend_from_slice(b"pocketmoe_llama/0.2.0 (llama.cpp ");
    if !version_ptr.is_null() {
        bytes.extend_from_slice(cstr_bytes(version_ptr));
    }
    bytes.push(b')');
    jstring_from_utf8(env, &bytes)
}

fn native_is_backend_available_impl(backend: jint) -> jboolean {
    let mut backend_error = String::new();
    let device = unsafe { ffi::find_backend_device(backend, &mut backend_error) };
    if device.is_null() {
        set_error(&backend_error);
        JNI_FALSE
    } else {
        clear_error();
        JNI_TRUE
    }
}

unsafe fn native_load_model_impl(
    env: JniEnvPtr,
    jpath: jstring,
    context_size: jint,
    threads: jint,
    batch_size: jint,
    backend: jint,
    mtp_enabled: jboolean,
    mtp_draft_max: jint,
    kv_cache_mode: jint,
    prefix_cache_enabled: jboolean,
) -> jlong {
    let path = match jstring_to_utf8(env, jpath) {
        Some(path) => path,
        None => {
            set_error("empty or invalid model path");
            return 0;
        }
    };
    if path.is_empty() {
        set_error("empty or invalid model path");
        return 0;
    }
    if path.contains(&0) {
        set_error("model path contains NUL byte");
        return 0;
    }
    let path_c = match CString::new(path) {
        Ok(value) => value,
        Err(_) => {
            set_error("model path contains NUL byte");
            return 0;
        }
    };

    let requested_context = if context_size > 0 { context_size } else { 4096 };
    if requested_context < 2 || requested_context > MAX_CONTEXT_SIZE {
        set_error("contextSize is outside the supported range");
        return 0;
    }
    let requested_threads = if threads > 0 {
        threads.min(MAX_THREADS)
    } else {
        4
    };
    let requested_batch = if batch_size > 0 {
        batch_size.min(MAX_BATCH_SIZE)
    } else {
        512
    };
    let mtp_draft_max = mtp_draft_max.clamp(1, MTP_DRAFT_MAX_LIMIT);

    let mut backend_error = String::new();
    let selected_device = ffi::find_backend_device(backend, &mut backend_error);
    if selected_device.is_null() {
        set_error(&backend_error);
        return 0;
    }

    let engine = Arc::new(Engine::new());
    let mut model_params = ffi::llama_model_default_params();
    model_params.n_gpu_layers = 0;
    let mut selected_devices: [ggml_backend_dev_t; 2] = [selected_device, ptr::null_mut()];
    if backend != BACKEND_CPU {
        model_params.devices = selected_devices.as_mut_ptr();
        model_params.n_gpu_layers = 99;
    }
    model_params.load_mtp = mtp_enabled != 0;
    let model = ffi::llama_model_load_from_file(path_c.as_ptr(), model_params);
    if model.is_null() {
        set_error("llama_model_load_from_file failed");
        return 0;
    }
    {
        let mut state = lock(&engine.command_mutex);
        state.model = model;
    }

    let mut context_params = ffi::llama_context_default_params();
    context_params.n_ctx = requested_context as u32;
    let mut effective_batch = requested_batch.min(requested_context) as u32;
    let mut effective_ubatch = effective_batch;
    match backend {
        BACKEND_HEXAGON => {
            effective_batch = effective_batch.min(128);
            effective_ubatch = effective_batch;
        }
        BACKEND_OPENCL => {
            effective_ubatch = effective_ubatch.min(256);
        }
        _ => {
            effective_ubatch = effective_ubatch.min(512);
        }
    }
    context_params.n_batch = effective_batch;
    context_params.n_ubatch = effective_ubatch;
    context_params.n_threads = requested_threads;
    context_params.n_threads_batch = requested_threads;
    context_params.abort_callback = Some(engine_abort_callback);
    context_params.abort_callback_data = Arc::as_ptr(&engine) as *mut c_void;
    let mtp_supported = mtp_enabled != 0
        && ffi::llama_model_n_layer_nextn(model) > 0
        && ffi::llama_model_n_embd_nextn(model) > 0;
    if mtp_supported {
        // Bounded partial sequence removal needs one recurrent-state snapshot
        // per possible draft token (Qwen3.5 hybrid layers).
        context_params.n_rs_seq = mtp_draft_max as u32;
    }
    // Configurable KV cache quantization. Auto keeps the historical defaults
    // (CPU -> Q8_0, accelerators -> F16); explicit quantized modes are tried
    // on every backend. If a build cannot initialize the quantized combination,
    // retry once with the legacy F16/AUTO defaults before reporting failure.
    let mut effective_kv_type = pure::select_kv_type(kv_cache_mode, backend);
    let quantized_kv = pure::kv_type_is_quantized(effective_kv_type);
    if quantized_kv {
        context_params.type_k = effective_kv_type;
        context_params.type_v = effective_kv_type;
        context_params.flash_attn_type = ffi::LLAMA_FLASH_ATTN_TYPE_ENABLED;
        context_params.offload_kqv = true;
    }

    let mut context = ffi::llama_init_from_model(model, context_params);
    if context.is_null() && quantized_kv {
        effective_kv_type = pure::KV_TYPE_F16;
        context_params.type_k = ffi::GGML_TYPE_F16;
        context_params.type_v = ffi::GGML_TYPE_F16;
        context_params.flash_attn_type = ffi::LLAMA_FLASH_ATTN_TYPE_AUTO;
        context = ffi::llama_init_from_model(model, context_params);
    }
    if context.is_null() {
        set_error("llama_init_from_model failed");
        return 0;
    }
    let mut mtp_state: Option<MtpState> = None;
    if mtp_supported {
        let mut mtp_params = context_params;
        mtp_params.ctx_type = 1; // LLAMA_CONTEXT_TYPE_MTP
        mtp_params.ctx_other = context;
        mtp_params.n_ctx = ffi::llama_n_ctx(context);
        mtp_params.n_rs_seq = 0;
        mtp_params.n_seq_max = 1;
        let dft = ffi::llama_init_from_model(model, mtp_params);
        if !dft.is_null() {
            ffi::llama_set_embeddings_nextn(dft, true, true);
            let n_embd = ffi::llama_model_n_embd_nextn(model);
            mtp_state = Some(MtpState {
                ctx: dft,
                n_embd,
                n_max: mtp_draft_max,
                pending_h: vec![0.0; n_embd as usize],
                verify_h: Vec::new(),
                verify_rows: 0,
                draft: Vec::new(),
                queue: VecDeque::new(),
                id_last: 0,
                session_active: false,
                adaptive: MtpAdaptive::default(),
            });
        } else {
            set_error("MTP draft context init failed");
        }
    }
    {
        let mut state = lock(&engine.command_mutex);
        state.context = context;
        state.cache_backend = backend;
        state.cache_n_ctx = requested_context as u32;
        state.cache_kv_type = effective_kv_type;
        state.prefix_cache_enabled = prefix_cache_enabled != 0;
        state.mtp = mtp_state;
        let vocab = ffi::llama_model_get_vocab(model);
        if vocab.is_null() {
            release_native_resources(&mut state, &engine.has_logits);
            set_error("llama_model_get_vocab returned null");
            return 0;
        }
        state.vocab = vocab;
    }

    let handle = register_engine(&engine);
    clear_error();
    handle
}

unsafe fn native_set_mmproj_impl(
    env: JniEnvPtr,
    handle: jlong,
    jpath: jstring,
    threads: jint,
) -> jboolean {
    let engine = match lookup_engine(handle) {
        Some(engine) => engine,
        None => {
            set_error("invalid engine handle");
            return JNI_FALSE;
        }
    };
    let path = match jstring_to_utf8(env, jpath) {
        Some(path) => path,
        None => {
            set_error("empty or invalid mmproj path");
            return JNI_FALSE;
        }
    };
    if path.is_empty() || path.contains(&0) {
        set_error("empty or invalid mmproj path");
        return JNI_FALSE;
    }
    let path_c = match CString::new(path) {
        Ok(value) => value,
        Err(_) => {
            set_error("mmproj path contains NUL byte");
            return JNI_FALSE;
        }
    };

    let mut state = lock(&engine.command_mutex);
    if engine.closing.load(Ordering::Acquire) {
        set_error("engine is closing");
        return JNI_FALSE;
    }
    if state.model.is_null() || state.context.is_null() {
        set_error("engine is not initialized");
        return JNI_FALSE;
    }
    if !state.mtmd.is_null() {
        ffi::mtmd_free(state.mtmd);
        state.mtmd = ptr::null_mut();
    }

    let mut params = ffi::mtmd_context_params_default();
    // Try the selected accelerator for the vision encoder; fall back to CPU
    // when that backend cannot run the mmproj graph.
    params.use_gpu = state.cache_backend != BACKEND_CPU;
    params.print_timings = false;
    params.n_threads = if threads > 0 {
        threads.min(MAX_THREADS)
    } else {
        4
    };
    params.warmup = false;
    params.image_min_tokens = -1;
    params.image_max_tokens = 1024;
    params.cb_eval = ptr::null();
    params.cb_eval_user_data = ptr::null_mut();
    params.batch_max_tokens = 1024;
    params.progress_callback = ptr::null();
    params.progress_callback_user_data = ptr::null_mut();

    let mut ctx = ffi::mtmd_init_from_file(path_c.as_ptr(), state.model, params);
    if ctx.is_null() && params.use_gpu {
        params.use_gpu = false;
        ctx = ffi::mtmd_init_from_file(path_c.as_ptr(), state.model, params);
    }
    if ctx.is_null() {
        set_error("mtmd_init_from_file failed");
        return JNI_FALSE;
    }
    if !ffi::mtmd_support_vision(ctx) {
        ffi::mtmd_free(ctx);
        set_error("mmproj does not support image input");
        return JNI_FALSE;
    }
    state.mtmd = ctx;
    clear_error();
    JNI_TRUE
}

fn contains_bytes(haystack: &[u8], needle: &[u8]) -> bool {
    if needle.is_empty() {
        return true;
    }
    haystack.windows(needle.len()).any(|window| window == needle)
}

/// Counts non-overlapping occurrences of `needle` in `haystack`.
fn count_occurrences(haystack: &[u8], needle: &[u8]) -> usize {
    if needle.is_empty() {
        return 0;
    }
    let mut count = 0usize;
    let mut index = 0usize;
    while index + needle.len() <= haystack.len() {
        if &haystack[index..index + needle.len()] == needle {
            count += 1;
            index += needle.len();
        } else {
            index += 1;
        }
    }
    count
}

/// Tokenize a prompt with a pre-sized buffer (one allocation in the common
/// case) instead of first counting tokens and then filling a second buffer.
fn tokenize_prompt(
    vocab: *const llama_vocab,
    prompt: &[u8],
    add_special: bool,
) -> Result<Vec<llama_token>, String> {
    if prompt.is_empty() {
        return Err("empty prompt".to_string());
    }
    let max_tokens = MAX_CONTEXT_SIZE as usize + 64;
    let mut capacity = prompt.len().saturating_add(16).clamp(16, max_tokens);
    loop {
        let mut tokens: Vec<llama_token> = vec![0; capacity];
        let count = unsafe {
            ffi::llama_tokenize(
                vocab,
                prompt.as_ptr() as *const c_char,
                prompt.len() as i32,
                tokens.as_mut_ptr(),
                capacity as i32,
                add_special,
                true,
            )
        };
        if count == i32::MIN {
            return Err("prompt token count overflow".to_string());
        }
        if count >= 0 {
            if count == 0 {
                return Err("prompt produced no tokens".to_string());
            }
            tokens.truncate(count as usize);
            return Ok(tokens);
        }
        let needed = count.unsigned_abs() as usize;
        if needed == 0 || needed > max_tokens {
            return Err("prompt produced too many tokens".to_string());
        }
        capacity = needed.saturating_add(8).min(max_tokens);
    }
}

const MAX_PROMPT_IMAGES: usize = 8;

/// Pixel data read from one JNI image argument before it is handed to mtmd.
struct PromptImage {
    width: u32,
    height: u32,
    pixels: Vec<u8>,
}

/// Image arguments as received over JNI. `Single` preserves the legacy
/// single-image validation order; `Multiple` is the multi-image entry point.
enum PromptImageSource {
    Single {
        rgb: jbyteArray,
        width: jint,
        height: jint,
    },
    Multiple {
        rgbs: jobjectArray,
        widths: jintArray,
        heights: jintArray,
    },
}

struct MultiImageMetadata {
    count: usize,
    widths: Vec<jint>,
    heights: Vec<jint>,
}

unsafe fn read_image_pixels(
    env: JniEnvPtr,
    rgb: jbyteArray,
    width: jint,
    height: jint,
) -> Result<PromptImage, String> {
    if rgb.is_null() {
        return Err("image data is missing".to_string());
    }
    if width <= 0 || height <= 0 || width > 16_384 || height > 16_384 {
        return Err("image dimensions are invalid".to_string());
    }
    let expected_len = (width as usize)
        .checked_mul(height as usize)
        .and_then(|value| value.checked_mul(3));
    let expected_len = match expected_len {
        Some(value) => value,
        None => return Err("image dimensions are too large".to_string()),
    };
    let array_len = jni::get_array_length(env, rgb);
    if array_len < 0 || array_len as usize != expected_len {
        return Err("image RGB buffer size mismatch".to_string());
    }
    let mut pixels = vec![0u8; expected_len];
    jni::get_byte_array_region(env, rgb, 0, array_len, pixels.as_mut_ptr() as *mut jbyte);
    if jni::exception_check(env) {
        return Err("failed to read image data".to_string());
    }
    Ok(PromptImage {
        width: width as u32,
        height: height as u32,
        pixels,
    })
}

/// Validates the array shapes without touching pixel data so callers can
/// reject a marker count mismatch before copying megabytes of RGB bytes.
unsafe fn read_multi_image_metadata(
    env: JniEnvPtr,
    rgbs: jobjectArray,
    widths: jintArray,
    heights: jintArray,
) -> Result<MultiImageMetadata, String> {
    if rgbs.is_null() {
        return Err("image data is missing".to_string());
    }
    if widths.is_null() || heights.is_null() {
        return Err("image dimensions are missing".to_string());
    }
    let raw_count = jni::get_array_length(env, rgbs);
    if jni::exception_check(env) || raw_count < 0 {
        return Err("failed to read image data".to_string());
    }
    if raw_count == 0 {
        return Err("no images".to_string());
    }
    let count = raw_count as usize;
    if count > MAX_PROMPT_IMAGES {
        return Err(format!("too many images (maximum is {})", MAX_PROMPT_IMAGES));
    }
    let width_len = jni::get_array_length(env, widths);
    let height_len = jni::get_array_length(env, heights);
    if jni::exception_check(env) || width_len != raw_count || height_len != raw_count {
        return Err("image dimensions count does not match image count".to_string());
    }
    let mut width_values: Vec<jint> = vec![0; count];
    jni::get_int_array_region(env, widths, 0, raw_count, width_values.as_mut_ptr());
    let mut height_values: Vec<jint> = vec![0; count];
    jni::get_int_array_region(env, heights, 0, raw_count, height_values.as_mut_ptr());
    if jni::exception_check(env) {
        return Err("failed to read image dimensions".to_string());
    }
    Ok(MultiImageMetadata {
        count,
        widths: width_values,
        heights: height_values,
    })
}

unsafe fn read_multi_image_pixels(
    env: JniEnvPtr,
    rgbs: jobjectArray,
    metadata: &MultiImageMetadata,
) -> Result<Vec<PromptImage>, String> {
    let mut images = Vec::with_capacity(metadata.count);
    for index in 0..metadata.count {
        let element = jni::get_object_array_element(env, rgbs, index as jsize);
        if jni::exception_check(env) {
            if !element.is_null() {
                jni::delete_local_ref(env, element);
            }
            return Err("failed to read image data".to_string());
        }
        if element.is_null() {
            return Err("image data is missing".to_string());
        }
        let pixels = read_image_pixels(
            env,
            element as jbyteArray,
            metadata.widths[index],
            metadata.heights[index],
        );
        jni::delete_local_ref(env, element);
        images.push(pixels?);
    }
    Ok(images)
}

struct MtmdBitmapGuard(*mut ffi::mtmd_bitmap);

impl Drop for MtmdBitmapGuard {
    fn drop(&mut self) {
        if !self.0.is_null() {
            unsafe { ffi::mtmd_bitmap_free(self.0) };
        }
    }
}

struct MtmdChunksGuard(*mut ffi::mtmd_input_chunks);

impl Drop for MtmdChunksGuard {
    fn drop(&mut self) {
        if !self.0.is_null() {
            unsafe { ffi::mtmd_input_chunks_free(self.0) };
        }
    }
}

unsafe fn native_start_prompt_with_images_impl(
    env: JniEnvPtr,
    handle: jlong,
    jprompt: jstring,
    source: PromptImageSource,
    temperature: jfloat,
    top_p: jfloat,
    repeat_penalty: jfloat,
    min_p: jfloat,
) -> jint {
    let engine = match lookup_engine(handle) {
        Some(engine) => engine,
        None => {
            set_error("invalid engine handle");
            return PROMPT_ERROR;
        }
    };

    let mut state = lock(&engine.command_mutex);
    if engine.closing.load(Ordering::Acquire) {
        set_error("engine is closing");
        return PROMPT_ERROR;
    }
    if !engine.begin_generation() {
        if engine.closing.load(Ordering::Acquire) {
            set_error("engine is closing");
        } else {
            set_error("prompt processing cancelled");
        }
        return PROMPT_CANCELLED;
    }
    let mut generation_guard = ActiveGenerationGuard::new(&engine);

    state.prompt_tokens = 0;
    state.generated_tokens = 0;
    engine.has_logits.store(false, Ordering::Relaxed);
    if let Some(mtp) = state.mtp.as_mut() {
        mtp.session_active = false;
        mtp.adaptive.reset();
    }
    if state.mtp.is_some() && !state.context.is_null() {
        ffi::llama_set_embeddings_nextn(state.context, false, false);
    }

    let prompt = match jstring_to_utf8(env, jprompt) {
        Some(prompt) => prompt,
        None => {
            set_error("invalid prompt string");
            return PROMPT_ERROR;
        }
    };
    if prompt.is_empty() {
        set_error("empty prompt");
        return PROMPT_ERROR;
    }
    if state.mtmd.is_null() || state.context.is_null() || state.model.is_null() || state.vocab.is_null() {
        set_error("multimodal projector is not initialized");
        return PROMPT_ERROR;
    }
    let marker = ffi::mtmd_get_marker(state.mtmd);
    let marker_bytes: &[u8] = if marker.is_null() {
        b"<__media__>"
    } else {
        CStr::from_ptr(marker).to_bytes()
    };
    if !contains_bytes(&prompt, marker_bytes) {
        set_error("prompt is missing the multimodal media marker");
        return PROMPT_ERROR;
    }

    let images: Vec<PromptImage> = match source {
        PromptImageSource::Single { rgb, width, height } => {
            match read_image_pixels(env, rgb, width, height) {
                Ok(image) => vec![image],
                Err(message) => {
                    set_error(&message);
                    return PROMPT_ERROR;
                }
            }
        }
        PromptImageSource::Multiple { rgbs, widths, heights } => {
            let metadata = match read_multi_image_metadata(env, rgbs, widths, heights) {
                Ok(value) => value,
                Err(message) => {
                    set_error(&message);
                    return PROMPT_ERROR;
                }
            };
            // Every image needs its own media marker, in order.
            if count_occurrences(&prompt, marker_bytes) != metadata.count {
                set_error("prompt media marker count does not match image count");
                return PROMPT_ERROR;
            }
            match read_multi_image_pixels(env, rgbs, &metadata) {
                Ok(value) => value,
                Err(message) => {
                    set_error(&message);
                    return PROMPT_ERROR;
                }
            }
        }
    };

    let mut bitmaps: Vec<MtmdBitmapGuard> = Vec::with_capacity(images.len());
    for image in &images {
        let bitmap = ffi::mtmd_bitmap_init(image.width, image.height, image.pixels.as_ptr());
        if bitmap.is_null() {
            set_error("mtmd_bitmap_init failed");
            return PROMPT_ERROR;
        }
        bitmaps.push(MtmdBitmapGuard(bitmap));
    }
    let chunks = ffi::mtmd_input_chunks_init();
    if chunks.is_null() {
        set_error("mtmd_input_chunks_init failed");
        return PROMPT_ERROR;
    }
    let chunks = MtmdChunksGuard(chunks);
    let bitmap_ptrs: Vec<*const ffi::mtmd_bitmap> = bitmaps
        .iter()
        .map(|bitmap| bitmap.0 as *const ffi::mtmd_bitmap)
        .collect();

    let outcome: Result<(i32, llama_pos), String> = (|| {
        let input_text = ffi::mtmd_input_text {
            text: prompt.as_ptr() as *const c_char,
            text_len: prompt.len(),
            add_special: false,
            parse_special: true,
        };
        let tokenize_result = ffi::mtmd_tokenize(
            state.mtmd,
            chunks.0,
            &input_text,
            bitmap_ptrs.as_ptr(),
            bitmap_ptrs.len(),
        );
        if tokenize_result != 0 {
            return Err(format!("mtmd_tokenize failed with status {}", tokenize_result));
        }
        let prompt_tokens_raw = ffi::mtmd_helper_get_n_tokens(chunks.0);
        if prompt_tokens_raw == 0 || prompt_tokens_raw > i32::MAX as usize {
            return Err("multimodal prompt produced no tokens".to_string());
        }
        let prompt_tokens = prompt_tokens_raw as i32;
        let context_capacity = ffi::llama_n_ctx(state.context);
        if prompt_tokens as u32 >= context_capacity {
            return Err(format!(
                "multimodal prompt requires {} tokens but context capacity is {}",
                prompt_tokens, context_capacity
            ));
        }
        let batch_capacity = ffi::llama_n_batch(state.context).min(i32::MAX as u32) as i32;
        if batch_capacity <= 0 {
            return Err("invalid llama batch capacity".to_string());
        }
        let mut sampler_error = String::new();
        let new_sampler = build_sampler(
            state.vocab,
            temperature,
            top_p,
            repeat_penalty,
            min_p,
            &mut sampler_error,
        );
        if new_sampler.is_null() {
            return Err(if sampler_error.is_empty() {
                "sampler setup failed".to_string()
            } else {
                sampler_error
            });
        }
        ffi::llama_memory_clear(ffi::llama_get_memory(state.context), true);
        state.next_pos = 0;
        state.cached_tokens.clear();
        state.prefix_cache_valid = false;
        state.cache_dirty = false;
        state.last_prompt_bytes.clear();
        state.last_prompt_tokens.clear();
        if state.prefix_cache_enabled {
            if let Some(cache_path) = effective_cache_path(&state) {
                let _ = std::fs::remove_file(cache_path);
            }
        }
        if !state.sampler.is_null() {
            ffi::llama_sampler_free(state.sampler);
        }
        state.sampler = new_sampler;
        if engine.closing.load(Ordering::Acquire) {
            return Err("engine is closing".to_string());
        }
        if engine.generation_abort_requested() {
            return Err("prompt processing cancelled".to_string());
        }
        let mut new_n_past: llama_pos = 0;
        let eval_result = ffi::mtmd_helper_eval_chunks(
            state.mtmd,
            state.context,
            chunks.0,
            0,
            0,
            batch_capacity,
            true,
            &mut new_n_past,
        );
        if eval_result != 0 {
            return Err(format!(
                "mtmd_helper_eval_chunks failed with status {}",
                eval_result
            ));
        }
        if new_n_past < 0 {
            return Err("multimodal evaluation returned an invalid position".to_string());
        }
        if engine.closing.load(Ordering::Acquire) {
            return Err("engine is closing".to_string());
        }
        if engine.generation_abort_requested() {
            return Err("prompt processing cancelled".to_string());
        }
        Ok((prompt_tokens, new_n_past))
    })();

    // `bitmaps` / `chunks` guards free every C allocation on all exit paths.
    match outcome {
        Ok((prompt_tokens, new_n_past)) => {
            state.prompt_tokens = prompt_tokens;
            state.next_pos = new_n_past;
            engine.has_logits.store(true, Ordering::Relaxed);
            generation_guard.keep_active = true;
            clear_error();
            prompt_tokens
        }
        Err(message) => {
            if message == "engine is closing" {
                set_error("engine is closing");
                PROMPT_CANCELLED
            } else if message == "prompt processing cancelled" {
                set_error("prompt processing cancelled");
                PROMPT_CANCELLED
            } else {
                set_error(&message);
                PROMPT_ERROR
            }
        }
    }
}

unsafe fn native_start_prompt_with_image_impl(
    env: JniEnvPtr,
    handle: jlong,
    jprompt: jstring,
    rgb: jbyteArray,
    width: jint,
    height: jint,
    temperature: jfloat,
    top_p: jfloat,
    repeat_penalty: jfloat,
    min_p: jfloat,
) -> jint {
    native_start_prompt_with_images_impl(
        env,
        handle,
        jprompt,
        PromptImageSource::Single { rgb, width, height },
        temperature,
        top_p,
        repeat_penalty,
        min_p,
    )
}

unsafe fn native_start_prompt_impl(
    env: JniEnvPtr,
    handle: jlong,
    jprompt: jstring,
    temperature: jfloat,
    top_p: jfloat,
    repeat_penalty: jfloat,
    min_p: jfloat,
) -> jint {
    let engine = match lookup_engine(handle) {
        Some(engine) => engine,
        None => {
            set_error("invalid engine handle");
            return PROMPT_ERROR;
        }
    };

    let mut state = lock(&engine.command_mutex);
    if engine.closing.load(Ordering::Acquire) {
        set_error("engine is closing");
        return PROMPT_ERROR;
    }
    if !engine.begin_generation() {
        if engine.closing.load(Ordering::Acquire) {
            set_error("engine is closing");
        } else {
            set_error("prompt processing cancelled");
        }
        return PROMPT_CANCELLED;
    }
    let mut generation_guard = ActiveGenerationGuard::new(&engine);

    state.prompt_tokens = 0;
    state.generated_tokens = 0;
    engine.has_logits.store(false, Ordering::Relaxed);

    if let Some(mtp) = state.mtp.as_mut() {
        mtp.session_active = false;
        mtp.adaptive.reset();
    }
    if state.mtp.is_some() && !state.context.is_null() {
        ffi::llama_set_embeddings_nextn(state.context, false, false);
    }

    let prompt = match jstring_to_utf8(env, jprompt) {
        Some(prompt) => prompt,
        None => {
            set_error("invalid prompt string");
            return PROMPT_ERROR;
        }
    };
    if prompt.is_empty() {
        set_error("empty prompt");
        return PROMPT_ERROR;
    }
    if prompt.len() > i32::MAX as usize {
        set_error("prompt is too large");
        return PROMPT_ERROR;
    }
    if state.vocab.is_null() || state.context.is_null() || state.model.is_null() {
        set_error("engine is not initialized");
        return PROMPT_ERROR;
    }

    let context_capacity = ffi::llama_n_ctx(state.context);
    let batch_capacity_raw = ffi::llama_n_batch(state.context);
    if context_capacity < 2 || batch_capacity_raw == 0 {
        set_error("invalid llama context or batch capacity");
        return PROMPT_ERROR;
    }
    let batch_capacity = batch_capacity_raw.min(i32::MAX as u32) as i32;

    let incremental = if !state.last_prompt_bytes.is_empty()
        && prompt.starts_with(&state.last_prompt_bytes)
    {
        let suffix = &prompt[state.last_prompt_bytes.len()..];
        if suffix.is_empty() {
            Some(state.last_prompt_tokens.clone())
        } else {
            tokenize_prompt(state.vocab, suffix, false).ok().map(|mut appended| {
                let mut combined = state.last_prompt_tokens.clone();
                combined.append(&mut appended);
                combined
            })
        }
    } else {
        None
    };
    let tokens = match incremental {
        Some(tokens) if !tokens.is_empty() => tokens,
        _ => match tokenize_prompt(state.vocab, &prompt, true) {
            Ok(tokens) => tokens,
            Err(message) => {
                set_error(&message);
                return PROMPT_ERROR;
            }
        },
    };
    state.last_prompt_bytes = prompt.clone();
    state.last_prompt_tokens = tokens.clone();
    let actual_count = tokens.len() as i32;
    if actual_count as u32 >= context_capacity {
        set_error(&format!(
            "prompt requires {} tokens but context capacity is {}",
            actual_count, context_capacity
        ));
        return PROMPT_ERROR;
    }

    let mut sampler_error = String::new();
    let new_sampler = build_sampler(
        state.vocab,
        temperature,
        top_p,
        repeat_penalty,
        min_p,
        &mut sampler_error,
    );
    if new_sampler.is_null() {
        set_error(if sampler_error.is_empty() {
            "sampler setup failed"
        } else {
            sampler_error.as_str()
        });
        return PROMPT_ERROR;
    }

    // Reuse the KV prefix from the previous turn (system prompt + chat
    // history + previous assistant reply) and only decode the new suffix.
    // Always re-evaluate at least the last token so fresh logits exist.
    let mtp_loaded = state.mtp.is_some();
    let memory = ffi::llama_get_memory(state.context);
    let mut common = if mtp_loaded || !state.prefix_cache_enabled {
        0
    } else if state.prefix_cache_valid {
        pure::common_prefix_len(&state.cached_tokens, &tokens)
    } else {
        0
    };
    if common >= tokens.len() {
        common = tokens.len().saturating_sub(1);
    }
    if common == 0 {
        ffi::llama_memory_clear(memory, true);
        state.cached_tokens.clear();
    } else if state.cached_tokens.len() != common || state.cache_dirty {
        let trimmed = ffi::llama_memory_seq_rm(memory, 0, common as llama_pos, -1);
        if !trimmed {
            ffi::llama_memory_clear(memory, true);
            state.cached_tokens.clear();
            common = 0;
        } else {
            state.cached_tokens.truncate(common);
        }
    }
    if mtp_loaded {
        if let Some(m) = state.mtp.as_mut() {
            ffi::llama_memory_clear(ffi::llama_get_memory(m.ctx), true);
            m.pending_h.fill(0.0);
            m.verify_h.clear();
            m.verify_rows = 0;
            m.draft.clear();
            m.queue.clear();
        }
        ffi::llama_set_embeddings_nextn(state.context, true, false);
    }
    state.cache_dirty = false;
    state.next_pos = common as llama_pos;
    if !state.sampler.is_null() {
        ffi::llama_sampler_free(state.sampler);
    }
    state.sampler = new_sampler;

    let process_end = if mtp_loaded { tokens.len() - 1 } else { tokens.len() };
    let mut position: llama_pos = common as llama_pos;
    let mut offset: usize = common;
    state.cache_dirty = true;
    while offset < process_end {
        if engine.closing.load(Ordering::Acquire) {
            set_error("engine is closing");
            return PROMPT_CANCELLED;
        }
        if engine.generation_abort_requested() {
            set_error("prompt processing cancelled");
            return PROMPT_CANCELLED;
        }

        let remaining = (process_end - offset) as i32;
        let chunk_size = batch_capacity.min(remaining);
        let is_last_chunk = offset + chunk_size as usize == process_end;
        let mut decode_error = String::new();
        // For MTP, prompt positions need h_nextn rows (unmasked embeddings_nextn
        // stores them for all tokens) but no logits: output flags stay false.
        let outcome = decode_token_span(
            state.context,
            &tokens[offset..offset + chunk_size as usize],
            position,
            is_last_chunk && !mtp_loaded,
            &mut decode_error,
        );
        if outcome == DecodeOutcome::Aborted {
            if engine.closing.load(Ordering::Acquire) {
                set_error("engine is closing");
            } else {
                set_error("prompt processing cancelled");
            }
            return PROMPT_CANCELLED;
        }
        if outcome != DecodeOutcome::Success {
            set_error(&decode_error);
            return PROMPT_ERROR;
        }
        if mtp_loaded {
            let mut mtp_error = String::new();
            let mtp_outcome = mtp_after_target_decode(
                &mut state,
                &tokens[offset..offset + chunk_size as usize],
                position,
                &mut mtp_error,
            );
            if mtp_outcome == DecodeOutcome::Aborted {
                if engine.closing.load(Ordering::Acquire) {
                    set_error("engine is closing");
                } else {
                    set_error("prompt processing cancelled");
                }
                return PROMPT_CANCELLED;
            }
            if mtp_outcome != DecodeOutcome::Success {
                set_error(&mtp_error);
                return PROMPT_ERROR;
            }
        }
        offset += chunk_size as usize;
        position += chunk_size;
    }

    if engine.closing.load(Ordering::Acquire) {
        set_error("engine is closing");
        return PROMPT_CANCELLED;
    }
    if engine.generation_abort_requested() {
        set_error("prompt processing cancelled");
        return PROMPT_CANCELLED;
    }

    state.prompt_tokens = actual_count;
    state.next_pos = position;
    if mtp_loaded {
        let m = state.mtp.as_mut().unwrap();
        m.session_active = true;
        m.id_last = tokens[tokens.len() - 1];
        m.draft.clear();
        m.queue.clear();
        m.adaptive.reset();
        state.cached_tokens.clear();
        state.prefix_cache_valid = false;
    } else {
        state.cached_tokens.truncate(common);
        state.cached_tokens.extend_from_slice(&tokens[common..]);
        state.prefix_cache_valid = true;
    }
    state.cache_dirty = false;
    engine.has_logits.store(true, Ordering::Relaxed);
    generation_guard.keep_active = true;
    clear_error();
    actual_count
}

unsafe fn native_next_token_impl(
    env: JniEnvPtr,
    handle: jlong,
    status_out: jintArray,
) -> jbyteArray {
    let engine = match lookup_engine(handle) {
        Some(engine) => engine,
        None => {
            set_error("invalid engine handle");
            return return_token_status(env, status_out, TOKEN_STATUS_CLOSING_OR_INVALID);
        }
    };

    let mut state = lock(&engine.command_mutex);
    let mut generation_guard = ActiveGenerationGuard::new(&engine);
    if engine.closing.load(Ordering::Acquire) {
        set_error("engine is closing");
        return return_token_status(env, status_out, TOKEN_STATUS_CLOSING_OR_INVALID);
    }
    if engine.generation_abort_requested() {
        set_error("generation cancelled");
        return return_token_status(env, status_out, TOKEN_STATUS_CANCELLED);
    }

    if !engine.has_logits.load(Ordering::Relaxed)
        || state.context.is_null()
        || state.sampler.is_null()
        || state.vocab.is_null()
    {
        set_error("no active prompt");
        return return_token_status(env, status_out, TOKEN_STATUS_ERROR);
    }

    let context_capacity = ffi::llama_n_ctx(state.context);
    if state.next_pos >= context_capacity as i32 {
        engine.has_logits.store(false, Ordering::Relaxed);
        set_error("context capacity reached");
        return return_token_status(env, status_out, TOKEN_STATUS_ERROR);
    }

    if state.mtp.as_ref().is_some_and(|m| m.session_active) {
        return native_next_token_mtp_impl(env, &engine, &mut state, &mut generation_guard, status_out);
    }

    let token = ffi::llama_sampler_sample(state.sampler, state.context, -1);
    if ffi::llama_vocab_is_eog(state.vocab, token) {
        engine.has_logits.store(false, Ordering::Relaxed);
        clear_error();
        return return_token_status(env, status_out, TOKEN_STATUS_EOG);
    }

    let mut piece: Vec<u8> = Vec::new();
    let mut piece_error = String::new();
    if !token_piece_utf8(state.vocab, token, &mut piece, &mut piece_error) {
        engine.has_logits.store(false, Ordering::Relaxed);
        set_error(if piece_error.is_empty() {
            "token decode failed"
        } else {
            piece_error.as_str()
        });
        return return_token_status(env, status_out, TOKEN_STATUS_ERROR);
    }

    let mut decode_error = String::new();
    let outcome = decode_token_span(state.context, &[token], state.next_pos, true, &mut decode_error);
    if outcome == DecodeOutcome::Aborted {
        state.cache_dirty = true;
        engine.has_logits.store(false, Ordering::Relaxed);
        if engine.closing.load(Ordering::Acquire) {
            set_error("engine is closing");
            return return_token_status(env, status_out, TOKEN_STATUS_CLOSING_OR_INVALID);
        }
        set_error("generation cancelled");
        return return_token_status(env, status_out, TOKEN_STATUS_CANCELLED);
    }
    if outcome != DecodeOutcome::Success {
        state.cache_dirty = true;
        engine.has_logits.store(false, Ordering::Relaxed);
        set_error(&decode_error);
        return return_token_status(env, status_out, TOKEN_STATUS_ERROR);
    }
    state.next_pos = state.next_pos.wrapping_add(1);
    if state.prefix_cache_valid {
        state.cached_tokens.push(token);
    }

    if engine.closing.load(Ordering::Acquire) {
        engine.has_logits.store(false, Ordering::Relaxed);
        set_error("engine is closing");
        return return_token_status(env, status_out, TOKEN_STATUS_CLOSING_OR_INVALID);
    }
    if engine.generation_abort_requested() {
        engine.has_logits.store(false, Ordering::Relaxed);
        set_error("generation cancelled");
        return return_token_status(env, status_out, TOKEN_STATUS_CANCELLED);
    }

    let bytes = byte_array_from_bytes(env, &piece);
    if bytes.is_null() {
        engine.has_logits.store(false, Ordering::Relaxed);
        return return_token_status(env, status_out, TOKEN_STATUS_ERROR);
    }
    if !write_token_status(env, status_out, TOKEN_STATUS_OK) {
        jni::delete_local_ref(env, bytes);
        return ptr::null_mut();
    }

    state.generated_tokens = state.generated_tokens.wrapping_add(1);
    generation_guard.keep_active = true;
    clear_error();
    bytes
}

unsafe fn native_next_token_mtp_impl(
    env: JniEnvPtr,
    engine: &Engine,
    state: &mut NativeState,
    generation_guard: &mut ActiveGenerationGuard<'_>,
    status_out: jintArray,
) -> jbyteArray {
    if state.mtp.as_ref().unwrap().queue.is_empty() {
        let mut error = String::new();
        let paused = state.mtp.as_ref().unwrap().adaptive.is_paused();
        let n_draft;
        if paused {
            // Plain single-step decode: keep the draft context in sync, no logits.
            state.mtp.as_mut().unwrap().draft.clear();
            n_draft = 0;
        } else {
            let draft_outcome = mtp_draft(state, &mut error);
            if draft_outcome == DecodeOutcome::Aborted {
                engine.has_logits.store(false, Ordering::Relaxed);
                if engine.closing.load(Ordering::Acquire) {
                    set_error("engine is closing");
                    return return_token_status(env, status_out, TOKEN_STATUS_CLOSING_OR_INVALID);
                }
                set_error("generation cancelled");
                return return_token_status(env, status_out, TOKEN_STATUS_CANCELLED);
            }
            if draft_outcome != DecodeOutcome::Success {
                engine.has_logits.store(false, Ordering::Relaxed);
                set_error(&error);
                return return_token_status(env, status_out, TOKEN_STATUS_ERROR);
            }
            n_draft = state.mtp.as_ref().unwrap().draft.len();
        }
        let verify_outcome = mtp_verify_round(state, &mut error);
        if verify_outcome == DecodeOutcome::Aborted {
            engine.has_logits.store(false, Ordering::Relaxed);
            if engine.closing.load(Ordering::Acquire) {
                set_error("engine is closing");
                return return_token_status(env, status_out, TOKEN_STATUS_CLOSING_OR_INVALID);
            }
            set_error("generation cancelled");
            return return_token_status(env, status_out, TOKEN_STATUS_CANCELLED);
        }
        if verify_outcome != DecodeOutcome::Success {
            engine.has_logits.store(false, Ordering::Relaxed);
            set_error(&error);
            return return_token_status(env, status_out, TOKEN_STATUS_ERROR);
        }
        let m = state.mtp.as_mut().unwrap();
        let n_accepted = (m.queue.len() - 1) as u64;
        if n_draft == 0 {
            m.adaptive.note_plain_round();
        } else {
            m.adaptive.note_draft_round(n_draft, n_accepted as usize);
        }
    }

    let token = match state.mtp.as_mut().unwrap().queue.pop_front() {
        Some(t) => t,
        None => {
            engine.has_logits.store(false, Ordering::Relaxed);
            set_error("MTP produced no token");
            return return_token_status(env, status_out, TOKEN_STATUS_ERROR);
        }
    };
    if ffi::llama_vocab_is_eog(state.vocab, token) {
        engine.has_logits.store(false, Ordering::Relaxed);
        clear_error();
        return return_token_status(env, status_out, TOKEN_STATUS_EOG);
    }
    let mut piece: Vec<u8> = Vec::new();
    let mut piece_error = String::new();
    if !token_piece_utf8(state.vocab, token, &mut piece, &mut piece_error) {
        engine.has_logits.store(false, Ordering::Relaxed);
        set_error(if piece_error.is_empty() {
            "token decode failed"
        } else {
            piece_error.as_str()
        });
        return return_token_status(env, status_out, TOKEN_STATUS_ERROR);
    }
    let bytes = byte_array_from_bytes(env, &piece);
    if bytes.is_null() {
        engine.has_logits.store(false, Ordering::Relaxed);
        return return_token_status(env, status_out, TOKEN_STATUS_ERROR);
    }
    if !write_token_status(env, status_out, TOKEN_STATUS_OK) {
        jni::delete_local_ref(env, bytes);
        return ptr::null_mut();
    }
    state.generated_tokens = state.generated_tokens.wrapping_add(1);
    generation_guard.keep_active = true;
    clear_error();
    bytes
}

unsafe fn native_count_tokens_impl(
    env: JniEnvPtr,
    handle: jlong,
    jtext: jstring,
) -> jint {
    let engine = match lookup_engine(handle) {
        Some(engine) => engine,
        None => {
            set_error("invalid engine handle");
            return -1;
        }
    };
    let state = lock(&engine.command_mutex);
    if engine.closing.load(Ordering::Acquire) || state.vocab.is_null() {
        set_error("engine is not initialized");
        return -1;
    }
    let text = match jstring_to_utf8(env, jtext) {
        Some(text) => text,
        None => {
            set_error("invalid text string");
            return -1;
        }
    };
    if text.is_empty() {
        clear_error();
        return 0;
    }
    if text.len() > i32::MAX as usize {
        set_error("text is too large");
        return -1;
    }
    match tokenize_prompt(state.vocab, &text, true) {
        Ok(tokens) => {
            clear_error();
            tokens.len().min(i32::MAX as usize) as jint
        }
        Err(message) => {
            set_error(&message);
            -1
        }
    }
}

fn effective_cache_path(state: &NativeState) -> Option<PathBuf> {
    let base = state.prompt_cache_path.as_ref()?;
    let name = base.file_name()?.to_string_lossy();
    let parent = base.parent().unwrap_or_else(|| Path::new(""));
    Some(parent.join(pure::effective_cache_name(
        name.as_ref(),
        state.cache_backend,
        state.cache_n_ctx,
        state.cache_kv_type,
    )))
}

unsafe fn try_load_prompt_cache(state: &mut NativeState) -> bool {
    if !state.prefix_cache_enabled || state.mtp.is_some() {
        return false;
    }
    let path = match effective_cache_path(state) {
        Some(path) => path,
        None => return false,
    };
    if state.context.is_null() {
        return false;
    }
    let path_c = match CString::new(path.to_string_lossy().as_bytes()) {
        Ok(path) => path,
        Err(_) => return false,
    };
    let context_capacity = ffi::llama_n_ctx(state.context);
    let mut token_count: usize = 0;
    let header_size = ffi::llama_state_seq_load_file(
        state.context,
        path_c.as_ptr(),
        0,
        ptr::null_mut(),
        0,
        &mut token_count,
    );
    if header_size == 0 || token_count == 0 || token_count >= context_capacity as usize {
        return false;
    }
    let mut tokens: Vec<llama_token> = vec![0; token_count];
    let loaded = ffi::llama_state_seq_load_file(
        state.context,
        path_c.as_ptr(),
        0,
        tokens.as_mut_ptr(),
        token_count,
        &mut token_count,
    );
    if loaded == 0 || token_count == 0 {
        ffi::llama_memory_clear(ffi::llama_get_memory(state.context), true);
        return false;
    }
    tokens.truncate(token_count);
    state.next_pos = token_count as llama_pos;
    state.cached_tokens = tokens;
    state.prefix_cache_valid = true;
    true
}

unsafe fn native_set_prompt_cache_path_impl(
    env: JniEnvPtr,
    handle: jlong,
    jpath: jstring,
) -> jboolean {
    let engine = match lookup_engine(handle) {
        Some(engine) => engine,
        None => {
            set_error("invalid engine handle");
            return JNI_FALSE;
        }
    };
    let path = match jstring_to_utf8(env, jpath) {
        Some(bytes) => match String::from_utf8(bytes) {
            Ok(path) if !path.is_empty() && !path.contains('\0') => path,
            _ => {
                set_error("invalid prompt cache path");
                return JNI_FALSE;
            }
        },
        _ => {
            set_error("invalid prompt cache path");
            return JNI_FALSE;
        }
    };
    let mut state = lock(&engine.command_mutex);
    if engine.closing.load(Ordering::Acquire) || state.context.is_null() {
        set_error("engine is not initialized");
        return JNI_FALSE;
    }
    if !state.prefix_cache_enabled {
        return JNI_FALSE;
    }
    state.prompt_cache_path = Some(PathBuf::from(path));
    if state.mtp.is_some() {
        return JNI_FALSE;
    }
    if state.cached_tokens.is_empty() && !state.prefix_cache_valid {
        if try_load_prompt_cache(&mut state) {
            clear_error();
            return JNI_TRUE;
        }
    }
    JNI_FALSE
}

unsafe fn native_save_prompt_cache_impl(handle: jlong) -> jboolean {
    let engine = match lookup_engine(handle) {
        Some(engine) => engine,
        None => return JNI_FALSE,
    };
    let state = lock(&engine.command_mutex);
    if engine.closing.load(Ordering::Acquire)
        || state.context.is_null()
        || !state.prefix_cache_enabled
        || state.mtp.is_some()
        || !state.prefix_cache_valid
        || state.cache_dirty
        || state.cached_tokens.is_empty()
    {
        return JNI_FALSE;
    }
    let path = match effective_cache_path(&state) {
        Some(path) => path,
        None => return JNI_FALSE,
    };
    if let Some(parent) = path.parent() {
        let _ = std::fs::create_dir_all(parent);
    }
    let path_c = match CString::new(path.to_string_lossy().as_bytes()) {
        Ok(path) => path,
        Err(_) => return JNI_FALSE,
    };
    let saved = ffi::llama_state_seq_save_file(
        state.context,
        path_c.as_ptr(),
        0,
        state.cached_tokens.as_ptr(),
        state.cached_tokens.len(),
    );
    if saved == 0 { JNI_FALSE } else { JNI_TRUE }
}

unsafe fn native_clear_mmproj_impl(handle: jlong) -> jboolean {
    let engine = match lookup_engine(handle) {
        Some(engine) => engine,
        None => return JNI_FALSE,
    };
    let mut state = lock(&engine.command_mutex);
    if engine.closing.load(Ordering::Acquire) {
        return JNI_FALSE;
    }
    if !state.mtmd.is_null() {
        ffi::mtmd_free(state.mtmd);
        state.mtmd = ptr::null_mut();
    }
    JNI_TRUE
}

unsafe fn native_apply_chat_template_impl(
    env: JniEnvPtr,
    handle: jlong,
    roles: jobjectArray,
    contents: jobjectArray,
    add_assistant: jboolean,
) -> jstring {
    let engine = match lookup_engine(handle) {
        Some(engine) => engine,
        None => {
            set_error("invalid engine handle");
            return ptr::null_mut();
        }
    };

    let state = lock(&engine.command_mutex);
    if engine.closing.load(Ordering::Acquire) {
        set_error("engine is closing");
        return ptr::null_mut();
    }

    if state.model.is_null() {
        set_error("engine is not initialized");
        return ptr::null_mut();
    }
    if roles.is_null() || contents.is_null() {
        set_error("roles and contents must not be null");
        return ptr::null_mut();
    }

    let count = jni::get_array_length(env, roles);
    if jni::exception_check(env) {
        set_error("failed to read roles array");
        return ptr::null_mut();
    }
    if count <= 0 {
        set_error("chat messages must not be empty");
        return ptr::null_mut();
    }
    if jni::get_array_length(env, contents) != count {
        set_error("roles and contents must have the same length");
        return ptr::null_mut();
    }

    let mut role_storage: Vec<CString> = Vec::with_capacity(count as usize);
    let mut content_storage: Vec<CString> = Vec::with_capacity(count as usize);

    for i in 0..count {
        let role_obj = jni::get_object_array_element(env, roles, i);
        if jni::exception_check(env) {
            set_error("failed to read role element");
            return ptr::null_mut();
        }
        let content_obj = jni::get_object_array_element(env, contents, i);
        if jni::exception_check(env) {
            if !role_obj.is_null() {
                jni::delete_local_ref(env, role_obj);
            }
            set_error("failed to read content element");
            return ptr::null_mut();
        }
        if role_obj.is_null() || content_obj.is_null() {
            if !role_obj.is_null() {
                jni::delete_local_ref(env, role_obj);
            }
            if !content_obj.is_null() {
                jni::delete_local_ref(env, content_obj);
            }
            set_error("chat role and content must not be null");
            return ptr::null_mut();
        }

        let role = jstring_to_utf8(env, role_obj);
        let content = jstring_to_utf8(env, content_obj);
        jni::delete_local_ref(env, role_obj);
        jni::delete_local_ref(env, content_obj);
        let (role, content) = match (role, content) {
            (Some(role), Some(content)) => (role, content),
            _ => {
                set_error("invalid chat message string");
                return ptr::null_mut();
            }
        };
        if role.is_empty() {
            set_error("chat role must not be empty");
            return ptr::null_mut();
        }
        if role.contains(&0) || content.contains(&0) {
            set_error("chat messages containing NUL are not supported");
            return ptr::null_mut();
        }
        let role_c = match CString::new(role) {
            Ok(value) => value,
            Err(_) => {
                set_error("chat messages containing NUL are not supported");
                return ptr::null_mut();
            }
        };
        let content_c = match CString::new(content) {
            Ok(value) => value,
            Err(_) => {
                set_error("chat messages containing NUL are not supported");
                return ptr::null_mut();
            }
        };
        role_storage.push(role_c);
        content_storage.push(content_c);
    }

    let mut messages: Vec<llama_chat_message> = Vec::with_capacity(role_storage.len());
    for i in 0..role_storage.len() {
        messages.push(llama_chat_message {
            role: role_storage[i].as_ptr(),
            content: content_storage[i].as_ptr(),
        });
    }

    let model_template = ffi::llama_model_chat_template(state.model as *const llama_model, ptr::null());
    let no_model_template = model_template.is_null() || *model_template == 0;
    let selected_template = if no_model_template {
        ptr::null()
    } else {
        model_template
    };

    let mut formatted: Vec<u8> = Vec::new();
    let mut template_error = String::new();
    let formatted_ok = if is_qwen35_chat_template(model_template) {
        apply_qwen35_chat_template(
            &messages,
            add_assistant != JNI_FALSE,
            &mut formatted,
            &mut template_error,
        )
    } else {
        apply_chat_template_once(
            selected_template,
            &messages,
            add_assistant != JNI_FALSE,
            &mut formatted,
            &mut template_error,
        ) == 0
    };
    if !formatted_ok {
        if no_model_template {
            set_error(&format!(
                "model has no chat template and built-in ChatML fallback failed: {}",
                template_error
            ));
        } else {
            set_error(&format!(
                "model chat template is incompatible with bundled llama.cpp: {}",
                template_error
            ));
        }
        return ptr::null_mut();
    }

    let result = jstring_from_utf8(env, &formatted);
    if result.is_null() {
        set_error("failed to allocate formatted chat string");
        return ptr::null_mut();
    }
    clear_error();
    result
}

fn native_cancel_impl(handle: jlong) {
    if let Some(engine) = lookup_engine(handle) {
        engine.request_cancel();
    }
}

unsafe fn native_free_impl(handle: jlong) {
    let engine = match take_engine(handle) {
        Some(engine) => engine,
        None => return,
    };

    // Publish closure before waiting. Any command that already owns an Arc but
    // has not entered command_mutex will observe closing=true.
    engine.begin_close();

    let mut state = lock(&engine.command_mutex);
    engine.end_generation();
    release_native_resources(&mut state, &engine.has_logits);
}

// ---------------------------------------------------------------------------
// Exported JNI symbols
// ---------------------------------------------------------------------------

#[cfg(target_os = "android")]
#[no_mangle]
pub unsafe extern "system" fn JNI_OnLoad(_vm: *mut c_void, _reserved: *mut c_void) -> jint {
    let _ = catch_unwind(AssertUnwindSafe(|| unsafe {
        ffi::configure_native_environment();
    }));
    JNI_VERSION_1_6
}

#[cfg(target_os = "android")]
#[no_mangle]
pub unsafe extern "system" fn Java_com_pocketmoe_app_nativebridge_LlamaJni_nativeVersion(
    env: JniEnvPtr,
    _this: jobject,
) -> jstring {
    match catch_unwind(AssertUnwindSafe(|| unsafe {
        native_version_impl(env)
    })) {
        Ok(result) => result,
        Err(payload) => {
            set_error_from_panic("nativeVersion", payload.as_ref());
            ptr::null_mut()
        }
    }
}

#[cfg(target_os = "android")]
#[no_mangle]
pub unsafe extern "system" fn Java_com_pocketmoe_app_nativebridge_LlamaJni_nativeIsBackendAvailable(
    _env: JniEnvPtr,
    _this: jobject,
    backend: jint,
) -> jboolean {
    match catch_unwind(AssertUnwindSafe(|| {
        native_is_backend_available_impl(backend)
    })) {
        Ok(result) => result,
        Err(payload) => {
            set_error_from_panic("nativeIsBackendAvailable", payload.as_ref());
            JNI_FALSE
        }
    }
}

#[cfg(target_os = "android")]
#[no_mangle]
pub unsafe extern "system" fn Java_com_pocketmoe_app_nativebridge_LlamaJni_nativeLoadModel(
    env: JniEnvPtr,
    _this: jobject,
    jpath: jstring,
    context_size: jint,
    threads: jint,
    batch_size: jint,
    backend: jint,
    mtp_enabled: jboolean,
    mtp_draft_max: jint,
    kv_cache_mode: jint,
    prefix_cache_enabled: jboolean,
) -> jlong {
    match catch_unwind(AssertUnwindSafe(|| unsafe {
        native_load_model_impl(
            env,
            jpath,
            context_size,
            threads,
            batch_size,
            backend,
            mtp_enabled,
            mtp_draft_max,
            kv_cache_mode,
            prefix_cache_enabled,
        )
    })) {
        Ok(result) => result,
        Err(payload) => {
            set_error_from_panic("nativeLoadModel", payload.as_ref());
            0
        }
    }
}

#[cfg(target_os = "android")]
#[no_mangle]
pub unsafe extern "system" fn Java_com_pocketmoe_app_nativebridge_LlamaJni_nativeStartPrompt(
    env: JniEnvPtr,
    _this: jobject,
    handle: jlong,
    jprompt: jstring,
    temperature: jfloat,
    top_p: jfloat,
    repeat_penalty: jfloat,
    min_p: jfloat,
) -> jint {
    match catch_unwind(AssertUnwindSafe(|| unsafe {
        native_start_prompt_impl(
            env,
            handle,
            jprompt,
            temperature,
            top_p,
            repeat_penalty,
            min_p,
        )
    })) {
        Ok(result) => result,
        Err(payload) => {
            set_error_from_panic("nativeStartPrompt", payload.as_ref());
            PROMPT_ERROR
        }
    }
}

#[cfg(target_os = "android")]
#[no_mangle]
pub unsafe extern "system" fn Java_com_pocketmoe_app_nativebridge_LlamaJni_nativeSetMmproj(
    env: JniEnvPtr,
    _this: jobject,
    handle: jlong,
    jpath: jstring,
    threads: jint,
) -> jboolean {
    match catch_unwind(AssertUnwindSafe(|| unsafe {
        native_set_mmproj_impl(env, handle, jpath, threads)
    })) {
        Ok(result) => result,
        Err(payload) => {
            set_error_from_panic("nativeSetMmproj", payload.as_ref());
            JNI_FALSE
        }
    }
}

#[cfg(target_os = "android")]
#[no_mangle]
pub unsafe extern "system" fn Java_com_pocketmoe_app_nativebridge_LlamaJni_nativeStartPromptWithImage(
    env: JniEnvPtr,
    _this: jobject,
    handle: jlong,
    jprompt: jstring,
    rgb: jbyteArray,
    width: jint,
    height: jint,
    temperature: jfloat,
    top_p: jfloat,
    repeat_penalty: jfloat,
    min_p: jfloat,
) -> jint {
    match catch_unwind(AssertUnwindSafe(|| unsafe {
        native_start_prompt_with_image_impl(
            env,
            handle,
            jprompt,
            rgb,
            width,
            height,
            temperature,
            top_p,
            repeat_penalty,
            min_p,
        )
    })) {
        Ok(result) => result,
        Err(payload) => {
            set_error_from_panic("nativeStartPromptWithImage", payload.as_ref());
            PROMPT_ERROR
        }
    }
}

#[cfg(target_os = "android")]
#[no_mangle]
pub unsafe extern "system" fn Java_com_pocketmoe_app_nativebridge_LlamaJni_nativeStartPromptWithImages(
    env: JniEnvPtr,
    _this: jobject,
    handle: jlong,
    jprompt: jstring,
    rgbs: jobjectArray,
    widths: jintArray,
    heights: jintArray,
    temperature: jfloat,
    top_p: jfloat,
    repeat_penalty: jfloat,
    min_p: jfloat,
) -> jint {
    match catch_unwind(AssertUnwindSafe(|| unsafe {
        native_start_prompt_with_images_impl(
            env,
            handle,
            jprompt,
            PromptImageSource::Multiple {
                rgbs,
                widths,
                heights,
            },
            temperature,
            top_p,
            repeat_penalty,
            min_p,
        )
    })) {
        Ok(result) => result,
        Err(payload) => {
            set_error_from_panic("nativeStartPromptWithImages", payload.as_ref());
            PROMPT_ERROR
        }
    }
}

#[cfg(target_os = "android")]
#[no_mangle]
pub unsafe extern "system" fn Java_com_pocketmoe_app_nativebridge_LlamaJni_nativeNextToken(
    env: JniEnvPtr,
    _this: jobject,
    handle: jlong,
    status_out: jintArray,
) -> jbyteArray {
    match catch_unwind(AssertUnwindSafe(|| unsafe {
        native_next_token_impl(env, handle, status_out)
    })) {
        Ok(result) => result,
        Err(payload) => {
            set_error_from_panic("nativeNextToken", payload.as_ref());
            return_token_status(env, status_out, TOKEN_STATUS_ERROR)
        }
    }
}

#[cfg(target_os = "android")]
#[no_mangle]
pub unsafe extern "system" fn Java_com_pocketmoe_app_nativebridge_LlamaJni_nativeApplyChatTemplate(
    env: JniEnvPtr,
    _this: jobject,
    handle: jlong,
    roles: jobjectArray,
    contents: jobjectArray,
    add_assistant: jboolean,
) -> jstring {
    match catch_unwind(AssertUnwindSafe(|| unsafe {
        native_apply_chat_template_impl(env, handle, roles, contents, add_assistant)
    })) {
        Ok(result) => result,
        Err(payload) => {
            set_error_from_panic("nativeApplyChatTemplate", payload.as_ref());
            ptr::null_mut()
        }
    }
}

#[cfg(target_os = "android")]
#[no_mangle]
pub unsafe extern "system" fn Java_com_pocketmoe_app_nativebridge_LlamaJni_nativeCountTokens(
    env: JniEnvPtr,
    _this: jobject,
    handle: jlong,
    jtext: jstring,
) -> jint {
    match catch_unwind(AssertUnwindSafe(|| unsafe {
        native_count_tokens_impl(env, handle, jtext)
    })) {
        Ok(result) => result,
        Err(payload) => {
            set_error_from_panic("nativeCountTokens", payload.as_ref());
            -1
        }
    }
}

#[cfg(target_os = "android")]
#[no_mangle]
pub unsafe extern "system" fn Java_com_pocketmoe_app_nativebridge_LlamaJni_nativeSetPromptCachePath(
    env: JniEnvPtr,
    _this: jobject,
    handle: jlong,
    jpath: jstring,
) -> jboolean {
    match catch_unwind(AssertUnwindSafe(|| unsafe {
        native_set_prompt_cache_path_impl(env, handle, jpath)
    })) {
        Ok(result) => result,
        Err(payload) => {
            set_error_from_panic("nativeSetPromptCachePath", payload.as_ref());
            JNI_FALSE
        }
    }
}

#[cfg(target_os = "android")]
#[no_mangle]
pub unsafe extern "system" fn Java_com_pocketmoe_app_nativebridge_LlamaJni_nativeSavePromptCache(
    _env: JniEnvPtr,
    _this: jobject,
    handle: jlong,
) -> jboolean {
    match catch_unwind(AssertUnwindSafe(|| unsafe {
        native_save_prompt_cache_impl(handle)
    })) {
        Ok(result) => result,
        Err(payload) => {
            set_error_from_panic("nativeSavePromptCache", payload.as_ref());
            JNI_FALSE
        }
    }
}

#[cfg(target_os = "android")]
#[no_mangle]
pub unsafe extern "system" fn Java_com_pocketmoe_app_nativebridge_LlamaJni_nativeClearMmproj(
    _env: JniEnvPtr,
    _this: jobject,
    handle: jlong,
) -> jboolean {
    match catch_unwind(AssertUnwindSafe(|| unsafe {
        native_clear_mmproj_impl(handle)
    })) {
        Ok(result) => result,
        Err(payload) => {
            set_error_from_panic("nativeClearMmproj", payload.as_ref());
            JNI_FALSE
        }
    }
}

#[cfg(target_os = "android")]
#[no_mangle]
pub unsafe extern "system" fn Java_com_pocketmoe_app_nativebridge_LlamaJni_nativeCancel(
    _env: JniEnvPtr,
    _this: jobject,
    handle: jlong,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        native_cancel_impl(handle);
    }));
}

#[cfg(target_os = "android")]
#[no_mangle]
pub unsafe extern "system" fn Java_com_pocketmoe_app_nativebridge_LlamaJni_nativeFree(
    _env: JniEnvPtr,
    _this: jobject,
    handle: jlong,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| unsafe {
        native_free_impl(handle);
    }));
}

#[cfg(target_os = "android")]
#[no_mangle]
pub unsafe extern "system" fn Java_com_pocketmoe_app_nativebridge_LlamaJni_nativeLastError(
    env: JniEnvPtr,
    _this: jobject,
) -> jstring {
    match catch_unwind(AssertUnwindSafe(|| {
        let error = get_error();
        jstring_from_utf8(env, error.as_bytes())
    })) {
        Ok(result) => result,
        Err(_) => ptr::null_mut(),
    }
}

#[cfg(target_os = "android")]
#[no_mangle]
pub unsafe extern "system" fn Java_com_pocketmoe_app_nativebridge_LlamaJni_nativeMtpStats(
    env: JniEnvPtr,
    _this: jobject,
    handle: jlong,
) -> jstring {
    match catch_unwind(AssertUnwindSafe(|| unsafe {
        native_mtp_stats_impl(env, handle)
    })) {
        Ok(result) => result,
        Err(payload) => {
            set_error_from_panic("nativeMtpStats", payload.as_ref());
            ptr::null_mut()
        }
    }
}

unsafe fn native_mtp_stats_impl(env: JniEnvPtr, handle: jlong) -> jstring {
    let engine = match lookup_engine(handle) {
        Some(engine) => engine,
        None => {
            set_error("invalid engine handle");
            return ptr::null_mut();
        }
    };
    let state = lock(&engine.command_mutex);
    let text = match state.mtp.as_ref() {
        Some(m) => format!(
            "rounds={},drafts={},accepted={},plain={},paused={}",
            m.adaptive.stat_rounds,
            m.adaptive.stat_drafts,
            m.adaptive.stat_accepted,
            m.adaptive.stat_plain,
            if m.adaptive.is_paused() { 1 } else { 0 },
        ),
        None => return ptr::null_mut(),
    };
    clear_error();
    jstring_from_utf8(env, text.as_bytes())
}

#[cfg(test)]
mod mtp_adaptive_tests {
    use super::{MtpAdaptive, MTP_ACCEPT_WINDOW, MTP_PAUSE_ROUNDS};

    fn fill_low_accept(a: &mut MtpAdaptive, accepted: u32, rounds: usize) {
        for _ in 0..rounds {
            a.note_draft_round(3, accepted as usize);
        }
    }

    #[test]
    fn pauses_after_full_window_below_threshold_then_resumes() {
        let mut a = MtpAdaptive::default();
        for _ in 0..MTP_ACCEPT_WINDOW - 1 {
            a.note_draft_round(3, 0);
            assert!(!a.is_paused(), "window not full yet");
        }
        a.note_draft_round(3, 0);
        assert!(a.is_paused());
        assert_eq!(a.pause_left, MTP_PAUSE_ROUNDS);
        assert!(a.window.is_empty());
        assert_eq!(a.stat_rounds, 16);
        assert_eq!(a.stat_drafts, 48);
        assert_eq!(a.stat_accepted, 0);

        // While paused the state only counts plain rounds, one per step.
        assert!(a.note_plain_round());
        assert_eq!(a.pause_left, MTP_PAUSE_ROUNDS - 1);
        for _ in 1..MTP_PAUSE_ROUNDS {
            assert_eq!(a.note_plain_round(), a.pause_left > 0);
        }
        assert_eq!(a.pause_left, 0);
        assert!(!a.is_paused());
        assert_eq!(a.stat_plain, u64::from(MTP_PAUSE_ROUNDS));
        assert!(a.probe_pending);

        // A good draft round after the pause does not re-pause.
        a.note_draft_round(3, 2);
        assert!(!a.is_paused());
        assert_eq!(a.window.len(), 1);
    }

    #[test]
    fn good_acceptance_never_pauses() {
        let mut a = MtpAdaptive::default();
        for _ in 0..64 {
            a.note_draft_round(3, 1);
        }
        assert!(!a.is_paused());
        assert_eq!(a.window.len(), MTP_ACCEPT_WINDOW);
        assert!(!MtpAdaptive::window_suggests_pause(&a.window));
    }

    #[test]
    fn zero_accept_probe_round_repauses_immediately() {
        let mut a = MtpAdaptive::default();
        fill_low_accept(&mut a, 0, MTP_ACCEPT_WINDOW);
        assert!(a.is_paused());
        for _ in 0..MTP_PAUSE_ROUNDS {
            a.note_plain_round();
        }
        assert!(!a.is_paused());
        a.note_draft_round(3, 0);
        assert!(a.is_paused());
        assert_eq!(a.pause_left, MTP_PAUSE_ROUNDS);
    }

    #[test]
    fn reset_clears_pause_but_keeps_totals() {
        let mut a = MtpAdaptive::default();
        fill_low_accept(&mut a, 0, MTP_ACCEPT_WINDOW);
        a.note_plain_round();
        a.reset();
        assert!(!a.is_paused());
        assert!(a.window.is_empty());
        assert!(!a.probe_pending);
        assert_eq!(a.stat_rounds, 16);
        assert_eq!(a.stat_plain, 1);
    }
}
