// Measures what this phone's hardware really does, the ceilings for tuning Hven: cores, memory bandwidth, storage
// reads, llama.cpp matrix-multiply speed per weight format and per mix of cores, and heat. One JSON object per line.
// Usage: fingerprint PARTS HEAT_SECONDS
//   PARTS: comma-separated, from info,mem,io,kernels,recipes,moe,heat. The io part writes a 1 GB file here, then deletes it.
#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <map>
#include <sched.h>
#include <string>
#include <sys/mman.h>
#include <thread>
#include <unistd.h>
#include <vector>

#include "ggml.h"
#include "ggml-alloc.h"
#include "ggml-backend.h"
#include "ggml-cpu.h"

using Cores = std::vector<int>;

static double now() {
    return std::chrono::duration<double>(std::chrono::steady_clock::now().time_since_epoch()).count();
}

// A small system file, trimmed; empty if it can't be read.
static std::string slurp(const std::string & path) {
    FILE * f = fopen(path.c_str(), "r");
    if (!f) return "";
    std::string s;
    char buf[4096];
    size_t n;
    while ((n = fread(buf, 1, sizeof buf, f)) > 0) s.append(buf, n);
    fclose(f);
    while (!s.empty() && (s.back() == '\n' || s.back() == ' ')) s.pop_back();
    return s;
}

// What a shell command prints, trimmed.
static std::string shell(const std::string & cmd) {
    FILE * p = popen(cmd.c_str(), "r");
    if (!p) return "";
    std::string s;
    char buf[4096];
    size_t n;
    while ((n = fread(buf, 1, sizeof buf, p)) > 0) s.append(buf, n);
    pclose(p);
    while (!s.empty() && s.back() == '\n') s.pop_back();
    return s;
}

// One JSON object, built field by field, printed as one line.
struct Json {
    std::string s = "{";
    static std::string quote(const std::string & v) {
        std::string q = "\"";
        for (char c : v) {
            if (c == '"' || c == '\\') q += '\\', q += c;
            else if (c == '\n') q += "\\n";
            else if ((unsigned char) c < 32) q += ' ';
            else q += c;
        }
        return q + "\"";
    }
    Json & raw(const char * k, const std::string & v) { s += (s.size() > 1 ? "," : "") + quote(k) + ":" + v; return *this; }
    Json & str(const char * k, const std::string & v) { return raw(k, quote(v)); }
    Json & num(const char * k, double v) { char b[32]; snprintf(b, sizeof b, "%.6g", v); return raw(k, b); }
    void print() { printf("%s}\n", s.c_str()); fflush(stdout); }
};

static std::string list(const Cores & v) {
    std::string s = "[";
    for (size_t i = 0; i < v.size(); i++) s += (i ? "," : "") + std::to_string(v[i]);
    return s + "]";
}

// Pins the calling thread to one core.
static bool pin(int core) {
    cpu_set_t set;
    CPU_ZERO(&set);
    CPU_SET(core, &set);
    return sched_setaffinity(0, sizeof set, &set) == 0;
}

// Cores grouped by maximum clock, fastest cluster first.
static std::vector<Cores> clusters() {
    std::map<long, Cores, std::greater<long>> by_clock;
    int n = (int) sysconf(_SC_NPROCESSORS_CONF);
    for (int i = 0; i < n; i++) {
        by_clock[atol(slurp("/sys/devices/system/cpu/cpu" + std::to_string(i) + "/cpufreq/cpuinfo_max_freq").c_str())].push_back(i);
    }
    std::vector<Cores> out;
    for (auto & [clock, cores] : by_clock) out.push_back(cores);
    return out;
}

struct Recipe { std::string name; Cores cores; };

