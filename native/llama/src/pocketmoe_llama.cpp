#include <jni.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <exception>
#include <limits>
#include <memory>
#include <mutex>
#include <new>
#include <string>
#include <string_view>
#include <unordered_map>
#include <utility>
#include <vector>

#ifdef POCKETMOE_HAVE_LLAMA
#include <dlfcn.h>
#include "llama.h"
#endif

namespace {

constexpr jint TOKEN_STATUS_OK = 0;
constexpr jint TOKEN_STATUS_EOG = 1;
constexpr jint TOKEN_STATUS_CANCELLED = 2;
constexpr jint TOKEN_STATUS_ERROR = 3;
constexpr jint TOKEN_STATUS_CLOSING_OR_INVALID = 4;

constexpr jint PROMPT_ERROR = -1;
constexpr jint PROMPT_CANCELLED = -5;

constexpr jint BACKEND_CPU = 0;
constexpr jint BACKEND_HEXAGON = 1;
constexpr jint BACKEND_OPENCL = 2;

constexpr int32_t MAX_CONTEXT_SIZE = 262144;
constexpr int32_t MAX_BATCH_SIZE = 65536;
constexpr int32_t MAX_THREADS = 256;
constexpr size_t MAX_TOKEN_BYTES = 1U << 20;
constexpr size_t MAX_TEMPLATE_BYTES = 64U << 20;

std::mutex g_error_mutex;
std::string g_last_error;

void set_error(const std::string &message) {
    std::lock_guard<std::mutex> lock(g_error_mutex);
    g_last_error = message;
}

void clear_error() {
    std::lock_guard<std::mutex> lock(g_error_mutex);
    g_last_error.clear();
}

std::string get_error() {
    std::lock_guard<std::mutex> lock(g_error_mutex);
    return g_last_error;
}

#ifdef POCKETMOE_HAVE_LLAMA
void configure_native_environment() {
    Dl_info info{};
    if (dladdr(
            reinterpret_cast<void *>(&configure_native_environment),
            &info
        ) == 0 || info.dli_fname == nullptr) {
        return;
    }

    const std::string module_path(info.dli_fname);
    const size_t separator = module_path.find_last_of('/');
    if (separator == std::string::npos) return;
    const std::string module_dir =
        separator == 0 ? "/" : module_path.substr(0, separator);

    setenv("ADSP_LIBRARY_PATH", module_dir.c_str(), 1);
    setenv("CDSP_LIBRARY_PATH", module_dir.c_str(), 1);
    setenv("GGML_HEXAGON_LIBHTP_DIR", module_dir.c_str(), 1);

    const char *power_mode = std::getenv("GGML_HEXAGON_POWER_MODE");
    if (power_mode == nullptr || power_mode[0] == '\0') {
        setenv("GGML_HEXAGON_POWER_MODE", "balanced", 1);
    }
}
#endif

struct Engine {
    std::mutex command_mutex;
    std::mutex cancel_state_mutex;
    std::atomic<bool> closing{false};
    std::atomic<bool> abort_requested{false};
    bool generation_active = false;
    bool pending_cancel = false;
    int32_t prompt_tokens = 0;
    int32_t generated_tokens = 0;

#ifdef POCKETMOE_HAVE_LLAMA
    llama_model *model = nullptr;
    llama_context *context = nullptr;
    const llama_vocab *vocab = nullptr;
    llama_sampler *sampler = nullptr;
    bool has_logits = false;
    llama_pos next_pos = 0;

    void release_native_resources() noexcept {
        if (sampler != nullptr) {
            llama_sampler_free(sampler);
            sampler = nullptr;
        }
        if (context != nullptr) {
            llama_free(context);
            context = nullptr;
        }
        if (model != nullptr) {
            llama_model_free(model);
            model = nullptr;
        }
        vocab = nullptr;
        has_logits = false;
        next_pos = 0;
    }

    ~Engine() {
        release_native_resources();
    }
#else
    void release_native_resources() noexcept {
    }
#endif

    void reset_generation_state_locked() {
        generation_active = false;
        abort_requested.store(false, std::memory_order_release);
#ifdef POCKETMOE_HAVE_LLAMA
        has_logits = false;
#endif
    }

    bool begin_generation() {
        std::lock_guard<std::mutex> lock(cancel_state_mutex);
        if (closing.load(std::memory_order_acquire)) {
            pending_cancel = false;
            reset_generation_state_locked();
            return false;
        }
        if (pending_cancel) {
            pending_cancel = false;
            reset_generation_state_locked();
            return false;
        }
        reset_generation_state_locked();
        generation_active = true;
        return true;
    }

    void request_cancel() {
        std::lock_guard<std::mutex> lock(cancel_state_mutex);
        if (closing.load(std::memory_order_acquire)) return;
        if (generation_active) {
            abort_requested.store(true, std::memory_order_release);
        } else {
            pending_cancel = true;
        }
    }

    void end_generation() {
        std::lock_guard<std::mutex> lock(cancel_state_mutex);
        reset_generation_state_locked();
    }

    void begin_close() {
        std::lock_guard<std::mutex> lock(cancel_state_mutex);
        closing.store(true, std::memory_order_release);
        pending_cancel = false;
        generation_active = false;
        abort_requested.store(true, std::memory_order_release);
    }

    bool generation_abort_requested() const {
        return abort_requested.load(std::memory_order_acquire);
    }
};

struct ActiveGenerationGuard {
    Engine &engine;
    bool keep_active = false;

