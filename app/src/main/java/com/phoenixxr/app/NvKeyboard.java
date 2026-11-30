package com.phoenixxr.app;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;

import java.util.ArrayList;
import java.util.List;

/** A floating keyboard window: English, Thai (Kedmanee) and symbols. Pinch on a key to type. */
public class NvKeyboard implements NvContent {
    public interface Sink { void onText(String s); void onBackspace(); void onEnter(String all); }
    public interface Copier { void copy(String s); }

    public Sink sink;               // where typed text goes; null = only the text line of this window
    public Copier copier;
    public Runnable onClose;
    public Runnable onMic;          // the 🎤 key: talk instead of typing

    private static final int W = 1000, H = 424;
    private static final int CHAR = 0, SHIFT = 1, BACK = 2, SPACE = 3, ENTER = 4, LANG = 5, SYM = 6, COPY = 7, CLOSE = 8, CLEAR = 9, T9K = 10, CAND = 11, MIC = 12;

    private static class Key {
        int type; String value; String label; float weight = 1f; final RectF r = new RectF();
    }

    private final Bitmap bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
    private final Canvas cv = new Canvas(bmp);
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final List<Key> keys = new ArrayList<>();
    private final RectF field = new RectF(14, 8, W - 14 - 2 * 74 - 2 * 8 - 74 - 8, 64);
    private final RectF handle = new RectF(W / 2f - 160, H - 40, W / 2f + 160, H - 2);

    private final StringBuilder text = new StringBuilder();
    private int lang = 3;               // 0 English, 1 Thai, 2 symbols, 3 Chinese nine-key (starts here: that is what the owner types in)
    private boolean shift = false;
    private boolean dirty = true, dragging = false;
    private Key hover = null, pressed = null;
    private long pressT = 0, holdT0 = 0, lastRep = 0, toastUntil = 0;
    private String toast = "";

    // Typing is contact, not pinch-and-release: while a finger stays down it types every key it comes to rest on, once.
    // A word is then one touch that slides across the keys, the way Quest's direct-touch keyboard feels, instead of one
    // pinch per letter with a release in between. Each hand has its own finger, so both can type at the same time.
    private static final int HANDS = 2;
    private static final long SETTLE_MS = 85;      // sliding onto a key needs it under the finger this long: a hand thrown across the board types nothing
    private static final long SAME_KEY_MS = 90;    // the same key again needs a fresh contact, so one shaky finger is not three letters
    private final String[] handOn = new String[HANDS], handFired = new String[HANDS];
    private final long[] handOnT = new long[HANDS], handFiredT = new long[HANDS];
    private final boolean[] handDown = new boolean[HANDS];
    private float ripX = 0f, ripY = 0f; private long ripT = 0;
    private final StringBuilder echo = new StringBuilder();     // what was just typed: the text line shows it even while a window takes the words

    // ---- Chinese nine-key: 2..9 are letters, the digit string picks the candidates ----
    private final StringBuilder py = new StringBuilder();
    private final List<String> cands = new ArrayList<>();
    private volatile java.util.HashMap<String, String> t9;
    private volatile boolean t9loading;
    private final android.content.Context app;

    public NvKeyboard() { this(null); }

    public NvKeyboard(android.content.Context c) { app = c; layout(); loadT9(); }   // the word table takes a second: start it before the first key

    public String text() { return text.toString(); }

    /** put spoken words in, whether a window is listening (sink) or just this keyboard's own text line */
    public void type(String s) {
        if (s == null || s.isEmpty()) return;
        if (sink != null) sink.onText(s); else text.append(s);
        dirty = true;
    }

    /** a key from a real keyboard (Bluetooth / USB): goes exactly where the on-screen keys go, and echoes on the text line either way */
    public void keyIn(String s) {
        if (s == null || s.isEmpty()) return;
        appendText(s);
        dirty = true;
    }

    // ---- real keyboard, Chinese: the letters a Bluetooth keyboard sends are pinyin, so they go through the same T9 table
    // the on-screen nine-key uses. A partly typed word often matches nothing (644 for "nih"), so the letters keep piling up
    // until a word matches or the word is ended — dropping them on the first miss breaks every word longer than two letters.
    private final StringBuilder pyRaw = new StringBuilder();    // the letters themselves, sent as they are when no word matches
    private boolean kbdCn = true;                               // a real keyboard types pinyin until told otherwise: that is what the owner asked for

