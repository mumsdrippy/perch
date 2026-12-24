package app.perch.core;

import java.util.Arrays;
import java.util.List;

/**
 * Watches one area of the picture for people, and notes when their clothes look khaki.
 *
 * A picture is only searched when something in the area moved. People are found by PersonNet; what does not move, such
 * as a post or a bag that the network takes for a person, is ignored. Colour is judged on the upper body, which tells
 * a uniform shirt from the khaki trousers many people wear. It is a guess from colour, not a way to know who it is.
 */
public final class Watch {
    /** One picture from the camera: brightness, and colour at half size. */
    public static final class Picture {
        public int w, h;
        public byte[] y, u, v;
    }

    private static final int N = PersonNet.SIZE, CELL = 8, G = N / CELL;
    private static final float LEAST = 0.55f;
    static final long VISIT_GAP = 15000, VISIT_MAX = 180000;

    private final PersonNet net;
    private final Settings set;
    private final Events events;
    private final Device device;

    private final float[] bgr = new float[3 * N * N], cells = new float[3 * G * G], still = new float[3 * G * G];
    private final boolean[] moved = new boolean[G * G];
    private boolean known;
    private String view = "";
    private int search;
    private float gain = 1;

    // Where the searched square sits in the upright picture, in fractions of it.
    private float sx, sy, sw, sh;
    private Picture pic;
    private int turn;

    // The visit going on now
    private long began, lastSeen, firstHint;
    private int seen, khakiSeen, coloured;
    private float bestShot;
    private Events.Event event;

    volatile long took;

    public Watch(PersonNet net, Settings set, Events events, Device device) {
        this.net = net;
        this.set = set;
        this.events = events;
        this.device = device;
    }

    /** Looks at one picture. turn is the clockwise turn that puts it upright. Call from one thread. */
    public void look(Picture p, int turn, long now) {
        pic = p;
        this.turn = turn;
        float[] z = upright(set.zone(), turn);
        place(z);
        String v = turn + " " + p.w + " " + Arrays.toString(z);
        if (!v.equals(view)) {
            view = v;
            known = false;
        }
        sample();
        if (motion()) search = 3;
        if (search > 0) {
            search--;
            long t = System.nanoTime();
            people(net.find(bgr, LEAST), z, now);
            took = (System.nanoTime() - t) / 1000000;
        }
        if (began != 0 && now - lastSeen > VISIT_GAP) close();
    }

    private void close() {
        began = 0;
        event = null;
        seen = khakiSeen = coloured = 0;
        bestShot = 0;
    }

    /** The area is stored as filmed, so it stays on the same spot when the picture is turned. */
    static float[] upright(float[] z, int turn) {
        float x = z[0], y = z[1], w = z[2], h = z[3];
        if (turn == 90) return new float[] {1 - y - h, x, h, w};
        if (turn == 180) return new float[] {1 - x - w, 1 - y - h, w, h};
        if (turn == 270) return new float[] {y, 1 - x - w, h, w};
        return new float[] {x, y, w, h};
    }

    /** A square around the area with some room, so that a person half outside it is still whole. */
    private void place(float[] z) {
        boolean side = turn % 180 != 0;
        float w = side ? pic.h : pic.w, h = side ? pic.w : pic.h;
        float want = Math.max(Math.max(z[2] * w, z[3] * h) * 1.5f, 200);
        float pw = Math.min(want, w), ph = Math.min(want, h);
        sx = Math.max(0, Math.min(w - pw, (z[0] + z[2] / 2) * w - pw / 2)) / w;
        sy = Math.max(0, Math.min(h - ph, (z[1] + z[3] / 2) * h - ph / 2)) / h;
        sw = pw / w;
        sh = ph / h;
    }

    /** Colour at a point of the upright picture, as 0xRRGGBB. */
    private int at(float u, float t) {
        float x, y;
        if (turn == 90) { x = t; y = 1 - u; }
        else if (turn == 180) { x = 1 - u; y = 1 - t; }
        else if (turn == 270) { x = 1 - t; y = u; }
        else { x = u; y = t; }
        int px = Math.max(0, Math.min(pic.w - 1, (int) (x * pic.w))), py = Math.max(0, Math.min(pic.h - 1, (int) (y * pic.h)));
        int c = (py / 2) * (pic.w / 2) + Math.min(px / 2, pic.w / 2 - 1);
        float l = pic.y[py * pic.w + px] & 255, cb = (pic.u[c] & 255) - 128, cr = (pic.v[c] & 255) - 128;
        return clamp(l + 1.402f * cr) << 16 | clamp(l - 0.344f * cb - 0.714f * cr) << 8 | clamp(l + 1.772f * cb);
    }