// Every mix of cores: 0 to all cores of each cluster (the first ones). Named by count per cluster, e.g. "4+2".
static std::vector<Recipe> recipes(const std::vector<Cores> & cl) {
    std::vector<Recipe> out;
    std::vector<size_t> count(cl.size(), 0);
    while (true) {
        size_t i = 0;
        while (i < cl.size() && ++count[i] > cl[i].size()) count[i++] = 0;
        if (i == cl.size()) break;
        Recipe r;
        for (size_t c = 0; c < cl.size(); c++) {
            r.name += (c ? "+" : "") + std::to_string(count[c]);
            r.cores.insert(r.cores.end(), cl[c].begin(), cl[c].begin() + count[c]);
        }
        out.push_back(r);
    }
    return out;
}

// One core of each cluster, all but the slowest cluster, and all cores: the mixes the kernel table compares.
static std::vector<Recipe> main_mixes(const std::vector<Cores> & cl) {
    std::vector<Recipe> out;
    Recipe fast, all;
    for (size_t c = 0; c < cl.size(); c++) {
        Recipe one{"", {cl[c][0]}};
        for (size_t d = 0; d < cl.size(); d++) one.name += std::string(d ? "+" : "") + (d == c ? "1" : "0");
        out.push_back(one);
        bool slowest = c + 1 == cl.size();
        fast.name += (c ? "+" : "") + std::to_string(slowest ? 0 : cl[c].size());
        if (!slowest) fast.cores.insert(fast.cores.end(), cl[c].begin(), cl[c].end());
        all.name += (c ? "+" : "") + std::to_string(cl[c].size());
        all.cores.insert(all.cores.end(), cl[c].begin(), cl[c].end());
    }
    if (cl.size() > 1) out.push_back(fast);
    out.push_back(all);
    return out;
}

// Temperatures as Android reports them (dumpsys thermalservice): every sensor by name, the hottest per standard type
// (CPU, battery, skin; -1 if none) and the thermal status (0 = no throttling).
static Json & temperatures(Json & j) {
    std::string out = shell("dumpsys thermalservice | sed -n '/Thermal Status/p; /Current temperatures from HAL/,/Current cooling devices/p'"
                            " | grep -Eo 'Thermal Status: [0-9]+|mValue=[0-9.]+, mType=[0-9]+, mName=[A-Za-z0-9_-]+'") + "\n";
    std::string all = "{";
    double hottest[4] = {-1, -1, -1, -1};
    int status = -1, type;
    float value;
    char name[64], b[32];
    for (size_t pos = 0, end; (end = out.find('\n', pos)) != std::string::npos; pos = end + 1) {
        std::string line = out.substr(pos, end - pos);
        if (sscanf(line.c_str(), "Thermal Status: %d", &status) == 1) continue;
        if (sscanf(line.c_str(), "mValue=%f, mType=%d, mName=%63s", &value, &type, name) != 3) continue;
        snprintf(b, sizeof b, "%.1f", value);
        all += (all.size() > 1 ? "," : "") + Json::quote(name) + ":" + b;
        if (type >= 0 && type < 4) hottest[type] = std::max(hottest[type], (double) value);
    }
    return j.raw("temps_c", all + "}").num("cpu_c", hottest[0]).num("battery_c", hottest[2]).num("skin_c", hottest[3])
        .num("thermal_status", status);
}

