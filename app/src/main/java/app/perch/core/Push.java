package app.perch.core;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.math.BigInteger;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Notifications to browsers whose page is closed, sent straight from the phone through each browser maker's push
 * service (the Web Push standard: RFC 8291 and 8292). The contents are encrypted for the receiving browser alone.
 */
public final class Push {
    private static final int MOST = 20;

    static final class Target {
        String endpoint;
        byte[] key, auth;
    }

    private final File file;
    private final Settings set;
    private final SecureRandom random = new SecureRandom();
    private final List<Target> targets = new ArrayList<Target>();
    private PrivateKey priv;
    private byte[] pub;

    public Push(File file, Settings set) {
        this.file = file;
        this.set = set;
        try {
            BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(file), "UTF-8"));
            try {
                String[] k = r.readLine().split(" ");
                priv = KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(decode(k[0])));
                pub = decode(k[1]);
                for (String l; (l = r.readLine()) != null; ) {
                    String[] p = l.split(" ");
                    if (p.length == 3) add(p[0], p[1], p[2]);
                }
            } finally {
                r.close();
            }
        } catch (Exception firstRun) {
            try {
                KeyPair k = pair();
                priv = k.getPrivate();
                pub = point((ECPublicKey) k.getPublic());
                save();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }

    private synchronized void save() throws IOException {
        StringBuilder s = new StringBuilder(encode(priv.getEncoded())).append(' ').append(encode(pub)).append('\n');
        for (Target t : targets) s.append(t.endpoint).append(' ').append(encode(t.key)).append(' ').append(encode(t.auth)).append('\n');
        File tmp = new File(file.getPath() + ".tmp");
        FileOutputStream o = new FileOutputStream(tmp);
        try { o.write(s.toString().getBytes("UTF-8")); } finally { o.close(); }
        tmp.renameTo(file);
    }

    /** Public key a browser needs to subscribe. */
    public String key() { return encode(pub); }

    public synchronized int count() { return targets.size(); }

    /** Only the push services of the browser makers, so this cannot be used to make the phone call other addresses. */
    static boolean known(String endpoint) {
        try {
            URL u = new URL(endpoint);
            String h = u.getHost();
            return u.getProtocol().equals("https") && u.getPort() < 0 && endpoint.length() < 1000 && endpoint.matches("[!-~]+")
                    && (h.equals("fcm.googleapis.com") || h.equals("updates.push.services.mozilla.com") || h.endsWith(".push.services.mozilla.com")
                    || h.endsWith(".push.apple.com") || h.endsWith(".notify.windows.com"));
        } catch (IOException e) {
            return false;
        }
    }

    private boolean add(String endpoint, String key, String auth) {
        Target t = new Target();
        try {
            t.key = decode(key);
            t.auth = decode(auth);
        } catch (RuntimeException e) {
            return false;
        }
        if (!known(endpoint) || t.key.length != 65 || t.key[0] != 4 || t.auth.length != 16) return false;
        t.endpoint = endpoint;
        remove(endpoint);
        targets.add(t);
        while (targets.size() > MOST) targets.remove(0);
        return true;
    }

    public synchronized boolean subscribe(String endpoint, String key, String auth) {
        if (endpoint == null || key == null || auth == null || !add(endpoint, key, auth)) return false;
        try { save(); } catch (IOException e) { return false; }
        return true;
    }

    private void remove(String endpoint) {
        for (int i = targets.size() - 1; i >= 0; i--) if (targets.get(i).endpoint.equals(endpoint)) targets.remove(i);
    }

    public synchronized void unsubscribe(String endpoint) {
        remove(endpoint);
        try { save(); } catch (IOException ignored) { }
    }

    /** Sends to every device. Slow, so call from a background thread. Returns how many services accepted it. */
    public int send(String json) {
        List<Target> to;
        synchronized (this) { to = new ArrayList<Target>(targets); }
        int ok = 0;
        for (Target t : to) {
            for (int attempt = 0; attempt < 3; attempt++) {
                try {
                    int code = post(t, json.getBytes("UTF-8"));
                    if (code == 404 || code == 410) unsubscribe(t.endpoint);        // the person turned alerts off
                    if (code >= 200 && code < 300) ok++;
                    if (code < 500 && code != 429) break;
                } catch (Exception e) {
                    // no internet for a moment: try again
                }
                try { Thread.sleep(3000L << attempt); } catch (InterruptedException e) { return ok; }
            }
        }
        return ok;
    }

    private int post(Target t, byte[] data) throws Exception {
        byte[] body = seal(t, data);
        URL u = new URL(t.endpoint);
        HttpURLConnection c = (HttpURLConnection) u.openConnection();
        c.setInstanceFollowRedirects(false);
        c.setConnectTimeout(15000);
        c.setReadTimeout(15000);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("TTL", "3600");
        c.setRequestProperty("Urgency", "high");
        c.setRequestProperty("Content-Encoding", "aes128gcm");
        c.setRequestProperty("Content-Type", "application/octet-stream");
        c.setRequestProperty("Authorization", vapid("https://" + u.getHost(), System.currentTimeMillis()));
        c.setFixedLengthStreamingMode(body.length);
        try {
            c.getOutputStream().write(body);
            return c.getResponseCode();
        } finally {
            c.disconnect();
        }
    }

    // ---- The two standards -----------------------------------------------------------------------------------

    String vapid(String audience, long now) throws Exception {
        String contact = set.relayUrl().isEmpty() ? "mailto:perch@example.com" : set.relayUrl();
        String s = encode("{\"typ\":\"JWT\",\"alg\":\"ES256\"}".getBytes("UTF-8")) + "."
                + encode(("{\"aud\":\"" + audience + "\",\"exp\":" + (now / 1000 + 43000) + ",\"sub\":\"" + contact + "\"}").getBytes("UTF-8"));
        Signature sig = Signature.getInstance("SHA256withECDSA");
        sig.initSign(priv);
        sig.update(s.getBytes("UTF-8"));
        byte[] der = sig.sign(), raw = new byte[64];
        int p = 2;                                       // SEQUENCE { INTEGER r, INTEGER s }
        for (int i = 0; i < 2; i++) {
            int len = der[p + 1];
            byte[] n = new BigInteger(Arrays.copyOfRange(der, p + 2, p + 2 + len)).toByteArray();
            int skip = Math.max(0, n.length - 32);
            System.arraycopy(n, skip, raw, 32 * (i + 1) - (n.length - skip), n.length - skip);
            p += 2 + len;
        }
        return "vapid t=" + s + "." + encode(raw) + ", k=" + encode(pub);
    }

    byte[] seal(Target t, byte[] data) throws Exception {
        KeyPair mine = pair();
        byte[] me = point((ECPublicKey) mine.getPublic()), salt = new byte[16];
        random.nextBytes(salt);
        ECParameterSpec curve = ((ECPublicKey) mine.getPublic()).getParams();
        ECPoint their = new ECPoint(new BigInteger(1, Arrays.copyOfRange(t.key, 1, 33)), new BigInteger(1, Arrays.copyOfRange(t.key, 33, 65)));
        KeyAgreement a = KeyAgreement.getInstance("ECDH");
        a.init(mine.getPrivate());
        a.doPhase(KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(their, curve)), true);
        byte[] base = mac(mac(t.auth, a.generateSecret()), join("WebPush: info\0".getBytes("UTF-8"), t.key, me, new byte[] {1}));
        byte[] prk = mac(salt, base);
        byte[] cek = Arrays.copyOf(mac(prk, "Content-Encoding: aes128gcm\0\1".getBytes("UTF-8")), 16);
        byte[] nonce = Arrays.copyOf(mac(prk, "Content-Encoding: nonce\0\1".getBytes("UTF-8")), 12);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(cek, "AES"), new GCMParameterSpec(128, nonce));
        return join(salt, new byte[] {0, 0, 16, 0, 65}, me, c.doFinal(join(data, new byte[] {2})));
    }

    private static KeyPair pair() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        return g.generateKeyPair();
    }

    private static byte[] point(ECPublicKey k) {
        byte[] o = new byte[65];
        o[0] = 4;
        BigInteger[] xy = {k.getW().getAffineX(), k.getW().getAffineY()};
        for (int i = 0; i < 2; i++) {
            byte[] n = xy[i].toByteArray();
            int skip = Math.max(0, n.length - 32);
            System.arraycopy(n, skip, o, 1 + 32 * (i + 1) - (n.length - skip), n.length - skip);
        }
        return o;
    }

    private static byte[] mac(byte[] key, byte[] data) throws Exception {
        Mac m = Mac.getInstance("HmacSHA256");
        m.init(new SecretKeySpec(key, "HmacSHA256"));
        return m.doFinal(data);
    }

    private static byte[] join(byte[]... all) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] b : all) o.write(b, 0, b.length);
        return o.toByteArray();
    }

    static String encode(byte[] b) { return Relay.base64(b).replace("=", "").replace('+', '-').replace('/', '_'); }

    static byte[] decode(String s) {
        String a = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        int v = 0, bits = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '=') break;
            int d = a.indexOf(c == '+' ? '-' : c == '/' ? '_' : c);
            if (d < 0) throw new IllegalArgumentException();
            v = v << 6 | d;
            bits += 6;
            if (bits >= 8) {
                bits -= 8;
                o.write(v >> bits);
            }
        }
        return o.toByteArray();
    }
}
