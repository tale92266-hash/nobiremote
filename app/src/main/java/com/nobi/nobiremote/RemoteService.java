package com.nobi.nobiremote;

import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.Settings;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.crypto.spec.SecretKeySpec;

/**
 * Foreground service that owns the encrypted connection to Sam's private
 * server for both roles. Host: polls commands, executes them, acks every
 * one, publishes a status heartbeat every 60s. Admin: polls status/acks and
 * forwarded notifications, persists them for the dashboard.
 */
public class RemoteService extends Service implements Transport.Listener {
    public interface UiListener {
        void onStateChanged();
        void onAck(JSONObject ack);
    }

    private static final int NOTIF_ID = 1001;
    private static final int FSI_NOTIF_ID = 1002;
    /** ONE reused id for forwarded notifications: replace, never stack. */
    private static final int FORWARDED_NOTIF_ID = 2000;
    private static final String CH_CONNECTION = "connection";
    private static final String CH_ALERTS = "alerts";
    // New channel id so the low importance actually applies on phones where
    // the old "forwarded" channel was already created at default importance.
    private static final String CH_FORWARDED = "forwarded_low";
    public static final String ACTION_STOP = "com.nobi.nobiremote.STOP";
    public static final String ACTION_RESTART = "com.nobi.nobiremote.RESTART";

    private static volatile RemoteService instance;
    private static final CopyOnWriteArrayList<UiListener> UI_LISTENERS = new CopyOnWriteArrayList<>();

    private Transport transport;
    private SecretKeySpec key;
    private String role = "";
    private String code = "";
    private volatile String connectionState = "offline"; // connecting | connected | offline
    private volatile String transportDescription = "";
    private final ExecutorService commandExecutor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ReplayGuard replayGuard = new ReplayGuard();

    // Ring state
    private Ringtone ringtone;
    private int priorAlarmVolume = -1;
    private final Runnable ringStopRunnable = this::stopRingInternal;

    public static RemoteService instance() { return instance; }
    public String connectionState() { return connectionState; }
    public String transportDescription() { return transportDescription; }
    public boolean isTransportConnected() {
        return transport != null && transport.isConnected();
    }

    public static void addUiListener(UiListener l) { if (!UI_LISTENERS.contains(l)) UI_LISTENERS.add(l); }
    public static void removeUiListener(UiListener l) { UI_LISTENERS.remove(l); }

    public static void start(Context c) {
        // Consent gate: the Plugin (Host) connection must never start
        // before the phone's owner has agreed on the consent screen.
        if (!Variant.IS_ADMIN && !Prefs.giftConsent(c)) return;
        Intent i = new Intent(c, RemoteService.class);
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
        else c.startService(i);
    }

    public static void restart(Context c) {
        if (!Variant.IS_ADMIN && !Prefs.giftConsent(c)) return;
        Intent i = new Intent(c, RemoteService.class).setAction(ACTION_RESTART);
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
        else c.startService(i);
    }

