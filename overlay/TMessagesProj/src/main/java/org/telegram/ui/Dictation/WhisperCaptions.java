// [WHISPER] Captions of round video messages and videos: made once, when their button is pressed (the whole audio goes
// through Whisper small on this device), kept in the app's files by the video's document, and shown over the video as it
// plays: in the chat (ChatMessageCell) and in the player (VideoPlayerCaptions). Pressed again, they hide or show.
// Everything here is on the main thread unless said otherwise.
package org.telegram.ui.Dictation;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.net.Uri;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.MotionEvent;
import android.view.View;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.FileStreamLoadOperation;
import org.telegram.messenger.ImageReceiver;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.LaunchActivity;
import org.telegram.ui.Stories.recorder.StoryCaptions;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.WeakHashMap;

public final class WhisperCaptions {

    private static final String PREF_ROUND = "whisper_round_captions";
    private static final int RATE = 16000;
    // Whisper hears 30 s at a time: a piece just under that is one pass, cut where it's quietest near its end
    private static final int PIECE = 28 * RATE, PIECE_MIN = 22 * RATE;
    private static final int MAX_CHARS = 48;
    private static final long MIN_SHOWN_MS = 900, JOIN_GAP_MS = 400;

    private static final int LOADING = 0; // looking for kept captions
    private static final int NONE = 1;
    private static final int MAKING = 2;
    private static final int READY = 3;

    /** A video's captions. */
    private static final class Track {
        final long id;
        int state = LOADING;
        boolean visible = true;
        boolean pressed; // while LOADING
        StoryCaptions.Source pressedSource;
        int percent;
        ArrayList<StoryCaptions.Segment> segments = new ArrayList<>();
        ByteBuffer cancel;
        MessageObject message;
        final WeakHashMap<View, Boolean> cells = new WeakHashMap<>(); // where it's drawn

        StoryCaptions.Segment laidOut;
        int laidOutWidth;
        StaticLayout layout;

        Track(long id) {
            this.id = id;
        }
    }

    private static final HashMap<Long, Track> tracks = new HashMap<>();
    private static final ArrayList<Runnable> listeners = new ArrayList<>();
    private static Boolean roundCaptions;

    private WhisperCaptions() {}

    // ---------------------------------------------------------------- what is asked about a message

    /** The button of a round video makes captions over it, rather than its text under it. */
    public static boolean isRoundCaptions() {
        if (roundCaptions == null) roundCaptions = MessagesController.getGlobalMainSettings().getBoolean(PREF_ROUND, true);
        return roundCaptions;
    }

    public static void setRoundCaptions(boolean on) {
        roundCaptions = on;
        MessagesController.getGlobalMainSettings().edit().putBoolean(PREF_ROUND, on).apply();
    }

    /** A video or a round video message on the server that may be watched more than once. */
    public static boolean canMake(MessageObject m) {
        if (m == null || m.messageOwner == null || !WhisperAsr.isEnabled()) return false;
        if (m.preview || m.sendPreview || m.isRepostPreview || !m.isSent()) return false;
        if (!m.isRoundVideo() && (!m.isVideo() || m.isGif() || m.isLivePhoto())) return false;
        final TLRPC.Document document = m.getDocument();
        return document != null && document.id != 0 && m.getDuration() > 0 && !m.needDrawBluredPreview();
    }

    /** The transcribe button of {@code m}, a round video, is these captions' (not while its text is open or being made). */
    public static boolean isForButton(MessageObject m) {
        return m != null && m.isRoundVideo() && isRoundCaptions() && canMake(m) && !m.isVoiceTranscriptionOpen()
            && !org.telegram.ui.Components.TranscribeButton.isTranscribing(m);
    }

    public static boolean isButtonLoading(MessageObject m) {
        return isForButton(m) && isMaking(m);
    }

    public static boolean isButtonOn(MessageObject m) {
        return isForButton(m) && isShown(m);
    }

    public static boolean isMaking(MessageObject m) {
        return canMake(m) && get(m).state == MAKING;
    }

