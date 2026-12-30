// [TGV] tinyasr's English / Russian / Ukrainian model, with what it needs beside it (Silero VAD, tinylid, tinypar), comes
// inside the APK: unpacked once to where Telegram keeps the ones it downloads, so that it's a downloaded language pack
// like any other (updated, deleted in the settings). Other languages are downloaded by Telegram as before.
package org.telegram.ui.Dictation;

import android.content.Context;

import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.zip.GZIPInputStream;

public final class SpeechBundle {

    private static final String PREF = "tgv_speech_bundle";
    private static final int VERSION = 1;
    private static final String MODEL = "en-ru-uk.tzf";

    private static volatile Boolean here;

    private SpeechBundle() {}

    /** The bundled model is unpacked (and not deleted): there's a speech model whatever the server's list says. */
    static boolean isHere(Context context) {
        Boolean h = here;
        if (h == null) here = h = new File(dir(context), MODEL).exists() && new File(dir(context), "silero_vad.onnx").exists();
        return h;
    }

    /** The files were deleted in the settings: they don't come back by themselves. */
    static void deleted() {
        here = false;
    }

    private static File dir(Context context) {
        return new File(context.getFilesDir(), "tinyasr");
    }

    /** On a background thread, at every start: does something only after the first install. */
    public static void install(Context context) {
        if (MessagesController.getGlobalMainSettings().getInt(PREF, 0) >= VERSION) return;
        try {
            dir(context).mkdirs();
            unpack(context, "silero_vad.onnx", new File(dir(context), "silero_vad.onnx"));
            unpack(context, "tinypar.tpar", new File(dir(context), "tinypar.tpar"));
            unpack(context, "tinylid.bin", new File(context.getFilesDir(), "tinylid.bin"));
            unpack(context, MODEL, new File(dir(context), MODEL)); // the last: with it there's a model
        } catch (Throwable e) {
            FileLog.e("Speech bundle: not unpacked, tried again at the next start", e);
            return;
        }
        MessagesController.getGlobalMainSettings().edit().putInt(PREF, VERSION).apply();
        here = true;
        final File[] old = new File(context.getFilesDir(), "whisper_captions").listFiles(); // made by an earlier version, with Whisper
        if (old != null) for (File f : old) f.delete();
        DictationAsr.rebuildModels();
        DictationAsr.notifyChanged();
        FileLog.d("Speech bundle: unpacked");
    }

    private static void unpack(Context context, String name, File to) throws java.io.IOException {
        if (to.exists()) return; // downloaded before: maybe a newer one
        final File part = new File(to.getPath() + ".unpack");
        try (InputStream in = new GZIPInputStream(context.getAssets().open("speech/" + name + ".packed"), 1 << 16); OutputStream out = new FileOutputStream(part)) {
            final byte[] buf = new byte[1 << 16];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
        }
        if (!part.renameTo(to)) throw new java.io.IOException("can't store " + to);
    }
}
