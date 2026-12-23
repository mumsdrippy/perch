package app.perch.core;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.lang.ref.SoftReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/** The footage on disk: an ordered list of clips that deletes its oldest entries to stay inside a size limit. */
public final class ClipStore {
    /** Footage filmed between recordings is still kept this long, so rewinding always works. */
    public static final long REWIND_MS = 10 * 60 * 1000L;
    /** Space always left free for the rest of the phone. */
    public static final long RESERVE = 400L << 20;

    public static final class Clip {
        public final long start;
        /** True for a recording, false for footage held only for rewinding. */
        public final boolean kept;
        /** Clockwise turn that puts the picture upright. */
        public final int rot;
        public volatile long end;
        volatile File file;
        volatile long bytes;
        volatile boolean open;
        /** Position in this run's sequence of clips and key frames; 0 for clips from before the app started. */
        int number;
        long firstFragment;
        private Mp4.Index live;
        private SoftReference<Mp4.Index> cache;
        private RandomAccessFile out;

        Clip(long start, long end, boolean kept, int rot, File file, long bytes) {
            this.start = start;
            this.rot = rot;
            this.end = end;
            this.kept = kept;
            this.file = file;
            this.bytes = bytes;
        }

        public long bytes() { return bytes; }
        public boolean isOpen() { return open; }
        public File file() { return file; }

        public synchronized Mp4.Index index() throws IOException {
            if (live != null) return live;
            Mp4.Index i = cache == null ? null : cache.get();
            if (i == null) {
                i = Mp4.index(file);
                if (i.init == null) throw new IOException("empty clip");
                cache = new SoftReference<Mp4.Index>(i);
            }
            return i;
        }

        public long wallOf(Mp4.Frag g) { return start + g.time * 1000 / Mp4.TIMESCALE; }
    }

    private final File dir;
    private final ArrayList<Clip> clips = new ArrayList<Clip>();
    private long total;
    private long freeCheckedAt;
    private boolean full;
    private int numbered;
    private long fragments;