// Phone, chip, cores, instruction features, RAM, allowed cores and storage identity.
static void part_info(const std::vector<Cores> & cl) {
    std::string cpuinfo = slurp("/proc/cpuinfo"), features, parts = "[";
    int cpu = -1;
    for (size_t pos = 0; pos < cpuinfo.size();) {
        size_t end = cpuinfo.find('\n', pos);
        std::string line = cpuinfo.substr(pos, end == std::string::npos ? std::string::npos : end - pos);
        pos = end == std::string::npos ? cpuinfo.size() : end + 1;
        auto value = [&] { size_t c = line.find(':'); return c == std::string::npos ? std::string() : line.substr(c + 2); };
        if (line.rfind("processor", 0) == 0) cpu = atoi(value().c_str());
        if (line.rfind("Features", 0) == 0 && features.empty()) features = value();
        if (line.rfind("CPU part", 0) == 0) parts += (parts.size() > 1 ? ",\"" : "\"") + std::to_string(cpu) + ":" + value() + "\"";
    }
    std::string clocks = "[";
    for (size_t c = 0; c < cl.size(); c++) {
        std::string base = "/sys/devices/system/cpu/cpu" + std::to_string(cl[c][0]) + "/cpufreq/";
        clocks += std::string(c ? "," : "") + "{\"cores\":" + list(cl[c]) + ",\"max_mhz\":" +
            std::to_string(atol(slurp(base + "cpuinfo_max_freq").c_str()) / 1000) + ",\"min_mhz\":" +
            std::to_string(atol(slurp(base + "cpuinfo_min_freq").c_str()) / 1000) + "}";
    }
    std::string meminfo = shell("grep -E '^(MemTotal|MemAvailable|SwapTotal|SwapFree):' /proc/meminfo");
    Json j;
    j.str("part", "info")
        .str("model", shell("getprop ro.product.model"))
        .str("manufacturer", shell("getprop ro.product.manufacturer"))
        .str("soc", shell("getprop ro.soc.manufacturer") + " " + shell("getprop ro.soc.model"))
        .str("platform", shell("getprop ro.board.platform"))
        .str("android", shell("getprop ro.build.version.release"))
        .raw("clusters", clocks + "]")
        .raw("cpu_parts", parts + "]")
        .str("features", features)
        .raw("ggml", "{\"dotprod\":" + std::to_string(ggml_cpu_has_dotprod()) + ",\"fp16\":" + std::to_string(ggml_cpu_has_fp16_va()) +
                     ",\"i8mm\":" + std::to_string(ggml_cpu_has_matmul_int8()) + ",\"sve_bytes\":" + std::to_string(ggml_cpu_has_sve() ? ggml_cpu_get_sve_cnt() : 0) +
                     ",\"sme2\":" + std::to_string(ggml_cpu_has_sme2()) + ",\"llamafile\":" + std::to_string(ggml_cpu_has_llamafile()) + "}")
        .str("meminfo", meminfo)
        .str("allowed_cpus", shell("grep Cpus_allowed_list /proc/self/status | cut -f2"))
        .str("cpuset_top_app", slurp("/dev/cpuset/top-app/cpus"))
        .str("cpuset_foreground", slurp("/dev/cpuset/foreground/cpus"))
        .str("cpuset_background", slurp("/dev/cpuset/background/cpus"))
        .str("ufs_props", shell("getprop | grep -i ufs"))
        .str("disk", slurp("/sys/block/sda/device/vendor") + " " + slurp("/sys/block/sda/device/model") + " " + slurp("/sys/block/sda/device/rev"));
    temperatures(j).print();
}

// Starts one thread per entry of `cores`, each pinned there, all released together; returns failed pins.
template <typename F>
static int run_pinned(const Cores & cores, F work) {
    std::atomic<bool> go{false};
    std::atomic<int> failed{0};
    std::vector<std::thread> threads;
    for (size_t i = 0; i < cores.size(); i++) {
        threads.emplace_back([&, i] {
            if (!pin(cores[i])) failed++;
            while (!go) {}
            work(i);
        });
    }
    go = true;
    for (auto & t : threads) t.join();
    return failed;
}

