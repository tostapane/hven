// Native side of LlamaEngine.kt, on Android and on a laptop: load a model, prefill, generate text, stop, timings, save
// and restore the model's memory, reset, free. For a mixture of experts read from storage, Prefetcher starts reading
// experts early. Kotlin can't hold C++ pointers, so it gets an Engine* as a Long (the "handle") and passes it back.

#include <jni.h>
#ifdef __ANDROID__
#include <android/log.h>
#endif

#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

#include <sys/mman.h>
#include <time.h>

#include <algorithm>
#include <cmath>
#include <array>
#include <fstream>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <deque>
#include <limits>
#include <memory>
#include <mutex>
#include <regex>
#include <string>
#include <thread>
#include <utility>
#include <vector>

#include "ggml-backend.h"
#include "ggml-cpu.h"
#include "gguf.h"
#include "llama.h"
#include "llama-model.h"
#include "thinking.h"

// Dense LFM matrices. The tied token table also serves lookups, so it stays mapped.
static constexpr char LFM_SHARED_MATRICES[] =
    R"(^blk\.[0-9]+\.(attn_(q|k|v|output)|ffn_(gate|up|down)(_shexp)?|shortconv\.(in|out)_proj)\.weight$)";

// Reads a mixture-of-experts model's experts from the file before the model computes with them: several threads read
// pieces that aren't in memory yet, in parallel and in large blocks, into the cache the model's mapped file uses.
struct Prefetcher {
    static constexpr size_t PIECE = 512 * 1024;
    int fd;
    const unsigned char *map;  // our own view of the file, only to ask which pages are in memory (mincore)
    size_t file_size;
    size_t warm_bytes;  // after each answer, read back this much of the experts, from the first layer (warm())
    int n_expert;
    // Per layer: file offsets of the gate, up and down expert tensors (empty for layers without experts),
    // and the bytes of one expert in each (an expert is one contiguous slice of each tensor).
    std::vector<std::array<size_t, 3>> offsets;
    std::vector<std::array<size_t, 3>> expert_bytes;
    std::mutex mutex;
    std::condition_variable wake;
    std::deque<std::pair<size_t, size_t>> queue;  // (offset, bytes) pieces still to read
    bool quit = false;
    std::vector<std::thread> threads;
};

using Clock = std::chrono::steady_clock;
static constexpr std::array<int, 5> CHECKPOINTS{1, 16, 64, 128, 256};

struct Counters {
    int64_t cpu_ns = -1;
    int64_t read_bytes = -1;
};

struct GenerationTrace {
    int prompt_tokens = 0;
    int output_tokens = 0;
    int end_tokens = 0;
    std::array<double, 5> checkpoints_ms{};
    Counters start, first, finish;
};

// The tool-call grammar as the first step of the sampler chain, around llama.cpp's lazy grammar sampler, so that tool
// routing can swap the grammar between answers (setGrammar) without touching the other steps or their order.
struct Grammar {
    const llama_vocab *vocab;
    llama_token trigger;   // switches the grammar on
    llama_sampler *inner;  // owned
    bool blocked = false;  // trigger can't be written, so no call can start (block)
};

// A lazy grammar: off until the model writes trigger. Null if the text doesn't parse.
static llama_sampler *lazy_grammar(const llama_vocab *vocab, const char *text, llama_token trigger) {
    return llama_sampler_init_grammar_lazy_patterns(vocab, text, "root", nullptr, 0, &trigger, 1);
}

// In llama.cpp's order: name, accept, apply, reset, clone, free. Every call goes to the current grammar.
static llama_sampler_i grammar_sampler_i = {
    [](const llama_sampler *) { return "grammar"; },
    [](llama_sampler *sampler, llama_token token) { llama_sampler_accept(static_cast<Grammar *>(sampler->ctx)->inner, token); },
    [](llama_sampler *sampler, llama_token_data_array *candidates) {
        auto *grammar = static_cast<Grammar *>(sampler->ctx);
        llama_sampler_apply(grammar->inner, candidates);
        for (size_t i = 0; grammar->blocked && i < candidates->size; i++) {
            if (candidates->data[i].id == grammar->trigger) candidates->data[i].logit = -INFINITY;
        }
    },
    [](llama_sampler *sampler) { llama_sampler_reset(static_cast<Grammar *>(sampler->ctx)->inner); },
    nullptr,
    [](llama_sampler *sampler) {
        auto *grammar = static_cast<Grammar *>(sampler->ctx);
        llama_sampler_free(grammar->inner);
        delete grammar;
    },
};

struct Engine {
    llama_model *model;
    llama_context *ctx;
    llama_sampler *sampler;
    Thinking *thinking;  // a step of sampler, which owns it
    Grammar *grammar;    // the same
    llama_batch_ext *batch;
    Prefetcher *prefetcher;  // null for models without experts or with prefetching off
    int random_access_ranges;
    ggml_threadpool *pool_prompt, *pool_generation;  // pinned threads; pool_generation null if it's pool_prompt
    ggml_threadpool *old_prompt, *old_generation;    // the previous pools: llama.cpp may still point at them
    bool pools_used;                                  // the model computed with pool_prompt/pool_generation
    std::vector<int> cores;                           // fastest first, from Cpu.kt
    // Written by stop() on the UI thread, read by generate() on the model thread.
    std::atomic<bool> stop_requested{false};
    // The same for prefill(): tokens read so far, and whether to give up because the model is being closed.
    std::atomic<int> prefilled{0};
    std::atomic<bool> closing{false};
    // Timings of the current or last generate(), returned by stats(). Atomic because stats()
    // reads them from the UI thread while generate() updates them on the model thread.
    std::atomic<int> prompt_tokens{0};
    std::atomic<double> prompt_ms{0};
    std::atomic<int> generated_tokens{0};
    std::atomic<double> generate_ms{0};
    GenerationTrace trace;
};

// Samples process-wide CPU and storage counters, including the expert-prefetch threads.
static Counters process_counters() {
    Counters counters;
    timespec cpu{};
    if (clock_gettime(CLOCK_PROCESS_CPUTIME_ID, &cpu) == 0) {
        counters.cpu_ns = cpu.tv_sec * INT64_C(1000000000) + cpu.tv_nsec;
    }
    FILE *io = fopen("/proc/self/io", "r");
    if (io) {
        char line[128];
        long long bytes;
        while (fgets(line, sizeof line, io)) {
            if (sscanf(line, "read_bytes: %lld", &bytes) == 1) {
                counters.read_bytes = bytes;
                break;
            }
        }
        fclose(io);
    }
    return counters;
}

// A missing or non-monotonic proc counter produces an unavailable delta.
static int64_t delta(int64_t before, int64_t after) {
    return before >= 0 && after >= before ? after - before : -1;
}

