// [TGV] Parakeet Ultra (Moondream's Parakeet TDT 0.6B v3 of NVIDIA, CC BY 4.0) on the device, with whisper.cpp's
// libparakeet: more accurate than tinyasr, slower, and a big download. Picked in the speech settings, it transcribes
// voice messages (TranscribeButton) and makes captions (VideoCaptions); dictation stays with tinyasr. Not downloaded, or
// not for this phone's processor: tinyasr does it all.
package org.telegram.ui.Dictation;

import android.os.Process;
import android.os.SystemClock;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.parakeet.ParakeetNative;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

public final class ParakeetAsr {

    private static final String FILE = "ggml-parakeet-ultra-q4_k.bin";
    private static final String SHA256 = "c463493169bd63c4de3787357f1c41f1cd51f83fb0b05a56bf64990fcc82f2f6";
    private static final String[] URLS = { // the same file in two places
        "https://huggingface.co/jjerphan/moondream-parakeet-ggml/resolve/main/" + FILE,
        "https://huggingface.co/AshBuk/dabri-models/resolve/main/" + FILE,
    };
    public static final int MEGABYTES = 416;

    private static final String PREF = "tgv_parakeet";
    private static final int RATE = 16000;
    // a piece at a time, cut where it's quietest near its end: the text comes as it's made, and a stop is soon
    private static final int PIECE = 28 * RATE, PIECE_MIN = 20 * RATE;
    private static final long UNLOAD_AFTER_MS = 60_000; // the loaded model takes about half a GB

