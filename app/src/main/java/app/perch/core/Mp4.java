package app.perch.core;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.List;

/**
 * Reads and writes the small part of MP4 this app needs: one H.264 video track.
 *
 * Clips are stored as fragmented MP4, one fragment for every fifth of a second or so. That lets a clip be watched
 * while it is still being written with almost no delay, and a power cut costs next to nothing.
 */
public final class Mp4 {
    public static final int TIMESCALE = 90000;

    private Mp4() {}

    /** A few frames on disk. Playback can only begin at a fragment that starts with a key frame. Times are in TIMESCALE ticks from the start of its clip. */
    public static final class Frag {
        public long off;
        public int size;
        public int moof;
        public long time;
        public long dur;
        public boolean key;
    }

    public static final class Index {
        public byte[] init;
        public final ArrayList<Frag> frags = new ArrayList<Frag>();
        /** Position just past the last complete fragment. */
        public long validEnd;
    }

    static final class Buf extends ByteArrayOutputStream {
        Buf u8(int v) { write(v); return this; }
        Buf u16(int v) { write(v >> 8); write(v); return this; }
        Buf u32(long v) { u16((int) (v >> 16)); u16((int) v); return this; }
        Buf u64(long v) { u32(v >>> 32); u32(v); return this; }
        Buf raw(byte[] b) { write(b, 0, b.length); return this; }
        Buf zero(int n) { for (int i = 0; i < n; i++) write(0); return this; }
    }

    private static byte[] box(String type, byte[]... parts) {
        int n = 8;
        for (byte[] p : parts) n += p.length;
        Buf b = new Buf();
        b.u32(n);
        for (int i = 0; i < 4; i++) b.u8(type.charAt(i));
        for (byte[] p : parts) b.raw(p);
        return b.toByteArray();
    }

    // ---- H.264 -----------------------------------------------------------------------------------------------