    public boolean kbdCn() { return kbdCn; }

    public void setKbdCn(boolean on) {
        if (kbdCn == on) return;
        kbdCn = on;
        lang = on ? 3 : 0;                        // the board on screen follows the real keyboard: one switch, not two
        shift = false;
        py.setLength(0); pyRaw.setLength(0); refreshCand(); dirty = true;
    }

    public void toggleKbdCn() { setKbdCn(!kbdCn); }

    private static char t9Digit(char c) {
        if (c < 'a' || c > 'z') return 0;
        if (c <= 'c') return '2';
        if (c <= 'f') return '3';
        if (c <= 'i') return '4';
        if (c <= 'l') return '5';
        if (c <= 'o') return '6';
        if (c <= 's') return '7';
        if (c <= 'v') return '8';
        return '9';
    }

    /** a letter from a real keyboard in Chinese mode: it builds pinyin until a word turns up or the word is ended */
    public boolean letterKey(char c) {
        if (!kbdCn) return false;
        char d = t9Digit(Character.toLowerCase(c));
        if (d == 0) return false;
        pyRaw.append(Character.toLowerCase(c));
        py.append(d);
        refreshCand();
        return true;
    }

    /** 1..8 on a real keyboard pick a candidate; false means the keyboard should use the digit as itself */
    public boolean digitKey(char c) {
        if (!kbdCn || c < '1' || c > '8') return false;
        int i = c - '1';
        if (i >= cands.size()) return false;
        appendText(cands.get(i));
        py.setLength(0); pyRaw.setLength(0); refreshCand();
        return true;
    }

    /** space / enter / a symbol ends the pinyin: the first word goes out, or the letters if there is no word */
    public boolean flushPy() {
        if (!cands.isEmpty()) { appendText(cands.get(0)); py.setLength(0); pyRaw.setLength(0); refreshCand(); return true; }
        if (pyRaw.length() > 0) { appendText(pyRaw.toString()); py.setLength(0); pyRaw.setLength(0); refreshCand(); return true; }
        return false;
    }

    /** backspace while pinyin is being built takes a letter off the pinyin, not off the text line */
    public boolean backPy() {
        if (py.length() == 0) return false;
        py.setLength(py.length() - 1);
        if (pyRaw.length() > 0) pyRaw.setLength(pyRaw.length() - 1);
        refreshCand();
        return true;
    }

    /** what the pinyin line is offering right now: pinyin digits -> the words they match (for the log) */
    public String candText() { return py + " -> " + cands; }

    public void back() {
        if (sink != null) sink.onBackspace();
        else if (text.length() > 0) text.setLength(text.offsetByCodePoints(text.length(), -1));
        dirty = true;
    }

    public void clear() { text.setLength(0); pyRaw.setLength(0); if (py.length() > 0) { py.setLength(0); refreshCand(); } dirty = true; }

    // ---------- layout ----------
    private static final String[][] EN = {
            {"1234567890", "!@#$%^&*()"}, {"qwertyuiop", "QWERTYUIOP"}, {"asdfghjkl", "ASDFGHJKL"}, {"zxcvbnm", "ZXCVBNM"}};
    private static final String[][] TH = {
            {"ๅ/-ภถุึคตจขช", "+๑๒๓๔ู฿๕๖๗๘๙"}, {"ๆไำพะัีรนยบลฃ", "๐\"ฎฑธํ๊ณฯญฐ,ฅ"}, {"ฟหกดเ้่าสวง", "ฤฆฏโฌ็๋ษศซ."}, {"ผปแอิืทมใฝ", "()ฉฮฺ์?ฒฬฦ"}};
    private static final String[][] SY = {
            {"1234567890", "1234567890"}, {"@#$%&-+()/", "@#$%&-+()/"}, {"*\"':;!?~,.", "*\"':;!?~,."}, {"_=[]{}<>", "_=[]{}<>"}};

    private Key mk(int type, String value, String label, float w) {
        Key k = new Key(); k.type = type; k.value = value; k.label = label; k.weight = w; return k;
    }

