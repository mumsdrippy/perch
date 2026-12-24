package app.perch.core;

import java.io.*;
import java.net.*;
import java.util.*;

public final class CoreTest {
    static int bad;
    static void ok(boolean c, String what) { System.out.println((c ? "ok    " : "FAIL  ") + what); if (!c) bad++; }
    static void wipe(File f) { File[] l = f.listFiles(); if (l != null) for (File x : l) wipe(x); f.delete(); }
    static Settings settings(File dir, String... kv) throws IOException {
        dir.mkdirs();
        Properties p = new Properties();
        for (int i = 0; i < kv.length; i += 2) p.setProperty(kv[i], kv[i + 1]);
        FileOutputStream o = new FileOutputStream(new File(dir, "settings"));
        p.store(o, null);
        o.close();
        return new Settings(new File(dir, "settings"));
    }
    static List<byte[]> au;
    /** Feeds simulated footage at 15 frames a second from t0 to t1 of made-up time. */
    static void feed(Recorder r, long t0, long t1, long pts0) {
        for (int i = 0; t0 + i * 200L / 3 < t1; i++) {
            byte[] f = au.get(i % (au.size() / 15 * 15));
            r.frame(f, f.length, pts0 + i * 200000L / 3, i % 15 == 0, t0 + i * 200L / 3);
        }
    }
    static int probe(File f, String... want) throws Exception {
        Process p = new ProcessBuilder("sh", "-c", "ffprobe -v error -count_frames -show_entries stream=nb_read_frames,duration,width,height:stream_side_data=rotation -of default=nk=0:nw=1 '" + f + "'; ffmpeg -v error -xerror -i '" + f + "' -f null - && echo decoded").redirectErrorStream(true).start();
        String s = new Scanner(p.getInputStream()).useDelimiter("\\A").next();
        for (String w : want) if (!s.contains(w)) { System.out.println(s); return 0; }
        return 1;
    }
    static String http(String m, String url, String cookie, String body, String... h) throws IOException {
        Socket s = new Socket("127.0.0.1", Integer.parseInt(url.split("/")[0]));
        String path = url.substring(url.indexOf('/'));
        StringBuilder b = new StringBuilder(m + " " + path + " HTTP/1.1\r\n");
        boolean host = false;
        for (String x : h) { b.append(x).append("\r\n"); host |= x.startsWith("Host"); }
        if (!host) b.append("Host: 127.0.0.1\r\n");
        if (cookie != null) b.append("Cookie: ").append(cookie).append("\r\n");
        if (m.equals("POST")) b.append("X-Perch: 1\r\nContent-Length: ").append(body.length()).append("\r\n");
        s.getOutputStream().write((b + "\r\n" + body).getBytes("ISO-8859-1"));
        String r = new Scanner(s.getInputStream(), "ISO-8859-1").useDelimiter("\\A").next();
        s.close();
        return r;
    }

