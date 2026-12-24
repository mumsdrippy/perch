package app.perch.core;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Finds people in a picture. Runs the FastestDet network (github.com/dog-qiuqiu/FastestDet, BSD 3-Clause) in plain
 * Java, so nothing leaves the phone and no native library is needed. The file comes from tools/convert_model.py.
 */
public final class PersonNet {
    public static final int SIZE = 352;

    /** A person, as fractions of the picture. */
    public static final class Box {
        public float left, top, right, bottom, score;
        float overlap(Box o) {
            float w = Math.max(0, Math.min(right, o.right) - Math.max(left, o.left));
            float h = Math.max(0, Math.min(bottom, o.bottom) - Math.max(top, o.top)), i = w * h;
            return i / ((right - left) * (bottom - top) + (o.right - o.left) * (o.bottom - o.top) - i + 1e-9f);
        }
    }

    private static final class Map {
        int c, w;                        // channels, and width = height
        float[] d;
        Map size(int c, int w) {
            this.c = c;
            this.w = w;
            if (d == null || d.length < c * w * w) d = new float[c * w * w];
            return this;
        }
    }

    private final short[][] steps;
    private final Map[] maps;
    private final int last;
    private final float[][] weights;

    public PersonNet(InputStream file) throws IOException {
        DataInputStream in = new DataInputStream(file);
        try {
            if (in.readInt() != 0x504e5431) throw new IOException("not a model");
            int n = in.readUnsignedShort();
            maps = new Map[in.readUnsignedShort()];
            for (int i = 0; i < maps.length; i++) maps[i] = new Map();
            last = in.readUnsignedShort();
            steps = new short[n][];
            weights = new float[n][];
            int[] lengths = {0, 9, 2, 2, 2, 0, 3, 3, 2, 2, 2};
            for (int i = 0; i < n; i++) {
                int op = in.readUnsignedByte(), len = lengths[op], first = 0;
                if (op == 5) { first = in.readShort(); len = first + 2; }
                steps[i] = new short[len + 1];
                steps[i][0] = (short) op;
                int k = 1;
                if (op == 5) steps[i][k++] = (short) first;
                for (; k <= len; k++) steps[i][k] = in.readShort();
            }
            for (int i = 0; i < n; i++) {
                short[] s = steps[i];
                if (s[0] != 1) continue;
                int ci = s[3], co = s[4], k = s[5], count = (s[8] == 1 ? co : ci * co) * k * k + co;
                byte[] raw = new byte[count * 2];
                in.readFully(raw);
                weights[i] = new float[count];
                for (int j = 0; j < count; j++) weights[i][j] = half((raw[2 * j] & 255) | (raw[2 * j + 1] & 255) << 8);
            }
        } finally {
            in.close();
        }
    }

    private static float half(int h) {
        int e = h >> 10 & 31, m = h & 1023;
        float v = e == 0 ? m / 16777216f : (float) Math.scalb(1 + m / 1024f, e - 15);
        return (h & 0x8000) != 0 ? -v : v;
    }

    /** The picture is SIZE by SIZE: three planes, blue then green then red, from 0 to 1. Thread-confined. */
    public List<Box> find(float[] bgr, float least) {
        Map in = maps[0].size(3, SIZE);
        System.arraycopy(bgr, 0, in.d, 0, 3 * SIZE * SIZE);
        for (int i = 0; i < steps.length; i++) step(steps[i], weights[i]);
        Map o = maps[last];
        int w = o.w, n = w * w;
        List<Box> all = new ArrayList<Box>();
        for (int i = 0; i < n; i++) {
            float score = (float) (Math.pow(o.d[i], 0.6) * Math.pow(o.d[5 * n + i], 0.4));
            if (!(score > least)) continue;
            float cx = ((float) Math.tanh(o.d[n + i]) + i % w) / w, cy = ((float) Math.tanh(o.d[2 * n + i]) + i / w) / w;
            float bw = sigmoid(o.d[3 * n + i]), bh = sigmoid(o.d[4 * n + i]);
            Box b = new Box();
            b.left = cx - bw / 2;
            b.right = cx + bw / 2;
            b.top = cy - bh / 2;
            b.bottom = cy + bh / 2;
            b.score = score;
            all.add(b);
        }
        Collections.sort(all, new Comparator<Box>() {
            @Override public int compare(Box a, Box b) { return Float.compare(b.score, a.score); }
        });
        List<Box> keep = new ArrayList<Box>();
        next:
        for (Box b : all) {
            for (Box k : keep) if (b.overlap(k) > 0.45f) continue next;
            keep.add(b);
        }
        return keep;
    }

    float[] raw() { return maps[last].d; }

    private static float sigmoid(float x) { return (float) (1 / (1 + Math.exp(-x))); }