    private static int clamp(float v) { return v < 0 ? 0 : v > 255 ? 255 : (int) (v + .5f); }

    private void sample() {
        boolean side = turn % 180 != 0;
        float w = side ? pic.h : pic.w;
        int fine = Math.max(1, Math.min(3, Math.round(sw * w / N)));       // average when shrinking
        Arrays.fill(cells, 0);
        for (int y = 0; y < N; y++)
            for (int x = 0; x < N; x++) {
                int r = 0, g = 0, b = 0;
                for (int j = 0; j < fine; j++)
                    for (int i = 0; i < fine; i++) {
                        int c = at(sx + sw * (x + (i + .5f) / fine) / N, sy + sh * (y + (j + .5f) / fine) / N);
                        r += c >> 16;
                        g += c >> 8 & 255;
                        b += c & 255;
                    }
                float k = 1f / (fine * fine * 255);
                int o = y * N + x, q = (y / CELL) * G + x / CELL;
                cells[q] += bgr[o] = b * k;
                cells[G * G + q] += bgr[N * N + o] = g * k;
                cells[2 * G * G + q] += bgr[2 * N * N + o] = r * k;
            }
        for (int i = 0; i < cells.length; i++) cells[i] /= CELL * CELL;
        brighten();
    }

    /** Lifts dark pictures in fixed steps, because people are hard to find in them. */
    private void brighten() {
        float[] g = Arrays.copyOfRange(cells, G * G, 2 * G * G);
        Arrays.sort(g);
        float bright = Math.max(0.01f, g[g.length * 9 / 10]), want = 0.7f / bright;
        while (gain < 5.6f && want > gain * 1.6f) step(1.4142f);
        while (gain > 1.01f && want < gain * 0.8f) step(1 / 1.4142f);
        if (gain < 1.01f) return;
        for (int i = 0; i < bgr.length; i++) bgr[i] = Math.min(1, bgr[i] * gain);
        for (int i = 0; i < cells.length; i++) cells[i] = Math.min(1, cells[i] * gain);
    }

    private void step(float by) {
        gain = Math.max(1, gain * by);
        for (int i = 0; i < still.length; i++) still[i] = Math.min(1, still[i] * by);
    }

    /** Compares with how the area usually looks, leaving out changes of light that affect all of it. */
    private boolean motion() {
        int n = G * G;
        if (!known) {
            System.arraycopy(cells, 0, still, 0, cells.length);
            Arrays.fill(moved, false);
            known = true;
            return false;
        }
        float[] light = new float[n];
        for (int i = 0; i < n; i++) light[i] = cells[n + i] - still[n + i];
        Arrays.sort(light);
        float shift = light[n / 2];
        int count = 0;
        for (int i = 0; i < n; i++) {
            float d = 0;
            for (int c = 0; c < 3; c++) d = Math.max(d, Math.abs(cells[c * n + i] - still[c * n + i] - shift));
            moved[i] = d > 0.055f;
            if (moved[i]) count++;
        }
        if (count > n * 6 / 10) {                // the camera was moved, or a light went on
            known = false;
            return true;
        }
        for (int i = 0; i < 3 * n; i++) still[i] += (cells[i] - still[i]) * (moved[i % n] ? 0.012f : 0.06f);
        return count >= 5;
    }

    private void people(List<PersonNet.Box> all, float[] z, long now) {
        PersonNet.Box best = null;
        int khaki = -1;
        for (PersonNet.Box b : all) {
            float cx = sx + sw * (b.left + b.right) / 2, mid = sy + sh * (b.top + b.bottom) / 2, foot = sy + sh * (b.bottom - 0.04f * (b.bottom - b.top));
            boolean inside = cx >= z[0] && cx <= z[0] + z[2] && (within(mid, z) || within(foot, z));
            if (!inside || !moving(b) || (b.bottom - b.top) < (b.right - b.left) * 0.9f) continue;
            int k = khaki(b);
            if (best == null || k > khaki) {
                best = b;
                khaki = k;
            }
        }
        if (best == null) return;
        if (began != 0 && now - began > VISIT_MAX) close();
        if (began == 0) {
            began = now;
            seen = khakiSeen = coloured = 0;
        }
        if (seen > 0 && now - lastSeen > 4000 && event == null) {     // a lone sighting a while ago does not count
            began = now;
            seen = khakiSeen = coloured = 0;
        }
        lastSeen = now;
        seen++;
        if (khaki >= 0) coloured++;
        if (khaki == 1 && ++khakiSeen == 1) firstHint = now;
        boolean sure = khakiSeen >= 2 && khakiSeen * 5 >= coloured * 2;
        if (event == null && seen >= 2) event = events.begin(began);
        if (event == null) return;
        boolean turned = sure && !event.khaki;
        float shot = best.score * (best.bottom - best.top) + (khaki == 1 ? 1 : 0);
        if (shot > bestShot * 1.15f || turned) {
            bestShot = shot;
            byte[] j = photo(best);
            if (j != null) events.photo(event, j);
        }
        if (turned) events.khaki(event, firstHint);
        events.settle(event);
    }

