// Speech -> words with their times, with Parakeet (whisper.cpp's libparakeet). No Android here, so that it also builds
// and runs on a computer.
#pragma once

#include <cstdint>
#include <string>
#include <vector>

struct parakeet_context;

namespace tgp {

parakeet_context *load(const char *path);

struct Word {
    int64_t start, end; // ms from the beginning of the audio
    std::string text;   // with the punctuation after it
};

struct Result {
    bool ok = false; // false: failed or cancelled
    std::vector<Word> words;
};

// pcm: mono, 16 kHz; cancel (may be null): non-zero stops it.
Result transcribe(parakeet_context *ctx, std::vector<float> &pcm, int threads, const volatile int32_t *cancel);

// Keeps the calling thread (and the threads it starts) on the fastest cores; returns how many threads to use.
int pinToBigCores();

} // namespace tgp