    private void layout() {
        keys.clear();
        if (lang == 3 || py.length() > 0) { layoutCn(); return; }   // pinyin from a real keyboard brings its candidate row up too
        String[][] set = lang == 0 ? EN : lang == 1 ? TH : SY;
        int si = shift ? 1 : 0;
        float top = 78, rowH = 56, gap = 6;
        for (int r = 0; r < 4; r++) {
            String s = set[r][si];
            List<Key> row = new ArrayList<>();
            if (r == 3) row.add(mk(SHIFT, "", "⇧", 1.5f));
            for (int i = 0; i < s.length(); i++) {
                String ch = s.substring(i, i + 1);
                boolean comb = Character.getType(ch.charAt(0)) == Character.NON_SPACING_MARK;
                row.add(mk(CHAR, ch, comb ? "◌" + ch : ch, 1f));
            }
            if (r == 3) row.add(mk(BACK, "", "⌫", 1.5f));
            place(row, top + r * (rowH + gap), rowH);
        }
        List<Key> bot = new ArrayList<>();
        bot.add(mk(SYM, "", lang == 2 ? "ABC" : "123", 1.5f));
        bot.add(mk(LANG, "", lang == 1 ? "泰语" : "EN", 1.5f));
        bot.add(mk(SPACE, " ", "", 5f));
        bot.add(mk(CHAR, ".", ".", 1f));
        bot.add(mk(ENTER, "", "⏎", 1.7f));
        place(bot, top + 4 * (rowH + gap), rowH);
        // top row: copy / clear / close next to the text line
        float x = W - 14 - 74;
        Key c = mk(CLOSE, "", "✕", 1f); c.r.set(x, 8, x + 74, 64); keys.add(c);
        x -= 82; Key cl = mk(CLEAR, "", "🗑", 1f); cl.r.set(x, 8, x + 74, 64); keys.add(cl);
        x -= 82; Key cp = mk(COPY, "", "📋", 1f); cp.r.set(x, 8, x + 74, 64); keys.add(cp);
        dirty = true;
    }

    private void place(List<Key> row, float y, float h) {
        float total = 0;
        for (Key k : row) total += k.weight;
        float gap = 6, avail = W - 28 - gap * (row.size() - 1);
        float x = 14;
        for (Key k : row) {
            float w = avail * k.weight / total;
            k.r.set(x, y, x + w, y + h);
            x += w + gap;
            keys.add(k);
        }
    }

    // ---------- typing ----------
    private void press(Key k) {
        long now = System.currentTimeMillis();
        pressed = k; pressT = now; dirty = true;
        switch (k.type) {
            case T9K:
                py.append(k.value);
                refreshCand();
                break;
            case CAND:
                appendText(k.value);
                py.setLength(0);
                pyRaw.setLength(0);
                refreshCand();
                break;
            case CHAR: case SPACE:
                if (py.length() > 0) { commitFirst(); break; }        // nine-key: a letter finish sends the word, not the letter
                appendText(k.value);
                if (shift && k.type == CHAR) { shift = false; layout(); }
                break;
            case SHIFT: shift = !shift; layout(); break;
            case SYM: lang = lang == 2 ? 0 : 2; py.setLength(0); shift = false; layout(); break;
            case LANG: lang = lang == 1 ? 3 : lang == 3 ? 0 : 1; py.setLength(0); pyRaw.setLength(0); kbdCn = lang == 3; shift = false; layout(); break;
            case BACK:
                if (py.length() > 0) { py.setLength(py.length() - 1); if (pyRaw.length() > 0) pyRaw.setLength(pyRaw.length() - 1); refreshCand(); break; }
                if (sink != null) sink.onBackspace();
                else if (text.length() > 0) text.setLength(text.offsetByCodePoints(text.length(), -1));
                break;
            case ENTER:
                if (py.length() > 0) { commitFirst(); break; }
                if (sink != null) sink.onEnter(text.toString()); else text.append('\n');
                break;
            case COPY:
                if (copier != null) { copier.copy(text.toString()); toast = "已复制"; toastUntil = now + 1500; }
                break;
            case CLEAR: text.setLength(0); break;
            case CLOSE: if (onClose != null) onClose.run(); break;
            case MIC: if (onMic != null) onMic.run(); break;
            default: break;
        }
    }

    // ---------- NvContent ----------
    @Override public Bitmap bitmap() { return bmp; }
    @Override public void markDirty() { dirty = true; }
    @Override public void setDragging(boolean d) { if (d != dragging) { dragging = d; dirty = true; } }
    @Override public boolean covers(float x, float y) { return true; }
    @Override public boolean inGrip(float x, float y) { return false; }
    @Override public boolean handleRecent() { return false; }
    @Override public boolean locked() { return true; }          // nailed to the bottom of the view: it is the one thing that is always in the same place

