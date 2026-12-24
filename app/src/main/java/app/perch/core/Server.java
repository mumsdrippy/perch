package app.perch.core;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Web server on the phone. Only answers devices on the same local network, and only after the PIN. */
public final class Server {
    private final ClipStore store;
    private final Recorder rec;
    private final Settings set;
    private final Device device;
    private final ServerSocket socket;
    private final ExecutorService pool =
            new ThreadPoolExecutor(2, 40, 30, TimeUnit.SECONDS, new SynchronousQueue<Runnable>());
    private final String localKey;
    private volatile boolean closed;
    private volatile Relay relay;
    private final Events events;
    private final Push push;

    private static final class Tries { int count; long until; }
    private final Map<String, Tries> tries = new HashMap<String, Tries>();

    public Server(ClipStore store, Recorder rec, Settings set, Events events, final Push push, Device device, int port) throws IOException {
        this.store = store;
        this.rec = rec;
        this.set = set;
        this.device = device;
        this.events = events;
        this.push = push;
        events.listen(new Events.Listener() {
            @Override public void alert(final Events.Event e) {
                if (push.count() > 0) pool.execute(new Runnable() { @Override public void run() { push.send(notice(e)); } });
            }
        });
        this.localKey = set.hex(16);
        ServerSocket s = null;
        for (int i = 0; s == null; i++) {
            ServerSocket t = new ServerSocket();
            t.setReuseAddress(true);
            try {
                t.bind(new InetSocketAddress(InetAddress.getByAddress(new byte[4]), port + i));
                s = t;
            } catch (IOException busy) {
                t.close();
                if (i == 9) throw busy;
            }
        }
        socket = s;
        Thread t = new Thread("perch-accept") {
            @Override public void run() { accept(); }
        };
        t.start();
    }

    public void use(Relay r) { relay = r; }

    public int port() { return socket.getLocalPort(); }

    /** Page for the camera phone's own screen. The key signs it in without the PIN. */
    public String localUrl() { return "http://127.0.0.1:" + port() + "/#local=" + localKey; }

    public void close() {
        closed = true;
        try { socket.close(); } catch (IOException ignored) { }
        pool.shutdownNow();
    }

    private void accept() {
        while (!closed) {
            final Socket c;
            try {
                c = socket.accept();
            } catch (IOException e) {
                if (closed) return;
                try { Thread.sleep(200); } catch (InterruptedException x) { return; }
                continue;
            }
            try {
                pool.execute(new Runnable() {
                    @Override public void run() {
                        try {
                            serve(c);
                        } catch (Exception gone) {
                            // the viewer closed the page or moved on
                        } finally {
                            try { c.close(); } catch (IOException ignored) { }
                        }
                    }
                });
            } catch (RejectedExecutionException full) {
                try { c.close(); } catch (IOException ignored) { }
            }
        }
    }

