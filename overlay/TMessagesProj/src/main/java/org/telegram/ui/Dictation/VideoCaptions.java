// [TGV] Captions of round video messages and videos: made once, when their button is pressed (the whole audio goes
// through tinyasr, or Parakeet when it's picked in the settings, on this device), kept in the app's files by the video's document, and shown over the video as it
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
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.WeakHashMap;

public final class VideoCaptions {

    private static final String PREF_ROUND = "tgv_round_captions";
    private static final int MAX_CHARS = 48; // of one caption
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
        Object job; // the making going on; null: none
        Runnable cancel;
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

    private VideoCaptions() {}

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
        if (m == null || m.messageOwner == null) return false;
        if (!ParakeetAsr.isEnabled() && !DictationAsr.isLocalTranscriptionAvailable(m.currentAccount)) return false;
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
        return (ParakeetAsr.isUkrainian() ? "Створюю субтитри…" : "Making captions…") + (percent > 0 ? " " + percent + "%" : "");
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
        final Runnable cancel = t.cancel;
        t.job = null;
        t.cancel = null;
        t.state = NONE;
        t.percent = 0;
        t.segments = new ArrayList<>();
        if (cancel != null) cancel.run();
        changed(t);
    }

    private static void start(Track t, StoryCaptions.Source source) {
        t.state = MAKING;
        t.percent = 0;
        t.visible = true;
        t.segments = new ArrayList<>();
        final Object job = t.job = new Object();
        changed(t);

        final MessageObject m = t.message;
        if (source == null) source = localOrStreamed(m);
        if (source != null) {
            make(t, m, source, job);
            return;
        }
        // neither here nor to be streamed: downloaded first
        final String name = FileLoader.getAttachFileName(m.getDocument());
        final NotificationCenter nc = NotificationCenter.getInstance(m.currentAccount);
        final NotificationCenter.NotificationCenterDelegate observer = new NotificationCenter.NotificationCenterDelegate() {
            @Override
            public void didReceivedNotification(int id, int account, Object... args) {
                if (!name.equals(args[0])) return;
                nc.removeObserver(this, NotificationCenter.fileLoaded);
                nc.removeObserver(this, NotificationCenter.fileLoadFailed);
                if (t.job != job) return; // stopped meanwhile
                if (id == NotificationCenter.fileLoaded && args.length > 1 && args[1] instanceof File) {
                    make(t, m, StoryCaptions.fromFile((File) args[1]), job);
                } else {
                    failed(t, null);
                }
            }
        };
        nc.addObserver(observer, NotificationCenter.fileLoaded);
        nc.addObserver(observer, NotificationCenter.fileLoadFailed);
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
            FileLog.e("Captions: can't find the video", e);
        }
        return null;
    }

    // ---------------------------------------------------------------- making

    private static void make(Track t, MessageObject m, StoryCaptions.Source source, Object job) {
        final long duration = Math.max(1, (long) (m.getDuration() * 1000));
        final long t0 = android.os.SystemClock.elapsedRealtime();
        final boolean uk = ParakeetAsr.isUkrainian();
        final java.util.concurrent.Callable<DictationAsr.AudioSource> audio = () -> StoryCaptions.openAudio(source);
        final DictationAsr.FileListener listener = new DictationAsr.FileListener() {
            @Override
            public void onText(String text, int[] words, boolean done) {
                if (t.job != job) return;
                if (text == null) {
                    failed(t, null);
                    return;
                }
                t.segments = cut(text, words);
                if (!done) {
                    t.percent = words.length < 4 ? 0 : (int) Math.min(99, words[words.length - 1] * 100L / duration);
                    for (View cell : new ArrayList<>(t.cells.keySet())) cell.invalidate();
                    for (Runnable r : new ArrayList<>(listeners)) r.run();
                    return;
                }
                FileLog.d("Captions: " + t.segments.size() + " of " + duration + " ms of video in " + (android.os.SystemClock.elapsedRealtime() - t0) + " ms");
                if (t.segments.isEmpty()) {
                    failed(t, uk ? "У відео не чути мовлення" : "No speech heard in the video");
                    return;
                }
                t.job = null;
                t.cancel = null;
                t.percent = 100;
                t.state = READY;
                save(t);
                changed(t);
            }

            @Override
            public void onModelMissing(String language) {
                if (t.job == job) failed(t, uk ? "Завантажте мову відео в налаштуваннях розшифровки" : "Download the video's language in the speech settings");
            }

            @Override
            public void onUnknownLanguage() {
                if (t.job == job) failed(t, uk ? "Для мови цього відео немає моделі" : "There's no model for the video's language");
            }
        };
        t.cancel = ParakeetAsr.isEnabled() ? ParakeetAsr.transcribe(audio, listener)
            : DictationAsr.transcribeAudio(audio, "a video", false, DictationAsr.route(DictationLanguages.collectForFile(m.getDialogId())),
                DictationAsr.contextFor(m.currentAccount, m.getDialogId(), m), listener);
    }

    private static void failed(Track t, String why) {
        stop(t);
        final String text = why != null ? why : ParakeetAsr.isUkrainian() ? "Не вдалося створити субтитри" : "Couldn't make captions";
        final BaseFragment fragment = LaunchActivity.getSafeLastFragment();
        if (fragment != null) BulletinFactory.of(fragment).createSimpleBulletin(R.raw.error, text).show();
    }

    /** The words -> captions, cut at sentences and pauses; each shown long enough to be read, and until the next one if that comes soon. */
    private static ArrayList<StoryCaptions.Segment> cut(String text, int[] words) {
        final ArrayList<StoryCaptions.Segment> out = new ArrayList<>();
        StoryCaptions.build(out, text, words, 0, CharSequence::length, MAX_CHARS, true);
        for (int i = 0; i < out.size(); i++) {
            final StoryCaptions.Segment s = out.get(i);
            final long next = i + 1 < out.size() ? out.get(i + 1).start : Long.MAX_VALUE;
            s.end = Math.max(s.end, s.start + MIN_SHOWN_MS);
            if (next - s.end < JOIN_GAP_MS) s.end = next;
        }
        return out;
    }

    private static StoryCaptions.Segment segment(long start, long end, String text, int[] words) {
        final StoryCaptions.Segment s = new StoryCaptions.Segment();
        s.start = start;
        s.end = end;
        s.text = text;
        s.words = words;
        return s;
    }

    // ---------------------------------------------------------------- kept captions

    private static File file(long id) {
        return new File(new File(ApplicationLoader.getFilesDirFixed(), "video_captions"), id + ".json");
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
                        final JSONArray w = a.getJSONArray(3);
                        final int[] words = new int[w.length()];
                        for (int k = 0; k < words.length; k++) words[k] = w.getInt(k);
                        list.add(segment(a.getLong(0), a.getLong(1), a.getString(2), words));
                    }
                } catch (Throwable e) {
                    FileLog.e("Captions: unreadable, dropped", e);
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
                for (StoryCaptions.Segment c : list) {
                    final JSONArray w = new JSONArray();
                    if (c.words != null) for (int x : c.words) w.put(x);
                    s.put(new JSONArray().put(c.start).put(c.end).put(c.text.toString()).put(w));
                }
                final byte[] bytes = new JSONObject().put("visible", visible).put("segments", s).toString().getBytes(StandardCharsets.UTF_8);
                final File f = file(t.id), part = new File(f.getPath() + ".part");
                f.getParentFile().mkdirs();
                try (FileOutputStream out = new FileOutputStream(part)) {
                    out.write(bytes);
                }
                if (!part.renameTo(f)) part.delete();
            } catch (Throwable e) {
                FileLog.e("Captions: not kept", e);
            }
        });
    }

    /** "Delete all local transcriptions" in the settings. */
    public static void deleteAll() {
        for (Track t : new ArrayList<>(tracks.values())) {
            if (t.state == READY) stop(t);
        }
        Utilities.globalQueue.postRunnable(() -> {
            final File[] files = file(0).getParentFile().listFiles();
            if (files != null) for (File f : files) f.delete();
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

// cache test