    @Override public boolean takeDirty() {
        long now = System.currentTimeMillis();
        if (pressed != null && now - pressT > 140) { pressed = null; dirty = true; }
        if (toastUntil != 0 && now > toastUntil) { toastUntil = 0; dirty = true; }
        if (!dirty) return false;
        dirty = false;
        draw();
        return true;
    }

    @Override public void update(boolean valid, float x, float y, boolean pinch) { contact(0, valid, x, y, pinch); }

    /** The other hand. Both hands type at once, each on the key under its own finger. */
    public void updateSecond(boolean valid, float x, float y, boolean press) { contact(1, valid, x, y, press); }

    /**
     * One finger's pass over the board. Lifted from the pinch edge (which needed a release per letter) to contact:
     * the key under the finger is the key, it fires once the finger has settled on it, and sliding on to the next key
     * fires that one too. Coming back to the same key needs a fresh contact, so one trembling finger is one letter.
     */
    private void contact(int hand, boolean valid, float x, float y, boolean press) {
        Key h = null;
        if (valid) {
            float hitD = Float.MAX_VALUE;
            for (Key k : keys) { float d = NvHit.near(k.r, x, y) ? NvHit.dist(k.r, x, y) : Float.MAX_VALUE; if (d < hitD) { hitD = d; h = k; } }
        }
        final long now = System.currentTimeMillis();
        // A key is remembered by what it says and where it sits, not by the object: typing rebuilds the whole board
        // (candidates appear, the layout changes), and an object identity would read that as a new key and type the same
        // letter again for as long as the finger rests on it.
        final String sig = h == null ? null : (h.type + ":" + h.value + ":" + Math.round(h.r.centerX()) + ":" + Math.round(h.r.centerY()));
        if (sig == null ? handOn[hand] != null : !sig.equals(handOn[hand])) { handOn[hand] = sig; handOnT[hand] = now; }
        if (hand == 0 && h != hover) { hover = h; dirty = true; }
        if (!press) { handDown[hand] = false; handFired[hand] = null; return; }
        final boolean fresh = !handDown[hand];                                   // the instant the finger comes down
        handDown[hand] = true;
        if (sig == null) return;
        // Closing on a key types it at once — waiting for it to settle is half a beat lost on every letter. Sliding on
        // to another key while the finger stays down does have to settle, so a hand thrown across the board leaves no
        // trail of letters behind it.
        if (!fresh && now - handOnT[hand] < SETTLE_MS) return;
        if (sig.equals(handFired[hand]) && now - handFiredT[hand] < SAME_KEY_MS) return;
        if (sig.equals(handFired[hand])) {                                  // finger parked on one key: only backspace keeps going
            if (h.type == BACK && now - holdT0 > 450 && now - lastRep > 90) { lastRep = now; press(h); }
            return;
        }
        handFired[hand] = sig; handFiredT[hand] = now; holdT0 = now; lastRep = now;
        ripX = h.r.centerX(); ripY = h.r.centerY(); ripT = now;
        press(h);
    }

    // ---------- Chinese nine-key ----------
    private void appendText(String s) {
        if (sink != null) sink.onText(s); else text.append(s);
        echo.append(s);
        while (echo.length() > 40) echo.deleteCharAt(0);
    }

    private void commitFirst() {
        if (cands.isEmpty()) return;
        appendText(cands.get(0));
        py.setLength(0);
        refreshCand();
    }

