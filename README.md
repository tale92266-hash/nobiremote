# NobiRemote v1.0

Control your second phone from your main phone — small useful things, no screen sharing.

One APK on both phones:

- **Admin — control another phone** (your main phone): the management dashboard.
- **This phone — be controlled** (the second phone you leave behind): shows a pairing code.

## Features (all 13)

1. Battery %, charging state, temperature, health
2. Wi-Fi status: on/off, network name (SSID), signal strength
3. Wi-Fi ON/OFF remotely
4. Hotspot ON/OFF + status
5. Torch ON/OFF
6. Media + ring volume sliders, ringer mode (silent / vibrate / ring)
7. Ring phone loudly (alarm stream, auto-stops after 30s, restores prior volume) + vibrate
8. Brightness slider
9. Storage free/total, RAM free/total, network type, uptime, model, Android version
10. Lock screen remotely
11. Notification forwarding from Host to Admin (local notification + last 50 list)
12. Location on demand (coordinates, accuracy, fix age, Open in Maps)
13. Online/offline + last seen (60s heartbeat, retained status)

Admin extras: pairing code entry, device name, **Test connection** (ping with latency),
live connection status, Unpair. Host extras: copy pairing code, editable device name,
live connection status, **Generate new code** (old code stops working immediately),
permission checklist with live status.

## How it connects

Two relay options, same end-to-end encryption on both:

1. **Your own server (recommended):** deploy `server/` on Render (see `server/README.md`),
   then paste the https URL into **Relay server → Server URL** on **both** phones.
2. **Public MQTT relay fallback:** leave Server URL empty. Uses `broker.emqx.io:8883`
   (fallback `broker.hivemq.com:8883`) over TLS.

Security either way:

- Pairing code (16 chars) is the only secret. Keep it secret — anyone with it can
  control the Host phone.
- Every command/status/notification payload is AES-256-GCM encrypted with a key
  derived from the code (PBKDF2, 120k iterations). Relays only see ciphertext.
- Topics/device ids are SHA-256 hashes of the code; the code itself never leaves the phones.
- Commands carry a timestamp + random nonce; stale or replayed commands are rejected.
- Every command gets an encrypted ack with the real result — success is never faked.
- Host is transparent: persistent notification while Host mode is on.

## Setup

### Second phone (Host)

1. Install the APK, open it, choose **This phone — be controlled**.
2. (Optional) Set your server URL under **Relay server**.
3. Tap **Start Host**.
4. Grant the permissions in the checklist — each row opens the right settings page:
   notifications, location (Allow all the time), accessibility helper,
   notification access, modify system settings, Do Not Disturb access,
   ignore battery optimization, full-screen intent.
5. Note the pairing code (or tap **Copy code**).
6. **Keep mobile data ON** on this phone. If Wi-Fi is turned off remotely and
   mobile data is also off, commands cannot reach the phone. Keep it charged
   and connected to the internet.

### Main phone (Admin)

1. Install the same APK, open it, choose **Admin — control another phone**.
2. Enter a device name and the pairing code from the Host phone.
3. (Optional) Enter the same Server URL as the Host phone.
4. Tap **Connect**, then **Test connection** to verify (shows reply latency).

## Honest limitations

- **Wi-Fi / Hotspot toggling:** Android 10+ blocks direct toggling for normal apps.
  NobiRemote opens Settings and taps the switch via its accessibility helper.
  The Host phone must be **unlocked**, and the exact Settings layout varies by
  brand — if the switch is not found, the Admin app says so instead of faking success.
- **Lock screen** needs Android 9+ and the accessibility helper.
- **Silent mode** needs Do Not Disturb access; **brightness** needs
  modify-system-settings access; **location** needs location permission
  (background = "Allow all the time").
- If the Host phone loses internet (Wi-Fi off + no mobile data, airplane mode,
  switched off), it is unreachable until it is back online. The dashboard shows
  offline + last seen and disables controls.
- Render free tier sleeps after ~15 minutes idle; the first command after that
  can take about a minute while the server wakes.
- One paired device in v1 (storage is structured for a future multi-device list).

## Build

- Gradle: `./gradlew :app:assembleDebug` (Gradle 8.11.1, AGP 8.9.2, compileSdk 35,
  pure Java, no AndroidX, minSdk 24, targetSdk 35).
- Manual fallback: `./build-manual.sh` (aapt2 + javac + d8 + zipalign + apksigner).
- Complete debug, unshrunk APK, signed with the fixed dedicated NobiRemote key
  (`~/workspace/NobiRemote-signing/nobiremote.p12`, alias `nobiremote`).
  Certificate SHA-256:
  `E7:19:A3:71:8C:D8:5C:A7:8D:91:48:A8:FB:63:5F:0E:72:48:94:9C:6A:51:E5:8F:52:C4:63:46:B9:1E:D7:2E`

## Project layout

- `app/src/main/java/com/nobi/nobiremote/` — app code
  (`MainActivity`, `RemoteService`, `Transport` + `MqttTransport`/`HttpRelayTransport`,
  `Crypto`, `ReplayGuard`, `DeviceState`, accessibility + notification listener services).
- `server/` — your own relay server (Node.js, zero dependencies) + security tests.