// Picks the highest-logit regular token without allocating a sampler or stopping at an end marker.
static llama_token greedy_without_end(llama_context *ctx, const llama_vocab *vocab) {
    const float *logits = llama_get_logits_ith(ctx, -1);
    if (!logits) return LLAMA_TOKEN_NULL;
    llama_token chosen = LLAMA_TOKEN_NULL;
    float best = -std::numeric_limits<float>::infinity();
    for (llama_token id = 0; id < llama_vocab_n_tokens(vocab); id++) {
        if (logits[id] > best && !llama_vocab_is_eog(vocab, id)) {
            chosen = id;
            best = logits[id];
        }
    }
    return chosen;
}

// Counts resident file bytes, discounting bytes beyond EOF on the final page.
static int64_t resident_bytes(void *mapping, size_t size) {
    long page_size = sysconf(_SC_PAGESIZE);
    if (page_size <= 0) return -1;
    size_t page = page_size;
    std::vector<unsigned char> pages((size - 1) / page + 1);
    if (mincore(mapping, size, pages.data()) != 0) return -1;
    size_t count = std::count_if(pages.begin(), pages.end(), [](unsigned char v) { return v & 1; });
    return count * page - ((pages.back() & 1) ? pages.size() * page - size : 0);
}

// One log line: to logcat on Android, else only warnings and errors, to stderr.
static void log_line(ggml_log_level level, const char *text) {
#ifdef __ANDROID__
    int priority = level == GGML_LOG_LEVEL_ERROR ? ANDROID_LOG_ERROR
                 : level == GGML_LOG_LEVEL_WARN  ? ANDROID_LOG_WARN
                 : ANDROID_LOG_INFO;
    __android_log_write(priority, "hven", text);
#else
    if (level == GGML_LOG_LEVEL_WARN || level == GGML_LOG_LEVEL_ERROR) fputs(text, stderr);
#endif
}

// What llama.cpp logs. It would print to stderr, which Android throws away.
static void log_llama(ggml_log_level level, const char *text, void * /* user_data */) {
    if (level != GGML_LOG_LEVEL_DEBUG) log_line(level, text);
}

// Text crosses JNI as raw UTF-8 bytes: JNI's own strings use "modified UTF-8",
// which encodes emoji differently from what the tokenizer expects.
static std::string bytes_from_java(JNIEnv *env, jbyteArray array) {
    std::string s(env->GetArrayLength(array), '\0');
    env->GetByteArrayRegion(array, 0, s.size(), reinterpret_cast<jbyte *>(s.data()));
    return s;
}

// Appends the tokens of text to out. With parse_special, control markers like <|im_start|> become
// control tokens (our template); without it they stay plain text (anything the user typed).
static bool tokenize(const llama_vocab *vocab, const std::string &text, bool add_start, bool parse_special,
                     std::vector<llama_token> &out) {
    int n = -llama_tokenize(vocab, text.data(), text.size(), nullptr, 0, add_start, parse_special);
    size_t old_size = out.size();
    out.resize(old_size + n);
    return llama_tokenize(vocab, text.data(), text.size(), out.data() + old_size, n, add_start, parse_special) >= 0;
}

// A turn's tokens. Control markers count in our template (before and after), not in user_text.
static bool tokenize_turn(JNIEnv *env, const Engine *engine, jbyteArray before, jbyteArray user_text, jbyteArray after,
                          std::vector<llama_token> &out) {
    const llama_vocab *vocab = llama_model_get_vocab(engine->model);
    bool first = llama_memory_seq_pos_max(llama_get_memory(engine->ctx), 0) == -1;
    return tokenize(vocab, bytes_from_java(env, before), first, true, out) &&
           tokenize(vocab, bytes_from_java(env, user_text), false, false, out) &&
           tokenize(vocab, bytes_from_java(env, after), false, true, out);
}

// Puts tokens into the batch at positions pos_0, pos_0 + 1, ...; we only need the
// model's prediction (logits) after the last one.
static void fill_batch(llama_batch_ext *batch, const llama_token *tokens, int n_tokens, llama_pos pos_0) {
    llama_batch_ext_clear(batch);
    for (int i = 0; i < n_tokens; i++) {
        int idx = llama_batch_ext_add_token(batch, 0, tokens[i]);
        llama_pos pos = pos_0 + i;
        llama_batch_ext_set_pos(batch, idx, &pos);
    }
    llama_batch_ext_set_output_logits(batch, n_tokens - 1, true);
}

// Whether every page of the file range is already in memory.
static bool in_memory(const Prefetcher *p, size_t offset, size_t bytes) {
    static const size_t page = sysconf(_SC_PAGESIZE);
    size_t start = offset / page * page;
    std::vector<unsigned char> pages((offset + bytes - start + page - 1) / page);
    if (mincore(const_cast<unsigned char *>(p->map) + start, offset + bytes - start, pages.data()) != 0) return false;
    return std::all_of(pages.begin(), pages.end(), [](unsigned char v) { return v & 1; });
}

// One reader thread: takes the next queued piece and, unless it's in memory already, reads it (and drops the copy:
// what we want is the file cache filled).
static void prefetch_loop(Prefetcher *p) {
    std::vector<char> buffer(Prefetcher::PIECE);
    std::unique_lock<std::mutex> lock(p->mutex);
    while (true) {
        p->wake.wait(lock, [p] { return p->quit || !p->queue.empty(); });
        if (p->quit) return;
        auto [offset, bytes] = p->queue.front();
        p->queue.pop_front();
        lock.unlock();
        if (!in_memory(p, offset, bytes)) pread(p->fd, buffer.data(), bytes, offset);
        lock.lock();
    }
}

// Queues one expert of one layer (its gate, up and down slices) in pieces. Expects the mutex held.
static void queue_expert(Prefetcher *p, int layer, int expert) {
    for (int i = 0; i < 3; i++) {
        size_t start = p->offsets[layer][i] + expert * p->expert_bytes[layer][i];
        size_t end = start + p->expert_bytes[layer][i];
        for (size_t o = start; o < end; o += Prefetcher::PIECE) p->queue.emplace_back(o, std::min(Prefetcher::PIECE, end - o));
    }
}

