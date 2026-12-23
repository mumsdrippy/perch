package app.perch.core;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;

/** Turns encoder output into clips, following the recording schedule in the settings. */
public final class Recorder {
    private final ClipStore store;
    private final Settings set;

    private byte[] sps, pps;
    private int width, height, rot;
    private boolean formatChanged;

    /** Longest wait before new frames are passed on to viewers. */
    private static final long SEND_US = 180000;

    private final ArrayList<byte[]> group = new ArrayList<byte[]>();
    private final ArrayList<Long> groupPts = new ArrayList<Long>();
    private ClipStore.Clip clip;
    private long clipPts;
    private boolean groupKey;
    private boolean started;
    private long lastPts;
    private long rateBytes, rateTicks;
    private int seq;
    private long anchorUs = Long.MIN_VALUE;
    private long lastEnd;

    private boolean phaseKept = true;
    private long phaseStart;
    private String phaseKey = "";
    private volatile long lastFrameWall;
    private volatile boolean outOfSpace;
    private volatile long bitsPerSecond;

    public Recorder(ClipStore store, Settings set) {
        this.store = store;
        this.set = set;
        this.lastEnd = store.newest();
    }

    /** csd holds the encoder's parameter sets with start codes; rot is the clockwise turn that puts the picture upright. */
    public synchronized void format(byte[] csd, int w, int h, int rotation) {
        byte[] s = null, p = null;
        for (byte[] n : Mp4.nals(csd, csd.length)) {
            if ((n[0] & 31) == 7) s = n;
            if ((n[0] & 31) == 8) p = n;
        }
        if (s == null || p == null) return;
        if (Arrays.equals(s, sps) && Arrays.equals(p, pps) && w == width && h == height && rotation == rot) return;
        sps = s;
        pps = p;
        width = w;
        height = h;
        rot = rotation;
        formatChanged = true;
    }

    public synchronized void rotation(int r) {
        if (r == rot) return;
        rot = r;
        formatChanged = true;
    }

    public synchronized void frame(byte[] data, int len, long ptsUs, boolean key, long now) {
        if (sps == null) return;
        lastFrameWall = now;
        if (started) {
            if (ptsUs <= lastPts) return;
            if (ptsUs - lastPts > 3000000) end();     // the camera paused: start a fresh clip after the gap
        }
        if (!key && !started) return;                 // cannot be shown without its key frame
        if (key || (!groupPts.isEmpty() && ptsUs - groupPts.get(0) >= SEND_US)) flush(ptsUs);
        if (key) {
            roll(ptsUs, now);
            started = true;
        }
        byte[] s = Mp4.toAvcc(data, len);
        if (s.length == 0) return;
        if (group.isEmpty()) groupKey = key;
        group.add(s);
        groupPts.add(ptsUs);
        lastPts = ptsUs;
    }

    /** Closes the current clip, for a camera restart or shutdown. */
    public synchronized void end() {
        if (!group.isEmpty()) {
            int n = groupPts.size();
            long step = n > 1 ? (groupPts.get(n - 1) - groupPts.get(0)) / (n - 1) : 66666;
            flush(groupPts.get(n - 1) + step);
        }
        group.clear();
        groupPts.clear();
        if (clip != null) {
            lastEnd = clip.end;
            store.finish(clip);
            clip = null;
        }
        anchorUs = Long.MIN_VALUE;
        started = false;
    }

    private static long ticks(long us) { return us * 9 / 100; }

    private void flush(long endPts) {
        if (group.isEmpty()) return;
        if (clip != null) {
            int n = group.size();
            long[] d = new long[n];
            for (int i = 0; i < n; i++) {
                long a = groupPts.get(i) - clipPts, b = (i + 1 < n ? groupPts.get(i + 1) : endPts) - clipPts;
                d[i] = ticks(b) - ticks(a);
            }
            Mp4.Frag g = new Mp4.Frag();
            byte[] b = Mp4.fragment(++seq, ticks(groupPts.get(0) - clipPts), groupKey, group, d, g);
            try {
                store.append(clip, b, g);
                rateBytes += b.length;
                rateTicks += g.dur;
                if (rateTicks > 5 * Mp4.TIMESCALE) {
                    long rate = rateBytes * 8 * Mp4.TIMESCALE / rateTicks;
                    bitsPerSecond = bitsPerSecond == 0 ? rate : (bitsPerSecond * 5 + rate) / 6;
                    rateBytes = rateTicks = 0;
                }
            } catch (IOException e) {
                outOfSpace = true;
            }
        }
        group.clear();
        groupPts.clear();
    }

    /** Runs before each key frame: decides whether this moment is recorded and whether a new clip starts here. */
    private void roll(long pts, long now) {
        long limit = set.limitBytes();
        outOfSpace = !store.trim(limit, now);

        if (anchorUs == Long.MIN_VALUE) anchorUs = Math.max(now, lastEndGuard(now)) * 1000 - pts;
        long wall = (anchorUs + pts) / 1000;
        boolean kept = schedule(wall);

        if (clip != null) {
            long age = wall - clip.start;
            long max = clip.kept ? set.clipMs() : 60000;
            boolean clockMoved = Math.abs(now - wall) > 3000;
            if (kept != clip.kept || age >= max - 400 || formatChanged || clockMoved || outOfSpace
                    || clip.bytes > limit / 8) {       // never let one long clip fill the whole allowance
                lastEnd = clip.end;
                store.finish(clip);
                clip = null;
                if (clockMoved) {
                    anchorUs = Math.max(now, lastEndGuard(now)) * 1000 - pts;
                    wall = (anchorUs + pts) / 1000;
                }
            }
        }
        if (clip == null && !outOfSpace) {
            try {
                clip = store.begin(Math.max(wall, lastEndGuard(now)), kept, rot, Mp4.init(sps, pps, width, height, rot, wall));
                clipPts = pts;
                seq = 0;
                formatChanged = false;
            } catch (IOException e) {
                outOfSpace = true;
            }
        }
    }

    /** Clips never overlap, unless the phone's clock was far ahead and has since been corrected. */
    private long lastEndGuard(long now) { return lastEnd - now > 3600000 ? 0 : lastEnd; }

    private boolean schedule(long wall) {
        String key = set.record() + "/" + set.clipMs() + "/" + set.pauseMs();
        if (!key.equals(phaseKey)) {
            phaseKey = key;
            phaseKept = true;
            phaseStart = wall;
        }
        if (!set.record()) return false;
        if (set.pauseMs() == 0) return true;
        long len = phaseKept ? set.clipMs() : set.pauseMs();
        if (wall < phaseStart) phaseStart = wall;
        if (wall - phaseStart >= len - 400) {
            phaseKept = !phaseKept;
            phaseStart = wall;
        }
        return phaseKept;
    }

    /** "recording", "waiting" between recordings, "off", "full" or "idle" when no picture is arriving. */
    public String status(long now) {
        if (now - lastFrameWall > 5000) return "idle";
        if (outOfSpace) return "full";
        if (!set.record()) return "off";
        return phaseKept || set.pauseMs() == 0 ? "recording" : "waiting";
    }

    /** When the schedule next switches between recording and waiting, or 0. */
    public long nextChange() {
        if (!set.record() || set.pauseMs() == 0) return 0;
        return phaseStart + (phaseKept ? set.clipMs() : set.pauseMs());
    }

    public long lastFrame() { return lastFrameWall; }

    public long bitrate() { return bitsPerSecond; }
}
