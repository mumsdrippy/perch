package app.perch.core;

import java.io.*;
import java.util.*;

/** Runs the app's real recorder and server on a computer, with ffmpeg standing in for the phone's camera. */
public final class Sim {
    static byte[] csd(byte[] au) {
        Mp4.Buf b = new Mp4.Buf();
        for (byte[] n : Mp4.nals(au, au.length)) if ((n[0] & 31) == 7 || (n[0] & 31) == 8) b.u32(1).raw(n);
        return b.toByteArray();
    }
    static boolean key(byte[] au) {
        for (byte[] n : Mp4.nals(au, au.length)) if ((n[0] & 31) == 5) return true;
        return false;
    }
    /** Splits a stream at access unit delimiters (00 00 00 01 09). */
    static byte[] nextAu(InputStream in, ByteArrayOutputStream hold) throws IOException {
        int z = 0, c;
        while ((c = in.read()) >= 0) {
            hold.write(c);
            if (z >= 3 && c == 1) {
                int t = in.read();
                hold.write(t);
                if ((t & 31) == 9 && hold.size() > 5) {
                    byte[] a = hold.toByteArray();
                    hold.reset();
                    hold.write(new byte[] {0, 0, 0, 1, (byte) t}, 0, 5);
                    return Arrays.copyOf(a, a.length - 5);
                }
                z = 0;
            } else z = c == 0 ? z + 1 : 0;
        }
        return null;
    }
    static List<byte[]> aus(File f) throws IOException {
        List<byte[]> l = new ArrayList<byte[]>();
        InputStream in = new BufferedInputStream(new FileInputStream(f));
        ByteArrayOutputStream hold = new ByteArrayOutputStream();
        for (byte[] a; (a = nextAu(in, hold)) != null; ) l.add(a);
        in.close();
        return l;
    }