// Called by llama.cpp at each step of the computation. At "ffn_moe_topk-N" layer N's router has picked: ask for those
// experts now and, when reading a prompt (nearly every expert gets picked), for all of layer N + 1 too.
static bool on_node(ggml_tensor *t, bool ask, void *user_data) {
    if (strncmp(t->name, "ffn_moe_topk-", 13) != 0) return false;
    if (ask) return true;
    auto *p = static_cast<Prefetcher *>(user_data);
    int layer = atoi(t->name + 13);
    if (layer >= static_cast<int>(p->offsets.size()) || p->offsets[layer][0] == 0) return true;
    std::vector<bool> picked(p->n_expert, false);
    for (int64_t token = 0; token < t->ne[1]; token++) {
        for (int64_t k = 0; k < t->ne[0]; k++) {
            int expert = *reinterpret_cast<const int32_t *>(static_cast<const char *>(t->data) + k * t->nb[0] + token * t->nb[1]);
            if (expert >= 0 && expert < p->n_expert) picked[expert] = true;
        }
    }
    {
        std::lock_guard<std::mutex> lock(p->mutex);
        p->queue.clear();  // what's still queued is for layers already computed
        for (int e = 0; e < p->n_expert; e++) if (picked[e]) queue_expert(p, layer, e);
        bool prompt = t->ne[1] > 1;
        if (prompt && layer + 1 < static_cast<int>(p->offsets.size()) && p->offsets[layer + 1][0] != 0) {
            for (int e = 0; e < p->n_expert; e++) queue_expert(p, layer + 1, e);
        }
    }
    p->wake.notify_all();
    return true;
}

// Between messages: queue whole layers of experts in the order the next prompt reads them, up to warm_bytes, so it
// finds its first layers in memory (a prompt pass leaves the last layers there and the first ones dropped).
// The next router step drops whatever is still queued.
static void warm(Prefetcher *p) {
    if (!p || p->warm_bytes == 0) return;
    {
        std::lock_guard<std::mutex> lock(p->mutex);
        p->queue.clear();
        size_t queued = 0;
        for (size_t layer = 0; layer < p->offsets.size(); layer++) {
            if (p->offsets[layer][0] == 0) continue;
            size_t layer_bytes = 0;
            for (int i = 0; i < 3; i++) layer_bytes += p->expert_bytes[layer][i] * p->n_expert;
            if (queued + layer_bytes > p->warm_bytes) break;
            for (int e = 0; e < p->n_expert; e++) queue_expert(p, layer, e);
            queued += layer_bytes;
        }
    }
    p->wake.notify_all();
}

// A Prefetcher with n_threads readers for the model file at path, or null if the model has no expert tensors.
static Prefetcher *prefetcher_open(const char *path, const llama_model *model, int n_threads, int warm_mb) {
    char arch[64], count[16];
    if (llama_model_meta_val_str(model, "general.architecture", arch, sizeof arch) < 0) return nullptr;
    if (llama_model_meta_val_str(model, (std::string(arch) + ".expert_count").c_str(), count, sizeof count) < 0) return nullptr;
    int n_expert = atoi(count);
    gguf_context *gguf = gguf_init_from_file(path, {/*.no_alloc =*/ true, /*.ctx =*/ nullptr});
    if (!gguf || n_expert <= 0) {
        if (gguf) gguf_free(gguf);
        return nullptr;
    }
    auto *p = new Prefetcher{};
    p->n_expert = n_expert;
    p->warm_bytes = static_cast<size_t>(warm_mb) * 1024 * 1024;
    bool any = false;
    for (int layer = 0; layer < llama_model_n_layer(model); layer++) {
        std::array<size_t, 3> offsets{}, bytes{};
        const char *names[3] = {"ffn_gate_exps", "ffn_up_exps", "ffn_down_exps"};
        bool found = true;
        for (int i = 0; i < 3 && found; i++) {
            int64_t id = gguf_find_tensor(gguf, ("blk." + std::to_string(layer) + "." + names[i] + ".weight").c_str());
            found = id >= 0;
            if (found) {
                offsets[i] = gguf_get_data_offset(gguf) + gguf_get_tensor_offset(gguf, id);
                bytes[i] = gguf_get_tensor_size(gguf, id) / n_expert;
            }
        }
        if (!found) offsets = bytes = {};
        any = any || found;
        p->offsets.push_back(offsets);
        p->expert_bytes.push_back(bytes);
    }
    gguf_free(gguf);
    p->fd = any ? open(path, O_RDONLY) : -1;
    struct stat st{};
    void *map = p->fd >= 0 && fstat(p->fd, &st) == 0 ? mmap(nullptr, st.st_size, PROT_READ, MAP_SHARED, p->fd, 0) : MAP_FAILED;
    if (map == MAP_FAILED) {
        if (p->fd >= 0) close(p->fd);
        delete p;
        return nullptr;
    }
    p->map = static_cast<const unsigned char *>(map);
    p->file_size = st.st_size;
    // Our reads get exactly the pieces asked for, without Android reading on past them.
    posix_fadvise(p->fd, 0, 0, POSIX_FADV_RANDOM);
    for (int i = 0; i < n_threads; i++) p->threads.emplace_back(prefetch_loop, p);
    return p;
}

static void prefetcher_close(Prefetcher *p) {
    if (!p) return;
    {
        std::lock_guard<std::mutex> lock(p->mutex);
        p->quit = true;
    }
    p->wake.notify_all();
    for (auto &t : p->threads) t.join();
    munmap(const_cast<unsigned char *>(p->map), p->file_size);
    close(p->fd);
    delete p;
}

// Tells Android that the mapped model file (found by name in /proc/self/maps) is read in random order: a missing
// page then reads only itself, not a window of neighbors that would push useful experts out of memory.
static int advise_random(const std::string &path) {
    std::string name = path.substr(path.find_last_of('/') + 1);
    std::ifstream maps("/proc/self/maps");
    std::string line;
    int ranges = 0;
    while (std::getline(maps, line)) {
        if (line.size() < name.size() || line.compare(line.size() - name.size(), name.size(), name) != 0) continue;
        uintptr_t start = std::stoull(line.substr(0, line.find('-')), nullptr, 16);
        uintptr_t end = std::stoull(line.substr(line.find('-') + 1, line.find(' ')), nullptr, 16);
        if (madvise(reinterpret_cast<void *>(start), end - start, MADV_RANDOM) == 0) ranges++;
    }
    log_line(GGML_LOG_LEVEL_INFO, ("random access advice on " + std::to_string(ranges) + " mapped ranges").c_str());
    return ranges;
}

// Frees what load() made so far, for its error paths; returns 0, load()'s "no handle".
static jlong load_failed(llama_model *model, llama_context *ctx, Prefetcher *prefetcher) {
    if (ctx) llama_free(ctx);
    prefetcher_close(prefetcher);
    llama_model_free(model);
    return 0;
}

// A llama.cpp thread pool of n threads, each kept on one core: the first n of cores (fastest first, from Cpu.kt).
// Without cores, Android places the threads.
static ggml_threadpool *pinned_pool(const std::vector<int> &cores, int n, bool paused) {
    ggml_threadpool_params params = ggml_threadpool_params_default(n);
    for (int i = 0; i < n && i < (int) cores.size(); i++) params.cpumask[cores[i]] = true;
    params.strict_cpu = true;
    params.paused = paused;
    return ggml_threadpool_new(&params);
}