// Read bandwidth with one thread per core, for every mix of cores, over a buffer far larger than the caches.
static void part_mem(const std::vector<Cores> & cl) {
    std::vector<uint64_t> buf((512u << 20) / 8, 1);
    std::atomic<uint64_t> sink{0};
    for (auto & r : recipes(cl)) {
        size_t slice = buf.size() / r.cores.size();
        std::vector<double> rate(r.cores.size());
        int failed = run_pinned(r.cores, [&](size_t i) {
            const uint64_t * p = buf.data() + i * slice;
            uint64_t sum = 0;
            double bytes = 0, t0 = now(), t;
            do {
                for (size_t j = 0; j < slice; j++) sum += p[j];
                bytes += slice * 8.0;
            } while ((t = now()) - t0 < 0.4);
            rate[i] = bytes / (t - t0);
            sink += sum;
        });
        double total = 0;
        for (double x : rate) total += x;
        Json().str("part", "mem").str("recipe", r.name).raw("cores", list(r.cores)).num("gbps", total / 1e9).num("pin_failed", failed).print();
    }
}

// Writes a 1 GB file in the current folder (sequential write speed), then random reads of it by block size, thread
// count and issuing cluster, the file dropped from the page cache before each test (no root needed); then deletes it.
static void part_io(const std::vector<Cores> & cl) {
    const char * path = "io-test.bin";
    size_t size = 1u << 30, page = sysconf(_SC_PAGESIZE);
    int fd = open(path, O_RDWR | O_CREAT | O_TRUNC, 0600);
    std::vector<char> chunk(2u << 20);
    for (auto & c : chunk) c = (char) rand();
    double t0 = now();
    size_t written = 0;
    while (fd >= 0 && written < size && write(fd, chunk.data(), chunk.size()) == (ssize_t) chunk.size()) written += chunk.size();
    if (fd < 0 || written < size || fsync(fd) != 0) {
        Json().str("part", "io").str("error", "can't write the 1 GB test file").print();
        if (fd >= 0) close(fd);
        unlink(path);
        return;
    }
    Json().str("part", "io").str("cores", "any").num("write_mbps", size / (now() - t0) / 1e6).print();
    void * map = mmap(nullptr, size, PROT_READ, MAP_SHARED, fd, 0);
    std::vector<unsigned char> pages((size + page - 1) / page);
    auto resident = [&] {
        if (map == MAP_FAILED || mincore(map, size, pages.data()) != 0) return -1.0;
        size_t n = 0;
        for (unsigned char p : pages) n += p & 1;
        return (double) n / pages.size();
    };
    auto test = [&](const char * name, const Cores & cores, size_t block, size_t threads, bool sequential) {
        posix_fadvise(fd, 0, 0, POSIX_FADV_DONTNEED);
        posix_fadvise(fd, 0, 0, sequential ? POSIX_FADV_SEQUENTIAL : POSIX_FADV_RANDOM);
        double before = resident();
        Cores where;
        for (size_t i = 0; i < threads; i++) where.push_back(cores[i % cores.size()]);
        std::atomic<size_t> total{0};
        double t0 = now();
        run_pinned(where, [&](size_t i) {
            std::vector<char> buf(block + 4096);
            char * b = (char *) (((uintptr_t) buf.data() + 4095) & ~(uintptr_t) 4095);
            uint64_t x = 0x9E3779B97F4A7C15ull * (i + 1);
            size_t next = 0;
            while (now() - t0 < 1.5 && total < (512u << 20)) {
                x ^= x << 13, x ^= x >> 7, x ^= x << 17;
                size_t off = sequential ? next : (x % (size / block)) * block;
                ssize_t got = pread(fd, b, block, off);
                if (got <= 0) break;
                next += got;
                total += got;
            }
        });
        Json().str("part", "io").str("cores", name).num("block_kb", block / 1024).num("threads", threads)
            .num("sequential", sequential).num("mbps", total / (now() - t0) / 1e6).num("resident_before", before).print();
    };
    std::vector<std::pair<const char *, Cores>> sets = {{"fast", cl.front()}};
    if (cl.size() > 1) sets.push_back({"slow", cl.back()});
    for (auto & [name, cores] : sets)
        for (size_t block : {4096, 65536, 524288, 2097152})
            for (size_t threads : {1, 2, 4, 8}) test(name, cores, block, threads, false);
    test("fast", cl.front(), 2097152, 1, true);
    if (map != MAP_FAILED) munmap(map, size);
    close(fd);
    unlink(path);
}

