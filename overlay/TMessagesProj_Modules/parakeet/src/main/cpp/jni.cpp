#include <jni.h>
#include <android/log.h>

#include "engine.h"
#include "ggml.h"
#include "parakeet.h"

namespace {

void log(ggml_log_level level, const char *text, void *) {
    if (level == GGML_LOG_LEVEL_ERROR || level == GGML_LOG_LEVEL_WARN) {
        __android_log_print(ANDROID_LOG_WARN, "tgparakeet", "%s", text);
    }
}

} // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_org_telegram_parakeet_ParakeetNative_load(JNIEnv *env, jclass, jstring path) {
    parakeet_log_set(log, nullptr);
    const char *c = env->GetStringUTFChars(path, nullptr);
    if (c == nullptr) return 0;
    parakeet_context *ctx = tgp::load(c);
    env->ReleaseStringUTFChars(path, c);
    return reinterpret_cast<jlong>(ctx);
}

extern "C" JNIEXPORT void JNICALL
Java_org_telegram_parakeet_ParakeetNative_free(JNIEnv *, jclass, jlong handle) {
    parakeet_free(reinterpret_cast<parakeet_context *>(handle));
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_org_telegram_parakeet_ParakeetNative_transcribe(JNIEnv *env, jclass, jlong handle, jfloatArray samples, jint count, jobject cancel) {
    std::vector<float> pcm(count);
    env->GetFloatArrayRegion(samples, 0, count, pcm.data());
    if (env->ExceptionCheck()) return nullptr;
    const tgp::Result result = tgp::transcribe(reinterpret_cast<parakeet_context *>(handle), pcm, tgp::pinToBigCores(),
                                               static_cast<const volatile int32_t *>(env->GetDirectBufferAddress(cancel)));
    if (!result.ok) return nullptr;
    std::string out;
    for (const tgp::Word &w : result.words) {
        out += std::to_string(w.start) + "\t" + std::to_string(w.end) + "\t" + w.text + "\n";
    }
    // UTF-8 bytes: NewStringUTF takes only the "modified" kind
    jbyteArray bytes = env->NewByteArray((jsize) out.size());
    if (bytes != nullptr) env->SetByteArrayRegion(bytes, 0, (jsize) out.size(), reinterpret_cast<const jbyte *>(out.data()));
    return bytes;
}