    /** Made and not hidden. */
    public static boolean isShown(MessageObject m) {
        if (!canMake(m)) return false;
        final Track t = get(m);
        return t.state == READY && t.visible;
    }

    /** Being made, or made (hidden ones too): Telegram's own captions of the video aren't needed. */
    public static boolean exists(MessageObject m) {
        if (!canMake(m)) return false;
        final int state = get(m).state;
        return state == MAKING || state == READY;
    }

    public static int percent(MessageObject m) {
        return canMake(m) ? get(m).percent : 0;
    }

    /** What there is of the captions (also while they're being made). */
    public static ArrayList<StoryCaptions.Segment> segments(MessageObject m) {
        return canMake(m) ? get(m).segments : null;
    }

    public static String makingText(int percent) {
        return (WhisperAsr.isUkrainian() ? "Створюю субтитри…" : "Making captions…") + (percent > 0 ? " " + percent + "%" : "");
    }

    /** {@code r}: when any video's captions change. */
    public static void addListener(Runnable r) {
        if (!listeners.contains(r)) listeners.add(r);
    }

    public static void removeListener(Runnable r) {
        listeners.remove(r);
    }

    // ---------------------------------------------------------------- the button

    /**
     * Makes the captions of {@code m}; stops making them; hides or shows those made. {@code source}: where the video is
     * being played from, or null.
     */
    public static void toggle(MessageObject m, StoryCaptions.Source source) {
        if (!canMake(m)) return;
        final Track t = get(m);
        t.message = m;
        switch (t.state) {
            case LOADING:
                t.pressed = true;
                t.pressedSource = source;
                break;
            case MAKING:
                stop(t);
                break;
            case READY:
                t.visible = !t.visible;
                save(t);
                changed(t);
                break;
            default:
                start(t, source);
                break;
        }
    }

    private static Track get(MessageObject m) {
        final long id = m.getDocument().id;
        Track t = tracks.get(id);
        if (t == null) {
            tracks.put(id, t = new Track(id));
            t.message = m;
            load(t);
        }
        return t;
    }

    private static void stop(Track t) {
        if (t.cancel != null) t.cancel.putInt(0, 1);
        t.cancel = null;
        t.state = NONE;
        t.percent = 0;
        t.segments = new ArrayList<>();
        changed(t);
    }

    private static void start(Track t, StoryCaptions.Source source) {
        t.state = MAKING;
        t.percent = 0;
        t.visible = true;
        t.segments = new ArrayList<>();
        final ByteBuffer cancel = t.cancel = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder());
        changed(t);

