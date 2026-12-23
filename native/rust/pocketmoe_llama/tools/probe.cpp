// Layout probe for the pinned llama.cpp headers.
// Run from the repository root with the NDK clang:
//   clang++.exe --target=aarch64-linux-android31 -std=c++17 \
//     -I native/llama/llama.cpp/include -I native/llama/llama.cpp/ggml/include \
//     -Xclang -fdump-record-layouts -fsyntax-only tools/probe.cpp
// Expected output is recorded in tools/layouts.txt.
#include "llama.h"
#include "ggml-backend.h"

llama_model_params g_model_params;
llama_context_params g_context_params;
llama_sampler_chain_params g_sampler_chain_params;
llama_chat_message g_chat_message;