static const int K = 2048, N_TOKEN = 16384, N_PROMPT = 2048, PROMPT = 512;
static const int EXPERTS = 32, USED = 4, N_EXPERT = 1792;
static ggml_backend_t backend;
static ggml_backend_dev_t device;
static ggml_backend_buffer_type_t repack_type;

// Weights in RAM, plain or repacked by llama.cpp, and two graphs: one token (writing) and 512 tokens (a prompt), with
// the bytes of weights the first reads and the operations the second does.
struct Mat {
    ggml_context * ctx_w = nullptr, * ctx = nullptr;
    ggml_backend_buffer_t buf_w = nullptr, buf = nullptr;
    ggml_tensor * w_token = nullptr, * w_prompt = nullptr;
    ggml_cgraph * token = nullptr, * prompt = nullptr;
    double token_bytes = 0, prompt_flops = 0;
    ~Mat() {
        if (buf) ggml_backend_buffer_free(buf);
        if (buf_w) ggml_backend_buffer_free(buf_w);
        if (ctx) ggml_free(ctx);
        if (ctx_w) ggml_free(ctx_w);
    }
};

static float rnd() { return rand() / (float) RAND_MAX * 2 - 1; }

// Fills a weight with random values in this format: 256 rows quantized once, repeated.
static void fill(ggml_tensor * w) {
    const int rows = 256;
    std::vector<float> src((size_t) rows * K);
    for (auto & v : src) v = rnd();
    size_t row = ggml_row_size(w->type, K);
    std::vector<uint8_t> tile(row * rows), data(ggml_nbytes(w));
    if (w->type == GGML_TYPE_F16) ggml_fp32_to_fp16_row(src.data(), (ggml_fp16_t *) tile.data(), (int64_t) rows * K);
    else ggml_quantize_chunk(w->type, src.data(), tile.data(), 0, rows, K, nullptr);
    for (size_t off = 0; off < data.size(); off += tile.size()) memcpy(data.data() + off, tile.data(), std::min(tile.size(), data.size() - off));
    ggml_backend_tensor_set(w, data.data(), 0, data.size());
}

// A Mat for one format: one token through a 2048 x 16384 matrix (bigger than the caches) and 512 tokens through
// 2048 x 2048. Null if llama.cpp can't repack this format on this CPU.
static Mat * make_mat(ggml_type type, bool repacked) {
    if (repacked && !repack_type) return nullptr;
    auto * m = new Mat;
    ggml_init_params pw = {2 * ggml_tensor_overhead(), nullptr, true};
    m->ctx_w = ggml_init(pw);
    m->w_token = ggml_new_tensor_2d(m->ctx_w, type, K, N_TOKEN);
    m->w_prompt = ggml_new_tensor_2d(m->ctx_w, type, K, N_PROMPT);
    m->buf_w = ggml_backend_alloc_ctx_tensors_from_buft(m->ctx_w, repacked ? repack_type : ggml_backend_get_default_buffer_type(backend));
    ggml_init_params pc = {8 * ggml_tensor_overhead() + 2 * ggml_graph_overhead(), nullptr, true};
    m->ctx = ggml_init(pc);
    ggml_tensor * x1 = ggml_new_tensor_2d(m->ctx, GGML_TYPE_F32, K, 1);
    ggml_tensor * xp = ggml_new_tensor_2d(m->ctx, GGML_TYPE_F32, K, PROMPT);
    ggml_tensor * y1 = ggml_mul_mat(m->ctx, m->w_token, x1);
    ggml_tensor * yp = ggml_mul_mat(m->ctx, m->w_prompt, xp);
    m->token = ggml_new_graph(m->ctx);
    ggml_build_forward_expand(m->token, y1);
    m->prompt = ggml_new_graph(m->ctx);
    ggml_build_forward_expand(m->prompt, yp);
    m->buf = ggml_backend_alloc_ctx_tensors(m->ctx, backend);
    if (!m->buf_w || !m->buf || (repacked && (!ggml_backend_dev_supports_op(device, y1) || !ggml_backend_dev_supports_op(device, yp)))) {
        delete m;
        return nullptr;
    }
    fill(m->w_token);
    fill(m->w_prompt);
    std::vector<float> x((size_t) K * PROMPT);
    for (auto & v : x) v = rnd();
    ggml_backend_tensor_set(x1, x.data(), 0, ggml_nbytes(x1));
    ggml_backend_tensor_set(xp, x.data(), 0, ggml_nbytes(xp));
    m->token_bytes = ggml_nbytes(m->w_token);
    m->prompt_flops = 2.0 * K * N_PROMPT * PROMPT;
    return m;
}

