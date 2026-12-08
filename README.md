# NobiRemote v1.5 (Admin + From My Heart Plugin, full XML UI)

**v1.5 notification flood fix:** the Plugin never forwards notifications from
any NobiRemote package (forwarding the Admin app's own notifications created
a self-amplifying loop), ongoing/foreground-service and group-summary
notifications are skipped, identical notifications within 60 seconds are
suppressed on both phones, title/text are capped, the Admin shade reuses one
low-importance notification (replaced, never stacked), and each dashboard
item renders in at most 3 short lines.

Control your second phone from your main phone — small useful things, no screen sharing.

**Private, two phones only.** Your main phone and your second phone connect to
each other through your own private server. Nobody else can join: the server
holds a single-pair lock (only one registered device at a time), and there is
no public relay and no server setting anywhere in the app.

Two separate apps:

- **NobiRemote Admin** (`com.nobi.nobiremote.admin`) — install on your
  **main phone**. Opens straight to pairing-code entry / dashboard.
- **From My Heart** (`com.nobi.nobiremote.plugin`, the Plugin app) — install
  on the **gift/second phone**. Opens to XML love-letter pages, then a clear
  consent screen, then a ready-to-connect screen with guided permission setup.

**v1.4: every screen of both apps is XML-based** (`res/layout/*.xml` with XML
drawables/colors/strings/dimens/styles; code only binds views). Plugin has a
fresh warm rose/cream romantic theme; Admin has a fresh deep navy/teal
dashboard showing her phone details prominently with all controls.

Each app does only its own job: Admin has no accessibility service, no
notification-listener service and no boot receiver; Plugin has no dashboard.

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
11. Notification forwarding from the second phone to the main phone
    (local notification + last 50 list)
12. Location on demand (coordinates, accuracy, fix age, Open in Maps)
13. Online/offline + last seen (60s heartbeat, retained status)

Extras: pairing code with Copy, **Generate new code** (old code stops working
immediately), **Test connection** (ping with latency), live connection status,
permission checklist (Plugin), Unpair (Admin).

## How it connects

Both phones connect automatically to your private server
(`https://nobiremote-relay.onrender.com`, baked into the app — nothing to type,
nothing to configure). That server is only a blind relay between your two
phones:

- The server accepts **one** registered device at a time (single-pair lock).
  A different pairing code cannot register while your pair holds the slot.
  "Generate new code" or Stop in the Plugin app unregisters the old code
  first, freeing the slot for the new one.
- Pairing code (16 chars) is the only secret. Keep it secret — anyone with it
  can control the second phone.
- Every command/status/notification payload is AES-256-GCM encrypted with a key
  derived from the code (PBKDF2, 120k iterations). The server only sees ciphertext.
- Device id and role tokens are SHA-256 hashes derived from the code; the code
  itself never leaves the phones.
- Commands carry a timestamp + random nonce; stale or replayed commands are rejected.
- Every command gets an encrypted ack with the real result — success is never faked.
- The second phone is transparent: persistent notification while it is started.

## Setup

### Gift/second phone — From My Heart (Plugin v1.4)

1. Install **From My Heart**, open it. It shows four love-letter pages
   (XML UI, tap **Next** through them; later opens go straight to the main
   screen, with a **Read the letters again** button).
2. Read the **"Before we begin"** consent screen. It plainly lists exactly
   what Sam's Admin app can see and do (battery/device info, Wi-Fi/hotspot,
   torch, volume/ringer, ring, brightness, lock, notifications, location).
   Nothing connects and no permission is requested before **I agree**.
   **Not now** leaves the app inert (letters only).
3. After agreeing, the app starts connecting right away and immediately asks
   for the runtime permissions (notifications, location). The main screen
   shows **Ready to connect** with the pairing code big and clear.