    /**
     * True when both ends are on one subnet, so requests from mobile data or a routed network are turned away.
     * With "away" on, the owner's own Tailscale devices are let in too.
     */
    static boolean allowed(InetAddress local, InetAddress remote, boolean away) throws IOException {
        if (remote.isLoopbackAddress()) return true;
        NetworkInterface ni = NetworkInterface.getByInetAddress(local);
        if (ni == null) return false;
        if (isTailscale(ni.getName(), local)) return away && inTailscaleRange(remote);
        byte[] a = local.getAddress(), b = remote.getAddress();
        if (a.length != b.length) return false;
        for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
            if (!local.equals(ia.getAddress())) continue;
            int bits = ia.getNetworkPrefixLength();
            if (bits < 8 || !(local.isSiteLocalAddress() || local.isLinkLocalAddress())) return false;
            for (int i = 0; i < bits; i++) if (((a[i >> 3] ^ b[i >> 3]) >> (7 - (i & 7)) & 1) != 0) return false;
            return true;
        }
        return false;
    }

    /** Tailscale gives each device an address in 100.64.0.0/10. */
    private static boolean inTailscaleRange(InetAddress a) {
        byte[] b = a.getAddress();
        return b.length == 4 && b[0] == 100 && (b[1] & 0xc0) == 0x40;
    }

    /** Mobile networks use the same address range, so it only counts on a VPN interface. */
    public static boolean isTailscale(String interfaceName, InetAddress a) {
        return interfaceName.startsWith("tun") && inTailscaleRange(a);
    }

    // ---- HTTP ------------------------------------------------------------------------------------------------

    private static final class Req {
        String method, path, ip;
        boolean loopback, relay;
        final Map<String, String> head = new HashMap<String, String>(), q = new HashMap<String, String>();
        long num(String k, long def) {
            try { return Long.parseLong(q.get(k)); } catch (RuntimeException e) { return def; }
        }
    }

    private static String line(InputStream in) throws IOException {
        StringBuilder s = new StringBuilder();
        int c;
        while ((c = in.read()) >= 0 && c != '\n') {
            if (c != '\r') s.append((char) c);
            if (s.length() > 8192) throw new IOException("line too long");
        }
        if (c < 0 && s.length() == 0) throw new IOException("closed");
        return s.toString();
    }

    private static void params(String s, Map<String, String> out) throws IOException {
        for (String kv : s.split("&")) {
            int e = kv.indexOf('=');
            if (e > 0) {
                try {
                    out.put(URLDecoder.decode(kv.substring(0, e), "UTF-8"), URLDecoder.decode(kv.substring(e + 1), "UTF-8"));
                } catch (IllegalArgumentException bad) { }
            }
        }
    }

    private void serve(Socket c) throws IOException, InterruptedException {
        if (!allowed(c.getLocalAddress(), c.getInetAddress(), set.away())) return;
        c.setSoTimeout(15000);
        c.setTcpNoDelay(true);
        c.setKeepAlive(true);
        Req r = new Req();
        r.ip = c.getInetAddress().getHostAddress();
        r.loopback = c.getInetAddress().isLoopbackAddress();
        serve(new BufferedInputStream(c.getInputStream()), new BufferedOutputStream(c.getOutputStream(), 32768), r);
    }

    /** Answers a request that arrived through the relay. */
    void answer(InputStream in, OutputStream out) throws IOException, InterruptedException {
        Req r = new Req();
        r.relay = true;
        r.ip = "relay";
        serve(in, new BufferedOutputStream(out, 32768), r);
    }

    private void serve(InputStream in, OutputStream out, Req r) throws IOException, InterruptedException {
        String[] first = line(in).split(" ");
        if (first.length < 2) return;
        r.method = first[0];
        int qm = first[1].indexOf('?');
        r.path = qm < 0 ? first[1] : first[1].substring(0, qm);
        if (qm >= 0) params(first[1].substring(qm + 1), r.q);
        for (int i = 0; i < 100; i++) {
            String h = line(in);
            if (h.isEmpty()) break;
            int k = h.indexOf(':');
            if (k > 0) r.head.put(h.substring(0, k).trim().toLowerCase(Locale.US), h.substring(k + 1).trim());
        }
        // A website cannot point its own domain name at this phone and read the footage through a visitor's browser.
        String host = r.head.get("host");
        if (r.relay) {
            r.ip = "relay " + r.head.get("x-relay-ip");
        } else if (host == null || !host.matches("(\\d{1,3}(\\.\\d{1,3}){3}|localhost)(:\\d+)?")) {
            text(out, 403, "Open this camera by its address.");
            return;
        }
        if (r.method.equals("POST")) {
            int len;
            try { len = Integer.parseInt(r.head.get("content-length")); } catch (RuntimeException e) { len = 0; }
            if (len > 8192 || !"1".equals(r.head.get("x-perch"))) {
                text(out, 403, "Not allowed");
                return;
            }
            byte[] b = new byte[Math.max(0, len)];
            for (int p = 0; p < b.length; ) {
                int n = in.read(b, p, b.length - p);
                if (n < 0) return;
                p += n;
            }
            params(new String(b, "UTF-8"), r.q);
        } else if (!r.method.equals("GET")) {
            text(out, 405, "Not allowed");
            return;
        }
        route(r, out);
        out.flush();
    }

    private static void head(OutputStream out, int code, String type, long len, String... extra) throws IOException {
        String why = code == 200 ? "OK" : code == 401 ? "Unauthorized" : code == 404 ? "Not Found" : code == 429 ? "Too Many Requests" : "Error";
        StringBuilder s = new StringBuilder("HTTP/1.1 ").append(code).append(' ').append(why).append("\r\n");
        s.append("Content-Type: ").append(type).append("\r\n");
        if (len >= 0) s.append("Content-Length: ").append(len).append("\r\n");
        s.append("Connection: close\r\nX-Content-Type-Options: nosniff\r\nX-Frame-Options: DENY\r\nReferrer-Policy: no-referrer\r\n");
        boolean cache = false;
        for (String e : extra) {
            s.append(e).append("\r\n");
            cache |= e.startsWith("Cache-Control");
        }
        if (!cache) s.append("Cache-Control: no-store\r\n");
        out.write(s.append("\r\n").toString().getBytes("UTF-8"));
    }

    private static void text(OutputStream out, int code, String s) throws IOException {
        byte[] b = s.getBytes("UTF-8");
        head(out, code, "text/plain; charset=utf-8", b.length);
        out.write(b);
        out.flush();
    }

    private static void json(OutputStream out, int code, String s, String... extra) throws IOException {
        byte[] b = s.getBytes("UTF-8");
        head(out, code, "application/json", b.length, extra);
        out.write(b);
    }

    // ---- Sign-in ---------------------------------------------------------------------------------------------

    private String sign(String nonce) {
        try {
            Mac m = Mac.getInstance("HmacSHA256");
            m.init(new SecretKeySpec(set.secret().getBytes("UTF-8"), "HmacSHA256"));
            StringBuilder s = new StringBuilder();
            // The PIN is part of the signature, so a new PIN signs every device out.
            // Sessions that came through the relay depend on the password instead, and are only good there.
            String word = nonce.startsWith("R") ? set.password() : set.pin();
            for (byte b : m.doFinal((nonce + "/" + word).getBytes("UTF-8"))) {
                s.append(Character.forDigit(b >> 4 & 15, 16)).append(Character.forDigit(b & 15, 16));
            }
            return s.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean same(String a, String b) {
        return a != null && b != null && MessageDigest.isEqual(Mp4.ascii(a), Mp4.ascii(b));
    }

    /** 0 signed out, 1 a viewer, 2 the camera phone itself. */
    private int session(Req r) {
        String ck = r.head.get("cookie");
        if (ck == null) return 0;
        for (String p : ck.split(";")) {
            p = p.trim();
            if (!p.startsWith("perch=")) continue;
            String[] v = p.substring(6).split("\\.");
            if (v.length != 2 || !same(v[1], sign(v[0]))) continue;
            if (r.relay != v[0].startsWith("R")) return 0;
            return v[0].startsWith("L") ? (r.loopback ? 2 : 0) : 1;
        }
        return 0;
    }

    private void login(Req r, OutputStream out) throws IOException {
        long now = System.nanoTime() / 1000000;
        boolean local = r.loopback && same(r.q.get("key"), localKey);
        if (!local) {
            synchronized (tries) {
                Tries t = tries.get(r.ip);
                if (t == null) {
                    if (tries.size() > 500) tries.clear();
                    tries.put(r.ip, t = new Tries());
                }
                if (t.count >= 5 && now < t.until) {
                    json(out, 429, "{\"wait\":" + ((t.until - now) / 1000 + 1) + "}");
                    return;
                }
                String given = r.q.get("pin");
                if (r.relay && given != null) given = given.toLowerCase(Locale.US).replaceAll("[^a-z0-9]", "");
                if (!same(given, r.relay ? set.password().replace("-", "") : set.pin())) {
                    t.count++;
                    if (t.count >= 5) t.until = now + 30000L * (1L << Math.min(6, t.count - 5));
                    json(out, 401, "{\"left\":" + Math.max(0, 5 - t.count) + "}");
                    return;
                }
                tries.remove(r.ip);
            }
        }
        String nonce = (local ? "L" : r.relay ? "R" : "V") + set.hex(12);
        json(out, 200, "{\"ok\":true}", "Set-Cookie: perch=" + nonce + "." + sign(nonce)
                + "; Path=/; HttpOnly; SameSite=Strict; Max-Age=31536000" + (r.relay ? "; Secure" : ""));
    }

    // ---- Routes ----------------------------------------------------------------------------------------------

    private void route(Req r, OutputStream out) throws IOException, InterruptedException {
        boolean post = r.method.equals("POST");
        String p = r.path;
        if (!post && !p.startsWith("/api/") && !p.startsWith("/hls/")) {
            asset(p.equals("/") ? "index.html" : p.substring(1), out);
            return;
        }
        if (post && p.equals("/api/login")) {
            login(r, out);
            return;
        }
        int who = session(r);
        if (who == 0) {
            json(out, 401, r.relay ? "{\"relay\":true}" : "{}");
            return;
        }
        if (post) {
            if (p.equals("/api/settings")) {
                if (who != 2) r.q.remove("away");          // only the camera phone itself can open this door
                set.update(r.q);
                device.settingsChanged();
                json(out, 200, state(who));
            } else if (p.equals("/api/torch")) {
                device.setTorch("1".equals(r.q.get("on")));
                json(out, 200, state(who));
            } else if (p.equals("/api/focus")) {
                float x = fraction(r.q.get("x")), y = fraction(r.q.get("y")), at = fraction(r.q.get("at"));
                if (x >= 0 && y >= 0) device.focusOn(x, y);
                else if (at >= 0) device.focusAt(at);
                else device.focusAuto();
                json(out, 200, state(who));
            } else if (p.equals("/api/pin") && who == 2) {
                set.newPin();
                String nonce = "L" + set.hex(12);
                json(out, 200, "{\"ok\":true}", "Set-Cookie: perch=" + nonce + "." + sign(nonce)
                        + "; Path=/; HttpOnly; SameSite=Strict; Max-Age=31536000");
            } else if (p.equals("/api/push")) {
                boolean good = push.subscribe(r.q.get("endpoint"), r.q.get("p256dh"), r.q.get("auth"));
                json(out, good ? 200 : 400, "{}");
                out.flush();
                if (good) push.send("{\"title\":\"Alerts are on\",\"body\":" + q(set.name() + " will tell you here.") + ",\"t\":0}");
            } else if (p.equals("/api/push-off")) {
                push.unsubscribe(String.valueOf(r.q.get("endpoint")));
                json(out, 200, "{}");
            } else if (p.equals("/api/relay") && who == 2) {
                if (!set.setRelay(r.q.get("url") == null ? "" : r.q.get("url"))) {
                    json(out, 400, "{}");
                    return;
                }
                if (relay != null) relay.changed();
                json(out, 200, connect());
            } else if (p.equals("/api/password") && who == 2) {
                set.newPassword();
                json(out, 200, connect());
            } else if (p.equals("/api/stop") && who == 2) {
                json(out, 200, "{\"ok\":true}");
                out.flush();
                device.stop();
            } else {
                text(out, 404, "Not found");
            }
        } else if (p.equals("/api/state")) {
            json(out, 200, state(who));
        } else if (p.equals("/api/connect") && who == 2) {
            json(out, 200, connect());
        } else if (p.equals("/api/timeline")) {
            json(out, 200, timeline(r.num("from", 0), r.num("to", Long.MAX_VALUE)));
        } else if (p.equals("/api/clips")) {
            json(out, 200, clips(r.num("from", 0), r.num("to", Long.MAX_VALUE)));
        } else if (p.equals("/api/events")) {
            StringBuilder s = new StringBuilder("{\"events\":[");
            for (Events.Event e : events.between(r.num("from", 0), r.num("to", Long.MAX_VALUE))) s.append(s.length() > 11 ? "," : "").append(event(e));
            json(out, 200, s.append("]}").toString());
        } else if (p.equals("/api/event.jpg")) {
            byte[] b;
            try {
                b = events.photoOf(r.num("t", 0));
            } catch (IOException e) {
                text(out, 404, "Not found");
                return;
            }
            head(out, 200, "image/jpeg", b.length, "Cache-Control: private, max-age=86400");
            out.write(b);
        } else if (p.equals("/api/stream")) {
            stream(r, out);
        } else if (p.equals("/api/export")) {
            export(r, out);
        } else if (p.startsWith("/hls/")) {
            hls(r, out);
        } else {
            text(out, 404, "Not found");
        }
    }

    private void asset(String name, OutputStream out) throws IOException {
        if (!name.matches("[a-z0-9-]+\\.(html|js|css|woff2|svg|png|webmanifest)")) {
            text(out, 404, "Not found");
            return;
        }
        InputStream in;
        try {
            in = device.asset(name);
        } catch (IOException e) {
            text(out, 404, "Not found");
            return;
        }
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        try {
            byte[] t = new byte[16384];
            for (int n; (n = in.read(t)) > 0; ) b.write(t, 0, n);
        } finally {
            in.close();
        }
        String type = name.endsWith("html") ? "text/html; charset=utf-8" : name.endsWith("js") ? "text/javascript; charset=utf-8"
                : name.endsWith("css") ? "text/css; charset=utf-8" : name.endsWith("svg") ? "image/svg+xml"
                : name.endsWith("png") ? "image/png" : name.endsWith("webmanifest") ? "application/manifest+json" : "font/woff2";
        head(out, 200, type, b.size(), "Cache-Control: " + (name.endsWith("woff2") ? "max-age=604800" : "no-cache"),
                "Content-Security-Policy: default-src 'self'; media-src 'self' blob:; img-src 'self' data:; "
                        + "style-src 'self' 'unsafe-inline'; frame-ancestors 'none'; form-action 'self'; base-uri 'none'");
        b.writeTo(out);
    }

    private static String q(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') b.append('\\').append(c);
            else if (c < 32 || c == '<' || c == 0x2028 || c == 0x2029) b.append(String.format("\\u%04x", (int) c));
            else b.append(c);
        }
        return b.append('"').toString();
    }

    /** A number from 0 to 1, or -1 for anything else. */
    private static float fraction(String s) {
        try {
            float f = Float.parseFloat(s);
            return f >= 0 && f <= 1 ? f : -1;
        } catch (RuntimeException e) {
            return -1;
        }
    }

    private String state(int who) {
        long now = System.currentTimeMillis();
        Device.Battery b = device.battery();
        Device.Focus f = device.focus();
        Events.Event last = events.lastAlert();
        long used = store.total();
        return "{\"now\":" + now + ",\"tz\":" + TimeZone.getDefault().getOffset(now) / 60000 + ",\"local\":" + (who == 2)
                + ",\"problem\":" + q(device.cameraProblem()) + ",\"status\":" + q(rec.status(now))
                + ",\"next\":" + rec.nextChange() + ",\"newest\":" + store.newest() + ",\"oldest\":" + store.oldest()
                + ",\"used\":" + used + ",\"room\":" + (used + store.usable()) + ",\"bitrate\":" + rec.bitrate()
                + ",\"torch\":" + device.torch() + ",\"hasTorch\":" + device.hasTorch() + ",\"hasFront\":" + device.hasFrontCamera()
                + ",\"focus\":{\"tap\":" + f.tap + ",\"slide\":" + f.slide + ",\"auto\":" + f.auto
                + ",\"at\":" + String.format(Locale.US, "%.3f", f.position) + ",\"result\":" + q(f.result) + "}"
                + ",\"watch\":{\"on\":" + set.watch() + ",\"problem\":" + q(device.watchProblem()) + ",\"alert\":" + q(set.alertAnyone() ? "anyone" : "khaki")
                + ",\"zone\":" + java.util.Arrays.toString(set.zone()) + ",\"last\":" + (last == null ? "null" : event(last)) + ",\"pushKey\":" + q(push.key()) + "}"
                + ",\"battery\":{\"level\":" + b.level + ",\"status\":" + q(b.status) + ",\"plug\":" + q(b.plug)
                + ",\"mv\":" + b.millivolts + ",\"chargerMv\":" + b.chargerMillivolts + ",\"temp\":" + b.temperature + "}"
                + ",\"settings\":{\"name\":" + q(set.name()) + ",\"quality\":" + set.quality() + ",\"fps\":" + set.fps()
                + ",\"facing\":" + q(set.front() ? "front" : "back") + ",\"rotate\":" + set.rotate()
                + ",\"record\":" + (set.record() ? 1 : 0) + ",\"clip\":" + set.clipMin() + ",\"pause\":" + set.pauseMin()
                + ",\"limit\":" + set.limitMb() + ",\"bitrate\":" + set.bitrate() + "}}";
    }

    private static String event(Events.Event e) {
        return "[" + e.time + "," + e.moment() + "," + (e.khaki ? 1 : 0) + "," + (e.alert ? 1 : 0) + "," + e.photo + "]";
    }

    private String notice(Events.Event e) {
        Date d = new Date(e.moment());
        return "{\"title\":" + q((e.khaki ? "Khaki clothing at " : "Someone at ") + set.name())
                + ",\"body\":" + q("Seen at " + new SimpleDateFormat("HH:mm:ss", Locale.US).format(d) + " on " + new SimpleDateFormat("EEE d MMM", Locale.US).format(d) + ". Tap to watch.")
                + ",\"t\":" + e.moment() + ",\"id\":" + e.time + "}";
    }

    private String connect() {
        String a = device.address();
        String u = set.relayUrl();
        return "{\"away\":" + set.away() + ",\"awayAddress\":" + q(device.awayAddress()) + ",\"address\":" + q(a)
                + ",\"pin\":" + q(set.pin()) + ",\"qr\":" + qr(a.isEmpty() ? null : a + "/#" + set.pin())
                + ",\"relay\":" + q(u) + ",\"relayStatus\":" + q(relay == null ? "off" : relay.status()) + ",\"password\":" + q(set.password())
                + ",\"relayQr\":" + qr(u.isEmpty() ? null : u + "/#" + set.password()) + "}";
    }

    private static String qr(String text) {
        String[] rows = text == null ? null : Qr.encode(text);
        StringBuilder s = new StringBuilder("[");
        if (rows != null) for (int i = 0; i < rows.length; i++) s.append(i > 0 ? "," : "").append(q(rows[i]));
        return s.append("]").toString();
    }

    /** Spans of footage as [start, end, recorded, turn], with back-to-back clips joined. */
    private String timeline(long from, long to) {
        List<long[]> spans = new ArrayList<long[]>();
        long[] last = null;
        for (ClipStore.Clip c : store.between(from, to)) {
            long k = c.kept ? 1 : 0;
            if (last != null && last[2] == k && last[3] == c.rot && Math.abs(c.start - last[1]) < 1500) last[1] = c.end;
            else spans.add(last = new long[] {c.start, c.end, k, c.rot});
        }
        StringBuilder s = new StringBuilder("{\"spans\":[");
        for (long[] x : spans) {
            if (s.length() > 10) s.append(',');
            s.append('[').append(x[0]).append(',').append(x[1]).append(',').append(x[2]).append(',').append(x[3]).append(']');
        }
        return s.append("]}").toString();
    }

    private String clips(long from, long to) {
        StringBuilder s = new StringBuilder("{\"clips\":[");
        boolean any = false;
        for (ClipStore.Clip c : store.between(from, to)) {
            if (!c.kept || c.end == c.start) continue;
            s.append(any ? "," : "").append("[").append(c.start).append(',').append(c.end).append(',').append(c.bytes())
                    .append(',').append(c.isOpen() ? 1 : 0).append(']');
            any = true;
        }
        return s.append("]}").toString();
    }

    /**
     * Endless footage from a moment onwards, or live. Each message is: type (1 byte), clip start in wall-clock
     * milliseconds (8), length (4), data. Type 1 is a clip header, with its quarter turns in the upper four bits,
     * 2 is a fragment and 3 a keep-alive.
     */
    private void stream(Req r, OutputStream out) throws IOException, InterruptedException {
        long from = r.num("from", 0);
        boolean live = from == 0, saver = r.num("saver", 0) == 1;
        head(out, 200, "application/octet-stream", -1);
        ClipStore.Cursor cur = store.new Cursor(live ? Long.MAX_VALUE : from);
        long sentHeader = -1;
        while (!closed) {
            Mp4.Frag g = cur.read(4000);
            if (g == null) {
                message(out, 3, 0, new byte[0]);
                continue;
            }
            if (live && store.newest() - cur.clip.wallOf(g) > 8000) {      // slow connection: skip ahead, stay live
                cur.seekLive();
                continue;
            }
            byte[] b, init;
            try {
                init = cur.clip.index().init;
                b = ClipStore.bytesOf(cur.clip, g);
            } catch (IOException overwritten) {
                continue;
            }
            if (cur.clip.start != sentHeader) {
                sentHeader = cur.clip.start;
                message(out, 1 | cur.clip.rot / 90 << 4, sentHeader, Mp4.unturned(init));
            }
            // A picture is sent at once and stays up for as long as needed: the next one cuts it short.
            if (!saver) message(out, 2, sentHeader, b);
            else if (g.key) message(out, 2, sentHeader, Mp4.still(b, g, 8L * Mp4.TIMESCALE));
        }
    }

    private static void message(OutputStream out, int type, long at, byte[] b) throws IOException {
        out.write(new Mp4.Buf().u8(type).u64(at).u32(b.length).toByteArray());
        out.write(b);
        out.flush();
    }

    private void export(Req r, OutputStream out) throws IOException {
        long from = r.num("from", 0), to = r.num("to", 0);
        if (to <= from || to - from > 2 * 3600 * 1000L) {
            text(out, 404, "Choose up to 2 hours of footage.");
            return;
        }
        Mp4.Export x = store.export(from, to);
        try {
            send(x, from, out);
        } finally {
            x.close();
        }
    }

    private void send(Mp4.Export x, long from, OutputStream out) throws IOException {
        if (x.isEmpty()) {
            text(out, 404, "There is no footage for that time.");
            return;
        }
        long len = x.prepare();
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd HH-mm-ss", Locale.US);
        String name = (set.name().replaceAll("[^A-Za-z0-9 _-]", "").trim() + " " + f.format(new Date(from))).trim() + ".mp4";
        head(out, 200, "video/mp4", len, "Content-Disposition: attachment; filename=\"" + name + "\"");
        x.write(out);
    }

    /** HTTP Live Streaming, for iPhones, which cannot play the stream above. */
    private void hls(Req r, OutputStream out) throws IOException {
        if (r.path.equals("/hls/init.mp4") || r.path.equals("/hls/part.m4s")) {
            ClipStore.Clip c = store.byStart(r.num("c", 0));
            byte[] b = null;
            if (c != null) {
                Mp4.Index ix = c.index();
                int i = (int) r.num("i", 0), n;
                synchronized (store) { n = ix.frags.size(); }
                if (r.path.endsWith("mp4")) {
                    b = Mp4.unturned(ix.init);
                } else if (i >= 0 && i < n) {
                    ByteArrayOutputStream part = new ByteArrayOutputStream();
                    do part.write(ClipStore.bytesOf(c, ix.frags.get(i))); while (++i < n && !ix.frags.get(i).key);
                    b = part.toByteArray();
                }
            }
            if (b == null) {
                text(out, 404, "Not found");
                return;
            }
            head(out, 200, "video/mp4", b.length);
            out.write(b);
            return;
        }
        long from = r.num("from", 0);
        boolean live = from == 0;
        long newest = store.newest(), start = live ? newest - 20000 : from, stop = live ? Long.MAX_VALUE : from + 600000;
        List<String> lines = new ArrayList<String>();
        double longest = 1;
        long sequence = -1, skipped = 0;
        ClipStore.Clip prev = null;
        for (ClipStore.Clip c : store.between(start, stop)) {
            if (live && c.number == 0) continue;
            Mp4.Index ix;
            try { ix = c.index(); } catch (IOException gone) { continue; }
            int n;
            synchronized (store) { n = ix.frags.size(); }
            int number = -1;
            for (int i = 0, end; i < n; i = end) {              // one part per key frame
                Mp4.Frag g = ix.frags.get(i);
                long ticks = g.dur;
                for (end = i + 1; end < n && !ix.frags.get(end).key; end++) ticks += ix.frags.get(end).dur;
                number++;
                if (end == n && c.isOpen()) break;              // still growing
                long w = c.wallOf(g);
                double d = ticks / (double) Mp4.TIMESCALE;
                if (w + d * 1000 <= start || w >= stop) continue;
                if (sequence < 0) {
                    sequence = c.firstFragment + number;
                    skipped = c.number;
                }
                if (c != prev) {
                    if (prev != null) lines.add("#EXT-X-DISCONTINUITY");
                    lines.add("#EXT-X-MAP:URI=\"init.mp4?c=" + c.start + "\"");
                    lines.add("#EXT-X-PROGRAM-DATE-TIME:" + iso(w));
                    prev = c;
                }
                longest = Math.max(longest, d);
                lines.add(String.format(Locale.US, "#EXTINF:%.3f,", d));
                lines.add("part.m4s?c=" + c.start + "&i=" + i);
            }
        }
        StringBuilder s = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-INDEPENDENT-SEGMENTS\n#EXT-X-TARGETDURATION:")
                .append((int) Math.ceil(longest)).append("\n#EXT-X-MEDIA-SEQUENCE:").append(live ? Math.max(0, sequence) : 0).append('\n');
        if (live) s.append("#EXT-X-DISCONTINUITY-SEQUENCE:").append(skipped).append('\n');
        if (!live) s.append("#EXT-X-PLAYLIST-TYPE:VOD\n");
        for (String l : lines) s.append(l).append('\n');
        // Players start an unfinished list at its newest end, so past footage is always sent as a finished list.
        // The page asks for the next one when it runs out.
        if (!live) s.append("#EXT-X-ENDLIST\n");
        byte[] b = s.toString().getBytes("UTF-8");
        head(out, 200, "application/vnd.apple.mpegurl", b.length);
        out.write(b);
    }

    private static String iso(long ms) {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return f.format(new Date(ms));
    }
}
