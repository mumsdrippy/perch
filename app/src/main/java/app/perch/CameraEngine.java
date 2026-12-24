package app.perch;

import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.util.Range;
import android.util.Size;
import android.view.OrientationEventListener;
import android.view.Surface;
import app.perch.core.Device;
import app.perch.core.Recorder;
import app.perch.core.Settings;
import app.perch.core.Watch;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * Camera into hardware H.264 encoder into Recorder. Everything runs on one background thread.
 *
 * The camera draws straight onto the encoder's input surface, so no picture passes through this app's memory and an
 * old phone stays cool. If anything fails (another app takes the camera, the encoder dies) it starts over by itself.
 */
final class CameraEngine {
    private static final String TAG = "Perch";
    private static final long RETRY_MS = 4000, STALL_MS = 12000;

    private final Context context;
    private final CameraManager cameras;
    private final Recorder recorder;
    private final Settings set;
    private final HandlerThread thread = new HandlerThread("perch-camera", android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY);
    private final Handler handler;
    private final OrientationEventListener tilt;

    private int run;                     // goes up on every start, so late callbacks from an old run are ignored
    private CameraDevice camera;
    private CameraCaptureSession session;
    private CaptureRequest.Builder request;
    private MediaCodec codec;
    private Surface surface;
    private byte[] buffer = new byte[1 << 18];
    private int width, height, sensorTurn, fallback;
    private boolean facingFront;
    private int held = -1;               // how the phone is held: 0, 90, 180, 270, or -1 before the first reading
    private int candidate = -1;
    private long startedAt, lastFrameAt, lastKeyPts;
    private String using = "";
    private boolean wanted;

    private volatile String problem = "";
    private volatile boolean torch, hasTorch;

    // Looking for people. A few times a second one extra picture goes to a reader, and is searched on its own thread.
    interface WatchMaker { Watch make() throws java.io.IOException; }
    private static final long LOOK_MS = 400;
    private final WatchMaker maker;
    private final HandlerThread watchThread = new HandlerThread("perch-watch", android.os.Process.THREAD_PRIORITY_BACKGROUND);
    private final Handler watchHandler;
    private final Watch.Picture picture = new Watch.Picture();
    private Watch watcher;
    private ImageReader reader;
    private boolean readerRefused;
    private volatile boolean looking;
    private volatile long lookedAt, lookTook;
    private volatile String watchProblem = "";

    // Focus. The lens works in dioptres: 0 is far away and nearest is the closest it can go.
    private volatile boolean canTap, canSlide, focusAuto = true;
    private volatile float nearest, lens;
    private volatile String focusResult = "";
    private int autoMode;
    private boolean spotting;            // locked on a chosen spot, rather than held at a distance
    private MeteringRectangle[] spot;
    private Rect sensor;

    CameraEngine(Context context, Recorder recorder, Settings set, WatchMaker maker) {
        this.maker = maker;
        watchThread.start();
        watchHandler = new Handler(watchThread.getLooper());
        this.context = context;
        this.recorder = recorder;
        this.set = set;
        cameras = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
        thread.start();
        handler = new Handler(thread.getLooper());
        tilt = new OrientationEventListener(context) {
            @Override public void onOrientationChanged(final int degrees) {
                handler.post(new Runnable() { @Override public void run() { tilted(degrees); } });
            }
        };
    }

    String problem() { return problem; }
    String watchProblem() { return set.watch() ? watchProblem : ""; }
    boolean hasTorch() { return hasTorch; }
    boolean torch() { return torch; }

    boolean hasFront() {
        try { return find(true) != null && find(false) != null; } catch (Exception e) { return false; }
    }

    void start() {
        if (tilt.canDetectOrientation()) tilt.enable();
        handler.post(new Runnable() {
            @Override public void run() {
                wanted = true;
                open();
                handler.removeCallbacks(watchdog);
                handler.postDelayed(watchdog, 3000);
            }
        });
    }

    /** Stops for good and waits until the last clip is safely closed. */
    void stop() {
        tilt.disable();
        handler.post(new Runnable() {
            @Override public void run() {
                wanted = false;
                handler.removeCallbacksAndMessages(null);
                close();
                watchThread.quitSafely();
                thread.quitSafely();
            }
        });
        try { thread.join(4000); } catch (InterruptedException ignored) { }
    }