    /** Splits an Annex B buffer (00 00 01 start codes) into NAL units. */
    public static List<byte[]> nals(byte[] d, int len) {
        List<byte[]> out = new ArrayList<byte[]>();
        int start = -1, i = 0;
        while (i + 2 < len) {
            if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1) {
                if (start >= 0) addNal(out, d, start, i);
                start = i + 3;
                i += 3;
            } else {
                i++;
            }
        }
        if (start >= 0) addNal(out, d, start, len);
        return out;
    }

    private static void addNal(List<byte[]> out, byte[] d, int from, int to) {
        while (to > from && d[to - 1] == 0) to--;
        if (to <= from) return;
        byte[] n = new byte[to - from];
        System.arraycopy(d, from, n, 0, n.length);
        out.add(n);
    }

    /** Annex B access unit to length-prefixed form. Parameter sets are dropped because the header holds them. */
    public static byte[] toAvcc(byte[] d, int len) {
        Buf b = new Buf();
        for (byte[] n : nals(d, len)) {
            int t = n[0] & 31;
            if (t == 7 || t == 8 || t == 9) continue;
            b.u32(n.length).raw(n);
        }
        return b.toByteArray();
    }

    // ---- Writing ---------------------------------------------------------------------------------------------

    private static byte[] ftyp() {
        return box("ftyp", new Buf().raw(ascii("isom")).u32(512).raw(ascii("isomiso6avc1mp41")).toByteArray());
    }

    static byte[] ascii(String s) {
        byte[] b = new byte[s.length()];
        for (int i = 0; i < b.length; i++) b[i] = (byte) s.charAt(i);
        return b;
    }

    private static void matrix(Buf b, int w, int h, int rot) {
        int o = 0x10000;
        int[] m;
        if (rot == 90) m = new int[] {0, o, 0, -o, 0, 0, h << 16, 0};
        else if (rot == 180) m = new int[] {-o, 0, 0, 0, -o, 0, w << 16, h << 16};
        else if (rot == 270) m = new int[] {0, -o, 0, o, 0, 0, 0, w << 16};
        else m = new int[] {o, 0, 0, 0, o, 0, 0, 0};
        for (int v : m) b.u32(v);
        b.u32(0x40000000);
    }

    private static byte[] mvhd(long created, long dur) {
        Buf b = new Buf().u32(0x01000000).u64(created).u64(created).u32(TIMESCALE).u64(dur);
        b.u32(0x10000).u16(0x100).zero(10);
        matrix(b, 0, 0, 0);
        return box("mvhd", b.zero(24).u32(2).toByteArray());
    }

    private static byte[] trak(byte[] sps, byte[] pps, int w, int h, int rot, long created, long dur, byte[][] tables) {
        Buf tk = new Buf().u32(0x01000003).u64(created).u64(created).u32(1).u32(0).u64(dur).zero(16);
        matrix(tk, w, h, rot);
        tk.u32((long) w << 16).u32((long) h << 16);
        byte[] mdhd = box("mdhd", new Buf().u32(0x01000000).u64(created).u64(created).u32(TIMESCALE).u64(dur)
                .u16(0x55c4).u16(0).toByteArray());
        byte[] hdlr = box("hdlr", new Buf().u32(0).u32(0).raw(ascii("vide")).zero(12).raw(ascii("Video")).u8(0).toByteArray());
        byte[] vmhd = box("vmhd", new Buf().u32(1).zero(8).toByteArray());
        byte[] dinf = box("dinf", box("dref", new Buf().u32(0).u32(1).raw(box("url ", new Buf().u32(1).toByteArray())).toByteArray()));
        byte[] avcC = box("avcC", new Buf().u8(1).u8(sps[1]).u8(sps[2]).u8(sps[3]).u8(0xff).u8(0xe1)
                .u16(sps.length).raw(sps).u8(1).u16(pps.length).raw(pps).toByteArray());
        byte[] avc1 = box("avc1", new Buf().zero(6).u16(1).zero(16).u16(w).u16(h).u32(0x480000).u32(0x480000)
                .u32(0).u16(1).zero(32).u16(24).u16(0xffff).raw(avcC).toByteArray());
        byte[] stsd = box("stsd", new Buf().u32(0).u32(1).raw(avc1).toByteArray());
        byte[][] st = new byte[tables.length + 1][];
        st[0] = stsd;
        System.arraycopy(tables, 0, st, 1, tables.length);
        return box("trak", box("tkhd", tk.toByteArray()),
                box("mdia", mdhd, hdlr, box("minf", vmhd, dinf, box("stbl", st))));
    }

    /** Header of a fragmented clip. */
    public static byte[] init(byte[] sps, byte[] pps, int w, int h, int rot, long wallMs) {
        long c = wallMs / 1000 + 2082844800L;
        byte[] empty = new byte[8];
        byte[][] t = {box("stts", empty), box("stsc", empty), box("stsz", new byte[12]), box("stco", empty)};
        byte[] mvex = box("mvex", box("trex", new Buf().u32(0).u32(1).u32(1).u32(0).u32(0).u32(0).toByteArray()));
        byte[] f = ftyp(), m = box("moov", mvhd(c, 0), trak(sps, pps, w, h, rot, c, 0, t), mvex);
        return new Buf().raw(f).raw(m).toByteArray();
    }

    /**
     * The same header without its turn. Browsers disagree about turned video in a live stream (Chrome squashes it),
     * so the page is given the picture as filmed and turns it itself.
     */
    static byte[] unturned(byte[] init) {
        byte[] b = init.clone();
        int[] t = find(b, 0, b.length, "moov/trak/tkhd");
        byte[] m = new byte[36];
        m[1] = m[17] = 1;
        m[32] = 0x40;
        System.arraycopy(m, 0, b, t[0] + 52, 36);
        return b;
    }

    /** One fragment: samples are length-prefixed frames, and key tells whether the first is a key frame. */
    public static byte[] fragment(int seq, long time, boolean key, List<byte[]> samples, long[] durs, Frag out) {
        int n = samples.size();
        int moofLen = 8 + 16 + 8 + 16 + 20 + 20 + n * 12;
        int data = 0;
        for (byte[] s : samples) data += s.length;
        Buf run = new Buf().u32(0x000701).u32(n).u32(moofLen + 8);
        long dur = 0;
        for (int i = 0; i < n; i++) {
            run.u32(durs[i]).u32(samples.get(i).length).u32(i == 0 && key ? 0x02000000 : 0x01010000);
            dur += durs[i];
        }
        byte[] moof = box("moof", box("mfhd", new Buf().u32(0).u32(seq).toByteArray()),
                box("traf", box("tfhd", new Buf().u32(0x020000).u32(1).toByteArray()),
                        box("tfdt", new Buf().u32(0x01000000).u64(time).toByteArray()),
                        box("trun", run.toByteArray())));
        if (moof.length != moofLen) throw new IllegalStateException("moof size");
        Buf b = new Buf();
        b.raw(moof).u32(data + 8).raw(ascii("mdat"));
        for (byte[] s : samples) b.raw(s);
        out.size = b.size();
        out.moof = moofLen;
        out.time = time;
        out.dur = dur;
        out.key = key;
        return b.toByteArray();
    }

    /** The key frame of a fragment, shown for the given time, for slow or metered connections. */
    static byte[] still(byte[] fragment, Frag g, long dur) {
        int[] u = find(fragment, 8, g.moof, "traf/trun");
        byte[] s = new byte[i32(fragment, u[0] + 16)];
        System.arraycopy(fragment, g.moof + 8, s, 0, s.length);
        ArrayList<byte[]> one = new ArrayList<byte[]>();
        one.add(s);
        return fragment((int) (g.time / TIMESCALE) + 1, g.time, true, one, new long[] {dur}, new Frag());
    }

    // ---- Reading ---------------------------------------------------------------------------------------------

    static int i32(byte[] b, int p) {
        return (b[p] & 255) << 24 | (b[p + 1] & 255) << 16 | (b[p + 2] & 255) << 8 | (b[p + 3] & 255);
    }

    static long i64(byte[] b, int p) {
        return ((long) i32(b, p) << 32) | (i32(b, p + 4) & 0xffffffffL);
    }

    /** Finds a box by path such as "moov/trak/mdia" and returns {payload start, payload end}, or null. */
    static int[] find(byte[] b, int from, int to, String path) {
        int slash = path.indexOf('/');
        String want = slash < 0 ? path : path.substring(0, slash);
        for (int p = from; p + 8 <= to; ) {
            int size = i32(b, p);
            if (size < 8 || p + size > to) return null;
            if (b[p + 4] == want.charAt(0) && b[p + 5] == want.charAt(1) && b[p + 6] == want.charAt(2) && b[p + 7] == want.charAt(3)) {
                return slash < 0 ? new int[] {p + 8, p + size} : find(b, p + 8, p + size, path.substring(slash + 1));
            }
            p += size;
        }
        return null;
    }

    /** Builds the fragment index of a clip. Stops quietly at a torn tail, which is what a power cut leaves. */
    public static Index index(File f) throws IOException {
        Index ix = new Index();
        RandomAccessFile r = new RandomAccessFile(f, "r");
        try {
            long len = r.length(), p = 0;
            byte[] h = new byte[8];
            while (p + 8 <= len) {
                r.seek(p);
                r.readFully(h);
                long size = i32(h, 0) & 0xffffffffL;
                if (size < 8 || p + size > len) break;
                if (h[4] == 'm' && h[5] == 'o' && h[6] == 'o' && h[7] == 'f') {
                    if (ix.init == null) {
                        if (p > 65536) break;
                        ix.init = new byte[(int) p];
                        r.seek(0);
                        r.readFully(ix.init);
                    }
                    if (size > (1 << 20) || p + size + 8 > len) break;
                    byte[] m = new byte[(int) size];
                    r.seek(p);
                    r.readFully(m);
                    r.readFully(h);
                    long md = i32(h, 0) & 0xffffffffL;
                    if (md < 8 || p + size + md > len) break;
                    int[] t = find(m, 8, m.length, "traf/tfdt"), u = find(m, 8, m.length, "traf/trun");
                    if (t == null || u == null) break;
                    Frag g = new Frag();
                    g.off = p;
                    g.moof = (int) size;
                    g.size = (int) (size + md);
                    g.time = i64(m, t[0] + 4);
                    int n = i32(m, u[0] + 4);
                    g.key = n > 0 && (i32(m, u[0] + 20) & 0x10000) == 0;
                    for (int i = 0; i < n; i++) g.dur += i32(m, u[0] + 12 + i * 12);
                    ix.frags.add(g);
                    p += size + md;
                    ix.validEnd = p;
                } else {
                    p += size;
                }
            }
        } finally {
            r.close();
        }
        return ix;
    }

    /** The part of a header that must match for two clips to share one exported file. */
    static String configOf(byte[] init) {
        int[] tk = find(init, 0, init.length, "moov/trak/tkhd");
        int[] sd = find(init, 0, init.length, "moov/trak/mdia/minf/stbl/stsd");
        if (tk == null || sd == null) return "";
        StringBuilder s = new StringBuilder();
        for (int i = tk[0] + 52; i < tk[1]; i++) s.append((char) (init[i] & 255));
        for (int i = sd[0]; i < sd[1]; i++) s.append((char) (init[i] & 255));
        return s.toString();
    }

    // ---- Exporting -------------------------------------------------------------------------------------------

    /** Joins fragments, possibly from several clips, into one ordinary MP4 that any player and phone gallery opens. */
    public static final class Export {
        private final ArrayList<RandomAccessFile> files = new ArrayList<RandomAccessFile>(), owned = new ArrayList<RandomAccessFile>();
        private final ArrayList<Frag> frags = new ArrayList<Frag>();
        private byte[] init, head;
        private String config;
        private long data;
        private long wall;

        /** False when this clip was filmed with other picture settings, so the export has to end before it. */
        public boolean accepts(byte[] clipInit) {
            return config == null || config.equals(configOf(clipInit));
        }

        void own(RandomAccessFile r) { owned.add(r); }

        public void close() {
            for (RandomAccessFile r : owned) try { r.close(); } catch (IOException ignored) { }
        }

        public void add(RandomAccessFile f, byte[] clipInit, Frag g, long wallMs) {
            if (init == null) {
                init = clipInit;
                config = configOf(clipInit);
                wall = wallMs;
            }
            files.add(f);
            frags.add(g);
            data += g.size - g.moof - 8;
        }

        /** A file has to begin with a key frame. */
        boolean wants(Frag g) { return g.key || init != null; }

        public boolean isEmpty() { return frags.isEmpty(); }

        public long prepare() throws IOException {
            ArrayList<int[]> durs = new ArrayList<int[]>(), sizes = new ArrayList<int[]>();
            long total = 0;
            int count = 0;
            for (int i = 0; i < frags.size(); i++) {
                Frag g = frags.get(i);
                RandomAccessFile r = files.get(i);
                byte[] m = new byte[g.moof];
                r.seek(g.off);
                r.readFully(m);
                int[] u = find(m, 8, m.length, "traf/trun");
                int n = i32(m, u[0] + 4);
                int[] d = new int[n], s = new int[n];
                for (int k = 0; k < n; k++) {
                    d[k] = i32(m, u[0] + 12 + k * 12);
                    s[k] = i32(m, u[0] + 16 + k * 12);
                    total += d[k];
                }
                durs.add(d);
                sizes.add(s);
                count += n;
            }
            Buf stts = new Buf(), stss = new Buf(), stsz = new Buf(), stsc = new Buf();
            int keys = 0;
            int sttsN = 0, last = -1, run = 0, stscN = 0, lastN = -1, sample = 1;
            for (int i = 0; i < durs.size(); i++) {
                int[] d = durs.get(i), s = sizes.get(i);
                if (frags.get(i).key) {
                    stss.u32(sample);
                    keys++;
                }
                if (d.length != lastN) {
                    stsc.u32(i + 1).u32(d.length).u32(1);
                    stscN++;
                    lastN = d.length;
                }
                for (int k = 0; k < d.length; k++) {
                    stsz.u32(s[k]);
                    if (d[k] == last) {
                        run++;
                    } else {
                        if (run > 0) { stts.u32(run).u32(last); sttsN++; }
                        last = d[k];
                        run = 1;
                    }
                }
                sample += d.length;
            }
            if (run > 0) { stts.u32(run).u32(last); sttsN++; }
            byte[] bStts = box("stts", new Buf().u32(0).u32(sttsN).raw(stts.toByteArray()).toByteArray());
            byte[] bStss = box("stss", new Buf().u32(0).u32(keys).raw(stss.toByteArray()).toByteArray());
            byte[] bStsz = box("stsz", new Buf().u32(0).u32(0).u32(count).raw(stsz.toByteArray()).toByteArray());
            byte[] bStsc = box("stsc", new Buf().u32(0).u32(stscN).raw(stsc.toByteArray()).toByteArray());

            int[] sd = find(init, 0, init.length, "moov/trak/mdia/minf/stbl/stsd");
            int e = sd[0] + 8 + 8;                       // start of the avc1 payload
            int w = (init[e + 24] & 255) << 8 | (init[e + 25] & 255);
            int h = (init[e + 26] & 255) << 8 | (init[e + 27] & 255);
            int[] av = find(init, e + 78, sd[1], "avcC");
            int sl = (init[av[0] + 6] & 255) << 8 | (init[av[0] + 7] & 255);
            byte[] sps = slice(init, av[0] + 8, sl);
            int pp = av[0] + 8 + sl + 1;
            byte[] pps = slice(init, pp + 2, (init[pp] & 255) << 8 | (init[pp + 1] & 255));
            int[] tk = find(init, 0, init.length, "moov/trak/tkhd");
            int a = i32(init, tk[0] + 52), b = i32(init, tk[0] + 56);
            int rot = a > 0 ? 0 : a < 0 ? 180 : b > 0 ? 90 : 270;

            long c = wall / 1000 + 2082844800L, base = 0;
            byte[] f = ftyp();
            for (int pass = 0; pass < 2; pass++) {
                Buf co = new Buf().u32(0).u32(frags.size());
                long p = base;
                for (Frag g : frags) { co.u64(p); p += g.size - g.moof - 8; }
                byte[] moov = box("moov", mvhd(c, total),
                        trak(sps, pps, w, h, rot, c, total, new byte[][] {bStts, bStss, bStsc, bStsz, box("co64", co.toByteArray())}));
                base = f.length + moov.length + 16;
                if (pass == 1) {
                    head = new Buf().raw(f).raw(moov).u32(1).raw(ascii("mdat")).u64(data + 16).toByteArray();
                }
            }
            return head.length + data;
        }

        private static byte[] slice(byte[] b, int off, int len) {
            byte[] o = new byte[len];
            System.arraycopy(b, off, o, 0, len);
            return o;
        }

        public void write(OutputStream os) throws IOException {
            os.write(head);
            byte[] buf = new byte[65536];
            for (int i = 0; i < frags.size(); i++) {
                Frag g = frags.get(i);
                RandomAccessFile r = files.get(i);
                r.seek(g.off + g.moof + 8);
                int left = g.size - g.moof - 8;
                while (left > 0) {
                    int n = Math.min(left, buf.length);
                    r.readFully(buf, 0, n);
                    os.write(buf, 0, n);
                    left -= n;
                }
            }
        }
    }
}