    private void loadT9() {
        if (t9 != null || app == null || t9loading) return;
        t9loading = true;
        final android.content.Context c = app;
        // 50k words parsed on the UI thread stall it for a second, and the render thread cannot wait that long for a frame
        new Thread(() -> {
            java.util.HashMap<String, String> m = new java.util.HashMap<>(50000);
            try (java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.InputStreamReader(c.getAssets().open("t9cn.txt"), "UTF-8"))) {
                String line;
                while ((line = r.readLine()) != null) {
                    int tab = line.indexOf('\t');
                    if (tab > 0) m.put(line.substring(0, tab), line.substring(tab + 1));
                }
            } catch (Exception e) { }
            t9 = m;
            new android.os.Handler(android.os.Looper.getMainLooper()).post(this::refreshCand);   // the words that arrive late still get shown
        }, "t9load").start();
    }

    private void refreshCand() {
        cands.clear();
        if (py.length() > 0) {
            loadT9();
            String row = t9 == null ? null : t9.get(py.toString());
            if (row != null) {
                int i = 0;
                while (i < row.length() && cands.size() < 8) {
                    int sp = row.indexOf(' ', i);
                    if (sp < 0) { cands.add(row.substring(i)); break; }
                    cands.add(row.substring(i, sp));
                    i = sp + 1;
                }
            }
        }
        layout();
    }

    /** the nine-key page: candidate row on top, 2..9 letters, 0 space, backspace and enter at the bottom */
    private void layoutCn() {
        float cy = 70, chh = 44;
        int n = cands.size();
        float right = W - 14 - 96;
        if (n > 0) {
            float cw = (right - 14 - 6 * (n - 1)) / n;
            float x = 14;
            for (int i = 0; i < n; i++) {
                Key k = mk(CAND, cands.get(i), cands.get(i), 1f);
                k.r.set(x, cy, x + cw, cy + chh);
                keys.add(k);
                x += cw + 6;
            }
        }
        Key lg = mk(LANG, "", "中/EN", 1f);
        lg.r.set(right + 6, cy, W - 14, cy + chh);
        keys.add(lg);

        float top = 122, rowH = 52, gap = 6;
        String[] subs = {"", "abc", "def", "ghi", "jkl", "mno", "pqrs", "tuv", "wxyz"};
        float colW = (W - 28 - gap * 2) / 3;
        for (int i = 0; i < 9; i++) {
            int r = i / 3, c = i % 3;
            float x = 14 + c * (colW + gap), y = top + r * (rowH + gap);
            Key k = i == 0 ? mk(CHAR, "，", "，", 1f) : mk(T9K, String.valueOf(i + 1), subs[i], 1f);
            k.r.set(x, y, x + colW, y + rowH);
            keys.add(k);
        }
        float y = top + 3 * (rowH + gap);
        float w4 = (W - 28 - gap * 3) / 4;
        Key b = mk(BACK, "", "⌫", 1f); b.r.set(14, y, 14 + w4, y + rowH); keys.add(b);
        Key s = mk(SPACE, " ", "0 空格", 1f); s.r.set(14 + w4 + gap, y, 14 + 2 * w4 + gap, y + rowH); keys.add(s);
        Key m = mk(MIC, "", "", 1f); m.r.set(14 + 2 * (w4 + gap), y, 14 + 3 * w4 + 2 * gap, y + rowH); keys.add(m);
        Key e = mk(ENTER, "", "⏎", 1f); e.r.set(14 + 3 * (w4 + gap), y, W - 14, y + rowH); keys.add(e);
        dirty = true;
    }

    // ---------- drawing ----------
    private void round(RectF r, int color, float rad) {
        p.setShader(null); p.setStyle(Paint.Style.FILL); p.setColor(color);
        cv.drawRoundRect(r, rad, rad, p);
    }

    private void stroke(RectF r, int color, float w, float rad) {
        p.setShader(null); p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(w); p.setColor(color);
        cv.drawRoundRect(r, rad, rad, p);
        p.setStyle(Paint.Style.FILL);
    }

    private void text(String s, float cx, float cy, float size, int color, Paint.Align al, float maxW) {
        s = Tr.x(s);
        p.setShader(null); p.setStyle(Paint.Style.FILL); p.setColor(color); p.setTextSize(size); p.setTextAlign(al);
        while (maxW > 0 && p.measureText(s) > maxW && size > 10) { size -= 1; p.setTextSize(size); }
        cv.drawText(s, cx, cy + size * 0.35f, p);
    }

    private void draw() {
        cv.drawColor(0, android.graphics.PorterDuff.Mode.CLEAR);
        RectF pr = new RectF(2, 2, W - 2, H - 2);
        NvGlass.panel(cv, p, pr, 36, 1.6f);
        NvPanel.grips(cv, p, pr, 36, 1.4f);

        // text line
        round(field, 0xFF15171D, 14);
        stroke(field, 0x33FFFFFF, 1.5f, 14);
        // a window takes the words, so the line shows what was just typed into it — otherwise there is no sign that anything happened
        String shown = ((sink != null ? echo : text).toString() + (pyRaw.length() > 0 ? "  " + pyRaw : "")).replace('\n', '↵');
        boolean tip = toastUntil != 0;
        if (tip) text(toast, field.centerX(), field.centerY(), 26, 0xFF7FE3A0, Paint.Align.CENTER, field.width() - 20);
        else if (shown.isEmpty()) text(sink != null ? "输入到选中的窗口里" : "捏合按键来打字", field.left + 16, field.centerY(), 24, 0x77FFFFFF, Paint.Align.LEFT, field.width() - 30);
        else {
            p.setTextSize(28);
            String s = shown;
            while (p.measureText(s + "|") > field.width() - 28 && s.length() > 1) s = s.substring(s.offsetByCodePoints(0, 1));
            text(s + "|", field.left + 16, field.centerY(), 28, 0xFFFFFFFF, Paint.Align.LEFT, 0);
        }

        if (lang == 3 && cands.isEmpty())
            text(kbdCn ? "拼音开着：打完按空格上词，Ctrl+空格 回英文" : "按字母键打拼音，0 是空格，右边切中/英", 14, 92, 22, 0x66FFFFFF, Paint.Align.LEFT, field.width());

        for (Key k : keys) {
            boolean special = k.type != CHAR && k.type != SPACE;
            int c1 = special ? 0xFF4A4E5A : 0xFF3F4452, c2 = special ? 0xFF2B2E38 : 0xFF2B2E38;
            if (k.type == SHIFT && shift) { c1 = 0xFF4D8DFF; c2 = 0xFF2E6BFF; }
            if (k.type == CAND) { c1 = 0xFF3C5A78; c2 = 0xFF2A4058; }
            if (k.type == LANG) { c1 = 0xFF3E6B52; c2 = 0xFF2A4A39; }
            if (k.type == MIC) { c1 = 0xFFB04A5A; c2 = 0xFF7A2E3C; }
            if (k.type == CLOSE) { c1 = 0xFF6A3036; c2 = 0xFF4A2024; }
            if (pressed == k) { c1 = 0xFF6FA8FF; c2 = 0xFF4D8DFF; }
            else if (hover == k) { c1 = 0xFF5F6675; c2 = 0xFF454B59; }
            p.setShader(new LinearGradient(0, k.r.top, 0, k.r.bottom, c1, c2, Shader.TileMode.CLAMP));
            p.setStyle(Paint.Style.FILL);
            cv.drawRoundRect(k.r, 14, 14, p);
            p.setShader(null);
            if (hover == k) stroke(k.r, 0xFF22B8CF, 3f, 14);
            if (k.type == SPACE) text(k.label != null && !k.label.isEmpty() ? k.label : (lang == 1 ? "空格" : "space"), k.r.centerX(), k.r.centerY(), 20, 0x99FFFFFF, Paint.Align.CENTER, k.r.width() - 8);
            else if (k.type == T9K) {
                text(k.label, k.r.centerX(), k.r.centerY() - 4, 26, 0xFFFFFFFF, Paint.Align.CENTER, k.r.width() - 8);
                text(k.value, k.r.centerX(), k.r.bottom - 13, 14, 0xAAFFFFFF, Paint.Align.CENTER, k.r.width() - 8);
            } else if (k.type == MIC) {
                text("🎤", k.r.centerX(), k.r.centerY() - 8, 24, 0xFFFFFFFF, Paint.Align.CENTER, k.r.width() - 8);
                text("说话", k.r.centerX(), k.r.bottom - 12, 15, 0xE6FFFFFF, Paint.Align.CENTER, k.r.width() - 8);
            } else text(k.label, k.r.centerX(), k.r.centerY(), special ? 26 : 30, 0xFFFFFFFF, Paint.Align.CENTER, k.r.width() - 8);
        }
        RectF hb = new RectF(handle.left + 10, handle.centerY() - 15, handle.right - 10, handle.centerY() + 15);
        round(hb, 0x22FFFFFF, 15);
        text("🔒 键盘固定，不会被拖走", hb.centerX(), hb.centerY(), 18, 0x99FFFFFF, Paint.Align.CENTER, hb.width() - 16);
        // a key that was hit throws off a ring, so every letter has an answer you can see
        long ra = System.currentTimeMillis() - ripT;
        if (ripT != 0 && ra >= 0 && ra < 260) {
            float k = ra / 260f;
            int al = (int) (150f * (1f - k) * (1f - k));
            p.setShader(null); p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(3f + 3f * (1f - k));
            p.setColor((al << 24) | 0x66CCFF);
            cv.drawCircle(ripX, ripY, 16f + 54f * k, p);
            p.setStyle(Paint.Style.FILL);
            dirty = true;
        } else if (ripT != 0) ripT = 0;
    }
}
