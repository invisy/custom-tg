// tgwhisper_test model.bin audio.wav [language] [expected words] [--cancel | --captions]
// The model is read from the middle of a bigger file, as from an APK. audio.wav: 16 kHz mono PCM16, 44-byte header.
#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

#include "engine.h"
#include "whisper.h"

int main(int argc, char **argv) {
    if (argc < 3) return 2;
    const bool cancelTest = argc > 3 && strcmp(argv[argc - 1], "--cancel") == 0;

    const bool captionsTest = argc > 3 && strcmp(argv[argc - 1], "--captions") == 0;

    char tmp[] = "/tmp/tgwXXXXXX";
    const int fd = mkstemp(tmp);
    unlink(tmp);
    const int64_t pad = 12345;
    std::vector<char> buf(1 << 20, 'x');
    if (write(fd, buf.data(), pad) != pad) return 2;
    FILE *m = fopen(argv[1], "rb");
    if (m == nullptr) return 2;
    int64_t length = 0;
    for (size_t n; (n = fread(buf.data(), 1, buf.size(), m)) > 0; length += n) {
        if (write(fd, buf.data(), n) != (ssize_t) n) return 2;
    }
    fclose(m);
    if (write(fd, buf.data(), 777) != 777) return 2; // what follows the asset must not be read

    whisper_log_set([](ggml_log_level, const char *, void *) {}, nullptr);
    whisper_context *ctx = tgw::load(fd, pad, length);
    close(fd);
    if (ctx == nullptr) {
        fprintf(stderr, "model not loaded\n");
        return 1;
    }

    tgw::Request r;
    FILE *w = fopen(argv[2], "rb");
    if (w == nullptr) return 2;
    fseek(w, 44, SEEK_SET);
    for (int16_t s; fread(&s, 2, 1, w) == 1;) r.pcm.push_back(s / 32768.f);
    fclose(w);
    r.language = argc > 3 && strcmp(argv[3], "auto") != 0 && !cancelTest && !captionsTest ? argv[3] : "";
    r.expected = {"uk", "en"};
    r.threads = 4;
    if (captionsTest) r.captionChars = 24;
    int32_t cancel = 0;
    r.cancel = &cancel;
    int partials = 0;
    if (cancelTest) {
        // stop after the first piece of a recording repeated many times
        const std::vector<float> once = r.pcm;
        for (int i = 0; i < 20; i++) r.pcm.insert(r.pcm.end(), once.begin(), once.end());
        r.language = "en";
    }
    r.onPartial = [&](const std::string &t) {
        partials++;
        if (cancelTest) cancel = 1;
        else printf("partial: %s\n", t.c_str());
    };
    const tgw::Result res = tgw::transcribe(ctx, r);
    whisper_free(ctx);
    if (captionsTest) {
        const int64_t audioMs = (int64_t) r.pcm.size() / 16 + 1;
        int64_t last = 0;
        for (const tgw::Segment &s : res.segments) {
            printf("caption %6lld - %6lld: %s\n", (long long) s.start, (long long) s.end, s.text.c_str());
            if (s.start < last || s.end < s.start || s.end > audioMs || s.text.size() > 48) {
                fprintf(stderr, "wrong times or length\n");
                return 1;
            }
            last = s.start;
        }
        printf("captions: ok=%d, %d pieces\n", res.ok, (int) res.segments.size());
        return res.ok ? 0 : 1;
    }
    if (cancelTest) {
        printf("cancel: ok=%d after %d pieces\n", res.ok, partials);
        return res.ok ? 1 : 0;
    }
    printf("ok=%d language=%s\ntext: %s\n", res.ok, res.language.c_str(), res.text.c_str());
    if (!res.ok) return 1;
    if (argc > 4 && res.text.find(argv[4]) == std::string::npos) {
        fprintf(stderr, "expected \"%s\"\n", argv[4]);
        return 1;
    }
    return 0;
}
