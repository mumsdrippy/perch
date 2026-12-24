package app.perch.core;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.List;

/** The people seen in the watched area: a time, whether they wore khaki, and a photo. Newest 1000 are kept. */
public final class Events {
    public static final class Event {
        public final long time;
        /** When khaki was first seen, or 0. */
        public volatile long khakiAt;
        public volatile boolean khaki;
        /** Whether this one was worth an alert under the settings of that moment. */
        public volatile boolean alert;
        volatile int photo;
        private Event(long time) { this.time = time; }
        /** The moment to show for it. */
        public long moment() { return khaki ? khakiAt : time; }
    }

    interface Listener { void alert(Event e); }

    private static final int MOST = 1000;
    private final File dir, list;
    private final Settings set;
    private final ArrayList<Event> all = new ArrayList<Event>();
    private Listener listener;

    public Events(File dir, Settings set) {
        this.dir = dir;
        this.set = set;
        list = new File(dir, "list");
        dir.mkdirs();
        try {
            BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(list), "UTF-8"));
            try {
                for (String l; (l = r.readLine()) != null; ) {
                    String[] p = l.split(" ");
                    try {
                        Event e = new Event(Long.parseLong(p[0]));
                        e.khakiAt = Long.parseLong(p[1]);
                        e.khaki = e.khakiAt != 0;
                        e.alert = p[2].equals("1");
                        all.add(e);
                    } catch (RuntimeException torn) { }
                }
            } finally {
                r.close();
            }
        } catch (IOException none) { }
    }

    void listen(Listener l) { listener = l; }

    private void save() {
        StringBuilder s = new StringBuilder();
        for (Event e : all) s.append(e.time).append(' ').append(e.khakiAt).append(' ').append(e.alert ? 1 : 0).append('\n');
        write(list, s.toString().getBytes());
    }

    private static void write(File f, byte[] b) {
        File tmp = new File(f.getPath() + ".tmp");
        try {
            FileOutputStream o = new FileOutputStream(tmp);
            try { o.write(b); } finally { o.close(); }
            tmp.renameTo(f);
        } catch (IOException ignored) { }
    }

    synchronized Event begin(long time) {
        if (!all.isEmpty() && time <= all.get(all.size() - 1).time) time = all.get(all.size() - 1).time + 1;
        Event e = new Event(time);
        all.add(e);
        while (all.size() > MOST) new File(dir, all.remove(0).time + ".jpg").delete();
        save();
        return e;
    }

    synchronized void photo(Event e, byte[] jpeg) {
        write(new File(dir, e.time + ".jpg"), jpeg);
        e.photo++;
    }

    synchronized void khaki(Event e, long at) {
        e.khakiAt = Math.max(at, e.time);
        e.khaki = true;
        save();
    }

    /** Decides, once the photo and colour are in, whether to raise an alert. */
    void settle(Event e) {
        synchronized (this) {
            if (e.alert || !(e.khaki || set.alertAnyone())) return;
            e.alert = true;
            save();
        }
        if (listener != null) listener.alert(e);
    }

    public synchronized List<Event> between(long from, long to) {
        List<Event> out = new ArrayList<Event>();
        for (Event e : all) if (e.moment() >= from && e.moment() < to) out.add(e);
        return out;
    }

    public synchronized Event lastAlert() {
        for (int i = all.size() - 1; i >= 0; i--) if (all.get(i).alert) return all.get(i);
        return null;
    }

    byte[] photoOf(long time) throws IOException {
        RandomAccessFile r = new RandomAccessFile(new File(dir, time + ".jpg"), "r");
        try {
            byte[] b = new byte[(int) r.length()];
            r.readFully(b);
            return b;
        } finally {
            r.close();
        }
    }
}