// A Mat for LFM2.5-8B-A1B's experts in Q4_0 (32 of 2048 x 1792, 4 used per token), through llama.cpp's expert
// multiply (MUL_MAT_ID). Writing: 8 layers of 4 experts, so all 32 are read once. Prompt: 4 random experts per token.
static Mat * make_moe(bool repacked) {
    if (repacked && !repack_type) return nullptr;
    auto * m = new Mat;
    ggml_init_params pw = {ggml_tensor_overhead(), nullptr, true};
    m->ctx_w = ggml_init(pw);
    m->w_token = m->w_prompt = ggml_new_tensor_3d(m->ctx_w, GGML_TYPE_Q4_0, K, N_EXPERT, EXPERTS);
    m->buf_w = ggml_backend_alloc_ctx_tensors_from_buft(m->ctx_w, repacked ? repack_type : ggml_backend_get_default_buffer_type(backend));
    ggml_init_params pc = {(4 + 2 * EXPERTS / USED) * ggml_tensor_overhead() + 2 * ggml_graph_overhead(), nullptr, true};
    m->ctx = ggml_init(pc);
    ggml_tensor * x1 = ggml_new_tensor_3d(m->ctx, GGML_TYPE_F32, K, 1, 1);
    ggml_tensor * xp = ggml_new_tensor_3d(m->ctx, GGML_TYPE_F32, K, 1, PROMPT);
    ggml_tensor * ids_prompt = ggml_new_tensor_2d(m->ctx, GGML_TYPE_I32, USED, PROMPT);
    ggml_tensor * yp = ggml_mul_mat_id(m->ctx, m->w_token, xp, ids_prompt);
    std::vector<ggml_tensor *> ids_token;
    m->token = ggml_new_graph(m->ctx);
    for (int layer = 0; layer < EXPERTS / USED; layer++) {
        ids_token.push_back(ggml_new_tensor_2d(m->ctx, GGML_TYPE_I32, USED, 1));
        ggml_build_forward_expand(m->token, ggml_mul_mat_id(m->ctx, m->w_token, x1, ids_token.back()));
    }
    m->prompt = ggml_new_graph(m->ctx);
    ggml_build_forward_expand(m->prompt, yp);
    m->buf = ggml_backend_alloc_ctx_tensors(m->ctx, backend);
    if (!m->buf_w || !m->buf || (repacked && !ggml_backend_dev_supports_op(device, yp))) {
        delete m;
        return nullptr;
    }
    fill(m->w_token);
    std::vector<float> x((size_t) K * PROMPT);
    for (auto & v : x) v = rnd();
    ggml_backend_tensor_set(x1, x.data(), 0, ggml_nbytes(x1));
    ggml_backend_tensor_set(xp, x.data(), 0, ggml_nbytes(xp));
    std::vector<int32_t> ids(EXPERTS), picks;
    for (int t = 0; t < PROMPT; t++) {
        for (int e = 0; e < EXPERTS; e++) ids[e] = e;
        for (int e = 0; e < USED; e++) std::swap(ids[e], ids[e + rand() % (EXPERTS - e)]);
        picks.insert(picks.end(), ids.begin(), ids.begin() + USED);
    }
    ggml_backend_tensor_set(ids_prompt, picks.data(), 0, ggml_nbytes(ids_prompt));
    for (int layer = 0; layer < EXPERTS / USED; layer++) {
        for (int e = 0; e < USED; e++) ids[e] = layer * USED + e;
        ggml_backend_tensor_set(ids_token[layer], ids.data(), 0, ggml_nbytes(ids_token[layer]));
    }
    m->token_bytes = ggml_nbytes(m->w_token);
    m->prompt_flops = 2.0 * K * N_EXPERT * USED * PROMPT;
    return m;
}

