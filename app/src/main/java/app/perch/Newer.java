package app.perch;

import android.app.Notification;
import android.app.NotificationManager;
import android.content.Context;

/** Calls that need a newer Android than the oldest one supported, made by name so the app builds against either. */
final class Newer {
    private Newer() {}

    /** Notification channels, Android 8 and later. */
    static Notification.Builder channelBuilder(Context c, String id, String name) {
        try {
            Class<?> ch = Class.forName("android.app.NotificationChannel");
            Object channel = ch.getConstructor(String.class, CharSequence.class, int.class).newInstance(id, name, 2);   // IMPORTANCE_LOW
            ch.getMethod("setShowBadge", boolean.class).invoke(channel, false);
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            NotificationManager.class.getMethod("createNotificationChannel", ch).invoke(nm, channel);
            return Notification.Builder.class.getConstructor(Context.class, String.class).newInstance(c, id);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static void startForegroundService(Context c, android.content.Intent i) {
        try {
            Context.class.getMethod("startForegroundService", android.content.Intent.class).invoke(c, i);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