    public ClipStore(File dir) {
        this.dir = dir;
        dir.mkdirs();
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            Clip c = open(f);
            if (c != null) {
                clips.add(c);
                total += c.bytes;
            }
        }
        Collections.sort(clips, new Comparator<Clip>() {
            @Override public int compare(Clip a, Clip b) { return a.start < b.start ? -1 : a.start > b.start ? 1 : 0; }
        });
    }

    /** Names are rec_START_END_TURN.mp4 or buf_START_END_TURN.mp4, and rec_START_TURN.part while being written. */
    private Clip open(File f) {
        String n = f.getName();
        boolean kept = n.startsWith("rec_");
        if (!kept && !n.startsWith("buf_")) return null;
        try {
            if (n.endsWith(".mp4")) {
                String[] p = n.substring(4, n.length() - 4).split("_");
                return new Clip(Long.parseLong(p[0]), Long.parseLong(p[1]), kept, Integer.parseInt(p[2]), f, f.length());
            }
            if (n.endsWith(".part")) {              // the app was killed or the phone lost power: keep what is whole
                String[] p = n.substring(4, n.length() - 5).split("_");
                long start = Long.parseLong(p[0]);
                int rot = Integer.parseInt(p[1]);
                Mp4.Index ix = Mp4.index(f);
                if (ix.frags.isEmpty()) {
                    f.delete();
                    return null;
                }
                RandomAccessFile r = new RandomAccessFile(f, "rw");
                r.setLength(ix.validEnd);
                r.close();
                Mp4.Frag last = ix.frags.get(ix.frags.size() - 1);
                long end = start + (last.time + last.dur) * 1000 / Mp4.TIMESCALE;
                File done = new File(dir, n.substring(0, 4) + start + "_" + end + "_" + rot + ".mp4");
                return new Clip(start, end, kept, rot, f.renameTo(done) ? done : f, ix.validEnd);
            }
        } catch (Exception e) {
            return null;
        }
        return null;
    }

    // ---- Writing, used only by Recorder ----------------------------------------------------------------------

    Clip begin(long start, boolean kept, int rot, byte[] init) throws IOException {
        File f = new File(dir, (kept ? "rec_" : "buf_") + start + "_" + rot + ".part");
        Clip c = new Clip(start, start, kept, rot, f, init.length);
        c.out = new RandomAccessFile(f, "rw");
        c.out.setLength(0);
        c.out.write(init);
        c.live = new Mp4.Index();
        c.live.init = init;
        c.open = true;
        synchronized (this) {
            c.number = ++numbered;
            c.firstFragment = fragments;
            clips.add(c);
            total += init.length;
        }
        return c;
    }

    void append(Clip c, byte[] data, Mp4.Frag g) throws IOException {
        g.off = c.bytes;
        c.out.seek(g.off);
        c.out.write(data);
        synchronized (this) {
            c.live.frags.add(g);
            if (g.key) fragments++;
            c.bytes += data.length;
            c.end = c.start + (g.time + g.dur) * 1000 / Mp4.TIMESCALE;
            total += data.length;
            notifyAll();
        }
    }

    void finish(Clip c) {
        try { c.out.close(); } catch (IOException ignored) { }
        synchronized (this) {
            if (c.live.frags.isEmpty()) {
                clips.remove(c);
                total -= c.bytes;
                c.file.delete();
            } else {
                File done = new File(dir, (c.kept ? "rec_" : "buf_") + c.start + "_" + c.end + "_" + c.rot + ".mp4");
                if (c.file.renameTo(done)) c.file = done;
                synchronized (c) {
                    c.cache = new SoftReference<Mp4.Index>(c.live);
                    c.live = null;
                }
            }
            c.open = false;
            notifyAll();
        }
    }

    /** Deletes expired rewind footage, then the oldest clips until the limit is met. Returns false if space ran out. */
    synchronized boolean trim(long limit, long now) {
        for (int i = 0; i < clips.size(); ) {
            Clip c = clips.get(i);
            if (!c.kept && !c.open && c.end < now - REWIND_MS) drop(i); else i++;
        }
        while (total > limit && dropOldest()) { }
        if (now - freeCheckedAt > 5000 || now < freeCheckedAt || full) {
            freeCheckedAt = now;
            long free = dir.getUsableSpace();
            while (free < RESERVE && dropOldest()) free = dir.getUsableSpace();
            full = free < RESERVE / 4;
        }
        return !full;
    }

    private boolean dropOldest() {
        for (int i = 0; i < clips.size(); i++) {
            if (!clips.get(i).open) {
                drop(i);
                return true;
            }
        }
        return false;
    }

    private void drop(int i) {
        Clip c = clips.remove(i);
        total -= c.bytes;
        c.file.delete();        // someone watching it right now keeps their open file
    }

    // ---- Reading ---------------------------------------------------------------------------------------------

    public synchronized long total() { return total; }

    public synchronized long usable() { return Math.max(0, dir.getUsableSpace() - RESERVE); }

    public synchronized List<Clip> between(long from, long to) {
        List<Clip> out = new ArrayList<Clip>();
        for (Clip c : clips) if (c.end > from && c.start < to) out.add(c);
        return out;
    }

    public synchronized Clip byStart(long start) {
        for (Clip c : clips) if (c.start == start) return c;
        return null;
    }

    public synchronized long oldest() {
        for (Clip c : clips) if (c.kept) return c.start;
        return 0;
    }

    public synchronized long newest() {
        return clips.isEmpty() ? 0 : clips.get(clips.size() - 1).end;
    }

    /** A position in the footage that can be read forwards and follows new footage as it is written. */
    public final class Cursor {
        public Clip clip;
        private int next;

        /** Starts at the last key frame before this moment, or at the first footage after it. */
        public Cursor(long at) throws IOException {
            List<Clip> c;
            synchronized (ClipStore.this) { c = new ArrayList<Clip>(clips); }
            for (Clip k : c) {
                if (k.end <= at) continue;
                List<Mp4.Frag> f;
                try { f = k.index().frags; } catch (IOException gone) { continue; }
                synchronized (ClipStore.this) {
                    for (int i = 0; i < f.size(); i++) {
                        if (k.wallOf(f.get(i)) + f.get(i).dur * 1000 / Mp4.TIMESCALE > at) {
                            clip = k;
                            next = keyBefore(f, i);
                            return;
                        }
                    }
                }
            }
            seekLive();
        }

        private int keyBefore(List<Mp4.Frag> f, int i) {
            while (i > 0 && !f.get(i).key) i--;
            return Math.max(0, i);
        }

        public void seekLive() throws IOException {
            synchronized (ClipStore.this) {
                if (clips.isEmpty()) return;
                clip = clips.get(clips.size() - 1);
                List<Mp4.Frag> f = clip.index().frags;
                next = keyBefore(f, f.size() - 1);
            }
        }

        /** Next fragment, or null if none arrives within the wait. {@link #clip} is the clip it belongs to. */
        public Mp4.Frag read(long waitMs) throws IOException, InterruptedException {
            long until = System.nanoTime() / 1000000 + waitMs;
            synchronized (ClipStore.this) {
                while (true) {
                    if (clip == null && !clips.isEmpty()) {
                        clip = clips.get(clips.size() - 1);
                        next = 0;
                    }
                    if (clip != null) {
                        List<Mp4.Frag> f = null;
                        try { f = clip.index().frags; } catch (IOException gone) { }
                        if (f != null && next < f.size()) return f.get(next++);
                        if (!clip.open) {
                            Clip after = null;
                            for (Clip c : clips) if (c.start > clip.start) { after = c; break; }
                            if (after != null) {
                                clip = after;
                                next = 0;
                                continue;
                            }
                        }
                    }
                    long left = until - System.nanoTime() / 1000000;
                    if (left <= 0) return null;
                    ClipStore.this.wait(left);
                }
            }
        }
    }

    public static byte[] bytesOf(Clip c, Mp4.Frag g) throws IOException {
        byte[] b = new byte[g.size];
        RandomAccessFile r = openFile(c);
        try {
            r.seek(g.off);
            r.readFully(b);
        } finally {
            r.close();
        }
        return b;
    }

    /** A clip is renamed when it is finished, so a missing file gets a second look under its new name. */
    private static RandomAccessFile openFile(Clip c) throws IOException {
        for (int i = 0; ; i++) {
            try {
                return new RandomAccessFile(c.file, "r");
            } catch (IOException e) {
                if (i == 3) throw e;
                try { Thread.sleep(20); } catch (InterruptedException x) { throw e; }
            }
        }
    }

    public Mp4.Export export(long from, long to) throws IOException {
        Mp4.Export x = new Mp4.Export();
        for (Clip c : between(from, to)) {
            Mp4.Index ix;
            RandomAccessFile r;
            try {
                ix = c.index();
                r = openFile(c);        // held open, so overwriting old footage cannot break a download
            } catch (IOException overwritten) {
                continue;
            }
            x.own(r);
            if (!x.accepts(ix.init)) break;
            List<Mp4.Frag> f;
            synchronized (this) { f = new ArrayList<Mp4.Frag>(ix.frags); }
            int first = 0;
            while (first < f.size() && c.wallOf(f.get(first)) + f.get(first).dur * 1000 / Mp4.TIMESCALE <= from) first++;
            while (first > 0 && first < f.size() && !f.get(first).key) first--;
            for (Mp4.Frag g : f.subList(first, f.size())) {
                long w = c.wallOf(g);
                if (w < to && x.wants(g)) x.add(r, ix.init, g, w);
            }
        }
        return x;
    }
}