// Median seconds per run of a graph, one llama.cpp thread pinned to each core.
static double time_on(ggml_cgraph * g, const Cores & cores) {
    ggml_threadpool_params p = ggml_threadpool_params_default((int) cores.size());
    memset(p.cpumask, 0, sizeof p.cpumask);
    for (int c : cores) p.cpumask[c] = true;
    p.strict_cpu = true;
    ggml_threadpool * pool = ggml_threadpool_new(&p);
    ggml_backend_cpu_set_n_threads(backend, (int) cores.size());
    ggml_backend_cpu_set_threadpool(backend, pool);
    ggml_backend_graph_compute(backend, g);
    std::vector<double> runs;
    double start = now();
    while (runs.size() < 2 || (now() - start < 0.3 && runs.size() < 50)) {
        double t = now();
        ggml_backend_graph_compute(backend, g);
        runs.push_back(now() - t);
    }
    ggml_backend_cpu_set_threadpool(backend, nullptr);
    ggml_threadpool_free(pool);
    std::sort(runs.begin(), runs.end());
    return runs[runs.size() / 2];
}

// One line: writing (1 token: ms, weight GB/s) and prompt reading (512 tokens: GFLOPS) on one mix of cores.
static void report(const char * part, Mat * m, ggml_type type, bool repacked, const Recipe & r) {
    double t1 = time_on(m->token, r.cores), tp = time_on(m->prompt, r.cores);
    Json().str("part", part).str("type", ggml_type_name(type)).num("repacked", repacked)
        .num("bits_per_weight", 8.0 * ggml_row_size(type, K) / K).str("recipe", r.name).raw("cores", list(r.cores))
        .num("token_ms", t1 * 1e3).num("token_gbps", m->token_bytes / t1 / 1e9)
        .num("prompt_ms", tp * 1e3).num("prompt_gflops", m->prompt_flops / tp / 1e9).print();
}

// Speed of every weight format we might use, plain and repacked, on one core of each cluster and on whole clusters.
static void part_kernels(const std::vector<Cores> & cl) {
    const ggml_type types[] = {GGML_TYPE_F16, GGML_TYPE_Q8_0, GGML_TYPE_Q6_K, GGML_TYPE_Q5_K, GGML_TYPE_Q4_K, GGML_TYPE_Q4_0,
                               GGML_TYPE_IQ4_NL, GGML_TYPE_IQ4_XS, GGML_TYPE_Q3_K, GGML_TYPE_IQ3_S, GGML_TYPE_IQ3_XXS,
                               GGML_TYPE_Q2_K, GGML_TYPE_IQ2_S};
    auto mixes = main_mixes(cl);
    for (ggml_type type : types) {
        for (bool repacked : {false, true}) {
            Mat * m = make_mat(type, repacked);
            if (!m) continue;
            for (auto & r : mixes) report("kernels", m, type, repacked, r);
            delete m;
        }
    }
}

// Q4_0, plain (how the app reads LFM's experts) and repacked (dense models), on every mix of cores.
static void part_recipes(const std::vector<Cores> & cl) {
    for (bool repacked : {false, true}) {
        Mat * m = make_mat(GGML_TYPE_Q4_0, repacked);
        if (!m) continue;
        for (auto & r : recipes(cl)) report("recipes", m, GGML_TYPE_Q4_0, repacked, r);
        delete m;
    }
}