    ~ActiveGenerationGuard() {
        if (!keep_active) engine.end_generation();
    }
};

std::mutex g_registry_mutex;
std::unordered_map<jlong, std::shared_ptr<Engine>> g_engines;
std::atomic<jlong> g_next_handle{1};

std::shared_ptr<Engine> lookup_engine(jlong handle) {
    if (handle == 0) return nullptr;
    std::lock_guard<std::mutex> lock(g_registry_mutex);
    const auto it = g_engines.find(handle);
    return it == g_engines.end() ? nullptr : it->second;
}

std::shared_ptr<Engine> take_engine(jlong handle) {
    if (handle == 0) return nullptr;
    std::lock_guard<std::mutex> lock(g_registry_mutex);
    const auto it = g_engines.find(handle);
    if (it == g_engines.end()) return nullptr;
    auto engine = it->second;
    g_engines.erase(it);
    return engine;
}

jlong register_engine(const std::shared_ptr<Engine> &engine) {
    jlong handle = g_next_handle.fetch_add(1, std::memory_order_relaxed);
    if (handle <= 0) {
        handle = g_next_handle.exchange(2, std::memory_order_relaxed);
        if (handle <= 0) handle = 1;
    }
    std::lock_guard<std::mutex> lock(g_registry_mutex);
    g_engines.emplace(handle, engine);
    return handle;
}

void append_utf8(std::string &out, uint32_t cp) {
    if (cp <= 0x7F) {
        out.push_back(static_cast<char>(cp));
    } else if (cp <= 0x7FF) {
        out.push_back(static_cast<char>(0xC0 | (cp >> 6)));
        out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
    } else if (cp <= 0xFFFF) {
        out.push_back(static_cast<char>(0xE0 | (cp >> 12)));
        out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
        out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
    } else {
        out.push_back(static_cast<char>(0xF0 | (cp >> 18)));
        out.push_back(static_cast<char>(0x80 | ((cp >> 12) & 0x3F)));
        out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
        out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
    }
}

// JNI's GetStringUTFChars returns modified UTF-8. Convert the UTF-16 string
// directly so emoji and supplementary-plane characters reach llama.cpp as
// standard UTF-8.
bool jstring_to_utf8(JNIEnv *env, jstring value, std::string &out) {
    if (value == nullptr) return false;
    const jsize length = env->GetStringLength(value);
    if (env->ExceptionCheck()) return false;
    const jchar *chars = env->GetStringChars(value, nullptr);
    if (chars == nullptr) return false;

    out.clear();
    out.reserve(static_cast<size_t>(length));
    for (jsize i = 0; i < length; ++i) {
        uint32_t cp = chars[i];
        if (cp >= 0xD800 && cp <= 0xDBFF) {
            if (i + 1 < length) {
                const uint32_t low = chars[i + 1];
                if (low >= 0xDC00 && low <= 0xDFFF) {
                    cp = 0x10000 + ((cp - 0xD800) << 10) + (low - 0xDC00);
                    ++i;
                } else {
                    cp = 0xFFFD;
                }
            } else {
                cp = 0xFFFD;
            }
        } else if (cp >= 0xDC00 && cp <= 0xDFFF) {
            cp = 0xFFFD;
        }
        append_utf8(out, cp);
    }

    env->ReleaseStringChars(value, chars);
    return !env->ExceptionCheck();
}

void append_utf16(std::vector<jchar> &out, uint32_t cp) {
    if (cp <= 0xFFFF) {
        out.push_back(static_cast<jchar>(cp));
    } else {
        cp -= 0x10000;
        out.push_back(static_cast<jchar>(0xD800 + (cp >> 10)));
        out.push_back(static_cast<jchar>(0xDC00 + (cp & 0x3FF)));
    }
}

std::vector<jchar> utf8_to_utf16(const std::string &bytes) {
    std::vector<jchar> out;
    out.reserve(bytes.size());
    size_t i = 0;
    while (i < bytes.size()) {
        const uint8_t b0 = static_cast<uint8_t>(bytes[i]);
        uint32_t cp = 0xFFFD;
        size_t extra = 0;
        uint32_t minimum = 0;

        if (b0 < 0x80) {
            cp = b0;
        } else if ((b0 & 0xE0) == 0xC0) {
            cp = b0 & 0x1F;
            extra = 1;
            minimum = 0x80;
        } else if ((b0 & 0xF0) == 0xE0) {
            cp = b0 & 0x0F;
            extra = 2;
            minimum = 0x800;
        } else if ((b0 & 0xF8) == 0xF0) {
            cp = b0 & 0x07;
            extra = 3;
            minimum = 0x10000;
        } else {
            ++i;
            append_utf16(out, 0xFFFD);
            continue;
        }

        bool valid = i + extra < bytes.size();
        if (valid) {
            for (size_t j = 1; j <= extra; ++j) {
                const uint8_t b = static_cast<uint8_t>(bytes[i + j]);
                if ((b & 0xC0) != 0x80) {
                    valid = false;
                    break;
                }
                cp = (cp << 6) | (b & 0x3F);
            }
        }
        if (valid) {
            valid = cp >= minimum && cp <= 0x10FFFF &&
                    !(cp >= 0xD800 && cp <= 0xDFFF);
        }

        if (!valid) {
            ++i;
            append_utf16(out, 0xFFFD);
            continue;
        }

        i += extra + 1;
        append_utf16(out, cp);
    }
    return out;
}

jstring jstring_from_utf8(JNIEnv *env, const std::string &bytes) {
    const std::vector<jchar> utf16 = utf8_to_utf16(bytes);
    const jchar empty = 0;
    return env->NewString(
        utf16.empty() ? &empty : utf16.data(),
        static_cast<jsize>(utf16.size())
    );
}

jbyteArray byte_array_from_bytes(JNIEnv *env, const std::string &bytes) {
    if (bytes.size() > static_cast<size_t>(std::numeric_limits<jsize>::max())) {
        set_error("token byte sequence is too large");
        return nullptr;
    }
    jbyteArray result = env->NewByteArray(static_cast<jsize>(bytes.size()));
    if (result == nullptr) {
        set_error("failed to allocate token byte array");
        return nullptr;
    }
    if (!bytes.empty()) {
        env->SetByteArrayRegion(
            result,
            0,
            static_cast<jsize>(bytes.size()),
            reinterpret_cast<const jbyte *>(bytes.data())
        );
    }
    if (env->ExceptionCheck()) {
        env->DeleteLocalRef(result);
        set_error("failed to copy token byte array");
        return nullptr;
    }
    return result;
}

bool write_token_status(JNIEnv *env, jintArray status_out, jint status) {
    if (status_out == nullptr) {
        set_error("statusOut is null");
        return false;
    }
    if (env->GetArrayLength(status_out) < 1) {
        set_error("statusOut must contain at least one element");
        return false;
    }
    const jint value = status;
    env->SetIntArrayRegion(status_out, 0, 1, &value);
    if (env->ExceptionCheck()) {
        set_error("failed to write statusOut");
        return false;
    }
    return true;
}

jbyteArray return_token_status(JNIEnv *env, jintArray status_out, jint status) {
    write_token_status(env, status_out, status);
    return nullptr;
}

#ifdef POCKETMOE_HAVE_LLAMA

std::once_flag g_backend_once;

enum class DecodeOutcome {
    Success,
    Aborted,
    Error,
};

struct BatchExtDeleter {
    void operator()(llama_batch_ext *batch) const noexcept {
        if (batch != nullptr) llama_batch_ext_free(batch);
    }
};

using BatchExtPtr = std::unique_ptr<llama_batch_ext, BatchExtDeleter>;

void ensure_backends_initialized() {
    std::call_once(g_backend_once, []() {
        llama_backend_init();
    });
}

bool engine_abort_callback(void *data) {
    const auto *engine = static_cast<const Engine *>(data);
    return engine != nullptr &&
           (engine->closing.load(std::memory_order_acquire) ||
            engine->generation_abort_requested());
}

bool starts_with(const char *value, const char *prefix) {
    if (value == nullptr || prefix == nullptr) return false;
    const size_t prefix_length = std::strlen(prefix);
    return std::strncmp(value, prefix, prefix_length) == 0;
}

using BackendDevCountFn = size_t (*)();
using BackendDevGetFn = ggml_backend_dev_t (*)(size_t);
using BackendDevNameFn = const char *(*)(ggml_backend_dev_t);
using BackendDevDescriptionFn = const char *(*)(ggml_backend_dev_t);
using BackendDevTypeFn = enum ggml_backend_dev_type (*)(ggml_backend_dev_t);

struct BackendInspectionApi {
    BackendDevCountFn dev_count = nullptr;
    BackendDevGetFn dev_get = nullptr;
    BackendDevNameFn dev_name = nullptr;
    BackendDevDescriptionFn dev_description = nullptr;
    BackendDevTypeFn dev_type = nullptr;

