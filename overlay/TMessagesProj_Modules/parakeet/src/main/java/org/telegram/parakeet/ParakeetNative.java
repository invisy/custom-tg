package org.telegram.parakeet;

import java.nio.ByteBuffer;

/** libtgparakeet.so: see src/main/cpp/jni.cpp. One thread at a time per model. */
public final class ParakeetNative {

    private ParakeetNative() {}

    public static void loadLibrary() {
        System.loadLibrary("tgparakeet");
    }

    /** 0: failed. */
    public static native long load(String path);

    /**
     * {@code pcm}: 16 kHz mono, half a minute or so; {@code cancel}: a direct buffer of an int in native order, set to
     * non-zero from any thread to stop. Returns UTF-8, a line for each word: start ms, end ms, the word, tab-separated;
     * null: failed or stopped.
     */
    public static native byte[] transcribe(long model, float[] pcm, int count, ByteBuffer cancel);

    public static native void free(long model);
}