    public static void main(String[] a) throws Exception {
        File dir = new File(a[0]);
        final File web = new File(a[1]);
        String live = a[2];
        dir.mkdirs();
        final Settings set = new Settings(new File(dir, "settings"));
        final ClipStore store = new ClipStore(new File(dir, "clips"));
        final Recorder rec = new Recorder(store, set);
        long now = System.currentTimeMillis();
        if (a.length > 3 && store.newest() == 0) {             // some days of history, in stretches
            List<byte[]> au = aus(new File(a[3]));
            Recorder r = new Recorder(store, set);
            long[][] spans = {{52 * 60, 47 * 60}, {30 * 60, 25 * 60}, {9 * 60, 7 * 60 + 40}, {6 * 60, 1}};
            for (long[] s : spans) {
                r.format(csd(au.get(0)), 1280, 720, 0);
                long t0 = now - s[0] * 60000, t1 = now - s[1] * 60000 - 20000;
                // long stretches are thinned to one frame a second to keep the test quick
                long step = s[0] > 600 ? 1000 : 66667 / 1000;
                boolean thin = step == 1000;
                for (long t = t0, i = 0; t < t1; t += thin ? 1000 : 66, i += thin ? 15 : 1) {
                    byte[] f = au.get((int) (i % (au.size() / 15 * 15)));
                    r.frame(f, f.length, (t - t0) * 1000 + 1, key(f), t);
                }
                r.end();
            }
        }
        final boolean[] torch = {false};
        final int[] batt = {78};
        Device d = new Device() {
            public Battery battery() {
                Battery b = new Battery();
                String m = System.getProperty("batt", "charging");
                try { m = new String(java.nio.file.Files.readAllBytes(new File("/tmp/batt").toPath())).trim(); } catch (IOException e) { }
                b.level = m.equals("low") ? 14 : m.equals("full") ? 100 : 78;
                b.status = m.equals("low") ? "discharging" : m;
                b.plug = m.equals("low") ? "" : "charger";
                b.millivolts = m.equals("low") ? 3612 : 4213;
                b.chargerMillivolts = m.equals("low") ? 0 : 9000;
                b.temperature = 314;
                return b;
            }
            public String cameraProblem() { return new File("/tmp/problem").exists() ? "Another app is using the camera. Close it and Perch will carry on by itself." : ""; }
            public boolean hasTorch() { return true; }
            public boolean torch() { return torch[0]; }
            public void setTorch(boolean on) { torch[0] = on; }
            public boolean hasFrontCamera() { return true; }
            final Focus foc = new Focus();
            long until;
            public Focus focus() {
                foc.tap = foc.slide = true;
                if (foc.result.equals("searching") && System.currentTimeMillis() > until) {
                    foc.result = foc.position < .1f ? "missed" : "sharp";
                    if (foc.position >= .1f) set.setFocus(foc.position);
                }
                return foc;
            }
            public void focusAuto() { foc.auto = true; foc.result = ""; set.setFocus(-1); System.out.println("focus auto"); }
            public void focusAt(float p) { foc.auto = false; foc.result = ""; foc.position = p; set.setFocus(p); System.out.println("focus at " + p); }
            public void focusOn(float x, float y) { foc.auto = false; foc.result = "searching"; foc.position = x; until = System.currentTimeMillis() + 900; System.out.println("focus on " + x + " " + y); }
            public void settingsChanged() { rec.rotation(set.rotate()); }
            public void stop() { System.exit(0); }
            public String address() { return "http://192.168.1.23:8080"; }
            public String awayAddress() { return new File("/tmp/tailscale").exists() ? "http://100.101.102.103:8080" : ""; }
            public byte[] jpeg(int[] px, int w, int h) {
                try {
                    java.awt.image.BufferedImage i = new java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB);
                    i.setRGB(0, 0, w, h, px, 0, w);
                    ByteArrayOutputStream o = new ByteArrayOutputStream();
                    javax.imageio.ImageIO.write(i, "jpg", o);
                    return o.toByteArray();
                } catch (IOException e) { return null; }
            }
            public String watchProblem() { return ""; }
            public InputStream asset(String n) throws IOException { return new FileInputStream(new File(web, n)); }
        };
        final Events events = new Events(new File(dir, "people"), set);
        Push push = new Push(new File(dir, "push"), set);
        Server s = new Server(store, rec, set, events, push, d, 8080);
        if (System.getenv("PIPE") != null) {                  // raw 1920x1080 pictures for the watcher, as they come
            final Watch watch = new Watch(new PersonNet(new FileInputStream(new File(web, "../person.bin"))), set, events, d);
            new Thread() {
                public void run() {
                    try {
                        DataInputStream in = new DataInputStream(new FileInputStream(System.getenv("PIPE")));
                        Watch.Picture p = new Watch.Picture();
                        p.w = 1920; p.h = 1080; p.y = new byte[1920 * 1080]; p.u = new byte[960 * 540]; p.v = new byte[960 * 540];
                        while (true) {
                            in.readFully(p.y); in.readFully(p.u); in.readFully(p.v);
                            if (set.watch()) watch.look(p, set.rotate(), System.currentTimeMillis());
                        }
                    } catch (Exception e) { e.printStackTrace(); }
                }
            }.start();
        }
        Relay.allowPlain = true;
        if (System.getenv("RELAY") != null) set.setRelay(System.getenv("RELAY"));
        s.use(new Relay(set, s));
        PrintWriter w = new PrintWriter(new File(dir, "info"));
        w.println(s.localUrl() + "\n" + set.pin() + "\n" + set.password());
        w.close();
        Process p = new ProcessBuilder("sh", "-c", live).redirectError(new File("/tmp/ff.log")).start();
        InputStream in = new BufferedInputStream(p.getInputStream(), 1 << 16);
        ByteArrayOutputStream hold = new ByteArrayOutputStream();
        long t0 = System.nanoTime();
        for (byte[] f; (f = nextAu(in, hold)) != null; ) {
            boolean k = key(f);
            if (k) rec.format(csd(f), 1280, 720, set.rotate());
            rec.frame(f, f.length, (System.nanoTime() - t0) / 1000 + 1, k, System.currentTimeMillis());
        }
    }
}
