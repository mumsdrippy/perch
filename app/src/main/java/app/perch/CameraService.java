package app.perch;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;
import app.perch.core.ClipStore;
import app.perch.core.Device;
import app.perch.core.Events;
import app.perch.core.PersonNet;
import app.perch.core.Push;
import app.perch.core.Recorder;
import app.perch.core.Relay;
import app.perch.core.Server;
import app.perch.core.Settings;
import app.perch.core.Watch;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;

/** Keeps the camera, recorder and web server running with the screen off, behind a permanent notification. */
public final class CameraService extends Service implements Device {
    static final String SERVICE_TYPE = "_perchcam._tcp.";
    private static final String CHANNEL = "camera";
    /** The running camera, for the activity in the same process. */
    static volatile CameraService running;

    private Settings settings;
    private Recorder recorder;
    private CameraEngine engine;
    private Server server;
    private Relay relay;
    private PowerManager.WakeLock wake;
    private WifiManager.WifiLock wifi;
    private NsdManager nsd;
    private NsdManager.RegistrationListener announced;
    private String announcedName;

    @Override public IBinder onBind(Intent i) { return new Binder(); }

    @Override public void onCreate() {
        super.onCreate();
        settings = new Settings(new File(getFilesDir(), "settings"));
    }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        try {
            startForeground(1, notification());
        } catch (RuntimeException blocked) {            // Android 12+ refuses when nobody has the app open
            Log.w("Perch", "cannot run in the background", blocked);
            ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).notify(2,
                    notice("The camera has stopped", "Android closed Perch. Tap, then turn the camera on again.").setAutoCancel(true).build());
            stopSelf();
            return START_NOT_STICKY;
        }
        if (server != null) return START_STICKY;
        try {
            File dir = getExternalFilesDir(null);
            if (dir == null) dir = getFilesDir();
            ClipStore store = new ClipStore(new File(dir, "footage"));
            final Events events = new Events(new File(dir, "people"), settings);
            recorder = new Recorder(store, settings);
            engine = new CameraEngine(this, recorder, settings, new CameraEngine.WatchMaker() {
                @Override public Watch make() throws IOException {
                    return new Watch(new PersonNet(getAssets().open("person.bin")), settings, events, CameraService.this);
                }
            });
            server = new Server(store, recorder, settings, events, new Push(new File(getFilesDir(), "push"), settings), this, 8080);
            relay = new Relay(settings, server);
            server.use(relay);
        } catch (IOException e) {
            Log.e("Perch", "cannot start the server", e);
            stopSelf();
            return START_NOT_STICKY;
        }
        wake = ((PowerManager) getSystemService(Context.POWER_SERVICE)).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "perch:camera");
        wake.acquire();
        wifi = ((WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE))
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "perch:camera");
        wifi.acquire();
        ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).cancel(2);
        engine.start();
        announce();
        running = this;
        return START_STICKY;
    }

    @Override public void onDestroy() {
        running = null;
        withdraw();
        if (relay != null) relay.close();
        if (server != null) server.close();
        if (engine != null) engine.stop();
        if (wake != null && wake.isHeld()) wake.release();
        if (wifi != null && wifi.isHeld()) wifi.release();
        super.onDestroy();
    }

    String localUrl() { return server == null ? null : server.localUrl(); }

    private Notification notification() {
        return notice("Camera is on", "Perch is watching. Tap to open.").setOngoing(true).build();
    }

    private Notification.Builder notice(String title, String text) {
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? Newer.channelBuilder(this, CHANNEL, "Camera") : new Notification.Builder(this);
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        return b.setSmallIcon(R.drawable.ic_camera).setContentTitle(title).setContentText(text).setContentIntent(open).setShowWhen(false);
    }

    // ---- Being found on the Wi-Fi ----------------------------------------------------------------------------

    private void announce() {
        nsd = (NsdManager) getSystemService(Context.NSD_SERVICE);
        if (nsd == null) return;
        NsdServiceInfo s = new NsdServiceInfo();
        announcedName = settings.name();
        s.setServiceName(announcedName);
        s.setServiceType(SERVICE_TYPE);
        s.setPort(server.port());
        announced = new NsdManager.RegistrationListener() {
            @Override public void onServiceRegistered(NsdServiceInfo i) { }
            @Override public void onRegistrationFailed(NsdServiceInfo i, int e) { }
            @Override public void onServiceUnregistered(NsdServiceInfo i) { }
            @Override public void onUnregistrationFailed(NsdServiceInfo i, int e) { }
        };
        try { nsd.registerService(s, NsdManager.PROTOCOL_DNS_SD, announced); } catch (RuntimeException e) { announced = null; }
    }

    private void withdraw() {
        if (announced != null) try { nsd.unregisterService(announced); } catch (RuntimeException ignored) { }
        announced = null;
    }

    // ---- Device ----------------------------------------------------------------------------------------------

    @Override public Battery battery() {
        Battery b = new Battery();
        Intent i = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (i == null) return b;
        int scale = Math.max(1, i.getIntExtra(BatteryManager.EXTRA_SCALE, 100));
        b.level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) * 100 / scale;
        int p = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
        b.plug = p == 0 ? "" : p == BatteryManager.BATTERY_PLUGGED_USB ? "usb" : p == BatteryManager.BATTERY_PLUGGED_WIRELESS ? "wireless" : "charger";
        int s = i.getIntExtra(BatteryManager.EXTRA_STATUS, 0);
        b.status = s == BatteryManager.BATTERY_STATUS_CHARGING ? "charging" : s == BatteryManager.BATTERY_STATUS_FULL ? "full" : p == 0 ? "discharging" : "idle";
        int mv = i.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0);
        b.millivolts = mv > 0 && mv < 100 ? mv * 1000 : mv > 100000 ? mv / 1000 : mv;      // a few phones report V or uV
        b.temperature = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0);
        // Android sends this along but does not document it, so it may be missing. It is in microvolts.
        int c = i.getIntExtra("max_charging_voltage", 0);
        if (p != 0 && c >= 3000000 && c <= 50000000) b.chargerMillivolts = c / 1000;
        return b;
    }

    @Override public String cameraProblem() { return engine == null ? "" : engine.problem(); }
    @Override public boolean hasTorch() { return engine != null && engine.hasTorch(); }
    @Override public boolean torch() { return engine != null && engine.torch(); }
    @Override public void setTorch(boolean on) { engine.setTorch(on); }

    @Override public Focus focus() { return engine == null ? new Focus() : engine.focus(); }
    @Override public void focusAuto() { engine.focusAuto(); }
    @Override public void focusAt(float position) { engine.focusAt(position); }
    @Override public void focusOn(float x, float y) { engine.focusOn(x, y); }

    private Boolean front;
    @Override public boolean hasFrontCamera() {
        if (front == null && engine != null) front = engine.hasFront();
        return front != null && front;
    }

    @Override public void settingsChanged() {
        engine.settingsChanged();
        if (!settings.name().equals(announcedName)) {
            withdraw();
            announce();
        }
    }

    @Override public void stop() {
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override public void run() { stopSelf(); }
        });
    }

    @Override public String address() {
        String found = "";
        try {
            for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                String name = n.getName();
                boolean mobile = name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("tun") || name.startsWith("ppp") || name.startsWith("v4-");
                if (!n.isUp() || n.isLoopback() || mobile) continue;
                for (InetAddress a : Collections.list(n.getInetAddresses())) {
                    if (!(a instanceof Inet4Address) || !a.isSiteLocalAddress()) continue;
                    String url = "http://" + a.getHostAddress() + ":" + server.port();
                    if (name.startsWith("wlan")) return url;
                    found = url;
                }
            }
        } catch (Exception ignored) { }
        return found;
    }

    @Override public String watchProblem() { return engine == null ? "" : engine.watchProblem(); }

    @Override public byte[] jpeg(int[] pixels, int width, int height) {
        android.graphics.Bitmap b = android.graphics.Bitmap.createBitmap(pixels, width, height, android.graphics.Bitmap.Config.ARGB_8888);
        java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
        boolean ok = b.compress(android.graphics.Bitmap.CompressFormat.JPEG, 84, o);
        b.recycle();
        return ok ? o.toByteArray() : null;
    }

    @Override public String awayAddress() {
        try {
            for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!n.isUp()) continue;
                for (InetAddress a : Collections.list(n.getInetAddresses())) {
                    if (Server.isTailscale(n.getName(), a)) return "http://" + a.getHostAddress() + ":" + server.port();
                }
            }
        } catch (Exception ignored) { }
        return "";
    }

    @Override public InputStream asset(String name) throws IOException { return getAssets().open("web/" + name); }
}
