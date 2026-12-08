package com.nobi.nobiremote;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Environment;
import android.os.StatFs;
import android.os.SystemClock;
import android.provider.Settings;

import org.json.JSONException;
import org.json.JSONObject;

import java.lang.reflect.Method;
import java.net.NetworkInterface;
import java.util.Collections;

/** Collects the Host phone's status snapshot that the Admin dashboard shows. */
public final class DeviceState {
    private DeviceState() {}

    public static JSONObject collect(Context context) {
        Context c = context.getApplicationContext();
        JSONObject s = new JSONObject();
        try {
            s.put("type", "status");
            s.put("ts", System.currentTimeMillis());
            s.put("online", true);
            s.put("deviceName", Prefs.hostDeviceName(c));
            s.put("model", (Build.MANUFACTURER + " " + Build.MODEL).trim());
            s.put("android", Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")");

            // Battery
            Intent battery = c.registerReceiver(null,
                    new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (battery != null) {
                int level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                int pct = (level >= 0 && scale > 0) ? Math.round(level * 100f / scale) : -1;
                int status = battery.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                int health = battery.getIntExtra(BatteryManager.EXTRA_HEALTH, -1);
                int tempTenths = battery.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1);
                s.put("battery", pct);
                s.put("charging", status == BatteryManager.BATTERY_STATUS_CHARGING
                        || status == BatteryManager.BATTERY_STATUS_FULL);
                s.put("batteryTempC", tempTenths >= 0 ? tempTenths / 10.0 : JSONObject.NULL);
                s.put("batteryHealth", healthName(health));
            }

            // Wi-Fi
            WifiManager wifi = (WifiManager) c.getSystemService(Context.WIFI_SERVICE);
            boolean wifiOn = wifi != null && wifi.isWifiEnabled();
            s.put("wifiOn", wifiOn);
            String ssid = "";
            int rssi = 0;
            if (wifi != null && wifiOn) {
                try {
                    WifiInfo info = wifi.getConnectionInfo();
                    if (info != null) {
                        ssid = info.getSSID() == null ? "" : info.getSSID().replace("\"", "");
                        if ("<unknown ssid>".equals(ssid)) ssid = "";
                        rssi = info.getRssi();
                    }
                } catch (Exception ignored) {}
            }
            s.put("wifiSsid", ssid);
            s.put("wifiRssi", rssi);
            s.put("hotspotOn", isHotspotOn(c));
            s.put("torchOn", Prefs.torchOn(c));

            // Audio
            AudioManager audio = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
            if (audio != null) {
                s.put("mediaVolume", audio.getStreamVolume(AudioManager.STREAM_MUSIC));
                s.put("mediaVolumeMax", audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
                s.put("ringVolume", audio.getStreamVolume(AudioManager.STREAM_RING));
                s.put("ringVolumeMax", audio.getStreamMaxVolume(AudioManager.STREAM_RING));
                s.put("ringerMode", ringerName(audio.getRingerMode()));
            }

            // Brightness
            try {
                s.put("brightness", Settings.System.getInt(
                        c.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS));
            } catch (Exception e) {
                s.put("brightness", -1);
            }

            // Storage / RAM / uptime / network
            StatFs stat = new StatFs(Environment.getDataDirectory().getPath());
            s.put("storageFree", stat.getAvailableBytes());
            s.put("storageTotal", stat.getTotalBytes());
            ActivityManager am = (ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                s.put("ramFree", mi.availMem);
                s.put("ramTotal", mi.totalMem);
            }
            s.put("uptimeMs", SystemClock.elapsedRealtime());
            s.put("networkType", networkType(c));
        } catch (JSONException ignored) {}
        return s;
    }

    private static String healthName(int health) {
        switch (health) {
            case BatteryManager.BATTERY_HEALTH_GOOD: return "Good";
            case BatteryManager.BATTERY_HEALTH_OVERHEAT: return "Overheating";
            case BatteryManager.BATTERY_HEALTH_DEAD: return "Dead";
            case BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE: return "Over voltage";
            case BatteryManager.BATTERY_HEALTH_COLD: return "Cold";
            default: return "Unknown";
        }
    }

    public static String ringerName(int mode) {
        switch (mode) {
            case AudioManager.RINGER_MODE_SILENT: return "silent";
            case AudioManager.RINGER_MODE_VIBRATE: return "vibrate";
            default: return "ring";
        }
    }

    private static String networkType(Context c) {
        try {
            ConnectivityManager cm =
                    (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return "Unknown";
            Network network = cm.getActiveNetwork();
            if (network == null) return "Offline";
            NetworkCapabilities caps = cm.getNetworkCapabilities(network);
            if (caps == null) return "Unknown";
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return "Wi-Fi";
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) return "Mobile data";
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return "Ethernet";
            return "Connected";
        } catch (Exception e) {
            return "Unknown";
        }
    }

    /**
     * Hotspot state has no public API. Try the hidden WifiManager method first,
     * then fall back to looking for an AP network interface.
     */
    public static boolean isHotspotOn(Context c) {
        try {
            WifiManager wifi = (WifiManager) c.getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wifi != null) {
                Method m = wifi.getClass().getMethod("isWifiApEnabled");
                Object result = m.invoke(wifi);
                if (result instanceof Boolean) return (Boolean) result;
            }
        } catch (Exception ignored) {}
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                String name = ni.getName();
                if (ni.isUp() && (name.startsWith("ap") || name.equals("wlan1")
                        || name.startsWith("swlan"))) {
                    return true;
                }
            }
        } catch (Exception ignored) {}
        return false;
    }
}
