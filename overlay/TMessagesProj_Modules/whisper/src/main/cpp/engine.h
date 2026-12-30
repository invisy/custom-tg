// Voice message -> text with whisper.cpp. No Android here, so that it also builds and runs on a computer.
#pragma once

#include <cstdint>
#include <functional>
#include <string>
#include <vector>

struct whisper_context;

namespace tgw {

// The model at [offset, offset + length) of the file (an uncompressed asset inside the APK). fd stays the caller's.
whisper_context *load(int fd, int64_t offset, int64_t length);

struct Request {
    std::vector<float> pcm;            // mono, 16 kHz
    std::string language;              // "uk"; empty or unknown to Whisper: detected
    std::vector<std::string> expected; // languages to prefer when the detection is unsure
    int captionChars = 0;              // captions: Result.segments, each of about this many characters; 0: text only
    int threads = 0;                   // 0: as many as pinToBigCores found
    const volatile int32_t *cancel = nullptr; // non-zero: stop
    std::function<void(const std::string &)> onPartial; // the whole text so far
};

struct Segment {
    int64_t start, end; // ms from the beginning of the audio
    std::string text;
};

struct Result {
    bool ok = false; // false: failed or cancelled
    std::string text;
    std::string language;
    std::vector<Segment> segments;
};

Result transcribe(whisper_context *ctx, Request &request);

// Keeps the calling thread (and the threads it starts) on the fastest cores; returns how many threads to use.
int pinToBigCores();

} // namespace tgw