4. Finish the guided setup: tap **Continue setup** (or each row's **Open**)
   and grant the special-access permissions one by one in Settings —
   background location (Allow all the time), accessibility helper,
   notification access, modify system settings, Do Not Disturb access,
   ignore battery optimization, full-screen intent. Each row ticks itself
   when you come back. Android requires her own taps for these; nothing is
   auto-granted.
5. Note the pairing code (or tap **Copy code**) and give it to Sam.
   Later opens go straight to the ready screen and auto-resume if it was on.
6. **Keep mobile data ON** on this phone. If Wi-Fi is turned off remotely and
   mobile data is also off, commands cannot reach the phone. Keep it charged
   and connected to the internet.

Consent is persisted. The main screen always shows **Stop**, plus
**Withdraw consent and disconnect**, which stops the connection,
unregisters from the private server and returns the app to the consent
screen. Upgrading from Plugin v1.2 without recorded consent also stops
any running Host connection until consent is given.

### Main phone — NobiRemote Admin

1. Install **NobiRemote Admin**, open it.
2. Enter the pairing code from the Plugin app on the second phone.
3. Tap **Connect**, then **Test connection** to verify (shows reply latency).

## Honest limitations

- **Wi-Fi / Hotspot toggling:** Android 10+ blocks direct toggling for normal apps.
  NobiRemote opens Settings and taps the switch via its accessibility helper.
  The second phone must be **unlocked**, and the exact Settings layout varies by
  brand — if the switch is not found, the main phone says so instead of faking success.
- **Lock screen** needs Android 9+ and the accessibility helper.
- **Silent mode** needs Do Not Disturb access; **brightness** needs
  modify-system-settings access; **location** needs location permission
  (background = "Allow all the time").
- If the second phone loses internet (Wi-Fi off + no mobile data, airplane mode,
  switched off), it is unreachable until it is back online. The dashboard shows
  offline + last seen and disables controls.
- Render free tier sleeps after ~15 minutes idle; the first command after that
  can take about a minute while the server wakes.
- Exactly one pair of phones. To pair a different second phone, generate a new
  code (or Stop) on the current one first so the single-pair slot frees up.

## Build

- Gradle: `./gradlew :app:assembleAdminDebug :app:assemblePluginDebug`
  (Gradle 8.11.1, AGP 8.9.2, compileSdk 35, pure Java, no AndroidX,
  minSdk 24, targetSdk 35). Product flavors `admin` / `plugin` share
  `app/src/main` and add `app/src/admin` / `app/src/plugin`
  (manifest + compile-time `Variant` role).
- Manual fallback: `./build-manual.sh` builds both APKs
  (aapt2 + javac + d8 + zipalign + apksigner).
- Complete debug, unshrunk APK, signed with the fixed dedicated NobiRemote key
  (`~/workspace/NobiRemote-signing/nobiremote.p12`, alias `nobiremote`).
  Certificate SHA-256:
  `E7:19:A3:71:8C:D8:5C:A7:8D:91:48:A8:FB:63:5F:0E:72:48:94:9C:6A:51:E5:8F:52:C4:63:46:B9:1E:D7:2E`

## Project layout

- `app/src/main/java/com/nobi/nobiremote/` — shared app code
  (`MainActivity`, `RemoteService`, `Transport` + `HttpRelayTransport`,
  `Crypto`, `ReplayGuard`, `DeviceState`, accessibility + notification listener services).
- `app/src/admin/` / `app/src/plugin/` — per-app manifest + `Variant.java`
  (fixed role; no role choice in either app).
- `app/src/main/res/layout/` — full XML UI for both apps:
  `activity_gift.xml` (love letters), `activity_consent.xml` (transparent
  consent), `activity_plugin_main.xml` (ready/setup), 
  `activity_admin_pairing.xml`, `activity_admin_dashboard.xml`
  (phone details + all controls). XML drawables/colors/strings/dimens/styles
  in `res/drawable/` + `res/values/`; `MainActivity` only binds views.
- `server/` — your private relay server (Node.js, zero dependencies) + security tests.
