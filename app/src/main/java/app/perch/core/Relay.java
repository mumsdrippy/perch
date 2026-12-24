package app.perch.core;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.security.SecureRandom;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Keeps one connection open to the owner's relay on the internet and answers the requests that come down it, so the
 * camera can be watched from anywhere without opening anything on the home router. See relay/src/index.js.
 */
public final class Relay {
    private static final int REQUEST = 1, CANCEL = 2, CREDIT = 3, DATA = 1, END = 2;
    /** How much an answer may run ahead of the browser. Small, so live video stays live on a slow connection. */
    private static final int WINDOW = 384 * 1024;
    private static final int CHUNK = 60000;

    private final Settings set;
    private final Server server;
    private final Thread thread;
    private final SecureRandom random = new SecureRandom();
    private final ExecutorService pool = new ThreadPoolExecutor(0, 32, 20, TimeUnit.SECONDS, new SynchronousQueue<Runnable>());
    private final Map<Integer, Answer> answers = new ConcurrentHashMap<Integer, Answer>();
    private volatile Socket socket;
    private OutputStream out;
    private volatile boolean closed;
    private volatile String status = "off";

    /** Lets tests use a relay on this computer without a certificate. */
    static boolean allowPlain;

    public Relay(Settings set, Server server) {
        this.set = set;
        this.server = server;
        thread = new Thread("perch-relay") { @Override public void run() { loop(); } };
        thread.start();
    }

    /** "off", "connecting", "connected", "taken" by another phone, "missing" when there is no relay there, or "offline". */
    public String status() { return status; }

    /** Address changed: drop the old connection and use the new one now. */
    public void changed() {
        drop();
        thread.interrupt();
    }

    public void close() {
        closed = true;
        thread.interrupt();
        pool.shutdownNow();
        new Thread("perch-hangup") { @Override public void run() { drop(); } }.start();     // may touch the network
    }

    private void drop() {
        Socket s = socket;
        if (s != null) try { s.close(); } catch (IOException ignored) { }
    }

    private void loop() {
        long wait = 2000;
        while (!closed) {
            String url = set.relayUrl();
            try {
                if (url.isEmpty()) {
                    status = "off";
                    Thread.sleep(3600000);
                    continue;
                }
                status = status.equals("connected") ? "connecting" : status.equals("off") ? "connecting" : status;
                long began = System.nanoTime();
                try {
                    talk(url);
                } catch (IOException | RuntimeException e) {
                    if (status.equals("connected") || status.equals("connecting")) status = "offline";
                }
                for (Answer a : answers.values()) a.cancel();
                answers.clear();
                if (System.nanoTime() - began > 60000000000L) wait = 2000;       // it had been working
                Thread.sleep(wait);
                wait = Math.min(status.equals("taken") || status.equals("missing") ? 300000 : 60000, wait * 2);
            } catch (InterruptedException wake) {
                wait = 2000;
                status = "connecting";
            }
        }
    }