// LFM's experts, plain (as the app reads them, from the file) and repacked, on every mix of cores.
static void part_moe(const std::vector<Cores> & cl) {
    for (bool repacked : {false, true}) {
        Mat * m = make_moe(repacked);
        if (!m) continue;
        for (auto & r : recipes(cl)) report("moe", m, GGML_TYPE_Q4_0, repacked, r);
        delete m;
    }
}

// Sustained prompt-style load on all but the slowest cluster; every 5 s: work rate, each cluster's clock, temperatures.
static void part_heat(const std::vector<Cores> & cl, double seconds) {
    Mat * m = make_mat(GGML_TYPE_Q4_0, true);
    if (!m) m = make_mat(GGML_TYPE_Q4_0, false);
    Cores cores;
    size_t fast = cl.size() > 1 ? cl.size() - 1 : 1;
    for (size_t c = 0; c < fast; c++) cores.insert(cores.end(), cl[c].begin(), cl[c].end());
    ggml_threadpool_params p = ggml_threadpool_params_default((int) cores.size());
    memset(p.cpumask, 0, sizeof p.cpumask);
    for (int c : cores) p.cpumask[c] = true;
    p.strict_cpu = true;
    ggml_threadpool * pool = ggml_threadpool_new(&p);
    ggml_backend_cpu_set_n_threads(backend, (int) cores.size());
    ggml_backend_cpu_set_threadpool(backend, pool);
    double start = now(), window = start;
    int runs = 0;
    while (now() - start < seconds) {
        ggml_backend_graph_compute(backend, m->prompt);
        runs++;
        if (now() - window < 5) continue;
        std::string mhz = "[";
        for (size_t c = 0; c < cl.size(); c++)
            mhz += (c ? "," : "") + std::to_string(atol(slurp("/sys/devices/system/cpu/cpu" + std::to_string(cl[c][0]) + "/cpufreq/scaling_cur_freq").c_str()) / 1000);
        Json j;
        j.str("part", "heat").raw("cores", list(cores)).num("seconds", now() - start)
            .num("prompt_gflops", runs * m->prompt_flops / (now() - window) / 1e9).raw("cluster_mhz", mhz + "]");
        temperatures(j).print();
        window = now();
        runs = 0;
    }
    ggml_backend_cpu_set_threadpool(backend, nullptr);
    ggml_threadpool_free(pool);
    delete m;
}

int main(int argc, char ** argv) {
    if (argc < 3) {
        fprintf(stderr, "usage: fingerprint PARTS HEAT_SECONDS\n");
        return 1;
    }
    std::string parts = std::string(",") + argv[1] + ",";
    auto has = [&](const char * p) { return parts.find(std::string(",") + p + ",") != std::string::npos; };
    auto cl = clusters();
    backend = ggml_backend_cpu_init();
    ggml_backend_reg_t reg = ggml_backend_cpu_reg();
    device = ggml_backend_reg_dev_get(reg, 0);
    auto extra = (ggml_backend_dev_get_extra_bufts_t) ggml_backend_reg_get_proc_address(reg, "ggml_backend_dev_get_extra_bufts");
    for (auto * b = extra ? extra(device) : nullptr; b && *b; b++)
        if (strcmp(ggml_backend_buft_name(*b), "CPU_REPACK") == 0) repack_type = *b;
    if (has("info")) part_info(cl);
    if (has("mem")) part_mem(cl);
    if (has("io")) part_io(cl);
    if (has("kernels")) part_kernels(cl);
    if (has("recipes")) part_recipes(cl);
    if (has("moe")) part_moe(cl);
    if (has("heat")) part_heat(cl, atof(argv[2]));
    ggml_backend_free(backend);
    Json().str("part", "done").print();
    return 0;
}
