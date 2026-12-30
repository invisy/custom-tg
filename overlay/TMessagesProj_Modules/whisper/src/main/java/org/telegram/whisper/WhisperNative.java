package org.telegram.whisper;

import java.nio.ByteBuffer;

/** libtgwhisper.so: see src/main/cpp/jni.cpp. One thread at a time per model. */
public final class WhisperNative {

    /** An uncompressed asset (androidResources.noCompress in the app), read in place from the APK. */
    public static final String MODEL_ASSET = "whisper/model.ggmlw";

    public interface Listener {
        /** The whole text so far, UTF-8, on the transcribing thread. */
        void onPartial(byte[] text);
    }

    private WhisperNative() {}

    public static void loadLibrary() {
        System.loadLibrary("tgwhisper");
    }

    /** 0: failed. */
    public static native long load(int fd, long offset, long length);

    /**
     * {@code pcm}: 16 kHz mono; {@code language}: null to detect it, preferring {@code expected} ("uk,en") when unsure;
     * {@code cancel}: a direct buffer of an int in native order, set to non-zero from any thread to stop.
     * Returns UTF-8, or null: failed or stopped.
     */
    public static native byte[] transcribe(long model, float[] pcm, int count, String language, String expected, ByteBuffer cancel, Listener listener);

    /**
     * As {@link #transcribe}, with times: UTF-8 "language\\n", then "start ms\\tend ms\\ttext\\n" for each caption of about
     * {@code maxChars} characters, cut between words. Null: failed or stopped.
     */
    public static native byte[] captions(long model, float[] pcm, int count, String language, String expected, int maxChars, ByteBuffer cancel);

    public static native void free(long model);
}