    private void step(short[] s, float[] w) {
        switch (s[0]) {
            case 1: conv(s, w); break;
            case 2: pool(maps[s[1]], maps[s[2]], true); break;
            case 3: pool(maps[s[1]], maps[s[2]], false); break;
            case 4: {
                Map a = maps[s[1]], o = maps[s[2]].size(a.c, a.w * 2);
                for (int c = 0; c < a.c; c++)
                    for (int y = 0; y < o.w; y++)
                        for (int x = 0; x < o.w; x++) o.d[(c * o.w + y) * o.w + x] = a.d[(c * a.w + y / 2) * a.w + x / 2];
                break;
            }
            case 5: {
                int n = s[1], c = 0;
                for (int i = 0; i < n; i++) c += maps[s[2 + i]].c;
                Map o = maps[s[2 + n]].size(c, maps[s[2]].w);
                for (int i = 0, at = 0; i < n; i++) {
                    Map a = maps[s[2 + i]];
                    System.arraycopy(a.d, 0, o.d, at, a.c * a.w * a.w);
                    at += a.c * a.w * a.w;
                }
                break;
            }
            case 6: {
                Map a = maps[s[1]], o = maps[s[2]].size(a.c / 2, a.w);
                int n = a.w * a.w;
                for (int c = 0; c < o.c; c++) System.arraycopy(a.d, (2 * c + s[3]) * n, o.d, c * n, n);
                break;
            }
            case 7: {
                Map a = maps[s[1]], b = maps[s[2]], o = maps[s[3]].size(a.c, a.w);
                for (int i = 0, n = a.c * a.w * a.w; i < n; i++) o.d[i] = a.d[i] + b.d[i];
                break;
            }
            case 8: {
                Map a = maps[s[1]], o = maps[s[2]].size(a.c, a.w);
                for (int i = 0, n = a.c * a.w * a.w; i < n; i++) o.d[i] = sigmoid(a.d[i]);
                break;
            }
            case 9: {
                Map a = maps[s[1]], o = maps[s[2]].size(a.c, a.w);
                int n = a.w * a.w;
                for (int i = 0; i < n; i++) {
                    float top = Float.NEGATIVE_INFINITY, sum = 0;
                    for (int c = 0; c < a.c; c++) top = Math.max(top, a.d[c * n + i]);
                    for (int c = 0; c < a.c; c++) sum += o.d[c * n + i] = (float) Math.exp(a.d[c * n + i] - top);
                    for (int c = 0; c < a.c; c++) o.d[c * n + i] /= sum;
                }
                break;
            }
            default: {
                Map a = maps[s[1]], o = maps[s[2]].size(a.c, a.w);
                for (int i = 0, n = a.c * a.w * a.w; i < n; i++) o.d[i] = Math.max(0, a.d[i]);
            }
        }
    }

    /** 3 by 3, every second pixel, with a border of one that counts as nothing. */
    private static void pool(Map a, Map o, boolean max) {
        o.size(a.c, (a.w + 1) / 2);
        for (int c = 0; c < a.c; c++)
            for (int y = 0; y < o.w; y++)
                for (int x = 0; x < o.w; x++) {
                    float v = max ? Float.NEGATIVE_INFINITY : 0;
                    for (int j = Math.max(0, 2 * y - 1); j <= Math.min(a.w - 1, 2 * y + 1); j++)
                        for (int i = Math.max(0, 2 * x - 1); i <= Math.min(a.w - 1, 2 * x + 1); i++) {
                            float p = a.d[(c * a.w + j) * a.w + i];
                            v = max ? Math.max(v, p) : v + p;
                        }
                    o.d[(c * o.w + y) * o.w + x] = max ? v : v / 9;
                }
    }

    private void conv(short[] s, float[] w) {
        Map a = maps[s[1]];
        int ci = s[3], co = s[4], k = s[5], stride = s[6], pad = s[7], aw = a.w, ow = (aw + 2 * pad - k) / stride + 1;
        boolean depth = s[8] == 1, relu = s[9] == 1;
        Map o = maps[s[2]].size(co, ow);
        int n = ow * ow, bias = w.length - co;
        float[] in = a.d, out = o.d;
        for (int c = 0; c < co; c++) {
            int at = c * n;
            java.util.Arrays.fill(out, at, at + n, w[bias + c]);
            if (k == 1) {
                for (int i = 0; i < ci; i++) add(out, at, in, i * n, w[c * ci + i], n);
            } else {
                for (int i = depth ? c : 0, end = depth ? c + 1 : ci, p = depth ? c * k * k : c * ci * k * k; i < end; i++) {
                    for (int ky = 0; ky < k; ky++)
                        for (int kx = 0; kx < k; kx++, p++) {
                            float v = w[p];
                            int x0 = Math.max(0, (pad - kx + stride - 1) / stride), x1 = Math.min(ow, (aw - 1 + pad - kx) / stride + 1);
                            for (int y = 0; y < ow; y++) {
                                int sy = y * stride - pad + ky;
                                if (sy < 0 || sy >= aw) continue;
                                int from = (i * aw + sy) * aw - pad + kx, to = at + y * ow;
                                if (stride == 1) add(out, to + x0, in, from + x0, v, x1 - x0);
                                else for (int x = x0; x < x1; x++) out[to + x] += in[from + x * stride] * v;
                            }
                        }
                }
            }
            if (relu) for (int i = at; i < at + n; i++) if (out[i] < 0) out[i] = 0;
        }
    }

    private static void add(float[] out, int o, float[] in, int i, float v, int n) {
        for (int e = o + n; o < e; o++, i++) out[o] += in[i] * v;
    }
}
