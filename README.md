# Perch

Turns an Android phone (Android 6 or later) into a home security camera. Other devices on the same Wi-Fi watch it in a browser, or in this app.

## Install

1. Copy `Perch.apk` to the phone and open it. Android asks you to allow installs from the app you opened it with.
2. If Play Protect says the developer is unknown, choose More details, then Install anyway. The app is signed with its own key, not through the Play Store.
3. Open Perch, tap **Use this phone as the camera**, and allow the camera.
4. Tap **Let it keep running**. On Xiaomi, Redmi, Oppo, Vivo, Realme and Samsung phones, also turn on autostart or turn off battery limits for Perch in the phone's settings, or the phone may close it.
5. On another device, scan the code or type the address, then the PIN.

After the phone restarts, open Perch and turn the camera on again. Android does not let apps start the camera by themselves.

## How recording works

- **Each recording lasts** and **Wait between recordings** set the schedule. With no wait it records non-stop.
- During a wait, the last 10 minutes are still held for rewinding, then deleted. They show as a thinner band on the strip.
- When the storage limit is reached, the oldest footage is deleted to make room. Perch also leaves about 400 MB of the phone free.
- Footage is in the app's own folder. Uninstalling Perch deletes it, so save anything you need first.
- A saved clip ends early if the phone was turned or the picture settings changed partway through.

## Voltage

- **Battery voltage** is measured at the battery, usually 3.5 to 4.5 V.
- **Charger voltage** is the maximum the charger has offered (5 V, 9 V and so on). Android passes this on unofficially, and some phones leave it out.

## Watching away from home

1. Install Tailscale from the Play Store on the camera phone and sign in. Do the same, with the same account, on each device you watch from.
2. On the camera phone, open Perch and turn on **Watch away from home**. Open the address it shows, starting with 100, and use the same PIN.
3. In Android's VPN settings on the camera phone, turn on **Always-on VPN** for Tailscale. Leave **Block connections without VPN** off, or home Wi-Fi viewing stops.
4. In Tailscale's admin page, choose **Disable key expiry** for the camera phone, or it signs out after about 180 days.

Video uses roughly 1 GB an hour at standard quality. **Data saver**, shown only at the away address, sends still pictures, about one a second, instead. Android runs one VPN at a time, so another VPN app on the phone will disconnect Tailscale.

## Privacy

Only devices on the same network can connect, or your own Tailscale devices if you turn that on, and they need the PIN. Five wrong PINs lock a device out for a while. Nothing leaves your network unless you turn on watching away from home, which Tailscale encrypts. At home the connection is ordinary HTTP, so use it only on a Wi-Fi network you trust. There is no sound recording.

## Building

- Android Studio: open this folder and run. (The Gradle files have not been tried; the supplied APK was built with the script below.)
- Without it: `./build-apk.sh` on Ubuntu or Debian. The script makes a signing key, `signing.jks`, if there isn't one. Keep it private and backed up: updates must be signed with the same key.

`app/src/main/java/app/perch/core` holds the recorder, storage and web server, with no Android code in it. `test/run-sim.sh` runs it on a computer with a pretend camera; it expects a sample video at `/tmp/scene.mp4` and `/tmp/scene.h264`.

The typeface is Atkinson Hyperlegible Next, SIL Open Font License 1.1.