// Gives llama.cpp fresh pinned thread pools. Called before every answer: going to the background and back resets
// the pins (kernel 5.15). As in llama.cpp's tools: one pool if the sizes match, else the writing one starts paused.
// The CPU backend keeps the last pool it computed with and pauses it at the next switch, so that one stays alive.
static void pin_threads(Engine *engine) {
    llama_detach_threadpool(engine->ctx);
    if (engine->pools_used) {
        ggml_threadpool_free(engine->old_prompt);
        ggml_threadpool_free(engine->old_generation);
        engine->old_prompt = engine->pool_prompt;
        engine->old_generation = engine->pool_generation;
    } else {
        ggml_threadpool_free(engine->pool_prompt);
        ggml_threadpool_free(engine->pool_generation);
    }
    engine->pools_used = false;
    int n_prompt = llama_n_threads_batch(engine->ctx), n_generation = llama_n_threads(engine->ctx);
    engine->pool_prompt = pinned_pool(engine->cores, n_prompt, false);
    engine->pool_generation = n_generation == n_prompt ? nullptr : pinned_pool(engine->cores, n_generation, true);
    ggml_threadpool *generation = engine->pool_generation ? engine->pool_generation : engine->pool_prompt;
    if (engine->pool_prompt && (engine->pool_generation || n_generation == n_prompt))
        llama_attach_threadpool(engine->ctx, generation, engine->pool_prompt);
}

// Checks that each shared matrix can use llama.cpp's repacked CPU buffer before overriding the loader.
static ggml_backend_buffer_type_t shared_repack_buffer(const char *path) {
    auto cpu = ggml_backend_dev_by_type(GGML_BACKEND_DEVICE_TYPE_CPU);
    if (!cpu) return nullptr;
    auto extras = reinterpret_cast<ggml_backend_dev_get_extra_bufts_t>(ggml_backend_reg_get_proc_address(
        ggml_backend_dev_backend_reg(cpu), "ggml_backend_dev_get_extra_bufts"));
    ggml_backend_buffer_type_t repack_buffer = nullptr;
    for (auto entry = extras ? extras(cpu) : nullptr; entry && *entry; ++entry) {
        if (strcmp(ggml_backend_buft_name(*entry), "CPU_REPACK") == 0) {
            repack_buffer = *entry;
            break;
        }
    }
    if (!repack_buffer) return nullptr;

    std::unique_ptr<gguf_context, decltype(&gguf_free)> model(gguf_init_from_file(path, {true, nullptr}), gguf_free);
    if (!model) return nullptr;
    auto architecture = gguf_find_key(model.get(), "general.architecture");
    if (architecture < 0 || gguf_get_kv_type(model.get(), architecture) != GGUF_TYPE_STRING ||
        strcmp(gguf_get_val_str(model.get(), architecture), "lfm2moe") != 0) return nullptr;

    std::unique_ptr<ggml_context, decltype(&ggml_free)> context(
        ggml_init({3 * ggml_tensor_overhead(), nullptr, true}), ggml_free);
    std::unique_ptr<ggml_backend_buffer, decltype(&ggml_backend_buffer_free)> buffer(
        ggml_backend_buft_alloc_buffer(repack_buffer, 0), ggml_backend_buffer_free);
    if (!context || !buffer) return nullptr;
    const std::regex pattern(LFM_SHARED_MATRICES);
    bool found = false;
    for (int64_t i = 0; i < gguf_get_n_tensors(model.get()); ++i) {
        if (!std::regex_match(gguf_get_tensor_name(model.get(), i), pattern)) continue;
        const int64_t *shape = gguf_get_tensor_ne(model.get(), i);
        if (shape[1] == 1 || shape[2] != 1 || shape[3] != 1) return nullptr;
        ggml_reset(context.get());
        auto *weight = ggml_new_tensor_2d(context.get(), gguf_get_tensor_type(model.get(), i), shape[0], shape[1]);
        auto *input = ggml_new_tensor_2d(context.get(), GGML_TYPE_F32, shape[0], 1);
        weight->buffer = buffer.get();
        if (!ggml_backend_dev_supports_op(cpu, ggml_mul_mat(context.get(), weight, input))) return nullptr;
        found = true;
    }
    return found ? repack_buffer : nullptr;
}

