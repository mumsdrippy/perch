package app.perch.core;

import java.io.*;
import java.net.*;
import javax.net.ssl.*;

/** Prints a sealed message and signature for checking with another implementation, and tries relay certificates. */
public final class PushTest {
    public static void main(String[] a) throws Exception {
        File d = java.nio.file.Files.createTempDirectory("push").toFile();
        Settings s = new Settings(new File(d, "s"));
        Push p = new Push(new File(d, "p"), s);
        Push again = new Push(new File(d, "p"), s);
        Push.Target t = new Push.Target();
        t.key = Push.decode(a[0]);
        t.auth = Push.decode(a[1]);
        for (int i = 0; i < 40; i++) System.out.println(Push.encode(again.seal(t, ("Khaki clothing \u2713 " + i).getBytes("UTF-8"))) + " " + again.vapid("https://fcm.googleapis.com", System.currentTimeMillis()));
        System.err.println("key kept: " + p.key().equals(again.key()));
        java.lang.reflect.Method open = Relay.class.getDeclaredMethod("open", URI.class);
        open.setAccessible(true);
        sun.misc.Unsafe u; java.lang.reflect.Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe"); f.setAccessible(true); u = (sun.misc.Unsafe) f.get(null);
        Object relay = u.allocateInstance(Relay.class);
        for (String url : new String[] {"https://good.localtest:9443", "https://a.wild.localtest:9443", "https://bad.localtest:9443", "http://good.localtest:9443"}) {
            try { ((Socket) open.invoke(relay, URI.create(url))).close(); System.err.println(url + " accepted"); }
            catch (java.lang.reflect.InvocationTargetException e) { System.err.println(url + " refused: " + e.getCause().getMessage()); }
        }
    }
}
