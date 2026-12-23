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

    /** Called after settings change. */
    void settingsChanged();

    /** Turns the camera and server off. */
    void stop();

    /** Address other devices can open, such as http://192.168.1.20:8080, or empty without Wi-Fi. */
    String address();

    /** Address on the owner's Tailscale network, or empty when Tailscale is not connected on this phone. */
    String awayAddress();

    InputStream asset(String name) throws IOException;
}
