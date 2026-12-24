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

## Focus

Press the focus button on the picture, then tap what should be sharp, or use the slider from far to near. The focus is held there, also after a restart, until you choose **Automatic**. Phones with a fixed lens do not show the button.

## Voltage

- **Battery voltage** is measured at the battery, usually 3.5 to 4.5 V.
- **Charger voltage** is the maximum the charger has offered (5 V, 9 V and so on). Android passes this on unofficially, and some phones leave it out.

## Watching away from home

The camera phone keeps a connection open to a small relay that you run for free on Cloudflare. You then open a normal web address from anywhere.

[![Deploy to Cloudflare](https://deploy.workers.cloudflare.com/button)](https://deploy.workers.cloudflare.com/?url=https://github.com/mumsdrippy/perch/tree/main/relay)

1. Press the button above, sign in to Cloudflare (a free account is enough), connect GitHub and choose **Deploy**.
2. Copy the address it gives you. It ends in `.workers.dev`.
3. On the camera phone, open Perch, scroll to **Watch away from home**, type the address and tap **Connect**. Do this soon after deploying: the first phone to connect owns the relay.
4. Perch shows a code and a password. Use them on the devices you watch from. The PIN only works at home.

If you reinstall Perch or change phones, change `PAIRING` in the relay's `wrangler.jsonc` to another value and let it deploy again. Then connect the new phone.

Video passes through your relay on Cloudflare's servers. It is encrypted on the way there and on the way to you, but not hidden from Cloudflare itself. It uses roughly 1 GB an hour at standard quality. **Data saver** sends still pictures, about one a second, instead.

Tailscale also works, under **Use Tailscale instead**: install it on both devices with the same account and open the `100.` address Perch shows.

## Area watch

Turn on **Area watch**, draw a box where people come in, and Perch notes each visit with a photo and the time. A diamond on the time strip marks khaki clothing and a dot marks anyone else.

- People are found on the phone itself. Pictures are not sent anywhere to be analysed.
- Khaki is judged by the colour of the shirt. It cannot tell who someone is, and orange evening light can make white or grey look khaki. Always check the photo.
- People need to be about 60 pixels tall in a 1080p picture. Point the camera so the area is large in the picture.
- Alerts to closed browsers need the away-from-home address: open it, then press **Get alerts on this device**. On an iPhone, add the page to the Home Screen first and open it from there.
- Film your own entrance and as little of the street and neighbours as you can, and tell the people who live there.

## Privacy

Devices on the same network need the PIN. From outside, the relay needs a separate 12-character password, and Tailscale only lets your own devices in. Five wrong PINs lock a device out for a while. Nothing leaves your network unless you turn on watching away from home or alerts. Alerts carry only the time and the camera's name, encrypted for your device. At home the connection is ordinary HTTP, so use it only on a Wi-Fi network you trust. There is no sound recording.

## Building

- Android Studio: open this folder and run. (The Gradle files have not been tried; the supplied APK was built with the script below.)
- Without it: `./build-apk.sh` on Ubuntu or Debian. The script makes a signing key, `signing.jks`, if there isn't one. Keep it private and backed up: updates must be signed with the same key.

`app/src/main/java/app/perch/core` holds the recorder, storage and web server, with no Android code in it. `test/run-sim.sh` runs it on a computer with a pretend camera; it expects a sample video at `/tmp/scene.mp4` and `/tmp/scene.h264`.

The typeface is Atkinson Hyperlegible Next, SIL Open Font License 1.1.

People are found with FastestDet by xuehao.ma, BSD 3-Clause (PERSON-MODEL-LICENSE.txt), converted by `tools/convert_model.py`.
