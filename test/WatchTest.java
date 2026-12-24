package app.perch.core;

import java.io.*;
import java.nio.file.*;
import java.util.*;

/** Feeds raw I420 pictures to Watch, 400 ms apart, and prints what it noted. */
public final class WatchTest {
    public static void main(String[] a) throws Exception {
        final int w = Integer.parseInt(a[1]), h = Integer.parseInt(a[2]);
        for (int k = 5; k < a.length; k++) {
            File dir = Files.createTempDirectory("watch").toFile();
            Settings set = new Settings(new File(dir, "s"));
            Map<String, String> m = new HashMap<String, String>();
            m.put("zone", a[3]); m.put("watch", "1"); m.put("alert", "khaki");
            set.update(m);
            Events ev = new Events(new File(dir, "e"), set);
            Device d = (Device) java.lang.reflect.Proxy.newProxyInstance(WatchTest.class.getClassLoader(), new Class<?>[] {Device.class}, new java.lang.reflect.InvocationHandler() {
                public Object invoke(Object p, java.lang.reflect.Method q, Object[] v) throws Throwable { return q.getName().equals("jpeg") ? jpeg((int[]) v[0], (Integer) v[1], (Integer) v[2]) : null; }
            });
            Watch watch = new Watch(new PersonNet(new FileInputStream(a[0])), set, ev, d);
            DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(a[k]), 1 << 20));
            Watch.Picture p = new Watch.Picture();
            p.w = w; p.h = h; p.y = new byte[w * h]; p.u = new byte[w * h / 4]; p.v = new byte[w * h / 4];
            long t = 1766466000000L, t0 = t;
            try { while (true) { in.readFully(p.y); in.readFully(p.u); in.readFully(p.v); watch.look(p, Integer.parseInt(a[4]), t); t += 400; } } catch (EOFException end) { }
            StringBuilder s = new StringBuilder(new File(a[k]).getName());
            for (Events.Event e : ev.between(0, Long.MAX_VALUE)) {
                s.append(String.format("  [%.1fs %s]", (e.moment() - t0) / 1000.0, e.khaki ? "KHAKI" : "person"));
                try { Files.write(Paths.get(a[k] + ".jpg"), ev.photoOf(e.time)); } catch (IOException none) { }
            }
            System.out.println(s);
        }
    }
    static byte[] jpeg(int[] px, int w, int h) throws IOException {
        java.awt.image.BufferedImage i = new java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB);
        i.setRGB(0, 0, w, h, px, 0, w);
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        javax.imageio.ImageIO.write(i, "jpg", o);
        return o.toByteArray();
    }
}
