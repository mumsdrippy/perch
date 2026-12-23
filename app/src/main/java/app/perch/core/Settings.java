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
        save();
    }

    private String digits() { return String.format(java.util.Locale.US, "%06d", random.nextInt(1000000)); }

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
            else if (k.equals("record") || k.equals("away")) ok = in(n, 0, 1);
            else if (k.equals("clip")) ok = in(n, 1, 2, 5, 10, 15, 30, 60);
            else if (k.equals("pause")) ok = in(n, 0, 1, 2, 5, 10, 15, 30, 60);
            else if (k.equals("limit")) ok = n >= 512 && n <= 2048 * 1024;
            else ok = false;
            if (ok) p.setProperty(k, v);
        }
        save();
    }
}
