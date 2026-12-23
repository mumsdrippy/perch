package app.perch;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.DownloadManager;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.View;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.DownloadListener;
import android.webkit.JavascriptInterface;
import android.webkit.JsResult;
import android.webkit.URLUtil;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Shows one of three pages: the start page, this phone's own camera, or another phone's camera.
 *
 * Pages from another phone never get the bridge into this app: they are shown in a WebView created without it.
 */
public final class MainActivity extends Activity {
    private static final String HOME = "file:///android_asset/web/home.html";
    private static final int ASK_CAMERA = 1, ASK_STORAGE = 2;

    private final Handler main = new Handler();
    private SharedPreferences prefs;
    private FrameLayout frame;
    private WebView web;
    private boolean remote;                  // showing another phone's camera
    private boolean atHome;
    private String remoteOrigin;
    private View fullView;
    private WebChromeClient.CustomViewCallback fullDone;
    private Runnable afterStorage;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        prefs = getPreferences(MODE_PRIVATE);
        getWindow().setStatusBarColor(0xff12332e);
        getWindow().setNavigationBarColor(0xff12332e);
        frame = new FrameLayout(this);
        frame.setBackgroundColor(0xff12332e);
        setContentView(frame);
        if (CameraService.running != null) showCamera(0);
        else home();
    }

    @Override protected void onResume() {
        super.onResume();
        if (web != null) web.onResume();
        if (!remote && CameraService.running == null && !atHome) home();
        if (!remote) discover();
    }

    @Override protected void onPause() {
        dark(false);
        stopDiscovery();
        if (web != null) web.onPause();
        super.onPause();
    }

    @Override protected void onDestroy() {
        if (web != null) web.destroy();
        web = null;
        super.onDestroy();
    }

    @Override public void onBackPressed() {
        if (fullView != null) ((Page) web).chrome.onHideCustomView();
        else if (remote) home();
        else moveTaskToBack(true);           // the camera keeps running
    }

    // ---- Pages -----------------------------------------------------------------------------------------------

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    private void page(String url, boolean isRemote) {
        if (web != null) {
            frame.removeView(web);
            web.destroy();
        }
        remote = isRemote;
        atHome = HOME.equals(url);
        remoteOrigin = isRemote ? url : null;
        web = new Page(this);
        web.setBackgroundColor(0xff12332e);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowContentAccess(false);
        s.setTextZoom(100);
        if (!isRemote) web.addJavascriptInterface(new Bridge(), "PerchHost");
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v, String u) { return !allowed(u); }
            @Override public void onReceivedError(WebView v, WebResourceRequest r, WebResourceError e) {
                if (!r.isForMainFrame() || !remote) return;
                toast("That camera did not answer. Check that it is on and on this Wi-Fi.");
                home();
            }
        });
        web.setDownloadListener(new DownloadListener() {
            @Override public void onDownloadStart(final String u, String agent, final String disposition, final String type, long size) {
                download(u, disposition, type);
            }
        });
        frame.addView(web, new FrameLayout.LayoutParams(-1, -1));
        web.loadUrl(url);
    }

    private boolean allowed(String u) {
        if (remote) return u.startsWith(remoteOrigin + "/") || u.equals(remoteOrigin);
        return u.startsWith("file:///android_asset/web/") || u.startsWith("http://127.0.0.1:");
    }

    private void home() {
        page(HOME, false);
        discover();
    }

    /** The server needs a moment to start, so this looks again until it is there. */
    private void showCamera(final int tries) {
        CameraService s = CameraService.running;
        if (s != null && s.localUrl() != null) {
            stopDiscovery();
            page(s.localUrl(), false);
        } else if (tries < 50) {
            main.postDelayed(new Runnable() { @Override public void run() { showCamera(tries + 1); } }, 100);
        } else {
            toast("The camera could not start. Close other camera apps and try again.");
            home();
        }
    }

    /** WebView with page dialogs and full-screen video, which it does not do by itself. */
    private final class Page extends WebView {
        private final Chrome chrome = new Chrome();
        Page(Context c) {
            super(c);
            setWebChromeClient(chrome);
        }
    }

    private final class Chrome extends WebChromeClient {
        @Override public boolean onJsConfirm(WebView v, String u, String text, final JsResult r) {
            new AlertDialog.Builder(MainActivity.this).setMessage(text)
                    .setPositiveButton("OK", new DialogInterface.OnClickListener() {
                        @Override public void onClick(DialogInterface d, int w) { r.confirm(); }
                    }).setNegativeButton("Cancel", new DialogInterface.OnClickListener() {
                        @Override public void onClick(DialogInterface d, int w) { r.cancel(); }
                    }).setOnCancelListener(new DialogInterface.OnCancelListener() {
                        @Override public void onCancel(DialogInterface d) { r.cancel(); }
                    }).show();
            return true;
        }

        @Override public void onShowCustomView(View v, CustomViewCallback done) {
            onHideCustomView();
            fullView = v;
            fullDone = done;
            v.setBackgroundColor(0xff000000);
            frame.addView(v, new FrameLayout.LayoutParams(-1, -1));
            getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        }

        @Override public void onHideCustomView() {
            if (fullView == null) return;
            frame.removeView(fullView);
            fullView = null;
            getWindow().getDecorView().setSystemUiVisibility(0);
            fullDone.onCustomViewHidden();
        }
    }

    // ---- Saving footage --------------------------------------------------------------------------------------

    private void download(final String url, final String disposition, final String type) {
        if (Build.VERSION.SDK_INT < 29 && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            afterStorage = new Runnable() { @Override public void run() { download(url, disposition, type); } };
            requestPermissions(new String[] {Manifest.permission.WRITE_EXTERNAL_STORAGE}, ASK_STORAGE);
            return;
        }
        try {
            String name = URLUtil.guessFileName(url, disposition, type);
            DownloadManager.Request r = new DownloadManager.Request(Uri.parse(url));
            r.addRequestHeader("Cookie", CookieManager.getInstance().getCookie(url));
            r.setMimeType("video/mp4");
            r.setTitle(name);
            r.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            r.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name);
            ((DownloadManager) getSystemService(DOWNLOAD_SERVICE)).enqueue(r);
        } catch (RuntimeException e) {
            toast("This phone could not save the video.");
        }
    }

    // ---- Permissions -----------------------------------------------------------------------------------------

    private void startCamera() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(Build.VERSION.SDK_INT >= 33
                    ? new String[] {Manifest.permission.CAMERA, "android.permission.POST_NOTIFICATIONS"}
                    : new String[] {Manifest.permission.CAMERA}, ASK_CAMERA);
            return;
        }
        Intent i = new Intent(this, CameraService.class);
        if (Build.VERSION.SDK_INT >= 26) Newer.startForegroundService(this, i); else startService(i);
        showCamera(0);
    }

    @Override public void onRequestPermissionsResult(int code, String[] names, int[] results) {
        if (code == ASK_CAMERA) {
            if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                startCamera();
            } else if (!shouldShowRequestPermissionRationale(Manifest.permission.CAMERA) && names.length > 0) {
                toast("Turn on Camera under Permissions, then come back.");
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
            } else {
                toast("Perch needs the camera to work as one.");
            }
        } else if (code == ASK_STORAGE && results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED && afterStorage != null) {
            afterStorage.run();
            afterStorage = null;
        }
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }

    private void dark(boolean on) {
        WindowManager.LayoutParams p = getWindow().getAttributes();
        p.screenBrightness = on ? 0.01f : WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
        getWindow().setAttributes(p);
        if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().getDecorView().setSystemUiVisibility(on ? View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY : 0);
    }

    // ---- Finding cameras on the Wi-Fi ------------------------------------------------------------------------

    private NsdManager nsd;
    private NsdManager.DiscoveryListener looking;
    private final Map<String, String> found = new LinkedHashMap<String, String>();
    private final ArrayDeque<NsdServiceInfo> toResolve = new ArrayDeque<NsdServiceInfo>();
    private boolean resolving;

    private void discover() {
        if (looking != null || remote || CameraService.running != null) return;
        nsd = (NsdManager) getSystemService(NSD_SERVICE);
        if (nsd == null) return;
        found.clear();
        toResolve.clear();
        resolving = false;
        looking = new NsdManager.DiscoveryListener() {
            @Override public void onStartDiscoveryFailed(String t, int e) { }
            @Override public void onStopDiscoveryFailed(String t, int e) { }
            @Override public void onDiscoveryStarted(String t) { }
            @Override public void onDiscoveryStopped(String t) { }
            @Override public void onServiceFound(final NsdServiceInfo s) {
                main.post(new Runnable() { @Override public void run() { toResolve.add(s); resolveNext(); } });
            }
            @Override public void onServiceLost(final NsdServiceInfo s) {
                main.post(new Runnable() { @Override public void run() { found.remove(s.getServiceName()); showFound(); } });
            }
        };
        try { nsd.discoverServices(CameraService.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, looking); } catch (RuntimeException e) { looking = null; }
    }

    private void stopDiscovery() {
        if (looking != null) try { nsd.stopServiceDiscovery(looking); } catch (RuntimeException ignored) { }
        looking = null;
    }

    /** Android resolves one service at a time. */
    private void resolveNext() {
        if (resolving || toResolve.isEmpty()) return;
        resolving = true;
        nsd.resolveService(toResolve.poll(), new NsdManager.ResolveListener() {
            @Override public void onResolveFailed(NsdServiceInfo s, int e) { done(null); }
            @Override public void onServiceResolved(NsdServiceInfo s) { done(s); }
            private void done(final NsdServiceInfo s) {
                main.post(new Runnable() {
                    @Override public void run() {
                        resolving = false;
                        if (s != null && s.getHost() instanceof java.net.Inet4Address) {
                            found.put(s.getServiceName(), s.getHost().getHostAddress() + ":" + s.getPort());
                            showFound();
                        }
                        resolveNext();
                    }
                });
            }
        });
    }

    private void showFound() {
        if (web == null || remote) return;
        web.evaluateJavascript("window.onCameras && onCameras(" + cameras() + ")", null);
    }

    private String cameras() {
        JSONArray a = new JSONArray();
        for (Map.Entry<String, String> e : found.entrySet()) {
            try { a.put(new JSONObject().put("name", e.getKey()).put("address", e.getValue())); } catch (org.json.JSONException ignored) { }
        }
        return a.toString();
    }

    // ---- Called by the app's own pages -----------------------------------------------------------------------

    /** Calls arrive on a WebView thread and are moved to the main one. */
    private final class Bridge {
        @JavascriptInterface public void startCamera() {
            main.post(new Runnable() { @Override public void run() { MainActivity.this.startCamera(); } });
        }

        @JavascriptInterface public void look() {
            main.post(new Runnable() { @Override public void run() { discover(); showFound(); } });
        }

        @JavascriptInterface public String lastCamera() { return prefs.getString("last", ""); }

        /** Opens another phone's camera, given as address and port. */
        @JavascriptInterface public void watch(final String address) {
            if (!address.matches("\\d{1,3}(\\.\\d{1,3}){3}:\\d{2,5}")) return;
            main.post(new Runnable() {
                @Override public void run() {
                    prefs.edit().putString("last", address).apply();
                    stopDiscovery();
                    page("http://" + address, true);
                }
            });
        }

        @JavascriptInterface public void stopped() {
            main.postDelayed(new Runnable() { @Override public void run() { home(); } }, 400);
        }

        @JavascriptInterface public void dark(final boolean on) {
            main.post(new Runnable() { @Override public void run() { MainActivity.this.dark(on); } });
        }

        @JavascriptInterface public boolean runsInBackground() {
            return ((PowerManager) getSystemService(POWER_SERVICE)).isIgnoringBatteryOptimizations(getPackageName());
        }

        @SuppressLint("BatteryLife")
        @JavascriptInterface public void askBackground() {
            main.post(new Runnable() {
                @Override public void run() {
                    try {
                        startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + getPackageName())));
                    } catch (ActivityNotFoundException e) {
                        startActivity(new Intent(Settings.ACTION_SETTINGS));
                    }
                }
            });
        }
    }
}