    bool complete() const {
        return dev_count != nullptr && dev_get != nullptr &&
               dev_name != nullptr && dev_description != nullptr &&
               dev_type != nullptr;
    }
};

std::once_flag g_backend_api_once;
BackendInspectionApi g_backend_api;
void *g_ggml_handle = nullptr;
void *g_ggml_base_handle = nullptr;
void *g_llama_handle = nullptr;

void *resolve_platform_symbol(const char *symbol) {
    if (void *resolved = dlsym(RTLD_DEFAULT, symbol)) return resolved;

    struct LibraryCandidate {
        const char *library;
        void **handle;
    };
    const LibraryCandidate candidates[] = {
        {"libggml.so", &g_ggml_handle},
        {"libggml-base.so", &g_ggml_base_handle},
        {"libllama.so", &g_llama_handle},
    };
    for (const auto &candidate : candidates) {
        if (*candidate.handle == nullptr) {
            *candidate.handle = dlopen(candidate.library, RTLD_NOW | RTLD_LOCAL);
        }
        if (*candidate.handle != nullptr) {
            if (void *resolved = dlsym(*candidate.handle, symbol)) {
                return resolved;
            }
        }
    }
    return nullptr;
}

const BackendInspectionApi &backend_inspection_api() {
    std::call_once(g_backend_api_once, []() {
        g_backend_api.dev_count = reinterpret_cast<BackendDevCountFn>(
            resolve_platform_symbol("ggml_backend_dev_count")
        );
        g_backend_api.dev_get = reinterpret_cast<BackendDevGetFn>(
            resolve_platform_symbol("ggml_backend_dev_get")
        );
        g_backend_api.dev_name = reinterpret_cast<BackendDevNameFn>(
            resolve_platform_symbol("ggml_backend_dev_name")
        );
        g_backend_api.dev_description =
            reinterpret_cast<BackendDevDescriptionFn>(
                resolve_platform_symbol("ggml_backend_dev_description")
            );
        g_backend_api.dev_type = reinterpret_cast<BackendDevTypeFn>(
            resolve_platform_symbol("ggml_backend_dev_type")
        );
    });
    return g_backend_api;
}

bool is_hexagon_device(
    const BackendInspectionApi &api,
    ggml_backend_dev_t device
) {
    if (device == nullptr) return false;
    const char *name = api.dev_name(device);
    const char *description = api.dev_description(device);
    return name != nullptr && description != nullptr &&
           starts_with(name, "HTP") &&
           std::strcmp(description, "Hexagon") == 0;
}

ggml_backend_dev_t find_hexagon_device(const BackendInspectionApi &api) {
    ggml_backend_dev_t prefixed = nullptr;
    const size_t device_count = api.dev_count();
    for (size_t i = 0; i < device_count; ++i) {
        ggml_backend_dev_t device = api.dev_get(i);
        if (!is_hexagon_device(api, device)) continue;

        const char *name = api.dev_name(device);
        if (std::strcmp(name, "HTP0") == 0) return device;
        if (prefixed == nullptr && starts_with(name, "HTP0:")) {
            prefixed = device;
        }
    }
    return prefixed;
}

ggml_backend_dev_t find_backend_device(jint backend, std::string &error) {
    ensure_backends_initialized();
    const BackendInspectionApi &api = backend_inspection_api();
    if (!api.complete()) {
        error = "failed to resolve ggml backend inspection API";
        return nullptr;
    }

    if (backend == BACKEND_CPU) {
        const size_t device_count = api.dev_count();
        for (size_t i = 0; i < device_count; ++i) {
            ggml_backend_dev_t device = api.dev_get(i);
            if (device == nullptr) continue;
            const char *name = api.dev_name(device);
            if (api.dev_type(device) == GGML_BACKEND_DEVICE_TYPE_CPU &&
                name != nullptr && std::strcmp(name, "CPU") == 0) {
                return device;
            }
        }
        error = "CPU backend is unavailable";
        return nullptr;
    }

    if (backend == BACKEND_HEXAGON) {
        ggml_backend_dev_t device = find_hexagon_device(api);
        if (device == nullptr) {
            error = "Hexagon HTP0 backend is unavailable";
        }
        return device;
    }

    if (backend == BACKEND_OPENCL) {
        const size_t device_count = api.dev_count();
        for (size_t i = 0; i < device_count; ++i) {
            ggml_backend_dev_t device = api.dev_get(i);
            if (device == nullptr) continue;
            const char *name = api.dev_name(device);
            if (name != nullptr && std::strcmp(name, "GPUOpenCL") == 0) {
                return device;
            }
        }
        error = "OpenCL GPUOpenCL backend is unavailable";
        return nullptr;
    }

    error = "unsupported backend id " + std::to_string(backend) +
            " (expected 0=CPU, 1=Hexagon, 2=OpenCL)";
    return nullptr;
}

DecodeOutcome decode_token_span(
    Engine &engine,
    const llama_token *tokens,
    size_t count,
    llama_pos start_pos,
    bool output_last,
    std::string &error
) {
    if (count == 0) {
        error = "cannot decode an empty token batch";
        return DecodeOutcome::Error;
    }

    BatchExtPtr batch(llama_batch_ext_init(engine.context));
    if (batch == nullptr) {
        error = "failed to allocate extended batch";
        return DecodeOutcome::Error;
    }

    for (size_t i = 0; i < count; ++i) {
        const int32_t index =
            llama_batch_ext_add_token(batch.get(), 0, tokens[i]);
        if (index < 0) {
            error = "llama_batch_ext_add_token failed";
            return DecodeOutcome::Error;
        }
        const llama_pos position =
            start_pos + static_cast<llama_pos>(i);
        llama_pos single_position = position;
        if (!llama_batch_ext_set_pos(batch.get(), index, &single_position)) {
            error = "llama_batch_ext_set_pos failed";
            return DecodeOutcome::Error;
        }
        if (output_last && i + 1 == count &&
            !llama_batch_ext_set_output_logits(batch.get(), index, true)) {
            error = "llama_batch_ext_set_output_logits failed";
            return DecodeOutcome::Error;
        }
    }

    const int32_t status = llama_process(
        engine.context,
        LLAMA_PROCESS_TYPE_DECODE,
        batch.get()
    );
    if (status == 0) return DecodeOutcome::Success;
    if (status == 2) return DecodeOutcome::Aborted;
    error = "llama_process(decode) failed with code " +
            std::to_string(status);
    return DecodeOutcome::Error;
}

llama_sampler *build_sampler(float temperature, float top_p, std::string &error) {
    if (!std::isfinite(temperature)) {
        error = "temperature must be finite";
        return nullptr;
    }
    const bool greedy = temperature <= 0.0f;
    if (!greedy && (!std::isfinite(top_p) || top_p <= 0.0f || top_p > 1.0f)) {
        error = "topP must be in (0, 1] when temperature > 0";
        return nullptr;
    }

    llama_sampler_chain_params params = llama_sampler_chain_default_params();
    llama_sampler *chain = llama_sampler_chain_init(params);
    if (chain == nullptr) {
        error = "failed to create sampler chain";
        return nullptr;
    }

    if (greedy) {
        llama_sampler *sampler = llama_sampler_init_greedy();
        if (sampler == nullptr) {
            llama_sampler_free(chain);
            error = "failed to create greedy sampler";
            return nullptr;
        }
        llama_sampler_chain_add(chain, sampler);
        return chain;
    }

    if (top_p < 1.0f) {
        llama_sampler *sampler = llama_sampler_init_top_p(top_p, 1);
        if (sampler == nullptr) {
            llama_sampler_free(chain);
            error = "failed to create top-p sampler";
            return nullptr;
        }
        llama_sampler_chain_add(chain, sampler);
    }

    llama_sampler *sampler = llama_sampler_init_temp(temperature);
    if (sampler == nullptr) {
        llama_sampler_free(chain);
        error = "failed to create temperature sampler";
        return nullptr;
    }
    llama_sampler_chain_add(chain, sampler);

    sampler = llama_sampler_init_dist(LLAMA_DEFAULT_SEED);
    if (sampler == nullptr) {
        llama_sampler_free(chain);
        error = "failed to create distribution sampler";
        return nullptr;
    }
    llama_sampler_chain_add(chain, sampler);
    return chain;
}

bool token_piece_utf8(
    const llama_vocab *vocab,
    llama_token token,
    std::string &piece,
    std::string &error
) {
    char buf[256];
    int32_t needed = llama_token_to_piece(
        vocab, token, buf, static_cast<int32_t>(sizeof(buf)), 0, true
    );
    if (needed >= 0) {
        piece.assign(buf, static_cast<size_t>(needed));
        return true;
    }
    if (needed == std::numeric_limits<int32_t>::min()) {
        error = "token piece size overflow";
        return false;
    }

    const size_t size = static_cast<size_t>(-needed);
    if (size > MAX_TOKEN_BYTES) {
        error = "token piece exceeds safety limit";
        return false;
    }
    std::vector<char> large(size);
    needed = llama_token_to_piece(
        vocab,
        token,
        large.data(),
        static_cast<int32_t>(large.size()),
        0,
        true
    );
    if (needed < 0) {
        error = "failed to decode token piece";
        return false;
    }
    piece.assign(large.data(), static_cast<size_t>(needed));
    return true;
}

int apply_chat_template_once(
    const char *template_text,
    const std::vector<llama_chat_message> &messages,
    bool add_assistant,
    std::string &result,
    std::string &error
) {
    auto call = [&](char *buffer, int32_t length) -> int32_t {
        return llama_chat_apply_template(
            template_text,
            messages.data(),
            messages.size(),
            add_assistant,
            buffer,
            length
        );
    };

    int32_t needed = call(nullptr, 0);
    if (needed < 0) {
        error = "chat template is not supported by llama_chat_apply_template";
        return -1;
    }
    if (static_cast<size_t>(needed) > MAX_TEMPLATE_BYTES) {
        error = "formatted chat prompt exceeds safety limit";
        return -2;
    }

    std::vector<char> buffer(static_cast<size_t>(needed));
    int32_t written = call(
        buffer.empty() ? nullptr : buffer.data(),
        static_cast<int32_t>(buffer.size())
    );
    if (written < 0) {
        error = "llama_chat_apply_template failed";
        return -1;
    }
    if (written > needed) {
        if (static_cast<size_t>(written) > MAX_TEMPLATE_BYTES) {
            error = "formatted chat prompt exceeds safety limit";
            return -2;
        }
        buffer.resize(static_cast<size_t>(written));
        written = call(buffer.data(), written);
        if (written < 0) {
            error = "llama_chat_apply_template failed on retry";
            return -1;
        }
    }
    if (written > static_cast<int32_t>(buffer.size())) {
        error = "llama_chat_apply_template returned an inconsistent size";
        return -1;
    }

    if (written == 0) {
        result.clear();
    } else {
        result.assign(buffer.data(), static_cast<size_t>(written));
    }
    return 0;
}

bool template_contains(std::string_view text, std::string_view needle) {
    return text.find(needle) != std::string_view::npos;
}

bool is_ascii_whitespace(char ch) {
    return ch == ' ' || ch == '\t' || ch == '\n' ||
           ch == '\r' || ch == '\v' || ch == '\f';
}

std::string_view trim_ascii_whitespace(std::string_view text) {
    size_t begin = 0;
    size_t end = text.size();
    while (begin < end && is_ascii_whitespace(text[begin])) {
        ++begin;
    }
    while (end > begin && is_ascii_whitespace(text[end - 1])) {
        --end;
    }
    return text.substr(begin, end - begin);
}

bool is_qwen35_chat_template(const char *template_text) {
    if (template_text == nullptr || template_text[0] == '\0') return false;
    const std::string_view text(template_text);
    const bool has_chatml_markers =
        template_contains(text, "<|im_start|>") &&
        template_contains(text, "<|im_end|>");
    const bool has_enable_thinking =
        template_contains(text, "enable_thinking");
    const bool has_closed_thinking_marker =
        template_contains(text, "<think>\\n\\n</think>\\n\\n");
    const bool has_qwen35_branches =
        template_contains(text, "render_content") ||
        template_contains(text, "<think>\\n' }}");
    return has_chatml_markers && has_enable_thinking &&
           has_closed_thinking_marker && has_qwen35_branches;
}

bool apply_qwen35_chat_template(
    const std::vector<llama_chat_message> &messages,
    bool add_assistant,
    std::string &result,
    std::string &error
) {
    if (messages.empty()) {
        error = "chat messages must not be empty";
        return false;
    }

    size_t last_user_index = 0;
    bool has_user_message = false;
    for (size_t i = 0; i < messages.size(); ++i) {
        const std::string_view role(messages[i].role);
        if (role == "system") {
            if (i != 0) {
                error = "Qwen3.5 chat template requires system to be first";
                return false;
            }
        } else if (role == "user") {
            last_user_index = i;
            has_user_message = true;
        } else if (role != "assistant") {
            error = "Qwen3.5 chat template only supports system/user/assistant";
            return false;
        }
    }
    if (!has_user_message) {
        error = "Qwen3.5 chat template requires at least one user message";
        return false;
    }

    result.clear();
    for (size_t i = 0; i < messages.size(); ++i) {
        const std::string_view role(messages[i].role);
        const std::string_view raw_content =
            messages[i].content == nullptr
                ? std::string_view()
                : std::string_view(messages[i].content);
        const std::string_view content =
            trim_ascii_whitespace(raw_content);
        result.append("<|im_start|>");
        result.append(messages[i].role);
        result.push_back('\n');
        if (role == "assistant" && i > last_user_index) {
            result.append("<think>\n\n</think>\n\n");
        }
        if (!content.empty()) {
            result.append(content.data(), content.size());
        }
        result.append("<|im_end|>\n");
        if (result.size() > MAX_TEMPLATE_BYTES) {
            error = "formatted chat prompt exceeds safety limit";
            return false;
        }
    }
    if (add_assistant) {
        result.append("<|im_start|>assistant\n<think>\n\n</think>\n\n");
    }
    if (result.size() > MAX_TEMPLATE_BYTES) {
        error = "formatted chat prompt exceeds safety limit";
        return false;
    }
    return true;
}

#endif  // POCKETMOE_HAVE_LLAMA

}  // namespace