// Returns the handle, or 0 if the model can't be loaded, the grammar doesn't parse, or the trigger or a banned text
// isn't one token. The grammar stays off until the model emits the trigger token; banned tokens are never picked.
extern "C" JNIEXPORT jlong JNICALL
Java_io_github_tostapane_hven_LlamaEngine_load(JNIEnv *env, jobject /* this */, jstring path,
                                               jint context_size, jint prompt_threads, jint generation_threads,
                                               jintArray cores, jfloat temperature, jint top_k, jfloat top_p, jfloat presence_penalty,
                                               jfloat repeat_penalty, jboolean repack, jboolean repack_non_experts,
                                               jint prefetch_threads, jint warm_mb,
                                               jint prompt_chunk, jboolean random_access, jstring grammar,
                                               jstring trigger_text, jobjectArray banned_texts, jobjectArray reasoning_markers,
                                               jint seed) {
    llama_log_set(log_llama, nullptr);
    llama_backend_init();

    llama_model_params model_params = llama_model_default_params();
    // Tables the model only looks rows up in (Gemma 4's per-layer embeddings) stay in the file, read on demand.
    model_params.lazy_mode = LLAMA_LAZY_MODE_ON;
    // Off: weights stay in the mapped file, so a model bigger than RAM still loads (see ModelConfig.repack).
    model_params.use_extra_bufts = repack;
    const char *c_path = env->GetStringUTFChars(path, nullptr);
    if (!c_path) return 0;
    llama_model_tensor_buft_override overrides[2]{};
    if (repack_non_experts) {
        auto buffer = shared_repack_buffer(c_path);
        if (!buffer || repack) {
            log_line(GGML_LOG_LEVEL_ERROR, "Can't selectively repack the shared LFM matrices\n");
            env->ReleaseStringUTFChars(path, c_path);
            return 0;
        }
        overrides[0] = {LFM_SHARED_MATRICES, buffer};
        model_params.tensor_buft_overrides = overrides;
    }
    llama_model *model = llama_model_load_from_file(c_path, model_params);
    // Selective repacking keeps the experts in the file, so prefetch still helps. A GPU build holds every layer on the
    // GPU, where reading ahead from the file has no use and the per-node callback would stall the GPU.
    bool gpu = ggml_backend_dev_by_type(GGML_BACKEND_DEVICE_TYPE_GPU) != nullptr;
    Prefetcher *prefetcher = model && prefetch_threads > 0 && !repack && !gpu
        ? prefetcher_open(c_path, model, prefetch_threads, warm_mb) : nullptr;
    int random_access_ranges = model && random_access ? advise_random(c_path) : 0;
    env->ReleaseStringUTFChars(path, c_path);
    if (!model) return 0;
    log_line(GGML_LOG_LEVEL_INFO, ("prefetching experts: " + std::to_string(prefetcher ? prefetch_threads : 0) + " threads").c_str());

    llama_context_params params = llama_context_default_params();
    params.n_ctx = context_size;
    params.n_threads = generation_threads;
    params.n_threads_batch = prompt_threads;
    // Prompt tokens computed together. A mixture of experts needs nearly every expert for each chunk, so bigger
    // chunks mean fewer passes over the experts (more working memory).
    params.n_ubatch = prompt_chunk;
    params.n_outputs_max = 1;  // we only read the last token's logits: saves ~500 MB
    params.cb_eval = prefetcher ? on_node : nullptr;
    params.cb_eval_user_data = prefetcher;
    llama_context *ctx = llama_init_from_model(model, params);
    if (!ctx) return load_failed(model, nullptr, prefetcher);

    const llama_vocab *vocab = llama_model_get_vocab(model);
    const char *c_trigger = env->GetStringUTFChars(trigger_text, nullptr);
    std::vector<llama_token> trigger_tokens;
    bool one_token = tokenize(vocab, c_trigger, false, true, trigger_tokens) && trigger_tokens.size() == 1;
    env->ReleaseStringUTFChars(trigger_text, c_trigger);
    if (!one_token) return load_failed(model, ctx, prefetcher);
    llama_token trigger = trigger_tokens[0];
    const char *c_grammar = env->GetStringUTFChars(grammar, nullptr);
    llama_sampler *inner_grammar = lazy_grammar(vocab, c_grammar, trigger);
    env->ReleaseStringUTFChars(grammar, c_grammar);
    if (!inner_grammar) return load_failed(model, ctx, prefetcher);
    std::vector<llama_logit_bias> banned;
    for (jsize i = 0; i < env->GetArrayLength(banned_texts); i++) {
        auto text = (jstring) env->GetObjectArrayElement(banned_texts, i);
        const char *c_text = env->GetStringUTFChars(text, nullptr);
        std::vector<llama_token> tokens;
        bool is_one_token = tokenize(vocab, c_text, false, true, tokens) && tokens.size() == 1;
        env->ReleaseStringUTFChars(text, c_text);
        env->DeleteLocalRef(text);
        if (!is_one_token) {
            llama_sampler_free(inner_grammar);
            return load_failed(model, ctx, prefetcher);
        }
        banned.push_back({tokens[0], -INFINITY});
    }

    // The experiment on reasoning needs the markers as single tokens. Other models load without it.
    std::array<llama_token, 2> markers{LLAMA_TOKEN_NULL, LLAMA_TOKEN_NULL};
    for (int i = 0; i < 2; i++) {
        auto text = (jstring) env->GetObjectArrayElement(reasoning_markers, i);
        const char *c_text = env->GetStringUTFChars(text, nullptr);
        std::vector<llama_token> tokens;
        if (tokenize(vocab, c_text, false, true, tokens) && tokens.size() == 1) markers[i] = tokens[0];
        env->ReleaseStringUTFChars(text, c_text);
        env->DeleteLocalRef(text);
    }

    // How the next token is picked from the model's predictions.
    llama_sampler *sampler = llama_sampler_chain_init(llama_sampler_chain_default_params());
    auto *tool_grammar = new Grammar{vocab, trigger, inner_grammar};
    llama_sampler_chain_add(sampler, llama_sampler_init(&grammar_sampler_i, tool_grammar));  // first: later steps see only allowed tokens
    if (!banned.empty()) {
        llama_sampler_chain_add(sampler, llama_sampler_init_logit_bias(llama_vocab_n_tokens(vocab), banned.size(), banned.data()));
    }
    // Penalize tokens seen in the last 64 (llama.cpp's default window), to avoid repetition.
    llama_sampler_chain_add(sampler, llama_sampler_init_penalties(llama_vocab_n_tokens(vocab), 64, repeat_penalty, 0.0f, presence_penalty));
    auto *thinking = new Thinking{vocab, markers[0], markers[1], trigger, temperature};
    llama_sampler_chain_add(sampler, llama_sampler_init(&thinking_sampler, thinking));
    llama_sampler_chain_add(sampler, llama_sampler_init_top_k(top_k));
    llama_sampler_chain_add(sampler, llama_sampler_init_top_p(top_p, 1));
    llama_sampler_chain_add(sampler, llama_sampler_init_temp(temperature));
    // A negative seed means a random one; the benchmark fixes it so the same build gives the same text.
    llama_sampler_chain_add(sampler, llama_sampler_init_dist(seed < 0 ? LLAMA_DEFAULT_SEED : seed));

    auto *engine = new Engine{model, ctx, sampler, thinking, tool_grammar, llama_batch_ext_init(ctx), prefetcher, random_access_ranges,
                              nullptr, nullptr, nullptr, nullptr, false};
    engine->cores.resize(env->GetArrayLength(cores));
    env->GetIntArrayRegion(cores, 0, engine->cores.size(), engine->cores.data());
    pin_threads(engine);
    return reinterpret_cast<jlong>(engine);
}

// Tokens in the model's memory.
extern "C" JNIEXPORT jint JNICALL
Java_io_github_tostapane_hven_LlamaEngine_used(JNIEnv * /* env */, jobject /* this */, jlong handle) {
    return llama_memory_seq_pos_max(llama_get_memory(reinterpret_cast<Engine *>(handle)->ctx), 0) + 1;
}

// Tokens a turn would take, or -1 on error.
extern "C" JNIEXPORT jint JNICALL
Java_io_github_tostapane_hven_LlamaEngine_count(JNIEnv *env, jobject /* this */, jlong handle, jbyteArray before,
                                                jbyteArray user_text, jbyteArray after) {
    std::vector<llama_token> tokens;
    bool ok = tokenize_turn(env, reinterpret_cast<Engine *>(handle), before, user_text, after, tokens);
    return ok ? static_cast<jint>(tokens.size()) : -1;
}

// Reads a turn into the model's memory without generating, one chunk at a time: the system turn, and the conversation
// when the context is rebuilt. Returns the number of tokens read, or -1 on error or if the model is being closed.
extern "C" JNIEXPORT jint JNICALL
Java_io_github_tostapane_hven_LlamaEngine_prefill(JNIEnv *env, jobject /* this */, jlong handle, jbyteArray before,
                                                  jbyteArray user_text, jbyteArray after) {
    auto *engine = reinterpret_cast<Engine *>(handle);
    llama_memory_t memory = llama_get_memory(engine->ctx);
    std::vector<llama_token> tokens;
    if (!tokenize_turn(env, engine, before, user_text, after, tokens)) return -1;
    int chunk = llama_n_ubatch(engine->ctx);
    engine->prefilled = 0;
    for (size_t i = 0; i < tokens.size(); i += chunk) {
        if (engine->closing) return -1;
        int n = std::min<int>(chunk, tokens.size() - i);
        int used = llama_memory_seq_pos_max(memory, 0) + 1;
        if (used + n > static_cast<int>(llama_n_ctx(engine->ctx))) return -1;
        fill_batch(engine->batch, tokens.data() + i, n, used);
        if (llama_process(engine->ctx, LLAMA_PROCESS_TYPE_DECODE, engine->batch) != 0) return -1;
        engine->pools_used = true;
        engine->prefilled = i + n;
    }
    return tokens.size();
}