    void settingsChanged() {
        handler.post(new Runnable() {
            @Override public void run() {
                if (!wanted) return;
                if (!using.equals(configuration())) {
                    fallback = 0;
                    readerRefused = false;
                    open();
                } else {
                    recorder.rotation(turn());
                }
            }
        });
    }

    Device.Focus focus() {
        Device.Focus f = new Device.Focus();
        f.tap = canTap;
        f.slide = canSlide;
        f.auto = focusAuto;
        f.position = nearest > 0 ? (float) Math.sqrt(Math.max(0, Math.min(1, lens / nearest))) : 0;
        f.result = focusResult;
        return f;
    }

    void focusAuto() {
        set.setFocus(-1);
        handler.post(new Runnable() {
            @Override public void run() {
                focusAuto = true;
                spotting = false;
                focusResult = "";
                handler.removeCallbacks(missed);
                repeat();
            }
        });
    }

    void focusAt(final float position) {
        if (!canSlide) return;
        set.setFocus(position);
        handler.post(new Runnable() {
            @Override public void run() {
                focusAuto = false;
                spotting = false;
                focusResult = "";
                handler.removeCallbacks(missed);
                repeat();
            }
        });
    }

    /** x and y run across the picture as the camera films it, before it is turned upright. */
    void focusOn(final float x, final float y) {
        if (!canTap) return;
        focusResult = "searching";
        handler.post(new Runnable() {
            @Override public void run() {
                if (session == null || sensor == null) {
                    focusResult = "missed";
                    return;
                }
                // The picture is the widest band of the sensor that has the picture's shape.
                float w = sensor.width(), h = sensor.height();
                float pw = Math.min(w, h * width / height), ph = Math.min(h, w * height / width);
                int cx = Math.round((w - pw) / 2 + x * pw), cy = Math.round((h - ph) / 2 + y * ph);
                int half = Math.round(Math.min(pw, ph) * 0.06f);
                Rect r = new Rect(Math.max(0, cx - half), Math.max(0, cy - half),
                        Math.min(sensor.width() - 1, cx + half), Math.min(sensor.height() - 1, cy + half));
                r.offset(sensor.left, sensor.top);
                spot = new MeteringRectangle[] {new MeteringRectangle(r, MeteringRectangle.METERING_WEIGHT_MAX)};
                focusAuto = false;
                spotting = true;
                listening = false;
                handler.removeCallbacks(missed);
                handler.postDelayed(missed, 5000);
                try {
                    aim();
                    request.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL);
                    session.capture(request.build(), null, handler);
                    request.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
                    session.setRepeatingRequest(request.build(), watch, handler);
                    request.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START);
                    request.setTag(START);
                    session.capture(request.build(), watch, handler);
                } catch (Exception e) {
                    fail("The camera stopped. Starting it again.", e);
                } finally {
                    if (request != null) {
                        request.setTag(null);
                        request.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
                    }
                }
            }
        });
    }

    /** A spot with no weight means the camera chooses for itself. */
    private static final MeteringRectangle[] NOWHERE = {new MeteringRectangle(0, 0, 0, 0, MeteringRectangle.METERING_WEIGHT_DONT_CARE)};
    private static final Object START = "start";
    private boolean listening;           // the search has begun, so its outcome can be believed

    private final Runnable missed = new Runnable() {
        @Override public void run() { if (focusResult.equals("searching")) focusResult = "missed"; }
    };

    private final CameraCaptureSession.CaptureCallback watch = new CameraCaptureSession.CaptureCallback() {
        @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest q, TotalCaptureResult r) {
            if (s != session) return;
            Float at = r.get(CaptureResult.LENS_FOCUS_DISTANCE);
            if (at != null) lens = at;
            if (!spotting || !focusResult.equals("searching")) return;
            if (q.getTag() == START) listening = true;
            Integer af = r.get(CaptureResult.CONTROL_AF_STATE);
            if (!listening || af == null) return;
            if (af == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED) {
                focusResult = "sharp";
                if (canSlide && at != null) set.setFocus(focus().position);      // so a restart comes back to the same distance
            } else if (af == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED) {
                focusResult = "missed";
            }
        }
    };

    private static boolean has(int[] all, int one) {
        if (all != null) for (int a : all) if (a == one) return true;
        return false;
    }

    private void learnFocus(CameraCharacteristics c) {
        int[] af = c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
        Float n = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
        Integer regions = c.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF);
        nearest = n == null ? 0 : n;
        sensor = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        canTap = has(af, CaptureRequest.CONTROL_AF_MODE_AUTO) && regions != null && regions > 0 && sensor != null;
        canSlide = nearest > 0 && has(af, CaptureRequest.CONTROL_AF_MODE_OFF);
        autoMode = has(af, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO) ? CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO : -1;
        spotting = false;
        focusResult = "";
        focusAuto = !canSlide || set.focus() < 0;
    }

    /** Puts the chosen kind of focus into the request. */
    private void aim() {
        if (spotting) {
            request.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO);
            request.set(CaptureRequest.CONTROL_AF_REGIONS, spot);
        } else {
            if (canTap) request.set(CaptureRequest.CONTROL_AF_REGIONS, NOWHERE);
            if (!focusAuto) {
                float p = Math.max(0, set.focus());
                request.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
                request.set(CaptureRequest.LENS_FOCUS_DISTANCE, nearest * p * p);     // squared: finer steps far away
            } else if (autoMode >= 0) {
                request.set(CaptureRequest.CONTROL_AF_MODE, autoMode);
            }
        }
    }

    void setTorch(boolean on) {
        torch = on && hasTorch;
        handler.post(new Runnable() { @Override public void run() { repeat(); } });
    }

    private String configuration() { return set.quality() + "/" + set.fps() + "/" + set.front() + "/" + set.watch(); }

    // ---- Which way is up -------------------------------------------------------------------------------------

    private final Runnable settle = new Runnable() {
        @Override public void run() {
            held = candidate;
            if (codec != null) recorder.rotation(turn());
        }
    };

    /** Follows the phone being turned, but only once it has rested in the new position. */
    private void tilted(int degrees) {
        if (degrees == OrientationEventListener.ORIENTATION_UNKNOWN) return;       // lying flat
        int d = (degrees + 45) / 90 * 90 % 360;
        int from = candidate < 0 ? 999 : Math.abs(((degrees - candidate) % 360 + 540) % 360 - 180);
        if (d == candidate || from < 60) return;                                   // no flicker near a corner
        candidate = d;
        handler.removeCallbacks(settle);
        if (held < 0) settle.run(); else handler.postDelayed(settle, 1500);
    }

    /** Clockwise turn that puts the encoded picture upright. */
    private int turn() {
        int h = held < 0 ? 0 : held;
        return ((facingFront ? sensorTurn - h : sensorTurn + h) + set.rotate() + 720) % 360;
    }

    // ---- Opening and closing ---------------------------------------------------------------------------------

    private final Runnable reopen = new Runnable() {
        @Override public void run() { if (wanted) open(); }
    };

    private final Runnable watchdog = new Runnable() {
        @Override public void run() {
            long now = android.os.SystemClock.elapsedRealtime();
            if (codec != null && now - Math.max(startedAt, lastFrameAt) > STALL_MS) {
                fail("The camera stopped sending pictures. Starting it again.", null);
            }
            handler.postDelayed(this, 3000);
        }
    };

    private void fail(String message, Throwable cause) {
        Log.w(TAG, message, cause);
        problem = message;
        close();
        handler.removeCallbacks(reopen);
        handler.postDelayed(reopen, RETRY_MS);
    }

    private void close() {
        run++;
        try { if (session != null) session.close(); } catch (Exception ignored) { }
        session = null;
        try { if (camera != null) camera.close(); } catch (Exception ignored) { }
        camera = null;
        request = null;
        if (codec != null) {
            try { codec.stop(); } catch (Exception ignored) { }
            try { codec.release(); } catch (Exception ignored) { }
            codec = null;
            recorder.end();
        }
        if (surface != null) surface.release();
        surface = null;
        handler.removeCallbacks(look);
        if (reader != null) reader.close();
        reader = null;
    }

    private String find(boolean front) throws CameraAccessException {
        int want = front ? CameraCharacteristics.LENS_FACING_FRONT : CameraCharacteristics.LENS_FACING_BACK;
        for (String id : cameras.getCameraIdList()) {
            Integer f = cameras.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING);
            if (f != null && f == want) return id;
        }
        return null;
    }

    private void open() {
        close();
        handler.removeCallbacks(reopen);
        final int mine = run;
        using = configuration();
        startedAt = android.os.SystemClock.elapsedRealtime();
        lastFrameAt = 0;
        lastKeyPts = 0;
        try {
            facingFront = set.front();
            String id = find(facingFront);
            if (id == null) {
                facingFront = !facingFront;
                id = find(facingFront);
            }
            if (id == null) {
                String[] all = cameras.getCameraIdList();
                if (all.length == 0) {
                    fail("This phone reports no camera.", null);
                    return;
                }
                id = all[0];
                facingFront = false;
            }
            final CameraCharacteristics c = cameras.getCameraCharacteristics(id);
            Integer so = c.get(CameraCharacteristics.SENSOR_ORIENTATION);
            sensorTurn = so == null ? 90 : so;
            Boolean flash = c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
            hasTorch = flash != null && flash;
            if (!hasTorch) torch = false;
            learnFocus(c);
            Size size = choose(c);
            width = size.getWidth();
            height = size.getHeight();
            startEncoder(mine);
            startReader(c, mine);
            cameras.openCamera(id, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice d) {
                    if (mine != run) { d.close(); return; }
                    camera = d;
                    startSession(c, mine);
                }
                @Override public void onDisconnected(CameraDevice d) {
                    d.close();
                    if (mine == run) fail("Another app is using the camera. Perch carries on when it is free.", null);
                }
                @Override public void onError(CameraDevice d, int error) {
                    d.close();
                    if (mine != run) return;
                    fail(error == ERROR_CAMERA_IN_USE || error == ERROR_MAX_CAMERAS_IN_USE
                            ? "Another app is using the camera. Perch carries on when it is free."
                            : error == ERROR_CAMERA_DISABLED ? "Camera use is switched off on this phone. Check its privacy settings."
                            : "The camera had a problem (" + error + "). Trying again.", null);
                }
            }, handler);
        } catch (SecurityException e) {
            fail("Perch is not allowed to use the camera. Open the app on the phone and allow it.", e);
        } catch (CameraAccessException e) {
            fail(e.getReason() == CameraAccessException.CAMERA_DISABLED
                    ? "Android is blocking the camera. Open Perch on the phone to continue."
                    : "The camera is busy. Trying again.", e);
        } catch (Exception e) {
            fallback++;
            fail("The camera could not start. Trying a simpler picture setting.", e);
        }
    }

    /** Largest 16:9 size within the chosen quality; failed attempts step down to smaller ones. */
    private Size choose(CameraCharacteristics c) {
        StreamConfigurationMap map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size[] all = map == null ? null : map.getOutputSizes(MediaCodec.class);
        if (all == null || all.length == 0) all = map == null ? null : map.getOutputSizes(SurfaceTexture.class);
        if (all == null || all.length == 0) return new Size(640, 480);
        int max = set.quality();
        if (fallback % 4 == 1) max = Math.min(max, 720);
        if (fallback % 4 >= 2) max = 480;
        Size best = null;
        double bestScore = -1;
        for (Size s : all) {
            int w = s.getWidth(), h = s.getHeight();
            if (h > max || w > max * 16 / 9 + 16 || w % 16 != 0 || h % 2 != 0 || w < h) continue;
            double wide = Math.abs(w / (double) h - 16 / 9.0) < .06 ? 1.5 : 1;
            double score = w * (double) h * wide;
            if (score > bestScore) { bestScore = score; best = s; }
        }
        return best != null ? best : new Size(640, 480);
    }

    private void startReader(CameraCharacteristics c, final int mine) {
        if (!set.watch()) return;
        watchProblem = "";
        looking = false;
        StreamConfigurationMap map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size[] all = map == null || readerRefused ? null : map.getOutputSizes(ImageFormat.YUV_420_888);
        Size best = null;
        if (all != null) for (Size s : all) {
            // The same shape as the video, so that the area means the same place in both.
            if (s.getWidth() > 1920 || s.getHeight() > 1088 || s.getWidth() % 2 != 0 || s.getHeight() % 2 != 0) continue;
            if (Math.abs(s.getWidth() / (double) s.getHeight() - width / (double) height) > 0.02) continue;
            if (best == null || s.getWidth() > best.getWidth()) best = s;
        }
        if (best == null) {
            watchProblem = "This phone's camera cannot record and look for people at the same time. Try another picture quality in Settings.";
            return;
        }
        reader = ImageReader.newInstance(best.getWidth(), best.getHeight(), ImageFormat.YUV_420_888, 2);
        reader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
            @Override public void onImageAvailable(ImageReader r) {
                try {
                    Image i = r.acquireLatestImage();
                    if (i == null) return;
                    try { copy(i, picture); } finally { i.close(); }
                    if (watcher == null) watcher = maker.make();
                    long t = android.os.SystemClock.elapsedRealtime();
                    watcher.look(picture, turnNow, System.currentTimeMillis());
                    lookTook = android.os.SystemClock.elapsedRealtime() - t;
                } catch (IllegalStateException closed) {
                    // the camera restarted while this picture was being read
                } catch (java.io.IOException e) {
                    watchProblem = "The part that finds people is damaged. Install Perch again.";
                } catch (RuntimeException e) {
                    Log.w(TAG, "looking for people", e);
                } finally {
                    looking = false;
                }
            }
        }, watchHandler);
    }

    private volatile int turnNow;

    private final Runnable look = new Runnable() {
        @Override public void run() {
            long now = android.os.SystemClock.elapsedRealtime();
            if (session != null && request != null && reader != null && (!looking || now - lookedAt > 8000)) {
                turnNow = turn();
                looking = true;
                lookedAt = now;
                Surface s = reader.getSurface();
                request.addTarget(s);
                try {
                    session.capture(request.build(), null, handler);
                } catch (Exception e) {
                    looking = false;
                    Log.w(TAG, "picture to search", e);
                } finally {
                    request.removeTarget(s);
                }
            }
            handler.postDelayed(this, Math.max(LOOK_MS, Math.min(2000, lookTook * 2)));     // at most half the time, to stay cool
        }
    };

    private static void copy(Image i, Watch.Picture p) {
        int w = i.getWidth(), h = i.getHeight();
        if (p.w != w || p.h != h) {
            p.w = w;
            p.h = h;
            p.y = new byte[w * h];
            p.u = new byte[w * h / 4];
            p.v = new byte[w * h / 4];
        }
        plane(i.getPlanes()[0], w, h, p.y);
        plane(i.getPlanes()[1], w / 2, h / 2, p.u);
        plane(i.getPlanes()[2], w / 2, h / 2, p.v);
    }

    private static void plane(Image.Plane a, int w, int h, byte[] out) {
        ByteBuffer b = a.getBuffer();
        int row = a.getRowStride(), step = a.getPixelStride(), end = b.limit();
        byte[] line = new byte[(w - 1) * step + 1];
        for (int y = 0; y < h; y++) {
            b.position(y * row);
            if (step == 1) {
                b.get(out, y * w, w);
            } else {
                b.get(line, 0, Math.min(line.length, end - y * row));
                for (int x = 0; x < w; x++) out[y * w + x] = line[x * step];
            }
        }
    }

    private void startEncoder(final int mine) throws Exception {
        MediaFormat f = MediaFormat.createVideoFormat("video/avc", width, height);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        f.setInteger(MediaFormat.KEY_BIT_RATE, set.bitrate());
        f.setInteger(MediaFormat.KEY_FRAME_RATE, set.fps());
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        if (fallback % 2 == 0) {
            f.setFloat("max-fps-to-encoder", set.fps());    // cameras often run at 30; extra frames only cost space
            f.setInteger("max-bframes", 0);
            f.setInteger("priority", 0);
        }
        codec = MediaCodec.createEncoderByType("video/avc");
        codec.setCallback(new MediaCodec.Callback() {
            @Override public void onInputBufferAvailable(MediaCodec m, int i) { }
            @Override public void onOutputBufferAvailable(MediaCodec m, int i, MediaCodec.BufferInfo b) {
                if (mine != run) return;
                try {
                    output(m, i, b);
                } catch (IllegalStateException e) {
                    fail("The video encoder stopped. Starting it again.", e);
                }
            }
            @Override public void onError(MediaCodec m, MediaCodec.CodecException e) {
                if (mine != run) return;
                fallback++;
                fail("The video encoder stopped. Starting it again.", e);
            }
            @Override public void onOutputFormatChanged(MediaCodec m, MediaFormat o) {
                if (mine != run) return;
                ByteBuffer a = o.getByteBuffer("csd-0"), p = o.getByteBuffer("csd-1");
                if (a == null) return;
                byte[] csd = new byte[a.remaining() + (p == null ? 0 : p.remaining())];
                int n = a.remaining();
                a.duplicate().get(csd, 0, n);
                if (p != null) p.duplicate().get(csd, n, csd.length - n);
                recorder.format(csd, width, height, turn());
            }
        }, handler);
        codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        surface = codec.createInputSurface();
        codec.start();
    }

    private void output(MediaCodec m, int i, MediaCodec.BufferInfo b) {
        ByteBuffer d = m.getOutputBuffer(i);
        int n = b.size;
        if (d != null && n > 0) {
            if (buffer.length < n) buffer = new byte[n * 3 / 2];
            d.position(b.offset);
            d.limit(b.offset + n);
            d.get(buffer, 0, n);
        }
        boolean config = (b.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0, key = (b.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
        long pts = b.presentationTimeUs;
        m.releaseOutputBuffer(i, false);
        if (d == null || n == 0) return;
        if (config) {                                       // some phones send the parameter sets only this way
            byte[] csd = new byte[n];
            System.arraycopy(buffer, 0, csd, 0, n);
            recorder.format(csd, width, height, turn());
            return;
        }
        lastFrameAt = android.os.SystemClock.elapsedRealtime();
        if (!problem.isEmpty()) problem = "";
        recorder.frame(buffer, n, pts, key, System.currentTimeMillis());
        if (key) {
            lastKeyPts = pts;
        } else if (lastKeyPts != 0 && pts - lastKeyPts > 1100000) {
            // In the dark the camera slows down and encoders count frames, not seconds, so ask for the key frame.
            Bundle k = new Bundle();
            k.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            m.setParameters(k);
            lastKeyPts = pts;
        }
    }

    private void startSession(final CameraCharacteristics c, final int mine) {
        try {
            request = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
            request.addTarget(surface);
            Range<Integer> r = frameRate(c);
            if (r != null) request.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, r);
            List<Surface> to = new ArrayList<Surface>();
            to.add(surface);
            if (reader != null) to.add(reader.getSurface());
            final boolean both = reader != null;
            camera.createCaptureSession(to, new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession s) {
                    if (mine != run) return;
                    session = s;
                    repeat();
                    handler.removeCallbacks(look);
                    if (both) handler.postDelayed(look, 1500);
                }
                @Override public void onConfigureFailed(CameraCaptureSession s) {
                    if (mine != run) return;
                    if (both) {                    // recording comes first: carry on without the extra pictures
                        readerRefused = true;
                        open();
                        return;
                    }
                    fallback++;
                    fail("The camera refused this picture setting. Trying a simpler one.", null);
                }
            }, handler);
        } catch (Exception e) {
            fallback++;
            fail("The camera could not start. Trying again.", e);
        }
    }

    /** Prefers a range that tops out at the chosen rate and can drop low, which gives longer exposures at night. */
    private Range<Integer> frameRate(CameraCharacteristics c) {
        Range<Integer>[] all = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (all == null) return null;
        Range<Integer> best = null;
        int want = set.fps(), bestScore = Integer.MAX_VALUE;
        for (Range<Integer> r : all) {
            int hi = r.getUpper(), lo = r.getLower();
            int score = (hi >= want ? (hi - want) * 10 : (want - hi) * 100) + Math.abs(lo - 8);
            if (score < bestScore) { bestScore = score; best = r; }
        }
        return best;
    }

    private void repeat() {
        if (session == null || request == null) return;
        try {
            if (hasTorch) request.set(CaptureRequest.FLASH_MODE, torch ? CaptureRequest.FLASH_MODE_TORCH : CaptureRequest.FLASH_MODE_OFF);
            aim();
            session.setRepeatingRequest(request.build(), watch, handler);
        } catch (Exception e) {
            fail("The camera stopped. Starting it again.", e);
        }
    }
}