    private static boolean within(float y, float[] z) { return y >= z[1] && y <= z[1] + z[3]; }

    private boolean moving(PersonNet.Box b) {
        int x0 = cell(b.left), x1 = cell(b.right), y0 = cell(b.top), y1 = cell(b.bottom), n = 0, m = 0;
        for (int y = y0; y <= y1; y++)
            for (int x = x0; x <= x1; x++) {
                n++;
                if (moved[y * G + x]) m++;
            }
        return m * 100 >= n * 18;
    }

    private static int cell(float f) { return Math.max(0, Math.min(G - 1, (int) (f * G))); }

    /** 1 if the upper body looks khaki, 0 if not, -1 if it is too dark or too small to tell. */
    private int khaki(PersonNet.Box b) {
        float w = b.right - b.left, h = b.bottom - b.top;
        int x0 = (int) ((b.left + w * .24f) * N), x1 = (int) ((b.right - w * .24f) * N);
        int y0 = (int) ((b.top + h * .2f) * N), y1 = (int) ((b.top + h * .46f) * N);
        int front = 0, frontYes = 0, all = 0, yes = 0;
        float light = 0;
        for (int y = Math.max(0, y0); y < Math.min(N, y1); y++)
            for (int x = Math.max(0, x0); x < Math.min(N, x1); x++) {
                int o = y * N + x, q = (y / CELL) * G + x / CELL, n = G * G;
                float bl = bgr[o], g = bgr[N * N + o], r = bgr[2 * N * N + o];
                boolean k = isKhaki(r, g, bl);
                all++;
                light += Math.max(r, g);
                if (k) yes++;
                float d = Math.max(Math.abs(bl - still[q]), Math.max(Math.abs(g - still[n + q]), Math.abs(r - still[2 * n + q])));
                if (d > 0.07f) {
                    front++;
                    if (k) frontYes++;
                }
            }
        if (all < 60 || light / all < 0.16f || gain > 4.5f) return -1;       // colours are noise at night
        if (front * 10 >= all * 3) return frontYes * 100 >= front * 52 ? 1 : 0;       // leave out what is behind the person
        return yes * 100 >= all * 60 ? 1 : 0;
    }

    /** Dull yellow-brown, from light sand to olive. */
    static boolean isKhaki(float r, float g, float b) {
        float max = Math.max(r, Math.max(g, b)), min = Math.min(r, Math.min(g, b)), d = max - min;
        if (max < 0.2f || max > 0.93f || d < max * 0.15f || d > max * 0.6f || b > min) return false;
        float hue = r >= g ? 60 * (g - b) / d : 60 * (2 - (r - b) / d);
        return hue >= 28 && hue <= 66;
    }

    private byte[] photo(PersonNet.Box b) {
        float cx = sx + sw * (b.left + b.right) / 2, cy = sy + sh * (b.top + b.bottom) / 2;
        boolean side = turn % 180 != 0;
        float w = side ? pic.h : pic.w, h = side ? pic.w : pic.h;
        float half = Math.max((b.bottom - b.top) * sh * h * 0.85f, 60);
        half = Math.min(half, Math.min(w, h) / 2);
        float x0 = Math.max(0, Math.min(w - 2 * half, cx * w - half)), y0 = Math.max(0, Math.min(h - 2 * half, cy * h - half));
        int out = Math.max(240, Math.min(480, Math.round(2 * half)));
        int[] rgb = new int[out * out];
        for (int y = 0; y < out; y++)
            for (int x = 0; x < out; x++)
                rgb[y * out + x] = 0xff000000 | at((x0 + (x + .5f) * 2 * half / out) / w, (y0 + (y + .5f) * 2 * half / out) / h);
        return device.jpeg(rgb, out, out);
    }
}