// Tokens prefill() has read so far.
extern "C" JNIEXPORT jint JNICALL
Java_io_github_tostapane_hven_LlamaEngine_prefilled(JNIEnv * /* env */, jobject /* this */, jlong handle) {
    return reinterpret_cast<Engine *>(handle)->prefilled;
}

// Asks prefill() and generate() to finish, before free().
extern "C" JNIEXPORT void JNICALL
Java_io_github_tostapane_hven_LlamaEngine_close(JNIEnv * /* env */, jobject /* this */, jlong handle) {
    auto *engine = reinterpret_cast<Engine *>(handle);
    engine->closing = true;
    engine->stop_requested = true;
}

// Bytes saveState() needs now.
extern "C" JNIEXPORT jlong JNICALL
Java_io_github_tostapane_hven_LlamaEngine_stateSize(JNIEnv * /* env */, jobject /* this */, jlong handle) {
    return llama_state_seq_get_size(reinterpret_cast<Engine *>(handle)->ctx, 0);
}

// Copies the model's memory (the conversation so far) into a direct buffer. Returns false on error.
extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_tostapane_hven_LlamaEngine_saveState(JNIEnv *env, jobject /* this */, jlong handle, jobject buffer) {
    auto *data = static_cast<uint8_t *>(env->GetDirectBufferAddress(buffer));
    return data && llama_state_seq_get_data(reinterpret_cast<Engine *>(handle)->ctx, data, env->GetDirectBufferCapacity(buffer), 0) > 0;
}

// Replaces the model's memory with a copy from saveState(), read straight from a direct buffer. Returns false on error.
extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_tostapane_hven_LlamaEngine_restoreState(JNIEnv *env, jobject /* this */, jlong handle, jobject buffer) {
    auto *engine = reinterpret_cast<Engine *>(handle);
    llama_memory_clear(llama_get_memory(engine->ctx), true);
    auto *data = static_cast<const uint8_t *>(env->GetDirectBufferAddress(buffer));
    return data && llama_state_seq_set_data(engine->ctx, data, env->GetDirectBufferCapacity(buffer), 0) > 0;
}

// What a saved copy depends on besides the model and the text: the llama.cpp commit and how load() lays out the memory.
extern "C" JNIEXPORT jstring JNICALL
Java_io_github_tostapane_hven_LlamaEngine_stateFormat(JNIEnv *env, jobject /* this */) {
    llama_context_params params = llama_context_default_params();
    char text[128];
    snprintf(text, sizeof text, "llama.cpp %s, keys %s, values %s, flash attention %s, full sliding window %d", ggml_commit(),
             ggml_type_name(params.type_k), ggml_type_name(params.type_v), llama_flash_attn_type_name(params.flash_attn_type), params.swa_full);
    return env->NewStringUTF(text);
}

// Feeds before + user_text + after, then generates until the end of the answer or stop().
// Each piece of text goes to listener.onPiece(bytes) as soon as it's ready.
// Returns 0 when done or stopped, 1 when the context is full, 2 on error.
extern "C" JNIEXPORT jint JNICALL
Java_io_github_tostapane_hven_LlamaEngine_generate(JNIEnv *env, jobject /* this */, jlong handle,
                                                   jbyteArray before, jbyteArray user_text,
                                                   jbyteArray after, jint fixed_prompt, jint fixed_output,
                                                   jint max_output, jboolean counters, jint thinking_method,
                                                   jfloat thinking_value, jobject listener) {
    auto *engine = reinterpret_cast<Engine *>(handle);
    pin_threads(engine);
    engine->stop_requested = false;
    engine->trace = {};
    engine->prompt_tokens = 0;
    engine->prompt_ms = 0;
    engine->generated_tokens = 0;
    engine->generate_ms = 0;
    bool fixed = fixed_prompt > 0;
    if (!fixed) llama_sampler_reset(engine->sampler);
    Thinking *thinking = engine->thinking;
    if (thinking_method != Thinking::OFF && (thinking->open == LLAMA_TOKEN_NULL || thinking->close == LLAMA_TOKEN_NULL)) return 2;
    thinking->method = thinking_method;
    thinking->value = thinking_value;
    const llama_vocab *vocab = llama_model_get_vocab(engine->model);
    llama_memory_t memory = llama_get_memory(engine->ctx);

    // The first prompt of a chat also gets the model's start-of-text token, if it has one.
    // Control markers count in our template, not in what the user typed.
    bool first = llama_memory_seq_pos_max(memory, 0) == -1;
    std::vector<llama_token> prompt_tokens;
    if (!tokenize(vocab, bytes_from_java(env, before), first, true, prompt_tokens)) return 2;
    size_t before_count = prompt_tokens.size();
    if (!tokenize(vocab, bytes_from_java(env, user_text), false, false, prompt_tokens)) return 2;
    if (fixed) {
        std::vector<llama_token> suffix;
        if (!tokenize(vocab, bytes_from_java(env, after), false, true, suffix)) return 2;
        size_t target = fixed_prompt;
        if (fixed_output <= 0 || target <= before_count + suffix.size() ||
            target > prompt_tokens.size() + suffix.size()) return 2;
        prompt_tokens.resize(fixed_prompt - suffix.size());
        prompt_tokens.insert(prompt_tokens.end(), suffix.begin(), suffix.end());
    } else if (!tokenize(vocab, bytes_from_java(env, after), false, true, prompt_tokens)) {
        return 2;
    }
    int n_prompt = prompt_tokens.size();
    engine->prompt_tokens = n_prompt;
    int context = llama_n_ctx(engine->ctx);
    int used = llama_memory_seq_pos_max(memory, 0) + 1;
    if (n_prompt <= 0) return 2;
    if (n_prompt > context - used || (fixed && fixed_output - 1 > context - used - n_prompt)) return 1;

    jmethodID on_piece = env->GetMethodID(env->GetObjectClass(listener), "onPiece", "([B)V");
    std::string pending;  // generated bytes not sent yet (an unfinished UTF-8 character)
    GenerationTrace &trace = engine->trace;
    if (fixed && counters) trace.start = process_counters();
    auto start = Clock::now();
    auto first_token = start;

    // Tokens to feed next: the whole prompt first, then one sampled token at a time.
    const llama_token *next = prompt_tokens.data();
    int n_next = n_prompt;
    llama_token token;
    bool limited = false;

    while (!engine->stop_requested) {
        used = llama_memory_seq_pos_max(memory, 0) + 1;
        if (used + n_next > context) return 1;

        fill_batch(engine->batch, next, n_next, used);
        if (llama_process(engine->ctx, LLAMA_PROCESS_TYPE_DECODE, engine->batch) != 0) return 2;
        engine->pools_used = true;

        bool prefill = next == prompt_tokens.data();
        if (prefill) trace.prompt_tokens = n_prompt;
        token = fixed ? greedy_without_end(engine->ctx, vocab) : llama_sampler_sample(engine->sampler, engine->ctx, -1);
        if (token == LLAMA_TOKEN_NULL) return 2;
        auto now = Clock::now();

        // The first round reads the whole prompt; every later round generates one token.
        if (prefill) {
            engine->prompt_ms = std::chrono::duration<double, std::milli>(now - start).count();
            first_token = now;
            if (fixed && counters) trace.first = process_counters();
        } else {
            engine->generated_tokens++;
            engine->generate_ms = std::chrono::duration<double, std::milli>(now - first_token).count();
        }
        if (llama_vocab_is_eog(vocab, token)) {
            trace.end_tokens++;
            break;
        }
        // A fixed probe has its own length.
        if (!fixed && max_output > 0 && trace.output_tokens == max_output) {
            limited = true;
            break;
        }
        trace.output_tokens++;
        if (fixed) {
            auto i = std::find(CHECKPOINTS.begin(), CHECKPOINTS.end(), trace.output_tokens);
            if (i != CHECKPOINTS.end()) {
                trace.checkpoints_ms[i - CHECKPOINTS.begin()] = std::chrono::duration<double, std::milli>(now - start).count();
            }
            if (counters && trace.output_tokens == fixed_output) {
                trace.finish = fixed_output == 1 ? trace.first : process_counters();
            }
        }

        char buf[256];
        // Control tokens show too: LFM2.5's <|tool_call_start|> is one, and parseToolCall looks for it.
        int len = llama_token_to_piece(vocab, token, buf, sizeof buf, 0, true);
        if (len < 0) return 2;
        pending.append(buf, len);

        size_t ready = complete_utf8_len(pending);
        if (ready > 0) {
            jbyteArray piece = env->NewByteArray(ready);
            env->SetByteArrayRegion(piece, 0, ready, reinterpret_cast<const jbyte *>(pending.data()));
            env->CallVoidMethod(listener, on_piece, piece);
            // Free the Java reference now: in a long loop they would pile up until we return.
            env->DeleteLocalRef(piece);
            if (env->ExceptionCheck()) return 2;  // the Kotlin listener threw
            pending.erase(0, ready);
        }

        if (fixed && trace.output_tokens == fixed_output) break;
        next = &token;
        n_next = 1;
    }
    warm(engine->prefetcher);
    return limited ? 3 : 0;
}