    public static void stop(Context c) {
        Intent i = new Intent(c, RemoteService.class).setAction(ACTION_STOP);
        try {
            c.startService(i);
        } catch (Exception e) {
            c.stopService(new Intent(c, RemoteService.class));
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        createChannels();
        startForegroundWithType(buildConnectionNotification());
        setupConnection();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            shutdownConnection();
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (intent != null && ACTION_RESTART.equals(intent.getAction())) {
            shutdownConnection();
            setupConnection();
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        shutdownConnection();
        if (instance == this) instance = null;
        notifyUi();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    private void startForegroundWithType(Notification notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIF_ID, notification);
        }
    }

    // ---- Connection setup ----

    private void setupConnection() {
        role = Variant.ROLE; // fixed by which app this is
        // Consent gate (defense in depth): no Host connection without consent.
        if (Prefs.ROLE_HOST.equals(role) && !Prefs.giftConsent(this)) {
            connectionState = "offline";
            updateConnectionNotification();
            notifyUi();
            return;
        }
        code = Prefs.pairingCode(this);
        if (role.isEmpty() || code.isEmpty()) {
            connectionState = "offline";
            updateConnectionNotification();
            notifyUi();
            return;
        }
        connectionState = "connecting";
        updateConnectionNotification();
        notifyUi();
        final String setupCode = code;
        final String setupRole = role;
        new Thread(() -> {
            try {
                SecretKeySpec derived = Crypto.deriveKey(setupCode);
                mainHandler.post(() -> {
                    if (!setupCode.equals(code) || !setupRole.equals(role)) return;
                    key = derived;
                    java.util.List<String> channels = Transport.channelsForRole(role);
                    transport = new HttpRelayTransport(RemoteService.this,
                            role, code, channels, RemoteService.this);
                    transportDescription = transport.describe();
                    transport.start();
                });
            } catch (Exception e) {
                connectionState = "offline";
                notifyUi();
            }
        }, "nobiremote-key").start();
    }

    private void shutdownConnection() {
        mainHandler.removeCallbacks(heartbeatRunnable);
        stopRingInternal();
        if (transport != null) {
            transport.stop();
            transport = null;
        }
        connectionState = "offline";
        transportDescription = "";
    }

    private final Runnable heartbeatRunnable = new Runnable() {
        @Override
        public void run() {
            publishStatus();
            mainHandler.postDelayed(this, 60000);
        }
    };

    @Override
    public void onConnected(String description) {
        connectionState = "connected";
        transportDescription = description;
        updateConnectionNotification();
        notifyUi();
        if (Prefs.ROLE_HOST.equals(role)) {
            publishStatus();
            flushPendingNotifications();
            mainHandler.removeCallbacks(heartbeatRunnable);
            mainHandler.postDelayed(heartbeatRunnable, 60000);
        }
    }

    @Override
    public void onDisconnected(String reason) {
        connectionState = "connecting";
        updateConnectionNotification();
        notifyUi();
    }

    @Override
    public void onMessage(String channel, String payload) {
        if (key == null) return;
        final String plaintext;
        try {
            plaintext = Crypto.decrypt(key, payload);
        } catch (Exception e) {
            return; // not for us / wrong code / tampered: ignore silently
        }
        try {
            JSONObject msg = new JSONObject(plaintext);
            String type = msg.optString("type");
            if (Prefs.ROLE_HOST.equals(role) && "command".equals(type)) {
                handleCommand(msg);
            } else if (Prefs.ROLE_ADMIN.equals(role) && "status".equals(type)) {
                Prefs.setLastStatus(this, msg.toString());
                notifyUi();
            } else if (Prefs.ROLE_ADMIN.equals(role) && "ack".equals(type)) {
                boolean stale = System.currentTimeMillis() - msg.optLong("ts", 0) > 300000;
                if (msg.has("lat")) {
                    // Keep the newest location fix only.
                    long existingTs = 0;
                    try {
                        existingTs = new JSONObject(Prefs.lastLocation(this)).optLong("ts", 0);
                    } catch (Exception ignored) {}
                    if (msg.optLong("ts", 0) >= existingTs) {
                        Prefs.setLastLocation(this, msg.toString());
                    }
                }
                if (!stale) {
                    String text = (msg.optBoolean("ok") ? "Done: " : "Failed: ")
                            + msg.optString("message", msg.optString("action"));
                    Prefs.setLastAck(this, text);
                    for (UiListener l : UI_LISTENERS) l.onAck(msg);
                }
                notifyUi();
            } else if (Prefs.ROLE_ADMIN.equals(role) && "notification".equals(type)) {
                if (Prefs.addForwardedNotification(this, msg)) {
                    postForwardedNotification(msg);
                }
                notifyUi();
            }
        } catch (Exception ignored) {}
    }

    // ---- Publishing ----

    private boolean publishEncrypted(String channel, JSONObject msg, boolean retained) {
        if (transport == null || key == null) return false;
        try {
            String payload = Crypto.encrypt(key, msg.toString());
            return transport.publish(channel, payload, retained);
        } catch (Exception e) {
            return false;
        }
    }

    public void publishStatus() {
        if (!Prefs.ROLE_HOST.equals(role)) return;
        publishEncrypted("status", DeviceState.collect(this), true);
    }

    public boolean publishNotification(JSONObject item) {
        return publishEncrypted("notify", item, false);
    }

    private void flushPendingNotifications() {
        JSONArray pending = Prefs.takePendingNotifications(this);
        for (int i = 0; i < pending.length(); i++) {
            try {
                JSONObject item = new JSONObject(pending.optString(i));
                if (!publishNotification(item)) {
                    Prefs.queuePendingNotification(this, item.toString());
                }
            } catch (Exception ignored) {}
        }
    }

    /** Admin side: sends a command. Returns the command id, or null if not connected. */
    public String sendCommand(String action, JSONObject params) {
        if (transport == null || !transport.isConnected() || key == null) return null;
        try {
            JSONObject cmd = new JSONObject();
            String id = UUID.randomUUID().toString();
            cmd.put("type", "command");
            cmd.put("id", id);
            cmd.put("ts", System.currentTimeMillis());
            cmd.put("nonce", Crypto.randomNonce());
            cmd.put("action", action);
            if (params != null) cmd.put("params", params);
            return publishEncrypted("cmd", cmd, false) ? id : null;
        } catch (Exception e) {
            return null;
        }
    }

    private void sendAck(String id, String action, boolean ok, String message, JSONObject extra) {
        try {
            JSONObject ack = new JSONObject();
            ack.put("type", "ack");
            ack.put("id", id);
            ack.put("action", action);
            ack.put("ok", ok);
            ack.put("message", message);
            ack.put("ts", System.currentTimeMillis());
            if (extra != null) {
                JSONArray names = extra.names();
                if (names != null) {
                    for (int i = 0; i < names.length(); i++) {
                        String name = names.optString(i);
                        ack.put(name, extra.opt(name));
                    }
                }
            }
            publishEncrypted("ack", ack, false);
        } catch (Exception ignored) {}
        // Fresh status after every command so the dashboard reflects reality.
        mainHandler.postDelayed(this::publishStatus, 600);
    }

    // ---- Command execution (Host) ----

    private void handleCommand(JSONObject cmd) {
        String id = cmd.optString("id");
        String action = cmd.optString("action");
        long ts = cmd.optLong("ts", 0);
        String nonce = cmd.optString("nonce", "");
        String rejection = replayGuard.check(ts, nonce, System.currentTimeMillis());
        if (rejection != null) {
            sendAck(id, action, false, rejection, null);
            return;
        }
        JSONObject params = cmd.optJSONObject("params");
        if (params == null) params = new JSONObject();
        final JSONObject p = params;
        commandExecutor.execute(() -> executeCommand(id, action, p));
    }

    private void executeCommand(String id, String action, JSONObject p) {
        try {
            switch (action) {
                case "ping":
                    sendAck(id, action, true, "pong", null);
                    break;
                case "refresh":
                    publishStatus();
                    sendAck(id, action, true, "Status refreshed.", null);
                    break;
                case "set_wifi":
                    toggleViaSettings(id, action, "wifi", p.optBoolean("on"));
                    break;
                case "set_hotspot":
                    toggleViaSettings(id, action, "hotspot", p.optBoolean("on"));
                    break;
                case "set_torch":
                    setTorch(id, p.optBoolean("on"));
                    break;
                case "set_volume":
                    setVolume(id, p.optString("stream", "media"), p.optInt("level", -1));
                    break;
                case "set_ringer":
                    setRinger(id, p.optString("mode", "ring"));
                    break;
                case "ring_start":
                    startRing(id);
                    break;
                case "ring_stop":
                    stopRingInternal();
                    sendAck(id, action, true, "Ringing stopped.", null);
                    break;
                case "set_brightness":
                    setBrightness(id, p.optInt("value", -1));
                    break;
                case "lock":
                    if (Build.VERSION.SDK_INT < 28) {
                        sendAck(id, action, false, "Lock needs Android 9 or newer.", null);
                    } else if (!RemoteAccessibilityService.isRunning()) {
                        sendAck(id, action, false,
                                "Accessibility helper is off on the second phone.", null);
                    } else if (RemoteAccessibilityService.lockScreen()) {
                        sendAck(id, action, true, "Screen locked.", null);
                    } else {
                        sendAck(id, action, false, "Lock request was refused.", null);
                    }
                    break;
                case "location":
                    fetchLocation(id);
                    break;
                default:
                    sendAck(id, action, false, "Unknown command: " + action, null);
            }
        } catch (Exception e) {
            sendAck(id, action, false, "Error: " + e.getMessage(), null);
        }
    }

    private void toggleViaSettings(String id, String action, String kind, boolean desired) {
        String label = "wifi".equals(kind) ? "Wi-Fi" : "Hotspot";
        boolean current = "wifi".equals(kind) ? isWifiOn() : DeviceState.isHotspotOn(this);
        if (current == desired) {
            sendAck(id, action, true, label + " is already " + (desired ? "on." : "off."), null);
            return;
        }
        if (!RemoteAccessibilityService.isRunning()) {
            sendAck(id, action, false, "Accessibility helper is off on the second phone. "
                    + "Android does not let apps toggle " + label + " directly.", null);
            return;
        }
        KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
        if (km != null && km.isKeyguardLocked()) {
            sendAck(id, action, false, "Second phone is locked, so Settings cannot be opened.", null);
            return;
        }
        RemoteAccessibilityService.requestToggle(kind, desired);
        launchSettingsViaFullScreenIntent(kind);
        long deadline = System.currentTimeMillis() + 14000;
        boolean done = false;
        while (System.currentTimeMillis() < deadline) {
            try { Thread.sleep(500); } catch (InterruptedException e) { break; }
            boolean now = "wifi".equals(kind) ? isWifiOn() : DeviceState.isHotspotOn(this);
            if (now == desired) { done = true; break; }
        }
        boolean clicked = RemoteAccessibilityService.pendingWasClicked();
        RemoteAccessibilityService.clearPending();
        // Leave the Settings screen again.
        mainHandler.postDelayed(RemoteAccessibilityService::goBack, 500);
        if (done) {
            sendAck(id, action, true, label + " turned " + (desired ? "on." : "off."), null);
        } else if (!clicked) {
            sendAck(id, action, false, "Could not find the " + label
                    + " switch on this phone's Settings screen.", null);
        } else {
            sendAck(id, action, false, "Tapped the " + label
                    + " switch but its state did not change.", null);
        }
    }

    private boolean isWifiOn() {
        WifiManager wifi = (WifiManager) getApplicationContext()
                .getSystemService(Context.WIFI_SERVICE);
        return wifi != null && wifi.isWifiEnabled();
    }

    private void launchSettingsViaFullScreenIntent(String kind) {
        Intent trampoline = new Intent(this, TrampolineActivity.class)
                .putExtra(TrampolineActivity.EXTRA_KIND, kind)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT
                | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent pi = PendingIntent.getActivity(this, 77, trampoline, flags);
        Notification.Builder builder = notificationBuilder(CH_ALERTS)
                .setSmallIcon(R.drawable.ic_wifi)
                .setContentTitle(Variant.APP_NAME)
                .setContentText("Opening Settings to change "
                        + ("wifi".equals(kind) ? "Wi-Fi" : "Hotspot") + "...")
                .setCategory(Notification.CATEGORY_CALL)
                .setPriority(Notification.PRIORITY_HIGH)
                .setFullScreenIntent(pi, true)
                .setAutoCancel(true);
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(FSI_NOTIF_ID, builder.build());
        mainHandler.postDelayed(() -> {
            NotificationManager n = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (n != null) n.cancel(FSI_NOTIF_ID);
        }, 8000);
    }

    private void setTorch(String id, boolean on) {
        try {
            CameraManager cm = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
            String flashId = null;
            if (cm != null) {
                for (String camId : cm.getCameraIdList()) {
                    Boolean flash = cm.getCameraCharacteristics(camId)
                            .get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                    if (flash != null && flash) { flashId = camId; break; }
                }
            }
            if (cm == null || flashId == null) {
                sendAck(id, "set_torch", false, "No camera flash found on this phone.", null);
                return;
            }
            cm.setTorchMode(flashId, on);
            Prefs.setTorchOn(this, on);
            sendAck(id, "set_torch", true, "Torch turned " + (on ? "on." : "off."), null);
        } catch (Exception e) {
            sendAck(id, "set_torch", false, "Torch failed: " + e.getMessage(), null);
        }
    }

    private void setVolume(String id, String stream, int level) {
        AudioManager audio = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        if (audio == null || level < 0) {
            sendAck(id, "set_volume", false, "Invalid volume request.", null);
            return;
        }
        int streamType = "ring".equals(stream)
                ? AudioManager.STREAM_RING : AudioManager.STREAM_MUSIC;
        int max = audio.getStreamMaxVolume(streamType);
        int clamped = Math.max(0, Math.min(max, level));
        try {
            audio.setStreamVolume(streamType, clamped, 0);
            sendAck(id, "set_volume", true,
                    ("ring".equals(stream) ? "Ring" : "Media") + " volume set to "
                            + clamped + "/" + max + ".", null);
        } catch (SecurityException e) {
            sendAck(id, "set_volume", false,
                    "Blocked by Do Not Disturb policy on the second phone.", null);
        }
    }

    private void setRinger(String id, String mode) {
        AudioManager audio = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (audio == null) {
            sendAck(id, "set_ringer", false, "Audio service unavailable.", null);
            return;
        }
        int target = "silent".equals(mode) ? AudioManager.RINGER_MODE_SILENT
                : "vibrate".equals(mode) ? AudioManager.RINGER_MODE_VIBRATE
                : AudioManager.RINGER_MODE_NORMAL;
        if (target == AudioManager.RINGER_MODE_SILENT
                && (nm == null || !nm.isNotificationPolicyAccessGranted())) {
            sendAck(id, "set_ringer", false,
                    "Silent mode needs Do Not Disturb access on the second phone.", null);
            return;
        }
        try {
            audio.setRingerMode(target);
            sendAck(id, "set_ringer", true, "Ringer mode set to " + mode + ".", null);
        } catch (SecurityException e) {
            sendAck(id, "set_ringer", false,
                    "Blocked by Do Not Disturb policy on the second phone.", null);
        }
    }

    private void startRing(String id) {
        stopRingInternal();
        AudioManager audio = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        if (audio != null) {
            priorAlarmVolume = audio.getStreamVolume(AudioManager.STREAM_ALARM);
            try {
                audio.setStreamVolume(AudioManager.STREAM_ALARM,
                        audio.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0);
            } catch (Exception ignored) {}
        }
        Uri uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM);
        if (uri == null) uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
        ringtone = RingtoneManager.getRingtone(this, uri);
        if (ringtone != null) {
            if (Build.VERSION.SDK_INT >= 28) ringtone.setLooping(true);
            ringtone.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build());
            ringtone.play();
        }
        Vibrator vibrator = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
        if (vibrator != null) {
            long[] pattern = {0, 600, 300, 600, 300, 600};
            if (Build.VERSION.SDK_INT >= 26) {
                vibrator.vibrate(VibrationEffect.createWaveform(pattern, 0));
            } else {
                vibrator.vibrate(pattern, 0);
            }
        }
        mainHandler.postDelayed(ringStopRunnable, 30000);
        sendAck(id, "ring_start", true, "Ringing loudly for 30 seconds.", null);
    }

    private void stopRingInternal() {
        mainHandler.removeCallbacks(ringStopRunnable);
        if (ringtone != null) {
            try { ringtone.stop(); } catch (Exception ignored) {}
            ringtone = null;
        }
        Vibrator vibrator = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
        if (vibrator != null) vibrator.cancel();
        if (priorAlarmVolume >= 0) {
            AudioManager audio = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            if (audio != null) {
                try {
                    audio.setStreamVolume(AudioManager.STREAM_ALARM, priorAlarmVolume, 0);
                } catch (Exception ignored) {}
            }
            priorAlarmVolume = -1;
        }
    }

    private void setBrightness(String id, int value) {
        if (value < 0) {
            sendAck(id, "set_brightness", false, "Invalid brightness value.", null);
            return;
        }
        if (Build.VERSION.SDK_INT >= 23 && !Settings.System.canWrite(this)) {
            sendAck(id, "set_brightness", false,
                    "Modify system settings access is off on the second phone.", null);
            return;
        }
        int clamped = Math.max(1, Math.min(255, value));
        try {
            Settings.System.putInt(getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
            Settings.System.putInt(getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS, clamped);
            sendAck(id, "set_brightness", true, "Brightness set to " + clamped + "/255.", null);
        } catch (Exception e) {
            sendAck(id, "set_brightness", false, "Brightness failed: " + e.getMessage(), null);
        }
    }

    private void fetchLocation(String id) {
        boolean fine = checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
        boolean coarse = checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
        if (!fine && !coarse) {
            sendAck(id, "location", false, "Location permission is off on the second phone.", null);
            return;
        }
        LocationManager lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) {
            sendAck(id, "location", false, "Location service unavailable.", null);
            return;
        }
        Location lastKnown = null;
        for (String provider : new String[]{LocationManager.GPS_PROVIDER,
                LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER}) {
            try {
                Location loc = lm.getLastKnownLocation(provider);
                if (loc != null && (lastKnown == null || loc.getTime() > lastKnown.getTime())) {
                    lastKnown = loc;
                }
            } catch (Exception ignored) {}
        }
        final Location fallback = lastKnown;
        final boolean[] answered = {false};
        HandlerThread thread = new HandlerThread("nobiremote-location");
        thread.start();
        Handler handler = new Handler(thread.getLooper());
        LocationListener listener = new LocationListener() {
            @Override
            public void onLocationChanged(Location location) {
                if (answered[0]) return;
                answered[0] = true;
                try { lm.removeUpdates(this); } catch (Exception ignored) {}
                thread.quitSafely();
                sendLocationAck(id, location, false);
            }
            @Override public void onStatusChanged(String provider, int status, Bundle extras) {}
            @Override public void onProviderEnabled(String provider) {}
            @Override public void onProviderDisabled(String provider) {}
        };
        boolean requested = false;
        for (String provider : new String[]{LocationManager.GPS_PROVIDER,
                LocationManager.NETWORK_PROVIDER}) {
            try {
                if (lm.isProviderEnabled(provider)) {
                    lm.requestLocationUpdates(provider, 0, 0, listener, thread.getLooper());
                    requested = true;
                }
            } catch (Exception ignored) {}
        }
        if (!requested) {
            thread.quitSafely();
            if (fallback != null) sendLocationAck(id, fallback, true);
            else sendAck(id, "location", false,
                    "Location is switched off on the second phone.", null);
            return;
        }
        handler.postDelayed(() -> {
            if (answered[0]) return;
            answered[0] = true;
            try { lm.removeUpdates(listener); } catch (Exception ignored) {}
            thread.quitSafely();
            if (fallback != null) sendLocationAck(id, fallback, true);
            else sendAck(id, "location", false, "No location fix within 20 seconds.", null);
        }, 20000);
    }

    private void sendLocationAck(String id, Location loc, boolean lastKnown) {
        try {
            JSONObject extra = new JSONObject();
            extra.put("lat", loc.getLatitude());
            extra.put("lon", loc.getLongitude());
            extra.put("accuracy", loc.hasAccuracy() ? loc.getAccuracy() : -1);
            extra.put("ageMs", Math.max(0, System.currentTimeMillis() - loc.getTime()));
            extra.put("provider", loc.getProvider() == null ? "" : loc.getProvider());
            extra.put("lastKnown", lastKnown);
            sendAck(id, "location", true,
                    lastKnown ? "Last known location." : "Current location.", extra);
        } catch (Exception e) {
            sendAck(id, "location", false, "Location failed: " + e.getMessage(), null);
        }
    }

    // ---- Notifications ----

    private void createChannels() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        nm.createNotificationChannel(new NotificationChannel(
                CH_CONNECTION, "Remote connection", NotificationManager.IMPORTANCE_LOW));
        nm.createNotificationChannel(new NotificationChannel(
                CH_ALERTS, "Remote actions", NotificationManager.IMPORTANCE_HIGH));
        nm.createNotificationChannel(new NotificationChannel(
                CH_FORWARDED, "Forwarded notifications", NotificationManager.IMPORTANCE_LOW));
    }

    private Notification.Builder notificationBuilder(String channel) {
        if (Build.VERSION.SDK_INT >= 26) return new Notification.Builder(this, channel);
        return new Notification.Builder(this);
    }

    private Notification buildConnectionNotification() {
        boolean host = !Variant.IS_ADMIN;
        String title = host ? "From My Heart is on" : "NobiRemote Admin is connected";
        String text;
        if ("connected".equals(connectionState)) {
            text = host ? "Connected. Sam\u2019s Admin app can help with this phone."
                    : "Connected to " + Prefs.pairedDeviceName(this) + ".";
        } else if ("connecting".equals(connectionState)) {
            text = "Connecting...";
        } else {
            text = "Offline. Check internet connection.";
        }
        Intent open = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT
                | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent pi = PendingIntent.getActivity(this, 1, open, flags);
        return notificationBuilder(CH_CONNECTION)
                .setSmallIcon(R.drawable.ic_wifi)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(pi)
                .setOngoing(true)
                .setPriority(Notification.PRIORITY_LOW)
                .build();
    }

    private void updateConnectionNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIF_ID, buildConnectionNotification());
    }

    private void postForwardedNotification(JSONObject item) {
        String app = item.optString("app", "App");
        String title = item.optString("title", "");
        String text = item.optString("text", "");
        Intent open = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT
                | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent pi = PendingIntent.getActivity(this, FORWARDED_NOTIF_ID, open, flags);
        String heading = title.isEmpty() || title.equalsIgnoreCase(app)
                ? app : app + ": " + title;
        Notification notification = notificationBuilder(CH_FORWARDED)
                .setSmallIcon(R.drawable.ic_bell)
                .setContentTitle(NotifyListenerService.cap(heading, 120))
                .setContentText(NotifyListenerService.cap(text, 300))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setPriority(Notification.PRIORITY_LOW)
                .build();
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        // Same id every time: the shade shows ONE forwarded notification,
        // replaced by the newest, never a stack.
        if (nm != null) nm.notify(FORWARDED_NOTIF_ID, notification);
    }

    private void notifyUi() {
        mainHandler.post(() -> {
            for (UiListener l : UI_LISTENERS) l.onStateChanged();
        });
    }
}
