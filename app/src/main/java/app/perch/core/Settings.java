package app.perch.core;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.security.SecureRandom;
import java.util.Map;
import java.util.Properties;

/** User choices, saved to a small file. Every value is checked here, so nothing else has to. */
public final class Settings {
    private final File file;
    private final Properties p = new Properties();
    private final SecureRandom random = new SecureRandom();

    public Settings(File file) {
        this.file = file;
        try {
            FileInputStream in = new FileInputStream(file);
            try { p.load(in); } finally { in.close(); }
        } catch (IOException firstRun) { }
        if (p.getProperty("secret") == null) p.setProperty("secret", hex(32));
        if (p.getProperty("pin") == null) p.setProperty("pin", digits());
        if (p.getProperty("relayKey") == null) p.setProperty("relayKey", hex(32));
        if (p.getProperty("password") == null) p.setProperty("password", letters());
        save();
    }

    private String digits() { return String.format(java.util.Locale.US, "%06d", random.nextInt(1000000)); }

    /** 12 letters and digits that are hard to misread: far too many combinations to guess. */
    private String letters() {
        String a = "abcdefghjkmnpqrstuvwxyz23456789";
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < 12; i++) s.append(i > 0 && i % 4 == 0 ? "-" : "").append(a.charAt(random.nextInt(a.length())));
        return s.toString();
    }

    String hex(int bytes) {
        byte[] b = new byte[bytes];
        random.nextBytes(b);
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(Character.forDigit(x >> 4 & 15, 16)).append(Character.forDigit(x & 15, 16));
        return s.toString();
    }

    private synchronized void save() {
        File tmp = new File(file.getPath() + ".tmp");
        try {
            FileOutputStream out = new FileOutputStream(tmp);
            try { p.store(out, null); out.getFD().sync(); } finally { out.close(); }
            tmp.renameTo(file);
        } catch (IOException ignored) { }
    }

    private int num(String k, int def) {
        try { return Integer.parseInt(p.getProperty(k)); } catch (RuntimeException e) { return def; }
    }

    public String name() { return p.getProperty("name", "Home camera"); }
    public int quality() { return num("quality", 720); }
    public int fps() { return num("fps", 15); }
    public boolean front() { return "front".equals(p.getProperty("facing")); }
    public int rotate() { return num("rotate", 0); }
    /** Focus position chosen by hand, from 0 (far) to 1 (near), or -1 for automatic. */
    public float focus() {
        try { return Math.max(-1, Math.min(1, Float.parseFloat(p.getProperty("focus", "-1")))); } catch (NumberFormatException e) { return -1; }
    }

    public void setFocus(float position) {
        p.setProperty("focus", String.valueOf(position));
        save();
    }

    /** Whether to look for people in the area. */
    public boolean watch() { return "1".equals(p.getProperty("watch")); }

    /** Alert for anyone, or only for khaki clothing. */
    public boolean alertAnyone() { return "anyone".equals(p.getProperty("alert")); }

    /** The watched area as filmed: left, top, width and height as fractions of the picture. */
    public float[] zone() {
        float[] z = {0, 0, 1, 1};
        String[] s = p.getProperty("zone", "").split(",");
        try {
            if (s.length == 4) for (int i = 0; i < 4; i++) z[i] = Float.parseFloat(s[i]);
        } catch (NumberFormatException e) { return new float[] {0, 0, 1, 1}; }
        return z;
    }

    private static boolean goodZone(String v) {
        if (!v.matches("[01](\\.\\d{1,5})?(,[01](\\.\\d{1,5})?){3}")) return false;
        String[] s = v.split(",");
        float x = Float.parseFloat(s[0]), y = Float.parseFloat(s[1]), w = Float.parseFloat(s[2]), h = Float.parseFloat(s[3]);
        return w >= .03f && h >= .03f && x + w <= 1.0005f && y + h <= 1.0005f;
    }

    /** Whether the owner's Tailscale devices may connect from outside the home network. */
    public boolean away() { return "1".equals(p.getProperty("away")); }
    public boolean record() { return !"0".equals(p.getProperty("record")); }
    public int clipMin() { return num("clip", 5); }
    public int pauseMin() { return num("pause", 0); }
    public int limitMb() { return num("limit", 5120); }
    public String pin() { return p.getProperty("pin"); }
    String secret() { return p.getProperty("secret"); }

    /** Lets tests run a day of schedule in seconds. */
    static long minute = 60000;
    long clipMs() { return clipMin() * minute; }
    long pauseMs() { return pauseMin() * minute; }
    long limitBytes() { return (long) limitMb() << 20; }

    public int bitrate() {
        int base = quality() >= 1080 ? 4000000 : quality() >= 720 ? 2000000 : 1000000;
        return fps() >= 24 ? base * 7 / 5 : base;
    }

    /** Identifies this phone to its relay. Never shown. */
    String relayKey() { return p.getProperty("relayKey"); }

    /** Address of the relay for watching from outside, or empty. */
    public String relayUrl() { return p.getProperty("relay", ""); }

    /** Password for signing in through the relay, where a PIN would be too easy to guess. */
    public String password() { return p.getProperty("password"); }

    public void newPassword() {
        p.setProperty("password", letters());
        save();
    }

    /** Takes an address as people paste it. Returns false if it is not one. */
    public boolean setRelay(String url) {
        url = url.trim().toLowerCase(java.util.Locale.US).replaceAll("/+$", "");
        if (!url.isEmpty() && !url.contains("://")) url = "https://" + url;
        if (!url.isEmpty() && !url.matches("https://([a-z0-9]([a-z0-9-]*[a-z0-9])?\\.)+[a-z]{2,}")
                && !(Relay.allowPlain && url.startsWith("http://127.0.0.1:"))) return false;
        p.setProperty("relay", url);
        save();
        return true;
    }

    public void newPin() {
        p.setProperty("pin", digits());
        save();
    }

    private static boolean in(int v, int... ok) {
        for (int o : ok) if (o == v) return true;
        return false;
    }

    /** Applies the known, valid entries and ignores the rest. */
    public void update(Map<String, String> in) {
        for (Map.Entry<String, String> e : in.entrySet()) {
            String k = e.getKey(), v = e.getValue().trim();
            int n;
            try { n = Integer.parseInt(v); } catch (NumberFormatException x) { n = -1; }
            boolean ok;
            if (k.equals("name")) {
                v = v.replaceAll("[\\p{Cntrl}]", "");
                if (v.length() > 40) v = v.substring(0, 40);
                ok = v.length() > 0;
            } else if (k.equals("quality")) ok = in(n, 480, 720, 1080);
            else if (k.equals("fps")) ok = in(n, 10, 15, 24, 30);
            else if (k.equals("facing")) ok = v.equals("back") || v.equals("front");
            else if (k.equals("rotate")) ok = in(n, 0, 90, 180, 270);
            else if (k.equals("record") || k.equals("away") || k.equals("watch")) ok = in(n, 0, 1);
            else if (k.equals("clip")) ok = in(n, 1, 2, 5, 10, 15, 30, 60);
            else if (k.equals("pause")) ok = in(n, 0, 1, 2, 5, 10, 15, 30, 60);
            else if (k.equals("alert")) ok = v.equals("khaki") || v.equals("anyone");
            else if (k.equals("zone")) ok = goodZone(v);
            else if (k.equals("limit")) ok = n >= 512 && n <= 2048 * 1024;
            else ok = false;
            if (ok && k.equals("facing") && !v.equals(p.getProperty(k, "back"))) p.setProperty("focus", "-1");    // another lens
            if (ok) p.setProperty(k, v);
        }
        save();
    }
}
