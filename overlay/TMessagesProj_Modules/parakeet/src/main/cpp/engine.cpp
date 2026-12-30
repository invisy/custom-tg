#include "engine.h"

#include <algorithm>
#include <cstdio>
#include <thread>
#include <sched.h>

#include "parakeet.h"

namespace tgp {

namespace {

long readNumber(const char *format, int cpu) {
    char path[96];
    snprintf(path, sizeof path, format, cpu);
    FILE *f = fopen(path, "r");
    if (f == nullptr) return 0;
    long v = 0;
    if (fscanf(f, "%ld", &v) != 1) v = 0;
    fclose(f);
    return v;
}

} // namespace

parakeet_context *load(const char *path) {
    parakeet_context_params params = parakeet_context_default_params();
    params.use_gpu = false;
    return parakeet_init_from_file_with_params(path, params);
}

int pinToBigCores() {
    const int n = (int) std::max(1u, std::thread::hardware_concurrency());
    std::vector<long> speed(n);
    long max = 0;
    for (int i = 0; i < n; i++) {
        speed[i] = readNumber("/sys/devices/system/cpu/cpu%d/cpu_capacity", i);
        max = std::max(max, speed[i]);
    }
    if (max == 0) {
        for (int i = 0; i < n; i++) {
            speed[i] = readNumber("/sys/devices/system/cpu/cpu%d/cpufreq/cpuinfo_max_freq", i);
            max = std::max(max, speed[i]);
        }
    }
    if (max == 0) return std::min(4, n);
    cpu_set_t set;
    CPU_ZERO(&set);
    int big = 0;
    for (int i = 0; i < n; i++) {
        if (speed[i] * 10 >= max * 7) { // the prime and the big cores, not the little ones
            CPU_SET(i, &set);
            big++;
        }
    }
    if (big < 2) return std::min(4, n); // a lone fast core: better all of them
    sched_setaffinity(0, sizeof set, &set);
    return std::min(big, 6);
}

Result transcribe(parakeet_context *ctx, std::vector<float> &pcm, int threads, const volatile int32_t *cancel) {
    Result result;
    if (ctx == nullptr || pcm.empty() || (cancel != nullptr && *cancel != 0)) return result;
    const int64_t audioMs = (int64_t) pcm.size() / 16;
    if (pcm.size() < 16000) pcm.resize(16000, 0.f);

    parakeet_full_params p = parakeet_full_default_params(PARAKEET_SAMPLING_GREEDY);
    p.n_threads = std::max(1, threads);
    p.no_context = true;
    p.abort_callback = [](void *user) {
        auto *c = static_cast<const volatile int32_t *>(user);
        return c != nullptr && *c != 0;
    };
    p.abort_callback_user_data = const_cast<int32_t *>(cancel);
    if (parakeet_full(ctx, p, pcm.data(), (int) pcm.size()) != 0 || (cancel != nullptr && *cancel != 0)) return result;

    char piece[256];
    for (int s = 0; s < parakeet_full_n_segments(ctx); s++) {
        for (int i = 0; i < parakeet_full_n_tokens(ctx, s); i++) {
            const parakeet_token_data t = parakeet_full_get_token_data(ctx, s, i);
            // not the first piece: a word's own begins with a space then
            parakeet_token_to_text(parakeet_token_to_str(ctx, t.id), false, piece, sizeof piece);
            std::string text = piece;
            const bool begins = !text.empty() && text[0] == ' ';
            const size_t a = text.find_first_not_of(' ');
            if (a == std::string::npos) text.clear();
            else text.erase(0, a);
            for (char &c : text) if (c == '\n' || c == '\r' || c == '\t') c = ' ';
            // times in 10 ms; kept in order and inside the audio
            const int64_t from = result.words.empty() ? 0 : result.words.back().start;
            const int64_t start = std::min(std::max<int64_t>(t.t0 * 10, from), audioMs);
            const int64_t end = std::min(std::max<int64_t>(t.t1 * 10, start), audioMs);
            if (begins || result.words.empty()) {
                if (!result.words.empty() && result.words.back().text.empty()) result.words.pop_back();
                result.words.push_back({start, end, text});
            } else {
                Word &w = result.words.back();
                w.text += text;
                w.end = std::max(w.end, end);
            }
        }
    }
    if (!result.words.empty() && result.words.back().text.empty()) result.words.pop_back();
    result.ok = true;
    return result;
}

} // namespace tgp