extern "C" {

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *, void *) {
#ifdef POCKETMOE_HAVE_LLAMA
    configure_native_environment();
#endif
    return JNI_VERSION_1_6;
}

JNIEXPORT jstring JNICALL
Java_com_pocketmoe_app_nativebridge_LlamaJni_nativeVersion(JNIEnv *env, jobject) {
    try {
#ifdef POCKETMOE_HAVE_LLAMA
        const std::string version =
            std::string("pocketmoe_llama/0.2.0 (llama.cpp ") + llama_version() + ")";
        return jstring_from_utf8(env, version);
#else
        return jstring_from_utf8(
            env, "pocketmoe_llama/0.2.0 (stub, llama.cpp not linked)"
        );
#endif
    } catch (const std::exception &e) {
        set_error(std::string("nativeVersion failed: ") + e.what());
        return nullptr;
    } catch (...) {
        set_error("nativeVersion failed");
        return nullptr;
    }
}

JNIEXPORT jboolean JNICALL
Java_com_pocketmoe_app_nativebridge_LlamaJni_nativeIsBackendAvailable(
    JNIEnv *,
    jobject,
    jint backend
) {
    try {
#ifdef POCKETMOE_HAVE_LLAMA
        std::string backend_error;
        if (find_backend_device(backend, backend_error) == nullptr) {
            set_error(backend_error);
            return JNI_FALSE;
        }
        clear_error();
        return JNI_TRUE;
#else
        (void) backend;
        set_error("llama.cpp submodule is not linked");
        return JNI_FALSE;
#endif
    } catch (const std::exception &e) {
        set_error(std::string("nativeIsBackendAvailable failed: ") + e.what());
        return JNI_FALSE;
    } catch (...) {
        set_error("nativeIsBackendAvailable failed");
        return JNI_FALSE;
    }
}