    public static void main(String[] a) throws Exception {
        au = Sim.aus(new File(a[0]));
        File root = new File("/tmp/coretest");
        wipe(root);
        long T = 1766466000000L;

        // Non-stop recording, 1 minute clips
        File d = new File(root, "a");
        Settings s = settings(d, "clip", "1", "pause", "0");
        ClipStore st = new ClipStore(new File(d, "clips"));
        Recorder r = new Recorder(st, s);
        r.format(Sim.csd(au.get(0)), 1280, 720, 0);
        feed(r, T, T + 200000, 5000000);
        List<ClipStore.Clip> l = st.between(0, Long.MAX_VALUE);
        ok(l.size() == 4 && l.get(0).end - l.get(0).start == 60000, "non-stop: 200 s become 4 clips, full ones exactly 60 s");
        boolean joined = true;
        for (int i = 1; i < l.size(); i++) joined &= Math.abs(l.get(i).start - l.get(i - 1).end) <= 1;
        ok(joined, "non-stop: no gap between clips");
        ok(probe(l.get(0).file(), "nb_read_frames=900", "decoded") == 1, "stored clip plays and has all 900 frames");

        // Rewind: cursor lands on the right second, also in the clip still being written
        Mp4.Export x;
        ClipStore.Cursor c = st.new Cursor(T + 70500);
        Mp4.Frag g = c.read(0);
        ok(c.clip.wallOf(g) == T + 70000 && g.key, "rewind starts at the key frame just before the moment asked for");
        c = st.new Cursor(T + 190200);
        g = c.read(0);
        ok(c.clip.isOpen() && c.clip.wallOf(g) == T + 190000, "rewind works inside the clip being recorded");
        int n = 1;
        while (c.read(0) != null) n++;
        ok(n >= 45 && c.clip.end > T + 199500, "reading runs up to the newest second (" + n + ")");

        byte[] whole = ClipStore.bytesOf(l.get(0), l.get(0).index().frags.get(0)), still = Mp4.still(whole, l.get(0).index().frags.get(0), 90000);
        File sf = new File(root, "still.mp4");
        FileOutputStream so = new FileOutputStream(sf);
        so.write(l.get(0).index().init);
        so.write(still);
        so.close();
        ok(probe(sf, "nb_read_frames=1", "decoded") == 1 && still.length < whole.length, "data saver sends one playable picture (" + still.length * 100 / whole.length + "% of the data)");

        x = st.export(T + 50400, T + 60000);
        x.prepare();
        FileOutputStream xo = new FileOutputStream(sf);
        x.write(xo);
        xo.close();
        ok(probe(sf, "nb_read_frames=150", "decoded") == 1, "a clip saved from mid-second begins at its key frame");

        // Export across clips
        x = st.export(T + 50000, T + 170000);
        long len = x.prepare();
        File e = new File(root, "export.mp4");
        FileOutputStream o = new FileOutputStream(e);
        x.write(o);
        o.close();
        x.close();
        ok(e.length() == len, "export length is announced correctly");
        ok(probe(e, "nb_read_frames=1800", "duration=120.0000", "decoded") == 1, "2 minute export across 3 clips has 1800 frames, 120.0 s");

        // Power cut: torn file is repaired on next start
        File part = null;
        for (File f : new File(d, "clips").listFiles()) if (f.getName().endsWith(".part")) part = f;
        RandomAccessFile t = new RandomAccessFile(part, "rw");
        long before = t.length();
        t.setLength(before - 3000);
        t.close();
        ClipStore again = new ClipStore(new File(d, "clips"));
        l = again.between(0, Long.MAX_VALUE);
        ClipStore.Clip last = l.get(l.size() - 1);
        ok(l.size() == 4 && last.end - last.start >= 19300, "after a power cut the torn clip keeps " + (last.end - last.start) + " of 20000 ms");
        ok(probe(last.file(), "decoded") == 1, "repaired clip plays");

        // Schedule: 2 minutes on, 5 off
        d = new File(root, "b");
        s = settings(d, "clip", "2", "pause", "5");
        st = new ClipStore(new File(d, "clips"));
        r = new Recorder(st, s);
        r.format(Sim.csd(au.get(0)), 1280, 720, 0);
        feed(r, T, T + 30 * 60000, 0);
        StringBuilder k = new StringBuilder();
        for (ClipStore.Clip q : st.between(0, Long.MAX_VALUE)) if (q.kept) k.append((q.start - T) / 1000).append('-').append((q.end - T) / 1000).append(' ');
        ok(k.toString().equals("0-120 420-540 840-960 1260-1380 1680-1799 "), "schedule records 2 min in every 7: " + k);
        long oldestBuf = Long.MAX_VALUE;
        for (ClipStore.Clip q : st.between(0, Long.MAX_VALUE)) if (!q.kept) oldestBuf = Math.min(oldestBuf, q.start);
        long back = (T + 30 * 60000 - oldestBuf) / 60000;
        ok(back >= 9 && back <= 12, "between recordings, rewind still reaches back 10 minutes, no more (" + back + ")");
        c = st.new Cursor(T + 24 * 60000);
        g = c.read(0);
        ok(Math.abs(c.clip.wallOf(g) - T - 24 * 60000) < 1000 && !c.clip.kept, "rewinding into a pause shows footage");

        // Storage limit
        d = new File(root, "c");
        s = settings(d, "clip", "1", "pause", "0", "limit", "4");
        st = new ClipStore(new File(d, "clips"));
        r = new Recorder(st, s);
        r.format(Sim.csd(au.get(0)), 1280, 720, 0);
        long peak = 0;
        for (int i = 0; i < 40; i++) {
            feed(r, T + i * 60000L, T + (i + 1) * 60000L, i * 60000000L);
            long disk = 0;
            for (File f : new File(d, "clips").listFiles()) disk += f.length();
            peak = Math.max(peak, disk);
            if (disk != st.total()) ok(false, "size on disk " + disk + " vs counted " + st.total());
        }
        ok(peak <= (4 << 20) + 200000 && peak > 3 << 20, "40 min into a 4 MB limit: never more than " + peak / 1024 + " KB on disk");
        l = st.between(0, Long.MAX_VALUE);
        ok(l.get(0).start > T && l.get(l.size() - 1).end > T + 39 * 60000, "oldest footage was replaced, newest is there");

        s = settings(new File(root, "d"), "clip", "60", "pause", "0", "limit", "4");
        st = new ClipStore(new File(root, "d/clips"));
        r = new Recorder(st, s);
        r.format(Sim.csd(au.get(0)), 1280, 720, 0);
        feed(r, T, T + 40 * 60000, 0);
        ok(st.total() <= (4 << 20) + 200000 && st.between(0, Long.MAX_VALUE).size() > 3, "60 min clips cannot outgrow a small limit");

        // Rotation starts a new clip
        d = new File(root, "e");
        s = settings(d, "clip", "5", "pause", "0");
        final ClipStore st2 = new ClipStore(new File(d, "clips"));
        final Recorder r2 = new Recorder(st2, s);
        r2.format(Sim.csd(au.get(0)), 1280, 720, 90);
        feed(r2, T, T + 10000, 0);
        r2.rotation(270);
        feed(r2, T + 10000, T + 20000, 10000000);
        r2.end();
        l = st2.between(0, Long.MAX_VALUE);
        ok(l.size() == 2 && probe(l.get(0).file(), "rotation=-90") + probe(l.get(1).file(), "rotation=90") == 2, "turning the phone starts a clip with the new direction");
        ok(new ClipStore(new File(d, "clips")).between(0, Long.MAX_VALUE).get(1).rot == 270, "direction is remembered after a restart");
        x = st2.export(T, T + 20000);
        x.prepare();
        o = new FileOutputStream(e);
        x.write(o);
        o.close();
        ok(probe(e, "nb_read_frames=150", "rotation=-90", "decoded") == 1, "export keeps the direction and stops where it changes");

        // Clock set back by a minute, then forward by an hour
        d = new File(root, "f");
        s = settings(d, "clip", "5", "pause", "0");
        st = new ClipStore(new File(d, "clips"));
        r = new Recorder(st, s);
        r.format(Sim.csd(au.get(0)), 1280, 720, 0);
        feed(r, T, T + 30000, 0);
        feed(r, T - 30000, T, 30000000);
        feed(r, T + 3600000, T + 3630000, 60000000);
        r.end();
        l = st.between(0, Long.MAX_VALUE);
        boolean order = true;
        for (int i = 1; i < l.size(); i++) order &= l.get(i).start >= l.get(i - 1).end;
        ok(order && l.get(l.size() - 1).start >= T + 3600000, "clock changes never make clips overlap");

        // Server
        final Settings fs = s;
        final StringBuilder focus = new StringBuilder();
        Device dev = (Device) java.lang.reflect.Proxy.newProxyInstance(CoreTest.class.getClassLoader(), new Class<?>[] {Device.class},
                new java.lang.reflect.InvocationHandler() {
                    public Object invoke(Object p, java.lang.reflect.Method m, Object[] v) throws Throwable {
                        if (m.getName().equals("battery")) return new Device.Battery();
                        if (m.getName().equals("focus")) return new Device.Focus();
                        if (m.getName().startsWith("focus")) { focus.append(m.getName()).append(v == null ? "" : Arrays.toString(v)).append(' '); return null; }
                        if (m.getReturnType() == String.class) return "";
                        if (m.getReturnType() == boolean.class) return false;
                        if (m.getName().equals("asset")) throw new FileNotFoundException();
                        return null;
                    }
                });
        final Events evs = new Events(new File(d, "people"), s);
        Server sv = new Server(st, r, s, evs, new Push(new File(d, "push"), s), dev, 18080);
        String u = sv.port() + "";
        ok(http("GET", u + "/api/state", null, "").startsWith("HTTP/1.1 401"), "no PIN, no access");
        ok(http("GET", u + "/hls/live.m3u8", null, "").startsWith("HTTP/1.1 401"), "video also needs the PIN");
        ok(http("GET", u + "/api/state", "perch=Vaaaa.bbbb", "").startsWith("HTTP/1.1 401"), "made-up session refused");
        ok(http("GET", u + "/", null, "", "Host: evil.example").startsWith("HTTP/1.1 403"), "foreign host name refused");
        ok(http("GET", u + "/../settings", null, "").startsWith("HTTP/1.1 404"), "cannot walk out of the web folder");
        String in = http("POST", u + "/api/login", null, "pin=" + s.pin());
        String ck = in.substring(in.indexOf("perch="), in.indexOf(';', in.indexOf("perch=")));
        ok(http("GET", u + "/api/state", ck, "").startsWith("HTTP/1.1 200"), "right PIN signs in");
        ok(http("GET", u + "/api/connect", ck, "").startsWith("HTTP/1.1 404"), "viewers cannot read the PIN");
        ok(http("POST", u + "/api/stop", ck, "").startsWith("HTTP/1.1 404"), "viewers cannot switch the camera off");
        ok(http("GET", u + "/api/events", null, "").startsWith("HTTP/1.1 401") && http("GET", u + "/api/event.jpg?t=1", null, "").startsWith("HTTP/1.1 401"), "people and photos need the PIN");
        Events.Event e1 = evs.begin(T);
        evs.photo(e1, new byte[] {1, 2, 3});
        evs.settle(e1);
        ok(!e1.alert && evs.lastAlert() == null, "someone not in khaki raises no alert by default");
        evs.khaki(e1, T + 2000);
        evs.settle(e1);
        ok(e1.alert && http("GET", u + "/api/events", ck, "").contains("[[" + T + "," + (T + 2000) + ",1,1,1]]"), "khaki raises an alert with its own time");
        ok(new Events(new File(d, "people"), s).lastAlert().moment() == T + 2000, "people seen are remembered after a restart");
        ok(http("POST", u + "/api/relay", ck, "url=perch.example.com").startsWith("HTTP/1.1 404") && s.relayUrl().isEmpty(), "viewers cannot point the camera at a relay");
        ok(!s.setRelay("http://x.workers.dev") && !s.setRelay("nonsense") && !s.setRelay("https://a.dev/../x y") && s.setRelay(" Perch-Relay.Me.workers.dev/ ") && s.relayUrl().equals("https://perch-relay.me.workers.dev"), "relay address is checked and tidied");
        s.setRelay("");
        ok(!Push.known("https://fcm.googleapis.com.evil.com/x") && !Push.known("http://fcm.googleapis.com/x") && !Push.known("https://192.168.1.1/x") && Push.known("https://fcm.googleapis.com/fcm/send/abc"), "alerts only go to browser makers' services");
        Map<String, String> zm = new HashMap<String, String>();
        zm.put("zone", "0.5,0.5,0.6,0.2");
        s.update(zm);
        ok(s.zone()[2] == 1, "an area outside the picture is refused");
        ok(http("POST", u + "/api/focus", null, "at=0.5").startsWith("HTTP/1.1 401") && focus.length() == 0, "focus needs the PIN");
        http("POST", u + "/api/focus", ck, "x=0.25&y=0.75");
        http("POST", u + "/api/focus", ck, "at=0.5");
        http("POST", u + "/api/focus", ck, "at=7");
        http("POST", u + "/api/focus", ck, "at=NaN");
        ok(focus.toString().equals("focusOn[0.25, 0.75] focusAt[0.5] focusAuto focusAuto "), "focus requests arrive, nonsense falls back to automatic");
        s.setFocus(.4f);
        ok(new Settings(new File(d, "settings")).focus() == .4f, "chosen focus is remembered after a restart");
        http("POST", u + "/api/settings", ck, "facing=front");
        ok(s.focus() == -1, "changing camera returns to automatic focus");
        http("POST", u + "/api/settings", ck, "away=1&name=Hall");
        ok(!s.away() && s.name().equals("Hall"), "viewers cannot turn away on, but can change other settings");
        s.newPin();
        ok(http("GET", u + "/api/state", ck, "").startsWith("HTTP/1.1 401"), "a new PIN signs devices out");
        String wrong = s.pin().equals("000000") ? "111111" : "000000", res = "";
        for (int i = 0; i < 5; i++) res = http("POST", u + "/api/login", null, "pin=" + wrong);
        res = http("POST", u + "/api/login", null, "pin=" + s.pin());
        ok(res.startsWith("HTTP/1.1 429"), "5 wrong PINs lock sign-in for a while");
        InetAddress lo = InetAddress.getByName("127.0.0.1"), me = null;
        for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces()))
            for (InterfaceAddress ia : ni.getInterfaceAddresses())
                if (ia.getAddress() instanceof Inet4Address && !ia.getAddress().isLoopbackAddress()) me = ia.getAddress();
        ok(Server.allowed(lo, lo, false) && (me == null || !Server.allowed(me, InetAddress.getByName("8.8.8.8"), true)), "addresses outside the network refused, also with away on");
        InetAddress ts = InetAddress.getByName("100.101.102.103"), peer = InetAddress.getByName("100.70.1.2");
        ok(Server.isTailscale("tun0", ts) && !Server.isTailscale("rmnet_data0", ts) && !Server.isTailscale("ccmni1", ts), "mobile data in the same range is not mistaken for Tailscale");
        ok(!Server.isTailscale("tun0", InetAddress.getByName("10.8.0.2")) && !Server.isTailscale("tun0", InetAddress.getByName("100.128.0.1")), "other VPNs are not let in");
        if (NetworkInterface.getByInetAddress(ts) != null) {
            ok(!Server.allowed(ts, peer, false), "Tailscale refused while away is off");
            ok(Server.allowed(ts, peer, true), "Tailscale accepted while away is on");
            ok(!Server.allowed(ts, InetAddress.getByName("192.168.1.5"), true), "only Tailscale addresses accepted on that side");
        }
        sv.close();

        // QR
        PrintWriter w = new PrintWriter("/tmp/qr.txt");
        for (String q : new String[] {"HI", "http://192.168.1.23:8080/#482913", "http://192.168.100.123:8080/#000000", "x123456789x123456789x123456789x123456789x123456789x123456789x123456789x123456789x123456789x123456789"})
            w.println(q + " " + String.join(",", Qr.encode(q)));
        w.close();
        System.out.println(bad == 0 ? "ALL PASSED" : bad + " FAILED");
        System.exit(bad == 0 ? 0 : 1);
    }
}