    // one piece at a time: the model is loaded, used and freed on this thread only
    private static final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "Parakeet"));
    private static long model;
    private static ScheduledFuture<?> unload;

    private static Boolean supported, enabled;

    private ParakeetAsr() {}

    static boolean isUkrainian() {
        return "uk".equals(LocaleController.getInstance().getCurrentLocale().getLanguage());
    }

    // ---------------------------------------------------------------- the choice

    /** A 64-bit ARM phone with the instructions the library is compiled for (dot product, half floats). */
    public static synchronized boolean isSupported() {
        if (supported == null) {
            supported = false;
            try {
                if (Process.is64Bit() && hasCpuFeatures()) {
                    ParakeetNative.loadLibrary();
                    supported = true;
                }
            } catch (Throwable e) {
                FileLog.e("Parakeet: not available", e);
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

    /** Picked in the settings (it may be not downloaded yet). */
    public static boolean isSelected() {
        return MessagesController.getGlobalMainSettings().getBoolean(PREF, false);
    }

    public static synchronized void setSelected(boolean on) {
        MessagesController.getGlobalMainSettings().edit().putBoolean(PREF, on).apply();
        enabled = null;
    }

    /** Picked, here and good for this phone. Asked while messages are drawn: no work after the first time. */
    public static synchronized boolean isEnabled() {
        if (enabled == null) enabled = isSelected() && isDownloaded() && isSupported();
        return enabled;
    }

    private static synchronized void refresh() {
        enabled = null;
    }

    // ---------------------------------------------------------------- the model's file

    private static volatile boolean downloading, stopDownload;
    private static volatile int percent;
    private static final ArrayList<Runnable> listeners = new ArrayList<>(); // main thread

    private static File file() {
        return new File(new File(ApplicationLoader.getFilesDirFixed(), "parakeet"), FILE);
    }

    public static boolean isDownloaded() {
        return file().exists();
    }

    public static boolean isDownloading() {
        return downloading;
    }

    public static int downloadPercent() {
        return percent;
    }

    /** {@code r}, on the main thread: the download goes on, ended or failed ({@link #isDownloaded} tells). */
    public static void addListener(Runnable r) {
        if (!listeners.contains(r)) listeners.add(r);
    }

    public static void removeListener(Runnable r) {
        listeners.remove(r);
    }

    private static void changed() {
        AndroidUtilities.runOnUIThread(() -> {
            for (Runnable r : new ArrayList<>(listeners)) r.run();
        });
    }

    public static void stopDownload() {
        stopDownload = true;
    }

    /** What was downloaded before a stop is kept: it goes on from there. */
    public static void download() {
        if (downloading || isDownloaded()) return;
        downloading = true;
        stopDownload = false;
        percent = 0;
        changed();
        new Thread(() -> {
            final File f = file(), part = new File(f.getPath() + ".part");
            f.getParentFile().mkdirs();
            boolean ok = false;
            for (int attempt = 0; attempt < 6 && !ok && !stopDownload; attempt++) {
                try {
                    if (attempt > 0) Thread.sleep(2000L * attempt);
                    fetch(URLS[attempt % URLS.length], part);
                    if (stopDownload) break;
                    if (!SHA256.equals(sha256(part))) {
                        FileLog.e("Parakeet: the downloaded file is damaged");
                        part.delete();
                        continue;
                    }
                    ok = part.renameTo(f);
                } catch (Throwable e) {
                    FileLog.e("Parakeet: download failed", e);
                }
            }
            downloading = false;
            refresh();
            FileLog.d("Parakeet: download " + (ok ? "done" : stopDownload ? "stopped" : "failed"));
            changed();
        }, "ParakeetDownload").start();
    }

    private static void fetch(String url, File part) throws java.io.IOException {
        long have = part.length();
        final HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(20_000);
            c.setReadTimeout(30_000);
            if (have > 0) c.setRequestProperty("Range", "bytes=" + have + "-");
            final int code = c.getResponseCode();
            if (code == 416) return; // all of it is here
            if (code != 200 && code != 206) throw new java.io.IOException("HTTP " + code);
            if (code == 200) have = 0; // from the beginning
            final long length = c.getContentLengthLong(), total = length > 0 ? have + length : MEGABYTES * 1_000_000L;
            if (part.getParentFile().getUsableSpace() < total - have + 50_000_000L) throw new java.io.IOException("no space");
            try (InputStream in = c.getInputStream(); FileOutputStream out = new FileOutputStream(part, have > 0)) {
                final byte[] buf = new byte[1 << 17];
                for (int n; !stopDownload && (n = in.read(buf)) > 0; ) {
                    out.write(buf, 0, n);
                    have += n;
                    final int p = (int) Math.min(99, have * 100 / total);
                    if (p != percent) {
                        percent = p;
                        changed();
                    }
                }
            }
            if (!stopDownload && length > 0 && have < total) throw new java.io.IOException("cut off at " + have + " of " + total);
        } finally {
            c.disconnect();
        }
    }

    private static String sha256(File f) throws Exception {
        final MessageDigest d = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(f)) {
            final byte[] buf = new byte[1 << 17];
            for (int n; (n = in.read(buf)) > 0; ) d.update(buf, 0, n);
        }
        final StringBuilder b = new StringBuilder();
        for (byte x : d.digest()) b.append(String.format(java.util.Locale.US, "%02x", x));
        return b.toString();
    }

    public static void delete() {
        stopDownload = true;
        file().delete();
        new File(file().getPath() + ".part").delete();
        refresh();
        executor.execute(ParakeetAsr::free);
        changed();
    }

    // ---------------------------------------------------------------- recognition

    /**
     * {@code opener}'s audio (called on a background thread) -> its text with word timings, as
     * {@link DictationAsr#transcribeFile}, a piece at a time; returns a cancel. A message tapped while a long video is
     * being recognized gets its turn between two pieces of it.
     */
    public static Runnable transcribe(Callable<DictationAsr.AudioSource> opener, DictationAsr.FileListener listener) {
        final ByteBuffer cancel = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder());
        final boolean[] cancelled = {false}; // on the main thread, as the listener
        new Thread(() -> {
            final long t0 = SystemClock.elapsedRealtime();
            final StringBuilder text = new StringBuilder();
            final ArrayList<Integer> timings = new ArrayList<>();
            long samples = -1;
            try (DictationAsr.AudioSource audio = opener.call()) {
                if (audio != null) samples = recognize(audio, cancel, text, timings, () -> post(listener, cancelled, text, timings, false));
            } catch (Throwable e) {
                FileLog.e("Parakeet: transcription failed", e);
                samples = -1;
            }
            FileLog.d("Parakeet: " + samples / 16 + " ms of audio, " + text.length() + " chars in " + (SystemClock.elapsedRealtime() - t0) + " ms");
            post(listener, cancelled, samples >= 0 ? text : null, timings, true);
        }, "ParakeetAudio").start();
        return () -> {
            cancelled[0] = true;
            cancel.putInt(0, 1);
        };
    }

    private static void post(DictationAsr.FileListener listener, boolean[] cancelled, StringBuilder text, ArrayList<Integer> timings, boolean done) {
        final String s = text == null ? null : text.toString();
        final int[] words = new int[s == null ? 0 : timings.size()];
        for (int i = 0; i < words.length; i++) words[i] = timings.get(i);
        AndroidUtilities.runOnUIThread(() -> {
            if (!cancelled[0]) listener.onText(s, words, done);
        });
    }

    /** The samples heard; −1: failed or stopped. */
    private static long recognize(DictationAsr.AudioSource audio, ByteBuffer cancel, StringBuilder text, ArrayList<Integer> timings, Runnable onPiece) throws Exception {
        final float[] buf = new float[PIECE];
        int have = 0;
        long before = 0; // samples recognized
        for (boolean end = false; !end; ) {
            while (have < PIECE && cancel.getInt(0) == 0) {
                final int n = audio.read(buf, have, Math.min(RATE, PIECE - have));
                if (n <= 0) {
                    end = true;
                    break;
                }
                have += n;
            }
            if (cancel.getInt(0) != 0) return -1;
            final int cut = end ? have : quietest(buf, PIECE_MIN, have);
            if (isHeard(buf, cut)) {
                final float[] pcm = Arrays.copyOf(buf, cut);
                final byte[] words = executor.submit(() -> piece(pcm, cancel)).get();
                if (words == null) return -1;
                append(new String(words, StandardCharsets.UTF_8), before / (RATE / 1000), text, timings);
                if (!end) onPiece.run();
            }
            before += cut;
            System.arraycopy(buf, cut, buf, 0, have - cut);
            have -= cut;
        }
        return before;
    }

    /** On the executor. */
    private static byte[] piece(float[] pcm, ByteBuffer cancel) {
        if (cancel.getInt(0) != 0) return null;
        if (unload != null) {
            unload.cancel(false);
            unload = null;
        }
        if (model == 0) {
            final long t0 = SystemClock.elapsedRealtime();
            model = ParakeetNative.load(file().getAbsolutePath());
            FileLog.d("Parakeet: " + (model != 0 ? "loaded" : "not loaded") + " in " + (SystemClock.elapsedRealtime() - t0) + " ms");
        }
        if (model == 0) return null;
        try {
            return ParakeetNative.transcribe(model, pcm, pcm.length, cancel);
        } finally {
            unload = executor.schedule(ParakeetAsr::free, UNLOAD_AFTER_MS, TimeUnit.MILLISECONDS);
        }
    }

    private static void free() {
        unload = null;
        if (model == 0) return;
        ParakeetNative.free(model);
        model = 0;
    }

    /** {@link ParakeetNative#transcribe}'s lines after {@code text}, with 4 ints a word: char start, char end, start ms, end ms. */
    private static void append(String lines, long offset, StringBuilder text, ArrayList<Integer> timings) {
        for (String line : lines.split("\n")) {
            final String[] c = line.split("\t", 3);
            if (c.length < 3 || c[2].isEmpty()) continue;
            if (text.length() > 0) text.append(' ');
            timings.add(text.length());
            timings.add(text.length() + c[2].length());
            timings.add((int) (offset + Long.parseLong(c[0])));
            timings.add((int) (offset + Long.parseLong(c[1])));
            text.append(c[2]);
        }
    }

    /** The middle of the quietest 0.3 s of {@code samples} in [from, to). */
    private static int quietest(float[] samples, int from, int to) {
        final int window = RATE * 3 / 10, step = RATE / 20;
        int best = to;
        double least = Double.MAX_VALUE;
        for (int i = from; i + window <= to; i += step) {
            double sum = 0;
            for (int j = i; j < i + window; j++) sum += samples[j] * samples[j];
            if (sum <= least) {
                least = sum;
                best = i + window / 2;
            }
        }
        return best;
    }

    /** Not silence. */
    private static boolean isHeard(float[] samples, int count) {
        final int window = RATE / 10;
        for (int i = 0; i + window <= count; i += window) {
            double sum = 0;
            for (int j = i; j < i + window; j++) sum += samples[j] * samples[j];
            if (Math.sqrt(sum / window) > .003) return true;
        }
        return false;
    }
}