JNIEXPORT jlong JNICALL
Java_com_pocketmoe_app_nativebridge_LlamaJni_nativeLoadModel(
    JNIEnv *env,
    jobject,
    jstring jpath,
    jint context_size,
    jint threads,
    jint batch_size,
    jint backend
) {
    try {
#ifdef POCKETMOE_HAVE_LLAMA
        std::string path;
        if (!jstring_to_utf8(env, jpath, path) || path.empty()) {
            set_error("empty or invalid model path");
            return 0;
        }
        if (path.find('\0') != std::string::npos) {
            set_error("model path contains NUL byte");
            return 0;
        }

        const int32_t requested_context =
            context_size > 0 ? context_size : 4096;
        if (requested_context < 2 || requested_context > MAX_CONTEXT_SIZE) {
            set_error("contextSize is outside the supported range");
            return 0;
        }
        const int32_t requested_threads = threads > 0
            ? std::min<int32_t>(threads, MAX_THREADS)
            : 4;
        const int32_t requested_batch = batch_size > 0
            ? std::min<int32_t>(batch_size, MAX_BATCH_SIZE)
            : 512;

        std::string backend_error;
        ggml_backend_dev_t selected_device =
            find_backend_device(backend, backend_error);
        if (selected_device == nullptr) {
            set_error(backend_error);
            return 0;
        }

        auto engine = std::make_shared<Engine>();
        llama_model_params model_params = llama_model_default_params();
        model_params.n_gpu_layers = 0;
        ggml_backend_dev_t selected_devices[] = {
            selected_device,
            nullptr,
        };
        if (backend != BACKEND_CPU) {
            model_params.devices = selected_devices;
            model_params.n_gpu_layers = 99;
        }
        llama_model *model = llama_model_load_from_file(path.c_str(), model_params);
        if (model == nullptr) {
            set_error("llama_model_load_from_file failed");
            return 0;
        }
        engine->model = model;

        llama_context_params context_params = llama_context_default_params();
        context_params.n_ctx = static_cast<uint32_t>(requested_context);
        uint32_t effective_batch = static_cast<uint32_t>(
            std::min(requested_batch, requested_context)
        );
        if (backend == BACKEND_HEXAGON) {
            effective_batch = std::min<uint32_t>(effective_batch, 128);
        }
        context_params.n_batch = effective_batch;
        context_params.n_ubatch = effective_batch;
        context_params.n_threads = requested_threads;
        context_params.n_threads_batch = requested_threads;
        context_params.abort_callback = engine_abort_callback;
        context_params.abort_callback_data = engine.get();

        llama_context *context = llama_init_from_model(model, context_params);
        if (context == nullptr) {
            set_error("llama_init_from_model failed");
            return 0;
        }
        engine->context = context;
        engine->vocab = llama_model_get_vocab(model);
        if (engine->vocab == nullptr) {
            engine->release_native_resources();
            set_error("llama_model_get_vocab returned null");
            return 0;
        }

        const jlong handle = register_engine(engine);
        clear_error();
        return handle;
#else
        (void) env;
        (void) jpath;
        (void) context_size;
        (void) threads;
        (void) batch_size;
        (void) backend;
        set_error("llama.cpp submodule is not linked");
        return 0;
#endif
    } catch (const std::bad_alloc &) {
        set_error("nativeLoadModel out of memory");
        return 0;
    } catch (const std::exception &e) {
        set_error(std::string("nativeLoadModel failed: ") + e.what());
        return 0;
    } catch (...) {
        set_error("nativeLoadModel failed");
        return 0;
    }
}

