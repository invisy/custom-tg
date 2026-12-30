#include "engine.h"

#include <algorithm>
#include <cstdio>
#include <thread>
#include <sched.h>
#include <unistd.h>

#include "whisper.h"

namespace tgw {

namespace {

struct Source {
    int fd;
    int64_t at, end;
};

size_t readSource(void *ctx, void *out, size_t size) {
    auto *s = static_cast<Source *>(ctx);
    size_t done = 0;
    while (done < size && s->at < s->end) {
        const size_t want = std::min<int64_t>(size - done, s->end - s->at);
        const ssize_t n = pread(s->fd, static_cast<char *>(out) + done, want, s->at);
        if (n <= 0) break;
        done += n;
        s->at += n;
    }
    return done;
}

bool sourceEnded(void *ctx) {
    auto *s = static_cast<Source *>(ctx);
    return s->at >= s->end;
}

bool cancelled(const Request &r) {
    return r.cancel != nullptr && *r.cancel != 0;
}

std::string trim(const std::string &s) {
    const size_t a = s.find_first_not_of(" \t\r\n");
    if (a == std::string::npos) return "";
    return s.substr(a, s.find_last_not_of(" \t\r\n") - a + 1);
}

std::string textOf(whisper_context *ctx) {
    std::string out;
    const int n = whisper_full_n_segments(ctx);
    for (int i = 0; i < n; i++) {
        const std::string part = trim(whisper_full_get_segment_text(ctx, i));
        if (part.empty()) continue;
        if (!out.empty()) out += ' ';
        out += part;
    }
    return out;
}

std::vector<Segment> segmentsOf(whisper_context *ctx, int64_t audioMs) {
    std::vector<Segment> out;
    const int n = whisper_full_n_segments(ctx);
    for (int i = 0; i < n; i++) {
        if (whisper_full_get_segment_no_speech_prob(ctx, i) > .8f) continue; // music, noise: what's "heard" there is made up
        Segment s{whisper_full_get_segment_t0(ctx, i) * 10, whisper_full_get_segment_t1(ctx, i) * 10, trim(whisper_full_get_segment_text(ctx, i))};
        for (char &c : s.text) if (c == '\n' || c == '\r' || c == '\t') c = ' ';
        if (s.text.empty()) continue;
        // the times of words are an estimate: kept in order and inside the audio
        const int64_t from = out.empty() ? 0 : out.back().start;
        s.start = std::min(std::max(s.start, from), audioMs);
        s.end = std::min(std::max(s.end, s.start), audioMs);
        out.push_back(std::move(s));
    }
    return out;
}

// Whisper's own verdict when it's sure; otherwise the likeliest of the languages expected in this chat.
std::string detect(whisper_context *ctx, const Request &r, int threads) {
    if (whisper_pcm_to_mel(ctx, r.pcm.data(), (int) r.pcm.size(), threads) != 0) return "";
    std::vector<float> p(whisper_lang_max_id() + 1, 0.f);
    const int top = whisper_lang_auto_detect(ctx, 0, threads, p.data());
    if (top < 0) return "";
    int best = top;
    if (p[top] < .8f) {
        float bestP = -1.f;
        for (const std::string &l : r.expected) {
            const int id = whisper_lang_id(l.c_str());
            if (id >= 0 && p[id] > bestP) {
                bestP = p[id];
                best = id;
            }
        }
    }
    return whisper_lang_str(best);
}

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

whisper_context *load(int fd, int64_t offset, int64_t length) {
    Source source{fd, offset, offset + length};
    whisper_model_loader loader{};
    loader.context = &source;
    loader.read = readSource;
    loader.eof = sourceEnded;
    loader.close = [](void *) {};
    whisper_context_params params = whisper_context_default_params();
    params.use_gpu = false;
    return whisper_init_with_params(&loader, params);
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

Result transcribe(whisper_context *ctx, Request &r) {
    Result result;
    if (ctx == nullptr || r.pcm.empty() || cancelled(r)) return result;
    const int64_t audioMs = (int64_t) r.pcm.size() / 16;
    if (r.pcm.size() < 17600) r.pcm.resize(17600, 0.f); // Whisper takes nothing under a second
    const int threads = r.threads > 0 ? r.threads : 2;

    std::string language = r.language;
    if (language.empty() || whisper_lang_id(language.c_str()) < 0) {
        language = detect(ctx, r, threads);
        if (language.empty() || cancelled(r)) return result;
    }

    whisper_full_params p = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    p.n_threads = threads;
    p.language = language.c_str();
    p.translate = false;
    p.no_context = true;     // a wrong phrase doesn't repeat itself in the next 30 seconds
    p.suppress_nst = true;
    p.greedy.best_of = 2;
    p.temperature_inc = .4f; // at most two retries of an unsure window: each costs as much as the first try
    p.print_progress = p.print_realtime = p.print_timestamps = p.print_special = false;
    if (r.captionChars > 0) {
        p.token_timestamps = true;
        p.max_len = r.captionChars;
        p.split_on_word = true;
    }
    p.new_segment_callback = [](whisper_context *c, whisper_state *, int, void *user) {
        auto *request = static_cast<Request *>(user);
        if (request->onPartial && !cancelled(*request)) request->onPartial(textOf(c));
    };
    p.new_segment_callback_user_data = &r;
    p.abort_callback = [](void *user) { return cancelled(*static_cast<Request *>(user)); };
    p.abort_callback_user_data = &r;

    if (whisper_full(ctx, p, r.pcm.data(), (int) r.pcm.size()) != 0 || cancelled(r)) return result;
    result.text = textOf(ctx);
    result.language = language;
    if (r.captionChars > 0) result.segments = segmentsOf(ctx, audioMs);
    result.ok = true;
    return result;
}

} // namespace tgw