// Actual sizes/threads of the loaded engine, the number of GGUF ranges advised for random access, and the longest
// context the model was trained for.
extern "C" JNIEXPORT jintArray JNICALL
Java_io_github_tostapane_hven_LlamaEngine_configuration(JNIEnv *env, jobject /* this */, jlong handle) {
    auto *engine = reinterpret_cast<Engine *>(handle);
    auto *prefetcher = engine->prefetcher;
    jint values[] = {static_cast<jint>(llama_n_ctx(engine->ctx)), llama_n_threads_batch(engine->ctx),
                     llama_n_threads(engine->ctx), static_cast<jint>(llama_n_batch(engine->ctx)),
                     static_cast<jint>(llama_n_ubatch(engine->ctx)),
                     prefetcher ? static_cast<jint>(prefetcher->threads.size()) : 0,
                     prefetcher ? static_cast<jint>(prefetcher->warm_bytes / (1024 * 1024)) : 0,
                     engine->random_access_ranges, llama_model_n_ctx_train(engine->model)};
    jintArray array = env->NewIntArray(std::size(values));
    env->SetIntArrayRegion(array, 0, std::size(values), values);
    return array;
}

// Counts bytes by the buffers actually assigned by llama.cpp.
extern "C" JNIEXPORT jlongArray JNICALL
Java_io_github_tostapane_hven_LlamaEngine_repackStats(JNIEnv *env, jobject /* this */, jlong handle) {
    auto *engine = reinterpret_cast<Engine *>(handle);
    jlong packed = 0, experts = 0, mapped_experts = 0;
    for (const auto &[name, tensor] : llama_internal_get_tensor_map(engine->model)) {
        const auto bytes = static_cast<jlong>(ggml_nbytes(tensor));
        const char *buffer = tensor->buffer ? ggml_backend_buffer_name(tensor->buffer) : "";
        if (strcmp(buffer, "CPU_REPACK") == 0) packed += bytes;
        if (name.find("_exps.") != std::string::npos) {
            experts += bytes;
            if (strcmp(buffer, "CPU_Mapped") == 0) mapped_experts += bytes;
        }
    }
    jlong values[] = {packed, experts, mapped_experts};
    jlongArray array = env->NewLongArray(std::size(values));
    env->SetLongArrayRegion(array, 0, std::size(values), values);
    return array;
}

// Bytes of the layers' weights (blk.*) held by a GPU, and of all of them: what really runs where.
extern "C" JNIEXPORT jlongArray JNICALL
Java_io_github_tostapane_hven_LlamaEngine_offload(JNIEnv *env, jobject /* this */, jlong handle) {
    auto *engine = reinterpret_cast<Engine *>(handle);
    jlong on_gpu = 0, layers = 0;
    for (const auto &[name, tensor] : llama_internal_get_tensor_map(engine->model)) {
        if (name.rfind("blk.", 0) != 0) continue;
        const auto bytes = static_cast<jlong>(ggml_nbytes(tensor));
        layers += bytes;
        if (tensor->buffer && !ggml_backend_buffer_is_host(tensor->buffer)) on_gpu += bytes;
    }
    jlong values[] = {on_gpu, layers};
    jlongArray array = env->NewLongArray(std::size(values));
    env->SetLongArrayRegion(array, 0, std::size(values), values);
    return array;
}

// The first GPU llama.cpp can use, as its backend and its name ("CUDA0", "Tesla T4"), or nothing on a CPU build.
extern "C" JNIEXPORT jobjectArray JNICALL
Java_io_github_tostapane_hven_LlamaEngine_gpu(JNIEnv *env, jobject /* this */) {
    ggml_backend_dev_t device = ggml_backend_dev_by_type(GGML_BACKEND_DEVICE_TYPE_GPU);
    jobjectArray array = env->NewObjectArray(device ? 2 : 0, env->FindClass("java/lang/String"), nullptr);
    if (device) {
        env->SetObjectArrayElement(array, 0, env->NewStringUTF(ggml_backend_dev_name(device)));
        env->SetObjectArrayElement(array, 1, env->NewStringUTF(ggml_backend_dev_description(device)));
    }
    return array;
}