JNIEXPORT jint JNICALL
Java_com_pocketmoe_app_nativebridge_LlamaJni_nativeStartPrompt(
    JNIEnv *env,
    jobject,
    jlong handle,
    jstring jprompt,
    jfloat temperature,
    jfloat top_p
) {
    try {
        auto engine = lookup_engine(handle);
        if (engine == nullptr) {
            set_error("invalid engine handle");
            return PROMPT_ERROR;
        }

        std::lock_guard<std::mutex> command_lock(engine->command_mutex);
        if (engine->closing.load(std::memory_order_acquire)) {
            set_error("engine is closing");
            return PROMPT_ERROR;
        }
        if (!engine->begin_generation()) {
            if (engine->closing.load(std::memory_order_acquire)) {
                set_error("engine is closing");
            } else {
                set_error("prompt processing cancelled");
            }
            return PROMPT_CANCELLED;
        }
        ActiveGenerationGuard generation_guard{*engine};

        engine->prompt_tokens = 0;
        engine->generated_tokens = 0;

#ifdef POCKETMOE_HAVE_LLAMA
        engine->has_logits = false;

        std::string prompt;
        if (!jstring_to_utf8(env, jprompt, prompt)) {
            set_error("invalid prompt string");
            return PROMPT_ERROR;
        }
        if (prompt.empty()) {
            set_error("empty prompt");
            return PROMPT_ERROR;
        }
        if (prompt.size() > static_cast<size_t>(std::numeric_limits<int32_t>::max())) {
            set_error("prompt is too large");
            return PROMPT_ERROR;
        }
        if (engine->vocab == nullptr || engine->context == nullptr ||
            engine->model == nullptr) {
            set_error("engine is not initialized");
            return PROMPT_ERROR;
        }

        const uint32_t context_capacity = llama_n_ctx(engine->context);
        const uint32_t batch_capacity_raw = llama_n_batch(engine->context);
        if (context_capacity < 2 || batch_capacity_raw == 0) {
            set_error("invalid llama context or batch capacity");
            return PROMPT_ERROR;
        }
        const int32_t batch_capacity = static_cast<int32_t>(
            std::min<uint32_t>(
                batch_capacity_raw,
                static_cast<uint32_t>(std::numeric_limits<int32_t>::max())
            )
        );

        int32_t token_count = llama_tokenize(
            engine->vocab,
            prompt.data(),
            static_cast<int32_t>(prompt.size()),
            nullptr,
            0,
            true,
            true
        );
        if (token_count == std::numeric_limits<int32_t>::min()) {
            set_error("prompt token count overflow");
            return PROMPT_ERROR;
        }
        if (token_count < 0) token_count = -token_count;
        if (token_count <= 0) {
            set_error("prompt produced no tokens");
            return PROMPT_ERROR;
        }
        if (static_cast<uint32_t>(token_count) >= context_capacity) {
            set_error(
                "prompt requires " + std::to_string(token_count) +
                " tokens but context capacity is " +
                std::to_string(context_capacity)
            );
            return PROMPT_ERROR;
        }

        std::vector<llama_token> tokens(static_cast<size_t>(token_count));
        const int32_t actual_count = llama_tokenize(
            engine->vocab,
            prompt.data(),
            static_cast<int32_t>(prompt.size()),
            tokens.data(),
            token_count,
            true,
            true
        );
        if (actual_count <= 0 || actual_count > token_count) {
            set_error("llama_tokenize failed");
            return PROMPT_ERROR;
        }
        tokens.resize(static_cast<size_t>(actual_count));

        std::string sampler_error;
        llama_sampler *new_sampler =
            build_sampler(temperature, top_p, sampler_error);
        if (new_sampler == nullptr) {
            set_error(sampler_error.empty() ? "sampler setup failed" : sampler_error);
            return PROMPT_ERROR;
        }

        // Every prompt is self-contained. Clearing here prevents stale positions
        // or duplicate history from leaking into this generation.
        llama_memory_clear(llama_get_memory(engine->context), true);
        engine->next_pos = 0;
        if (engine->sampler != nullptr) {
            llama_sampler_free(engine->sampler);
        }
        engine->sampler = new_sampler;

        llama_pos position = 0;
        for (size_t offset = 0; offset < tokens.size();) {
            if (engine->closing.load(std::memory_order_acquire)) {
                set_error("engine is closing");
                return PROMPT_CANCELLED;
            }
            if (engine->generation_abort_requested()) {
                set_error("prompt processing cancelled");
                return PROMPT_CANCELLED;
            }

            const int32_t remaining = static_cast<int32_t>(
                tokens.size() - offset
            );
            const int32_t chunk_size = std::min(batch_capacity, remaining);
            const bool is_last_chunk =
                offset + static_cast<size_t>(chunk_size) == tokens.size();
            std::string decode_error;
            const DecodeOutcome outcome = decode_token_span(
                *engine,
                tokens.data() + offset,
                static_cast<size_t>(chunk_size),
                position,
                is_last_chunk,
                decode_error
            );
            if (outcome == DecodeOutcome::Aborted) {
                if (engine->closing.load(std::memory_order_acquire)) {
                    set_error("engine is closing");
                } else {
                    set_error("prompt processing cancelled");
                }
                return PROMPT_CANCELLED;
            }
            if (outcome != DecodeOutcome::Success) {
                set_error(decode_error);
                return PROMPT_ERROR;
            }
            offset += static_cast<size_t>(chunk_size);
            position += chunk_size;
        }

        if (engine->closing.load(std::memory_order_acquire)) {
            set_error("engine is closing");
            return PROMPT_CANCELLED;
        }
        if (engine->generation_abort_requested()) {
            set_error("prompt processing cancelled");
            return PROMPT_CANCELLED;
        }

        engine->prompt_tokens = actual_count;
        engine->next_pos = position;
        engine->has_logits = true;
        generation_guard.keep_active = true;
        clear_error();
        return actual_count;
#else
        (void) env;
        (void) jprompt;
        (void) temperature;
        (void) top_p;
        set_error("llama.cpp submodule is not linked");
        return PROMPT_ERROR;
#endif
    } catch (const std::bad_alloc &) {
        set_error("nativeStartPrompt out of memory");
        return PROMPT_ERROR;
    } catch (const std::exception &e) {
        set_error(std::string("nativeStartPrompt failed: ") + e.what());
        return PROMPT_ERROR;
    } catch (...) {
        set_error("nativeStartPrompt failed");
        return PROMPT_ERROR;
    }
}

