#include <jni.h>
#include <android/log.h>

#include <sstream>

#include "engine.h"
#include "ggml.h"
#include "whisper.h"

namespace {

std::string toString(JNIEnv *env, jstring s) {
    if (s == nullptr) return "";
    const char *c = env->GetStringUTFChars(s, nullptr);
    std::string out = c != nullptr ? c : "";
    if (c != nullptr) env->ReleaseStringUTFChars(s, c);
    return out;
}

// UTF-8 bytes: NewStringUTF takes only the "modified" kind
jbyteArray toBytes(JNIEnv *env, const std::string &s) {
    jbyteArray out = env->NewByteArray((jsize) s.size());
    if (out != nullptr) env->SetByteArrayRegion(out, 0, (jsize) s.size(), reinterpret_cast<const jbyte *>(s.data()));
    return out;
}

void log(ggml_log_level level, const char *text, void *) {
    if (level == GGML_LOG_LEVEL_ERROR || level == GGML_LOG_LEVEL_WARN) {
        __android_log_print(ANDROID_LOG_WARN, "tgwhisper", "%s", text);
    }
}

tgw::Request makeRequest(JNIEnv *env, jfloatArray pcm, jint count, jstring language, jstring expected, jobject cancel) {
    tgw::Request request;
    request.pcm.resize(count);
    env->GetFloatArrayRegion(pcm, 0, count, request.pcm.data());
    request.language = toString(env, language);
    std::stringstream list(toString(env, expected));
    for (std::string l; std::getline(list, l, ',');) request.expected.push_back(l);
    request.cancel = static_cast<const volatile int32_t *>(env->GetDirectBufferAddress(cancel));
    request.threads = tgw::pinToBigCores();
    return request;
}

} // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_org_telegram_whisper_WhisperNative_load(JNIEnv *, jclass, jint fd, jlong offset, jlong length) {
    whisper_log_set(log, nullptr);
    return reinterpret_cast<jlong>(tgw::load(fd, offset, length));
}

extern "C" JNIEXPORT void JNICALL
Java_org_telegram_whisper_WhisperNative_free(JNIEnv *, jclass, jlong handle) {
    whisper_free(reinterpret_cast<whisper_context *>(handle));
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_org_telegram_whisper_WhisperNative_transcribe(JNIEnv *env, jclass, jlong handle, jfloatArray pcm, jint count,
                                                   jstring language, jstring expected, jobject cancel, jobject listener) {
    tgw::Request request = makeRequest(env, pcm, count, language, expected, cancel);
    if (env->ExceptionCheck()) return nullptr;

    jclass type = env->GetObjectClass(listener);
    jmethodID onPartial = env->GetMethodID(type, "onPartial", "([B)V");
    if (onPartial == nullptr) return nullptr;
    // whisper.cpp calls it on this very thread, so env is good for it
    request.onPartial = [env, listener, onPartial](const std::string &text) {
        jbyteArray bytes = toBytes(env, text);
        if (bytes == nullptr) {
            env->ExceptionClear();
            return;
        }
        env->CallVoidMethod(listener, onPartial, bytes);
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(bytes);
    };

    const tgw::Result result = tgw::transcribe(reinterpret_cast<whisper_context *>(handle), request);
    if (!result.ok) return nullptr;
    __android_log_print(ANDROID_LOG_INFO, "tgwhisper", "%d ms of audio, language %s, %d threads",
                        count / 16, result.language.c_str(), request.threads);
    return toBytes(env, result.text);
}

// "uk\n" and a line per caption: "start ms \t end ms \t text \n"
extern "C" JNIEXPORT jbyteArray JNICALL
Java_org_telegram_whisper_WhisperNative_captions(JNIEnv *env, jclass, jlong handle, jfloatArray pcm, jint count,
                                                 jstring language, jstring expected, jint maxChars, jobject cancel) {
    tgw::Request request = makeRequest(env, pcm, count, language, expected, cancel);
    if (env->ExceptionCheck()) return nullptr;
    request.captionChars = maxChars;
    const tgw::Result result = tgw::transcribe(reinterpret_cast<whisper_context *>(handle), request);
    if (!result.ok) return nullptr;
    std::string out = result.language + "\n";
    for (const tgw::Segment &s : result.segments) {
        out += std::to_string(s.start) + "\t" + std::to_string(s.end) + "\t" + s.text + "\n";
    }
    return toBytes(env, out);
}