// The GGUF's model description, including the weight type reported by llama.cpp.
extern "C" JNIEXPORT jstring JNICALL
Java_io_github_tostapane_hven_LlamaEngine_modelDescription(JNIEnv *env, jobject /* this */, jlong handle) {
    auto *engine = reinterpret_cast<Engine *>(handle);
    char name[256]{};
    llama_model_desc(engine->model, name, sizeof name);
    return env->NewStringUTF(name);
}

// Residency of a single full-file view of the GGUF. mincore does not fault in the mapped pages.
extern "C" JNIEXPORT jlong JNICALL
Java_io_github_tostapane_hven_LlamaEngine_residentBytes(JNIEnv *env, jobject /* this */, jlong handle, jstring path) {
    auto *prefetcher = reinterpret_cast<Engine *>(handle)->prefetcher;
    const char *name = env->GetStringUTFChars(path, nullptr);
    int fd = prefetcher ? prefetcher->fd : open(name, O_RDONLY | O_CLOEXEC);
    bool writable = access(name, W_OK) == 0;
    env->ReleaseStringUTFChars(path, name);
    if (fd < 0) return -1;
    struct stat st{};
    jlong result = -1;
    if (fstat(fd, &st) == 0 && st.st_size > 0 && (writable || st.st_uid == geteuid())) {
        size_t size = st.st_size;
        void *mapping = prefetcher ? const_cast<unsigned char *>(prefetcher->map)
                                   : mmap(nullptr, size, PROT_NONE, MAP_SHARED, fd, 0);
        if (mapping != MAP_FAILED) {
            result = resident_bytes(mapping, size);
            if (!prefetcher) munmap(mapping, size);
        }
    }
    if (!prefetcher) close(fd);
    return result;
}

// Output and end markers have separate counts. Missing phase counters use -1.
extern "C" JNIEXPORT jlongArray JNICALL
Java_io_github_tostapane_hven_LlamaEngine_tokenTrace(JNIEnv *env, jobject /* this */, jlong handle) {
    auto &trace = reinterpret_cast<Engine *>(handle)->trace;
    jlong values[] = {trace.prompt_tokens, trace.output_tokens, trace.end_tokens,
                      delta(trace.start.read_bytes, trace.first.read_bytes),
                      delta(trace.first.read_bytes, trace.finish.read_bytes),
                      delta(trace.start.cpu_ns, trace.first.cpu_ns),
                      delta(trace.first.cpu_ns, trace.finish.cpu_ns)};
    jlongArray array = env->NewLongArray(std::size(values));
    env->SetLongArrayRegion(array, 0, std::size(values), values);
    return array;
}

// What the last reply's reasoning did: blocks, tokens, then how each block ended (thinking.h).
extern "C" JNIEXPORT jdoubleArray JNICALL
Java_io_github_tostapane_hven_LlamaEngine_thinkingTrace(JNIEnv *env, jobject /* this */, jlong handle) {
    auto *thinking = reinterpret_cast<Engine *>(handle)->thinking;
    std::vector<jdouble> values{static_cast<double>(thinking->blocks), static_cast<double>(thinking->tokens)};
    values.insert(values.end(), thinking->events.begin(), thinking->events.end());
    jdoubleArray array = env->NewDoubleArray(values.size());
    env->SetDoubleArrayRegion(array, 0, values.size(), values.data());
    return array;
}

// Milliseconds since the prompt pass began, at output tokens 1, 16, 64, 128 and 256.
extern "C" JNIEXPORT jdoubleArray JNICALL
Java_io_github_tostapane_hven_LlamaEngine_checkpoints(JNIEnv *env, jobject /* this */, jlong handle) {
    auto &times = reinterpret_cast<Engine *>(handle)->trace.checkpoints_ms;
    jdoubleArray array = env->NewDoubleArray(times.size());
    env->SetDoubleArrayRegion(array, 0, times.size(), times.data());
    return array;
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_tostapane_hven_LlamaEngine_stop(JNIEnv * /* env */, jobject /* this */, jlong handle) {
    reinterpret_cast<Engine *>(handle)->stop_requested = true;
}

extern "C" JNIEXPORT jdoubleArray JNICALL
Java_io_github_tostapane_hven_LlamaEngine_stats(JNIEnv *env, jobject /* this */, jlong handle) {
    auto *engine = reinterpret_cast<Engine *>(handle);
    jdouble values[] = {static_cast<double>(engine->prompt_tokens), engine->prompt_ms,
                        static_cast<double>(engine->generated_tokens), engine->generate_ms};
    jdoubleArray array = env->NewDoubleArray(4);
    env->SetDoubleArrayRegion(array, 0, 4, values);
    return array;
}

// Replaces the tool-call grammar for the next answers, with the same trigger. False, keeping the old one, if the text
// doesn't parse: the caller must then stop rather than generate.
extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_tostapane_hven_LlamaEngine_setGrammar(JNIEnv *env, jobject /* this */, jlong handle, jstring text) {
    Grammar *grammar = reinterpret_cast<Engine *>(handle)->grammar;
    const char *c_text = env->GetStringUTFChars(text, nullptr);
    llama_sampler *inner = lazy_grammar(grammar->vocab, c_text, grammar->trigger);
    env->ReleaseStringUTFChars(text, c_text);
    if (!inner) return false;
    llama_sampler_free(grammar->inner);
    grammar->inner = inner;
    return true;
}

// While on, the next answers can't start a tool call.
extern "C" JNIEXPORT void JNICALL
Java_io_github_tostapane_hven_LlamaEngine_block(JNIEnv * /* env */, jobject /* this */, jlong handle, jboolean on) {
    reinterpret_cast<Engine *>(handle)->grammar->blocked = on;
}

// Forgets the conversation (new chat); the model stays loaded.
extern "C" JNIEXPORT void JNICALL
Java_io_github_tostapane_hven_LlamaEngine_reset(JNIEnv * /* env */, jobject /* this */, jlong handle) {
    auto *engine = reinterpret_cast<Engine *>(handle);
    llama_memory_clear(llama_get_memory(engine->ctx), true);
    llama_sampler_reset(engine->sampler);
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_tostapane_hven_LlamaEngine_free(JNIEnv * /* env */, jobject /* this */, jlong handle) {
    auto *engine = reinterpret_cast<Engine *>(handle);
    llama_batch_ext_free(engine->batch);
    llama_sampler_free(engine->sampler);
    llama_free(engine->ctx);
    ggml_threadpool_free(engine->pool_prompt);
    ggml_threadpool_free(engine->pool_generation);
    ggml_threadpool_free(engine->old_prompt);
    ggml_threadpool_free(engine->old_generation);
    prefetcher_close(engine->prefetcher);
    llama_model_free(engine->model);
    delete engine;
}