JNIEXPORT jbyteArray JNICALL
Java_com_pocketmoe_app_nativebridge_LlamaJni_nativeNextToken(
    JNIEnv *env,
    jobject,
    jlong handle,
    jintArray status_out
) {
    try {
        auto engine = lookup_engine(handle);
        if (engine == nullptr) {
            set_error("invalid engine handle");
            return return_token_status(
                env, status_out, TOKEN_STATUS_CLOSING_OR_INVALID
            );
        }

        std::lock_guard<std::mutex> command_lock(engine->command_mutex);
        ActiveGenerationGuard generation_guard{*engine};
        if (engine->closing.load(std::memory_order_acquire)) {
            set_error("engine is closing");
            return return_token_status(
                env, status_out, TOKEN_STATUS_CLOSING_OR_INVALID
            );
        }
        if (engine->generation_abort_requested()) {
            set_error("generation cancelled");
            return return_token_status(
                env, status_out, TOKEN_STATUS_CANCELLED
            );
        }

#ifdef POCKETMOE_HAVE_LLAMA
        if (!engine->has_logits || engine->context == nullptr ||
            engine->sampler == nullptr || engine->vocab == nullptr) {
            set_error("no active prompt");
            return return_token_status(env, status_out, TOKEN_STATUS_ERROR);
        }

        const uint32_t context_capacity = llama_n_ctx(engine->context);
        if (engine->next_pos >= static_cast<llama_pos>(context_capacity)) {
            engine->has_logits = false;
            set_error("context capacity reached");
            return return_token_status(env, status_out, TOKEN_STATUS_ERROR);
        }

        const llama_token token =
            llama_sampler_sample(engine->sampler, engine->context, -1);
        if (llama_vocab_is_eog(engine->vocab, token)) {
            engine->has_logits = false;
            clear_error();
            return return_token_status(env, status_out, TOKEN_STATUS_EOG);
        }

        std::string piece;
        std::string piece_error;
        if (!token_piece_utf8(engine->vocab, token, piece, piece_error)) {
            engine->has_logits = false;
            set_error(piece_error.empty() ? "token decode failed" : piece_error);
            return return_token_status(env, status_out, TOKEN_STATUS_ERROR);
        }

        std::string decode_error;
        const DecodeOutcome outcome = decode_token_span(
            *engine,
            &token,
            1,
            engine->next_pos,
            true,
            decode_error
        );
        if (outcome == DecodeOutcome::Aborted) {
            engine->has_logits = false;
            if (engine->closing.load(std::memory_order_acquire)) {
                set_error("engine is closing");
                return return_token_status(
                    env, status_out, TOKEN_STATUS_CLOSING_OR_INVALID
                );
            }
            set_error("generation cancelled");
            return return_token_status(
                env, status_out, TOKEN_STATUS_CANCELLED
            );
        }
        if (outcome != DecodeOutcome::Success) {
            engine->has_logits = false;
            set_error(decode_error);
            return return_token_status(env, status_out, TOKEN_STATUS_ERROR);
        }
        engine->next_pos += 1;

        if (engine->closing.load(std::memory_order_acquire)) {
            engine->has_logits = false;
            set_error("engine is closing");
            return return_token_status(
                env, status_out, TOKEN_STATUS_CLOSING_OR_INVALID
            );
        }
        if (engine->generation_abort_requested()) {
            engine->has_logits = false;
            set_error("generation cancelled");
            return return_token_status(
                env, status_out, TOKEN_STATUS_CANCELLED
            );
        }

        jbyteArray bytes = byte_array_from_bytes(env, piece);
        if (bytes == nullptr) {
            engine->has_logits = false;
            return return_token_status(env, status_out, TOKEN_STATUS_ERROR);
        }
        if (!write_token_status(env, status_out, TOKEN_STATUS_OK)) {
            env->DeleteLocalRef(bytes);
            return nullptr;
        }

        engine->generated_tokens += 1;
        generation_guard.keep_active = true;
        clear_error();
        return bytes;
#else
        (void) env;
        set_error("llama.cpp submodule is not linked");
        return return_token_status(env, status_out, TOKEN_STATUS_ERROR);
#endif
    } catch (const std::bad_alloc &) {
        set_error("nativeNextToken out of memory");
        return return_token_status(env, status_out, TOKEN_STATUS_ERROR);
    } catch (const std::exception &e) {
        set_error(std::string("nativeNextToken failed: ") + e.what());
        return return_token_status(env, status_out, TOKEN_STATUS_ERROR);
    } catch (...) {
        set_error("nativeNextToken failed");
        return return_token_status(env, status_out, TOKEN_STATUS_ERROR);
    }
}