    private Socket open(URI u) throws IOException {
        boolean tls = "https".equals(u.getScheme());
        if (!tls && !allowPlain) throw new IOException("not secure");
        int port = u.getPort() > 0 ? u.getPort() : tls ? 443 : 80;
        Socket plain = new Socket();
        plain.connect(new InetSocketAddress(u.getHost(), port), 15000);
        if (!tls) return plain;
        SSLSocket s = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault()).createSocket(plain, u.getHost(), port, true);
        s.setSoTimeout(15000);
        s.startHandshake();
        // Java does not compare the certificate with the name by itself.
        if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(u.getHost(), s.getSession())
                && !matches(u.getHost(), s)) {
            s.close();
            throw new IOException("certificate is for another address");
        }
        return s;
    }

    /** Checks the certificate's names, for systems whose default verifier refuses everything. */
    private static boolean matches(String host, SSLSocket s) {
        try {
            java.security.cert.X509Certificate c = (java.security.cert.X509Certificate) s.getSession().getPeerCertificates()[0];
            if (c.getSubjectAlternativeNames() == null) return false;
            for (java.util.List<?> n : c.getSubjectAlternativeNames()) {
                if (!Integer.valueOf(2).equals(n.get(0))) continue;
                String name = String.valueOf(n.get(1)).toLowerCase(java.util.Locale.US);
                if (name.equals(host)) return true;
                int dot = host.indexOf('.');
                if (name.startsWith("*.") && dot > 0 && name.substring(1).equals(host.substring(dot))) return true;
            }
        } catch (Exception ignored) { }
        return false;
    }

    private static String line(InputStream in) throws IOException {
        StringBuilder s = new StringBuilder();
        for (int c; (c = in.read()) != '\n'; ) {
            if (c < 0 || s.length() > 8192) throw new IOException("closed");
            if (c != '\r') s.append((char) c);
        }
        return s.toString();
    }

    private void talk(String url) throws IOException {
        URI u = URI.create(url);
        Socket s = open(u);
        socket = s;
        try {
            s.setTcpNoDelay(true);
            s.setSoTimeout(15000);
            DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 32768));
            OutputStream o = new BufferedOutputStream(s.getOutputStream(), 65536);
            byte[] nonce = new byte[16];
            random.nextBytes(nonce);
            String host = u.getHost() + (u.getPort() > 0 ? ":" + u.getPort() : "");
            o.write(Mp4.ascii("GET /camera HTTP/1.1\r\nHost: " + host + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                    + "Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: " + base64(nonce) + "\r\nAuthorization: Bearer " + set.relayKey()
                    + "\r\nUser-Agent: Perch\r\n\r\n"));
            o.flush();
            String[] first = line(in).split(" ");
            while (!line(in).isEmpty()) { }
            String code = first.length > 1 ? first[1] : "";
            if (!code.equals("101")) {
                status = code.equals("403") ? "taken" : code.equals("404") ? "missing" : "offline";
                throw new IOException("refused " + code);
            }
            synchronized (this) { out = o; }
            status = "connected";
            s.setSoTimeout(25000);
            boolean asked = false;
            java.io.ByteArrayOutputStream whole = new java.io.ByteArrayOutputStream();
            while (true) {
                int b0;
                try {
                    b0 = in.readUnsignedByte();
                } catch (java.net.SocketTimeoutException quiet) {
                    if (asked) throw quiet;                 // no answer to the last ping either
                    send(9, new byte[0], 0);
                    asked = true;
                    continue;
                }
                asked = false;
                int b1 = in.readUnsignedByte();
                long len = b1 & 127;
                if (len == 126) len = in.readUnsignedShort();
                else if (len == 127) len = in.readLong();
                if (len < 0 || len > 1 << 20 || (b1 & 128) != 0) throw new IOException("bad frame");
                byte[] data = new byte[(int) len];
                in.readFully(data);
                int op = b0 & 15;
                if (op == 8) throw new IOException("closed by relay");
                if (op == 9) { send(10, data, data.length); continue; }
                if (op == 10) continue;
                whole.write(data, 0, data.length);
                if ((b0 & 128) == 0) continue;
                byte[] m = whole.toByteArray();
                whole.reset();
                if (m.length >= 5) received(m);
            }
        } finally {
            synchronized (this) { out = null; }
            try { s.close(); } catch (IOException ignored) { }
        }
    }

    private void received(byte[] m) {
        final int id = Mp4.i32(m, 1);
        if (m[0] == CREDIT && m.length >= 9) {
            Answer a = answers.get(id);
            if (a != null) a.credit(Mp4.i32(m, 5));
        } else if (m[0] == CANCEL) {
            Answer a = answers.remove(id);
            if (a != null) a.cancel();
        } else if (m[0] == REQUEST) {
            final byte[] q = new byte[m.length - 5];
            System.arraycopy(m, 5, q, 0, q.length);
            final Answer a = new Answer(id);
            answers.put(id, a);
            try {
                pool.execute(new Runnable() {
                    @Override public void run() {
                        try {
                            server.answer(new ByteArrayInputStream(q), a);
                        } catch (Exception gone) {
                            // the browser left, or the connection dropped
                        } finally {
                            answers.remove(id);
                            a.end();
                        }
                    }
                });
            } catch (RejectedExecutionException full) {
                answers.remove(id);
                a.end();
            }
        }
    }

    /** One answer on its way to a browser. Waits when the browser has not kept up. */
    private final class Answer extends OutputStream {
        private final int id;
        private int room = WINDOW;
        private boolean cancelled;

        Answer(int id) { this.id = id; }

        synchronized void credit(int n) { room += n; notifyAll(); }
        synchronized void cancel() { cancelled = true; notifyAll(); }

        @Override public void write(int b) throws IOException { write(new byte[] {(byte) b}, 0, 1); }

        @Override public void write(byte[] b, int off, int len) throws IOException {
            while (len > 0) {
                int n;
                synchronized (this) {
                    while (room <= 0 && !cancelled) {
                        try { wait(); } catch (InterruptedException e) { throw new IOException("stopped"); }
                    }
                    if (cancelled) throw new IOException("cancelled");
                    n = Math.min(Math.min(len, room), CHUNK);
                    room -= n;
                }
                byte[] m = new byte[n + 5];
                m[0] = DATA;
                put(m, id);
                System.arraycopy(b, off, m, 5, n);
                send(2, m, m.length);
                off += n;
                len -= n;
            }
        }

        void end() {
            synchronized (this) { if (cancelled) return; }
            byte[] m = new byte[5];
            m[0] = END;
            put(m, id);
            try { send(2, m, 5); } catch (IOException ignored) { }
        }
    }

    private static void put(byte[] m, int v) {
        for (int i = 0; i < 4; i++) m[1 + i] = (byte) (v >> (24 - 8 * i));
    }

    /** Sends one masked frame, as the WebSocket standard requires from this side. */
    private void send(int op, byte[] d, int len) throws IOException {
        byte[] f = new byte[len + 14];
        int p = 0;
        f[p++] = (byte) (0x80 | op);
        if (len < 126) {
            f[p++] = (byte) (0x80 | len);
        } else if (len < 65536) {
            f[p++] = (byte) (0x80 | 126);
            f[p++] = (byte) (len >> 8);
            f[p++] = (byte) len;
        } else {
            throw new IOException("frame too long");
        }
        int mask = random.nextInt(), at = p;
        for (int i = 0; i < 4; i++) f[p++] = (byte) (mask >> (24 - 8 * i));
        for (int i = 0; i < len; i++) f[p + i] = (byte) (d[i] ^ f[at + (i & 3)]);
        synchronized (this) {
            if (out == null) throw new IOException("not connected");
            out.write(f, 0, p + len);
            out.flush();
        }
    }

    static String base64(byte[] b) {
        String a = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < b.length; i += 3) {
            int v = (b[i] & 255) << 16 | (i + 1 < b.length ? (b[i + 1] & 255) << 8 : 0) | (i + 2 < b.length ? b[i + 2] & 255 : 0);
            s.append(a.charAt(v >> 18)).append(a.charAt(v >> 12 & 63)).append(i + 1 < b.length ? a.charAt(v >> 6 & 63) : '=')
                    .append(i + 2 < b.length ? a.charAt(v & 63) : '=');
        }
        return s.toString();
    }
}
