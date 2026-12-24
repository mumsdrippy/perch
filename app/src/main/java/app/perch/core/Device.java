package app.perch.core;

import java.io.IOException;
import java.io.InputStream;

/** What the server needs from the phone it runs on. */
public interface Device {
    final class Battery {
        public int level = -1;
        /** Android's status: "charging", "full", "discharging" or "idle" (plugged in but not charging). */
        public String status = "discharging";
        /** "charger", "usb", "wireless" or "" when unplugged. */
        public String plug = "";
        /** Millivolts measured at the battery. */
        public int millivolts;
        /** Millivolts supplied by the charger, or 0 when the phone does not report it. */
        public int chargerMillivolts;
        /** Tenths of a degree Celsius. */
        public int temperature;
    }

    Battery battery();

    /** Empty when the camera is working, otherwise a sentence for the user. */
    String cameraProblem();

    boolean hasTorch();
    boolean torch();
    void setTorch(boolean on);
    boolean hasFrontCamera();

    final class Focus {
        /** Can focus on a chosen spot. */
        public boolean tap;
        /** Can hold a distance chosen by hand. */
        public boolean slide;
        /** True while the camera keeps focusing by itself. */
        public boolean auto = true;
        /** Where the lens is now, from 0 (far away) to 1 (as close as it goes). */
        public float position;
        /** After choosing a spot: "searching", "sharp" or "missed". Otherwise empty. */
        public String result = "";
    }

    Focus focus();
    void focusAuto();

    /** Holds the lens at a position from 0 (far away) to 1 (as close as it goes). */
    void focusAt(float position);

    /** Focuses once on a spot and stays there. x and y run from 0 to 1 across the picture as filmed, before turning. */
    void focusOn(float x, float y);

    /** Called after settings change. */
    void settingsChanged();

    /** Turns the camera and server off. */
    void stop();

    /** Address other devices can open, such as http://192.168.1.20:8080, or empty without Wi-Fi. */
    String address();

    /** Address on the owner's Tailscale network, or empty when Tailscale is not connected on this phone. */
    String awayAddress();

    /** Compresses a photo. Each pixel is 0xAARRGGBB. Null if it cannot. */
    byte[] jpeg(int[] pixels, int width, int height);

    /** Empty when people can be watched for, otherwise a sentence saying why not. */
    String watchProblem();

    InputStream asset(String name) throws IOException;
}
