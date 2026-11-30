# Bambu LAN Status (Android)

A minimal, read-only Android app that shows the current print status of a Bambu Lab printer
running in **LAN-only mode**, the same data Bambu Studio's Device tab shows. No cloud account needed.

It connects to the printer's local MQTT broker (`ssl://<printer-ip>:8883`, user `bblp`,
password = the printer's access code), subscribes to `device/<serial>/report` and sends one
`pushall` request to get the full state. It never sends print or control commands.

Shows: state (Idle / Preparing / Printing / Paused / Finished / Failed), file name, progress %,
layer x / y, time left and estimated finish time, nozzle / bed / chamber temperatures, speed
profile, part fan, and any print error or HMS codes (look these up on the Bambu wiki).

**Live camera (P1P / P1S, also A1 / A1 mini).** The status screen shows the chamber camera at the
top. The app opens a TLS connection to `<printer-ip>:6000`, sends the 80-byte login packet
(user `bblp` + access code) and then just reads JPEG frames. Expect about 1 frame per second
or less: that's how the P1 camera works, not a bug. Use the **Camera** switch to hide it (the
setting is remembered, and the stream is not opened while it's off). If the stream drops,
the last picture stays visible and the app reconnects by itself every few seconds. X1-series
printers use an RTSP stream instead, which this app doesn't support.

**Printer discovery.** Bambu printers announce themselves on the network every few seconds
(SSDP-style UDP messages on broadcast port 2021 and multicast `239.255.255.250:1990`). The app
listens for these and also sends an `M-SEARCH` for `urn:bambulab-com:device:3dprinter:1`.

## Build the APK

**Just want the app?** Download the `.apk` from the
[latest release](https://github.com/kedidie/bambu-lan-status/releases/latest) and install it.

**Option A: GitHub (no tools needed)**
1. Fork this repository (or create your own and push the contents of this folder).
2. Open the **Actions** tab. The "Build APK" workflow runs on every push (or run it by hand).
3. When it's green, download the `BambuLanStatus-apk` artifact, unzip it, and install
   `app-debug.apk` on the phone (allow "install unknown apps" for your browser / file manager).
4. To publish a release, push a version tag (`git tag v0.2 && git push origin v0.2`): the
   workflow then creates a GitHub Release with the APK attached.

**Option B: Android Studio**
Open this folder in Android Studio, let it sync, then *Build → Build APK(s)*.

## Set up in the app
1. Tap **Scan network**. For about 10 seconds the app lists the printers it hears
   (name, model, IP). Tap yours to fill in its **IP address** and **serial number**.
2. Enter the **access code** (8 characters). Printers don't broadcast it, so you type it once;
   it's on the printer's touchscreen under the network / LAN settings.
3. Tap **Save and connect**.

If the scan finds nothing (some routers / mesh Wi-Fi block broadcast and multicast between
devices, or "client isolation" / guest networks are on), type the IP and serial by hand: they're
on the printer's screen too (network settings; serial under device info).

The phone must be on the same network (Wi-Fi) as the printer. The app connects while it's open
and disconnects when you leave it.

If the printer gets a new IP from the router (DHCP), the app notices on start-up: it listens for
the saved printer's serial for a few seconds and, if it now announces a different address, saves
the new IP and reconnects. A DHCP reservation for the printer in your router avoids this entirely.

## Notes
- The printer uses a self-signed certificate, so the app accepts it without verification, like
  Bambu Studio does. Only use it on your own network.
- Still read-only: the only MQTT message the app ever publishes is the `pushall` status request.
  On the camera socket it only sends the login packet; for discovery it only sends `M-SEARCH`.
- Discovery uses the `CHANGE_WIFI_MULTICAST_STATE` and `ACCESS_WIFI_STATE` permissions (granted
  automatically, no prompt) to hold a Wi-Fi multicast lock while scanning; without it many
  phones drop broadcast / multicast packets to save battery.
- Recent Bambu firmware restricts third-party *control* of the printer, but read-only status
  monitoring in LAN mode works. If you can't connect, check that LAN-only mode is on and that
  the access code hasn't changed (toggling LAN mode can regenerate it).

## License
[MIT](LICENSE). The app uses the [Eclipse Paho MQTT client](https://github.com/eclipse-paho/paho.mqtt.java)
(EPL-2.0 / EDL-1.0), which is downloaded by Gradle at build time.

This is an unofficial hobby project. It is not affiliated with, endorsed by or supported by
Bambu Lab. "Bambu Lab", "P1P" and "P1S" are trademarks of their respective owner and are used
here only to describe which printers the app works with. Use at your own risk.