        final MessageObject m = t.message;
        if (source == null) source = localOrStreamed(m);
        if (source != null) {
            make(t, m, source, cancel);
            return;
        }
        // neither here nor to be streamed: downloaded first
        final String name = FileLoader.getAttachFileName(m.getDocument());
        final NotificationCenter nc = NotificationCenter.getInstance(m.currentAccount);
        nc.addObserver(new NotificationCenter.NotificationCenterDelegate() {
            {
                nc.addObserver(this, NotificationCenter.fileLoadFailed);
            }

            @Override
            public void didReceivedNotification(int id, int account, Object... args) {
                if (!name.equals(args[0])) return;
                nc.removeObserver(this, NotificationCenter.fileLoaded);
                nc.removeObserver(this, NotificationCenter.fileLoadFailed);
                if (t.cancel != cancel) return; // stopped meanwhile
                if (id == NotificationCenter.fileLoaded && args.length > 1 && args[1] instanceof File) {
                    make(t, m, StoryCaptions.fromFile((File) args[1]), cancel);
                } else {
                    failed(t, cancel, false);
                }
            }
        }, NotificationCenter.fileLoaded);
        FileLoader.getInstance(m.currentAccount).loadFile(m.getDocument(), m, FileLoader.PRIORITY_HIGH, 0);
    }

    private static StoryCaptions.Source localOrStreamed(MessageObject m) {
        try {
            if (!TextUtils.isEmpty(m.messageOwner.attachPath)) {
                final File sent = new File(m.messageOwner.attachPath);
                if (sent.exists() && sent.length() > 0) return StoryCaptions.fromFile(sent);
            }
            final File file = FileLoader.getInstance(m.currentAccount).getPathToMessage(m.messageOwner);
            if (file != null && file.exists() && file.length() > 0 && !file.getName().endsWith(".temp") && !file.getName().endsWith(".preload")) {
                return StoryCaptions.fromFile(file);
            }
            if (!m.isRoundVideo() && m.canStreamVideo()) {
                final Uri uri = FileStreamLoadOperation.prepareUri(m.currentAccount, m.getDocument(), m);
                if (uri != null) return StoryCaptions.fromStream(uri);
            }
        } catch (Throwable e) {
            FileLog.e("Whisper: captions: can't find the video", e);
        }
        return null;
    }

    // ---------------------------------------------------------------- making

    private static void make(Track t, MessageObject m, StoryCaptions.Source source, ByteBuffer cancel) {
        final String expected = WhisperAsr.expectedLanguages(m.getDialogId());
        final double seconds = m.getDuration();
        new Thread(() -> {
            final long t0 = android.os.SystemClock.elapsedRealtime();
            final ArrayList<StoryCaptions.Segment> all = new ArrayList<>();
            boolean ok = false;
            try {
                ok = recognize(t, source, seconds, expected, cancel, all);
            } catch (Throwable e) {
                FileLog.e("Whisper: captions failed", e);
            }
            FileLog.d("Whisper: captions of " + (int) seconds + " s: " + (ok ? all.size() + " pieces" : "failed or stopped") + " in " + (android.os.SystemClock.elapsedRealtime() - t0) + " ms");
            final boolean done = ok;
            final ArrayList<StoryCaptions.Segment> result = tidy(all);
            AndroidUtilities.runOnUIThread(() -> {
                if (t.cancel != cancel) return; // stopped, or made anew
                if (!done || result.isEmpty()) {
                    failed(t, cancel, done);
                    return;
                }
                t.cancel = null;
                t.segments = result;
                t.percent = 100;
                t.state = READY;
                save(t);
                changed(t);
            });
        }, "WhisperCaptions").start();
    }

    private static void failed(Track t, ByteBuffer cancel, boolean noSpeech) {
        if (t.cancel != cancel) return;
        stop(t);
        final boolean uk = WhisperAsr.isUkrainian();
        final String text = noSpeech ? (uk ? "У відео не чути мовлення" : "No speech heard in the video")
            : (uk ? "Не вдалося створити субтитри" : "Couldn't make captions");
        final BaseFragment fragment = LaunchActivity.getSafeLastFragment();
        if (fragment != null) BulletinFactory.of(fragment).createSimpleBulletin(R.raw.error, text).show();
    }

    /** On a thread of its own: the audio a piece at a time, each recognized before the next is decoded. False: failed or stopped. */
    private static boolean recognize(Track t, StoryCaptions.Source source, double seconds, String expected, ByteBuffer cancel, ArrayList<StoryCaptions.Segment> all) throws Exception {
        try (DictationAsr.AudioSource audio = StoryCaptions.openAudio(source)) {
            if (audio == null) return true; // no audio track: no speech
            final float[] buf = new float[PIECE];
            int have = 0;
            long before = 0; // samples recognized
            String language = null;
            boolean end = false;
            while (!end) {
                while (have < PIECE && cancel.getInt(0) == 0) {
                    final int n = audio.read(buf, have, Math.min(RATE, PIECE - have));
                    if (n <= 0) {
                        end = true;
                        break;
                    }
                    have += n;
                }
                if (cancel.getInt(0) != 0) return false;
                final int cut = end ? have : quietest(buf, PIECE_MIN, have);
                if (isHeard(buf, cut)) {
                    final byte[] lines = WhisperAsr.captions(Arrays.copyOf(buf, cut), language, expected, MAX_CHARS, cancel);
                    if (lines == null) return false;
                    final String heard = parse(new String(lines, StandardCharsets.UTF_8), before / (RATE / 1000), all);
                    if (heard != null) language = heard; // the video goes on in the language its first words were in
                }
                before += cut;
                System.arraycopy(buf, cut, buf, 0, have - cut);
                have -= cut;
                final int percent = (int) Math.min(99, before * 100 / Math.max(1, (long) (seconds * RATE)));
                final ArrayList<StoryCaptions.Segment> soFar = tidy(all);
                AndroidUtilities.runOnUIThread(() -> {
                    if (t.cancel != cancel) return;
                    t.percent = percent;
                    t.segments = soFar;
                    for (View cell : new ArrayList<>(t.cells.keySet())) cell.invalidate();
                    for (Runnable r : new ArrayList<>(listeners)) r.run();
                });
            }
            return true;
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

    /** Not silence: Whisper makes phrases up when there's nothing to hear. */
    private static boolean isHeard(float[] samples, int count) {
        final int window = RATE / 10;
        for (int i = 0; i + window <= count; i += window) {
            double sum = 0;
            for (int j = i; j < i + window; j++) sum += samples[j] * samples[j];
            if (Math.sqrt(sum / window) > .003) return true;
        }
        return false;
    }

    /** {@link org.telegram.whisper.WhisperNative#captions}' lines into {@code out}, {@code offset} ms on; the language, null: nothing said. */
    private static String parse(String lines, long offset, ArrayList<StoryCaptions.Segment> out) {
        final String[] rows = lines.split("\n");
        boolean any = false;
        for (int i = 1; i < rows.length; i++) {
            final String[] cells = rows[i].split("\t", 3);
            if (cells.length < 3 || TextUtils.isEmpty(cells[2])) continue;
            out.add(segment(offset + Long.parseLong(cells[0]), offset + Long.parseLong(cells[1]), cells[2]));
            any = true;
        }
        return any ? rows[0] : null;
    }

    private static StoryCaptions.Segment segment(long start, long end, String text) {
        final StoryCaptions.Segment s = new StoryCaptions.Segment();
        s.start = start;
        s.end = end;
        s.text = text;
        return s;
    }

    /** Copies, each shown long enough to be read and until the next one if that comes soon, never two at once. */
    private static ArrayList<StoryCaptions.Segment> tidy(ArrayList<StoryCaptions.Segment> all) {
        final ArrayList<StoryCaptions.Segment> list = new ArrayList<>(all);
        final ArrayList<StoryCaptions.Segment> out = new ArrayList<>(list.size());
        for (int i = 0; i < list.size(); i++) {
            final StoryCaptions.Segment s = list.get(i);
            final long next = i + 1 < list.size() ? list.get(i + 1).start : Long.MAX_VALUE;
            long end = Math.max(s.end, s.start + MIN_SHOWN_MS);
            if (next < end || next - end < JOIN_GAP_MS) end = next;
            if (end <= s.start) { // two begin at once: the first words go on in the next
                if (i + 1 < list.size()) list.set(i + 1, segment(s.start, list.get(i + 1).end, s.text + " " + list.get(i + 1).text));
                continue;
            }
            out.add(segment(s.start, end, s.text.toString()));
        }
        return out;
    }

    // ---------------------------------------------------------------- kept captions

    private static File file(long id) {
        return new File(new File(ApplicationLoader.getFilesDirFixed(), "whisper_captions"), id + ".json");
    }

    private static void load(Track t) {
        Utilities.globalQueue.postRunnable(() -> {
            final ArrayList<StoryCaptions.Segment> list = new ArrayList<>();
            boolean visible = true;
            final File f = file(t.id);
            if (f.exists()) {
                try (FileInputStream in = new FileInputStream(f)) {
                    final byte[] bytes = new byte[(int) f.length()];
                    int n = 0;
                    for (int r; n < bytes.length && (r = in.read(bytes, n, bytes.length - n)) > 0; ) n += r;
                    final JSONObject json = new JSONObject(new String(bytes, 0, n, StandardCharsets.UTF_8));
                    visible = json.optBoolean("visible", true);
                    final JSONArray s = json.getJSONArray("segments");
                    for (int i = 0; i < s.length(); i++) {
                        final JSONArray a = s.getJSONArray(i);
                        list.add(segment(a.getLong(0), a.getLong(1), a.getString(2)));
                    }
                } catch (Throwable e) {
                    FileLog.e("Whisper: captions: unreadable, dropped", e);
                    list.clear();
                    f.delete();
                }
            }
            final boolean shown = visible;
            AndroidUtilities.runOnUIThread(() -> {
                if (t.state != LOADING) return;
                final boolean pressed = t.pressed;
                final StoryCaptions.Source source = t.pressedSource;
                t.pressed = false;
                t.pressedSource = null;
                if (!list.isEmpty()) {
                    t.segments = list;
                    t.percent = 100;
                    t.visible = shown || pressed;
                    t.state = READY;
                    changed(t);
                } else {
                    t.state = NONE;
                    if (pressed) start(t, source);
                }
            });
        });
    }

    private static void save(Track t) {
        final ArrayList<StoryCaptions.Segment> list = t.segments;
        final boolean visible = t.visible;
        Utilities.globalQueue.postRunnable(() -> {
            try {
                final JSONArray s = new JSONArray();
                for (StoryCaptions.Segment c : list) s.put(new JSONArray().put(c.start).put(c.end).put(c.text.toString()));
                final byte[] bytes = new JSONObject().put("visible", visible).put("segments", s).toString().getBytes(StandardCharsets.UTF_8);
                final File f = file(t.id), part = new File(f.getPath() + ".part");
                f.getParentFile().mkdirs();
                try (FileOutputStream out = new FileOutputStream(part)) {
                    out.write(bytes);
                }
                if (!part.renameTo(f)) part.delete();
            } catch (Throwable e) {
                FileLog.e("Whisper: captions: not kept", e);
            }
        });
    }

    /** The state changed: the message's button, the cells it's drawn in and the player show it. */
    private static void changed(Track t) {
        for (View cell : new ArrayList<>(t.cells.keySet())) cell.invalidate();
        for (Runnable r : new ArrayList<>(listeners)) r.run();
        final MessageObject m = t.message;
        if (m != null && m.isRoundVideo()) {
            NotificationCenter.getInstance(m.currentAccount).postNotificationName(NotificationCenter.voiceTranscriptionUpdate, m);
        }
    }

    // ---------------------------------------------------------------- in the chat

    private static TextPaint textPaint, buttonPaint;
    private static Paint backPaint;
    private static final RectF rect = new RectF();
    private static java.lang.ref.WeakReference<View> pressedCell;

    private static void createPaints() {
        if (textPaint != null) return;
        textPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        textPaint.setTypeface(AndroidUtilities.bold());
        textPaint.setColor(0xffffffff);
        buttonPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        buttonPaint.setTypeface(AndroidUtilities.bold());
        buttonPaint.setTextAlign(Paint.Align.CENTER);
        backPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    }

    /** Over a round video, from its cell's draw; {@code ms}: its position, −1: not playing. */
    public static void drawRound(View cell, Canvas canvas, MessageObject m, ImageReceiver image, long ms) {
        if (!isRoundCaptions() || !canMake(m)) return;
        final Track t = get(m);
        t.cells.put(cell, true);
        if (t.state != READY || !t.visible || ms < 0) return;
        drawText(canvas, t, image, ms, image.getImageWidth() * .76f, image.getImageY() + image.getImageHeight() * .87f);
        cell.postInvalidateDelayed(50); // the next one in time, whatever else the cell redraws for
    }

    /** Over a video in the chat, from its cell's draw: the CC button, and the captions while it plays ({@code ms}, −1: it doesn't). */
    public static void drawVideo(View cell, Canvas canvas, MessageObject m, ImageReceiver image, long ms) {
        if (!hasButton(m, image)) return;
        createPaints();
        final Track t = get(m);
        t.cells.put(cell, true);
        final boolean on = t.state == READY && t.visible;
        buttonRect(image);
        backPaint.setColor(on ? 0xffffffff : 0x80000000);
        canvas.drawRoundRect(rect, dp(7), dp(7), backPaint);
        buttonPaint.setColor(on ? 0xff000000 : 0xffffffff);
        buttonPaint.setTextSize(dp(12));
        final String label = t.state == MAKING ? (t.percent > 0 ? t.percent + "%" : "…") : "CC";
        canvas.drawText(label, rect.centerX(), rect.centerY() - (buttonPaint.ascent() + buttonPaint.descent()) / 2f, buttonPaint);
        if (on && ms >= 0) {
            drawText(canvas, t, image, ms, image.getImageWidth() - dp(32), rect.top - dp(6));
            cell.postInvalidateDelayed(50);
        }
    }

    private static boolean hasButton(MessageObject m, ImageReceiver image) {
        return m != null && !m.isRoundVideo() && image.getVisible() && image.getImageWidth() >= dp(120) && image.getImageHeight() >= dp(90) && canMake(m);
    }

    private static void buttonRect(ImageReceiver image) {
        final float left = image.getImageX() + dp(8), bottom = image.getImageY() + image.getImageHeight() - dp(8);
        rect.set(left, bottom - dp(24), left + dp(38), bottom);
    }

    /** The CC button's touches; true: it's the button's. */
    public static boolean onTouch(View cell, MotionEvent event, float x, float y, MessageObject m, ImageReceiver image) {
        final boolean pressed = pressedCell != null && pressedCell.get() == cell;
        final int action = event.getActionMasked();
        if (action != MotionEvent.ACTION_DOWN && !pressed) return false;
        if (!hasButton(m, image)) {
            pressedCell = null;
            return false;
        }
        buttonRect(image);
        rect.inset(-dp(8), -dp(8));
        final boolean inside = rect.contains(x, y);
        if (action == MotionEvent.ACTION_DOWN) {
            pressedCell = inside ? new java.lang.ref.WeakReference<>(cell) : null;
            return inside;
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            pressedCell = null;
            if (action == MotionEvent.ACTION_UP && inside) {
                cell.playSoundEffect(android.view.SoundEffectConstants.CLICK);
                toggle(m, null);
            }
        }
        return true;
    }

    static StoryCaptions.Segment at(ArrayList<StoryCaptions.Segment> list, long ms) {
        for (int i = 0; i < list.size(); i++) {
            final StoryCaptions.Segment s = list.get(i);
            if (ms < s.start) return null;
            if (ms < s.end) return s;
        }
        return null;
    }

    private static void drawText(Canvas canvas, Track t, ImageReceiver image, long ms, float maxWidth, float bottom) {
        final StoryCaptions.Segment s = at(t.segments, ms);
        if (s == null || maxWidth < dp(60)) return;
        createPaints();
        final int width = (int) maxWidth;
        textPaint.setTextSize(dp(image.getImageWidth() >= dp(240) ? 14.5f : 12.5f));
        if (t.laidOut != s || t.laidOutWidth != width) {
            t.laidOut = s;
            t.laidOutWidth = width;
            t.layout = StaticLayout.Builder.obtain(s.text, 0, s.text.length(), new TextPaint(textPaint), width)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setIncludePad(false)
                .setMaxLines(4)
                .setEllipsize(TextUtils.TruncateAt.END)
                .setBreakStrategy(Layout.BREAK_STRATEGY_BALANCED)
                .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
                .build();
        }
        float w = 0;
        for (int i = 0; i < t.layout.getLineCount(); i++) w = Math.max(w, t.layout.getLineWidth(i));
        final float cx = image.getImageX() + image.getImageWidth() / 2f, top = bottom - t.layout.getHeight() - dp(8);
        rect.set(cx - w / 2f - dp(8), top, cx + w / 2f + dp(8), bottom);
        backPaint.setColor(0x99000000);
        canvas.drawRoundRect(rect, dp(8), dp(8), backPaint);
        canvas.save();
        canvas.translate(cx - width / 2f, top + dp(4));
        t.layout.draw(canvas);
        canvas.restore();
    }
}
