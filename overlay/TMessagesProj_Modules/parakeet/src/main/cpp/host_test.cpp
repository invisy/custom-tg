// tgparakeet_test model.bin audio.wav [expected word | --cancel]
// audio.wav: 16 kHz mono PCM16, 44-byte header.
#include <algorithm>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <thread>

#include "engine.h"
#include "parakeet.h"

int main(int argc, char **argv) {
    if (argc < 3) return 2;
    const bool cancelTest = argc > 3 && strcmp(argv[3], "--cancel") == 0;
    parakeet_log_set([](ggml_log_level, const char *, void *) {}, nullptr);
    parakeet_context *ctx = tgp::load(argv[1]);
    if (ctx == nullptr) {
        fprintf(stderr, "model not loaded\n");
        return 1;
    }
    std::vector<float> pcm;
    FILE *w = fopen(argv[2], "rb");
    if (w == nullptr) return 2;
    fseek(w, 44, SEEK_SET);
    for (int16_t s; fread(&s, 2, 1, w) == 1;) pcm.push_back(s / 32768.f);
    fclose(w);
    const int64_t audioMs = (int64_t) pcm.size() / 16;
    const int threads = (int) std::max(1u, std::thread::hardware_concurrency());

    int32_t cancel = 0;
    std::thread stopper;
    if (cancelTest) {
        const std::vector<float> once = pcm; // longer, so that there's what to stop
        for (int i = 0; i < 3; i++) pcm.insert(pcm.end(), once.begin(), once.end());
        stopper = std::thread([&] {
            std::this_thread::sleep_for(std::chrono::milliseconds(300));
            *const_cast<volatile int32_t *>(&cancel) = 1;
        });
    }
    std::vector<float> again = pcm;
    const auto t0 = std::chrono::steady_clock::now();
    tgp::Result r = tgp::transcribe(ctx, pcm, threads, &cancel);
    const long ms = std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - t0).count();
    if (cancelTest) {
        stopper.join();
        printf("cancel: ok=%d after %ld ms\n", r.ok, ms);
        // and the model still works after it
        cancel = 0;
        const bool after = tgp::transcribe(ctx, again, threads, &cancel).ok;
        parakeet_free(ctx);
        return !r.ok && after ? 0 : 1;
    }
    std::string text;
    int64_t last = 0;
    for (const tgp::Word &x : r.words) {
        printf("%6lld - %6lld  %s\n", (long long) x.start, (long long) x.end, x.text.c_str());
        if (x.start < last || x.end < x.start || x.end > audioMs || x.text.empty()) {
            fprintf(stderr, "wrong times\n");
            return 1;
        }
        last = x.start;
        text += (text.empty() ? "" : " ") + x.text;
    }
    printf("ok=%d in %ld ms\ntext: %s\n", r.ok, ms, text.c_str());
    parakeet_free(ctx);
    if (!r.ok) return 1;
    if (argc > 3 && argv[3][0] != 0 && text.find(argv[3]) == std::string::npos) {
        fprintf(stderr, "expected \"%s\"\n", argv[3]);
        return 1;
    }
    return 0;
}
