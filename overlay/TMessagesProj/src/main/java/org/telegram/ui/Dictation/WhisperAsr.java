// [WHISPER] Voice and round video messages -> text with Whisper small (whisper.cpp), on the device. The model is an
// asset of the APK: nothing is downloaded. Takes the place of tinyasr behind the transcribe button (TranscribeButton)
// while it's switched on; WhisperCaptions makes captions of videos with it; dictation stays with tinyasr.
package org.telegram.ui.Dictation;

import android.content.res.AssetFileDescriptor;
import android.os.Process;
import android.os.SystemClock;
import android.text.TextUtils;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.whisper.WhisperNative;

import java.io.BufferedReader;
import java.io.FileReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

public final class WhisperAsr {

    private static final String PREF = "whisper_transcription";
    private static final int SAMPLE_RATE = 16000;
    private static final long UNLOAD_AFTER_MS = 60_000; // the loaded model takes hundreds of MB

    // one message at a time: the model is loaded, used and freed on this thread only
    private static final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "Whisper"));
    private static long model;
    private static ScheduledFuture<?> unload;

    private static Boolean supported;
    private static Boolean enabled;

    private WhisperAsr() {}

    /** A 64-bit ARM phone with the instructions the library is compiled for (dot product, half floats). */
    public static synchronized boolean isSupported() {
        if (supported == null) {
            supported = false;
            try {
                if (Process.is64Bit() && hasCpuFeatures()) {
                    ApplicationLoader.applicationContext.getAssets().openFd(WhisperNative.MODEL_ASSET).close();
                    WhisperNative.loadLibrary();
                    supported = true;
                }
            } catch (Throwable e) {
                FileLog.e("Whisper: not available", e);
            }
        }
        return supported;
    }

    private static boolean hasCpuFeatures() throws java.io.IOException {
        try (BufferedReader in = new BufferedReader(new FileReader("/proc/cpuinfo"))) {
            String line;
            while ((line = in.readLine()) != null) {
                if (!line.startsWith("Features")) continue;
                final List<String> have = Arrays.asList(line.substring(line.indexOf(':') + 1).trim().split("\\s+"));
                return have.contains("asimddp") && have.contains("asimdhp");
            }
        }
        return false;
    }

    /** Asked while messages are drawn: no work after the first time. */
    public static synchronized boolean isEnabled() {
        if (enabled == null) {
            enabled = isSupported() && MessagesController.getGlobalMainSettings().getBoolean(PREF, true);
        }
        return enabled;
    }

    public static synchronized void setEnabled(boolean on) {
        enabled = on && isSupported();
        MessagesController.getGlobalMainSettings().edit().putBoolean(PREF, on).apply();
    }

    static boolean isUkrainian() {
        return "uk".equals(org.telegram.messenger.LocaleController.getInstance().getCurrentLocale().getLanguage());
    }

    /**
     * A piece of a video's audio -> what {@link WhisperNative#captions} returns; null: failed or stopped. Called from a
     * thread of the caller's own and waits its turn: a voice message tapped meanwhile is transcribed between two pieces.
     */
    static byte[] captions(float[] pcm, String language, String expected, int maxChars, ByteBuffer cancel) throws Exception {
        return executor.submit(() -> {
            if (cancel.getInt(0) != 0 || !ensureModel()) return null;
            org.telegram.ui.Components.ChatAutoplayCaptions.setForegroundTranscribing(true);
            try {
                final String l = language != null ? language : heardLanguage(pcm, pcm.length);
                return WhisperNative.captions(model, pcm, pcm.length, l, expected, maxChars, cancel);
            } finally {
                org.telegram.ui.Components.ChatAutoplayCaptions.setForegroundTranscribing(false);
                scheduleUnload();
            }
        }).get();
    }

    /** The message's file (.ogg or .mp4) -> its text, growing piece by piece; returns a cancel. */
    public static Runnable transcribeFile(String path, long dialogId, DictationAsr.FileListener listener) {
        final ByteBuffer cancel = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder());
        final boolean[] cancelled = {false}; // on the main thread, as the listener
        final String expected = expectedLanguages(dialogId);
        executor.execute(() -> {
            String text = null;
            try {
                if (cancel.getInt(0) == 0) text = run(path, expected, cancel, cancelled, listener);
            } catch (Throwable e) {
                FileLog.e("Whisper: transcription failed", e);
            }
            scheduleUnload();
            final String result = text;
            AndroidUtilities.runOnUIThread(() -> {
                if (!cancelled[0]) listener.onText(result, new int[0], true);
            });
        });
        return () -> {
            cancelled[0] = true;
            cancel.putInt(0, 1);
        };
    }

    private static String run(String path, String expected, ByteBuffer cancel, boolean[] cancelled, DictationAsr.FileListener listener) {
        final long t0 = SystemClock.elapsedRealtime();
        final float[][] out = new float[1][];
        final int count = decode(path, cancel, out);
        if (count <= 0) return null;
        final String language = heardLanguage(out[0], count);
        final long t1 = SystemClock.elapsedRealtime();
        if (!ensureModel()) return null;
        final long t2 = SystemClock.elapsedRealtime();
        final byte[] text;
        org.telegram.ui.Components.ChatAutoplayCaptions.setForegroundTranscribing(true); // captions wait: the fast cores are taken
        try {
            text = WhisperNative.transcribe(model, out[0], count, language, expected, cancel, partial -> {
                final String s = new String(partial, StandardCharsets.UTF_8);
                AndroidUtilities.runOnUIThread(() -> {
                    if (!cancelled[0]) listener.onText(s, new int[0], false);
                });
            });
        } finally {
            org.telegram.ui.Components.ChatAutoplayCaptions.setForegroundTranscribing(false);
        }
        FileLog.d("Whisper: " + count / 16 + " ms of audio (" + language + "): decoded in " + (t1 - t0) + " ms, model in " + (t2 - t1)
            + " ms, " + (text == null ? "failed or stopped" : text.length + " bytes") + " in " + (SystemClock.elapsedRealtime() - t2) + " ms");
        return text == null ? null : new String(text, StandardCharsets.UTF_8);
    }

    /** The whole message as 16 kHz mono; its length in samples, 0: unreadable or stopped. */
    private static int decode(String path, ByteBuffer cancel, float[][] out) {
        float[] pcm = new float[SAMPLE_RATE * 30];
        int count = 0;
        try (DictationAsr.AudioSource source = DictationAsr.openAudioStream(path)) {
            if (source == null) return 0;
            while (cancel.getInt(0) == 0) {
                if (count == pcm.length) pcm = Arrays.copyOf(pcm, pcm.length * 2);
                final int n = source.read(pcm, count, Math.min(SAMPLE_RATE * 3, pcm.length - count));
                if (n <= 0) break;
                count += n;
            }
        } catch (Exception e) {
            FileLog.e("Whisper: can't decode the message", e);
            return 0;
        }
        out[0] = pcm;
        return cancel.getInt(0) == 0 ? count : 0;
    }

    /** Telegram's small language model, if it's here and sure: Whisper's own detection costs a whole pass. Null: unknown. */
    private static String heardLanguage(float[] pcm, int count) {
        try {
            if (!DictationLid.isReady()) return null;
            final int n = Math.min(count, SAMPLE_RATE * 30);
            final byte[] pcm16 = new byte[n * 2];
            for (int i = 0; i < n; i++) {
                final int v = Math.max(-32768, Math.min(32767, Math.round(pcm[i] * 32768f)));
                pcm16[i * 2] = (byte) v;
                pcm16[i * 2 + 1] = (byte) (v >> 8);
            }
            final int[] speechMs = {0};
            final DictationLid.Verdict v = DictationLid.verdict(DictationLid.predictNow(pcm16, 500, speechMs), .8f);
            if (v == null || !v.sure || speechMs[0] < 3000 || "other".equals(v.lang) || "nospeech".equals(v.lang)) return null;
            return Locale.forLanguageTag(v.lang).getLanguage();
        } catch (Throwable e) {
            FileLog.e("Whisper: language detection failed", e);
            return null;
        }
    }

    /** The chat's and the user's languages, with Ukrainian and English always among them: "uk,en,pl". */
    static String expectedLanguages(long dialogId) {
        final LinkedHashSet<String> out = new LinkedHashSet<>();
        out.add("uk");
        out.add("en");
        try {
            final List<String> tags = DictationLanguages.collectForFile(dialogId);
            if (tags != null) {
                for (String tag : tags) {
                    final String l = Locale.forLanguageTag(tag).getLanguage();
                    if (!TextUtils.isEmpty(l)) out.add(l);
                }
            }
        } catch (Throwable e) {
            FileLog.e("Whisper: languages", e);
        }
        return TextUtils.join(",", out);
    }

    private static boolean ensureModel() {
        if (unload != null) {
            unload.cancel(false);
            unload = null;
        }
        if (model != 0) return true;
        try (AssetFileDescriptor fd = ApplicationLoader.applicationContext.getAssets().openFd(WhisperNative.MODEL_ASSET)) {
            model = WhisperNative.load(fd.getParcelFileDescriptor().getFd(), fd.getStartOffset(), fd.getLength());
        } catch (java.io.IOException e) {
            FileLog.e("Whisper: can't open the model", e);
        }
        return model != 0;
    }

    private static void scheduleUnload() {
        if (unload != null) unload.cancel(false);
        unload = executor.schedule(() -> {
            unload = null;
            if (model != 0) {
                WhisperNative.free(model);
                model = 0;
            }
        }, UNLOAD_AFTER_MS, TimeUnit.MILLISECONDS);
    }
}