JNIEXPORT jstring JNICALL
Java_com_pocketmoe_app_nativebridge_LlamaJni_nativeApplyChatTemplate(
    JNIEnv *env,
    jobject,
    jlong handle,
    jobjectArray roles,
    jobjectArray contents,
    jboolean add_assistant
) {
    try {
        auto engine = lookup_engine(handle);
        if (engine == nullptr) {
            set_error("invalid engine handle");
            return nullptr;
        }

        std::lock_guard<std::mutex> command_lock(engine->command_mutex);
        if (engine->closing.load(std::memory_order_acquire)) {
            set_error("engine is closing");
            return nullptr;
        }

#ifdef POCKETMOE_HAVE_LLAMA
        if (engine->model == nullptr) {
            set_error("engine is not initialized");
            return nullptr;
        }
        if (roles == nullptr || contents == nullptr) {
            set_error("roles and contents must not be null");
            return nullptr;
        }

        const jsize count = env->GetArrayLength(roles);
        if (env->ExceptionCheck()) {
            set_error("failed to read roles array");
            return nullptr;
        }
        if (count <= 0) {
            set_error("chat messages must not be empty");
            return nullptr;
        }
        if (env->GetArrayLength(contents) != count) {
            set_error("roles and contents must have the same length");
            return nullptr;
        }

        std::vector<std::string> role_storage;
        std::vector<std::string> content_storage;
        role_storage.reserve(static_cast<size_t>(count));
        content_storage.reserve(static_cast<size_t>(count));

        for (jsize i = 0; i < count; ++i) {
            auto role_obj = static_cast<jstring>(
                env->GetObjectArrayElement(roles, i)
            );
            if (env->ExceptionCheck()) {
                set_error("failed to read role element");
                return nullptr;
            }
            auto content_obj = static_cast<jstring>(
                env->GetObjectArrayElement(contents, i)
            );
            if (env->ExceptionCheck()) {
                if (role_obj != nullptr) env->DeleteLocalRef(role_obj);
                set_error("failed to read content element");
                return nullptr;
            }
            if (role_obj == nullptr || content_obj == nullptr) {
                if (role_obj != nullptr) env->DeleteLocalRef(role_obj);
                if (content_obj != nullptr) env->DeleteLocalRef(content_obj);
                set_error("chat role and content must not be null");
                return nullptr;
            }

            std::string role;
            std::string content;
            const bool role_ok = jstring_to_utf8(env, role_obj, role);
            const bool content_ok = jstring_to_utf8(env, content_obj, content);
            env->DeleteLocalRef(role_obj);
            env->DeleteLocalRef(content_obj);
            if (!role_ok || !content_ok) {
                set_error("invalid chat message string");
                return nullptr;
            }
            if (role.empty()) {
                set_error("chat role must not be empty");
                return nullptr;
            }
            if (role.find('\0') != std::string::npos ||
                content.find('\0') != std::string::npos) {
                set_error("chat messages containing NUL are not supported");
                return nullptr;
            }
            role_storage.emplace_back(std::move(role));
            content_storage.emplace_back(std::move(content));
        }

        std::vector<llama_chat_message> messages;
        messages.reserve(role_storage.size());
        for (size_t i = 0; i < role_storage.size(); ++i) {
            messages.push_back({
                role_storage[i].c_str(),
                content_storage[i].c_str()
            });
        }

        const char *model_template =
            llama_model_chat_template(engine->model, nullptr);
        const bool no_model_template =
            model_template == nullptr || model_template[0] == '\0';
        const char *selected_template =
            no_model_template ? nullptr : model_template;

        std::string formatted;
        std::string template_error;
        bool formatted_ok = false;
        if (is_qwen35_chat_template(model_template)) {
            formatted_ok = apply_qwen35_chat_template(
                messages,
                add_assistant != JNI_FALSE,
                formatted,
                template_error
            );
        } else {
            formatted_ok = apply_chat_template_once(
                selected_template,
                messages,
                add_assistant != JNI_FALSE,
                formatted,
                template_error
            ) == 0;
        }
        if (!formatted_ok) {
            if (no_model_template) {
                set_error(
                    "model has no chat template and built-in ChatML fallback failed: " +
                    template_error
                );
            } else {
                set_error(
                    "model chat template is incompatible with bundled llama.cpp: " +
                    template_error
                );
            }
            return nullptr;
        }

        jstring result = jstring_from_utf8(env, formatted);
        if (result == nullptr) {
            set_error("failed to allocate formatted chat string");
            return nullptr;
        }
        clear_error();
        return result;
#else
        (void) env;
        (void) roles;
        (void) contents;
        (void) add_assistant;
        set_error("llama.cpp submodule is not linked");
        return nullptr;
#endif
    } catch (const std::bad_alloc &) {
        set_error("nativeApplyChatTemplate out of memory");
        return nullptr;
    } catch (const std::exception &e) {
        set_error(std::string("nativeApplyChatTemplate failed: ") + e.what());
        return nullptr;
    } catch (...) {
        set_error("nativeApplyChatTemplate failed");
        return nullptr;
    }
}

JNIEXPORT void JNICALL
Java_com_pocketmoe_app_nativebridge_LlamaJni_nativeCancel(
    JNIEnv *,
    jobject,
    jlong handle
) {
    auto engine = lookup_engine(handle);
    if (engine != nullptr) {
        engine->request_cancel();
    }
}

JNIEXPORT void JNICALL
Java_com_pocketmoe_app_nativebridge_LlamaJni_nativeFree(
    JNIEnv *,
    jobject,
    jlong handle
) {
    auto engine = take_engine(handle);
    if (engine == nullptr) return;

    // Publish closure before waiting. Any command that already owns a
    // shared_ptr but has not entered command_mutex will observe closing=true.
    engine->begin_close();

    std::lock_guard<std::mutex> command_lock(engine->command_mutex);
    engine->end_generation();
    engine->release_native_resources();
}

JNIEXPORT jstring JNICALL
Java_com_pocketmoe_app_nativebridge_LlamaJni_nativeLastError(JNIEnv *env, jobject) {
    try {
        return jstring_from_utf8(env, get_error());
    } catch (...) {
        return nullptr;
    }
}

}  // extern "C"
