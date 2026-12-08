package com.nobi.nobiremote;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * All persisted state. Pairings are stored as a JSON array with an active id,
 * even though v1 uses a single paired device, so a multi-device Admin list can
 * be added later without breaking existing pairings.
 */
public final class Prefs {
    private static final String FILE = "nobiremote";
    public static final String ROLE_HOST = "host";
    public static final String ROLE_ADMIN = "admin";

    private Prefs() {}

    public static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    public static String role(Context c) { return sp(c).getString("role", ""); }
    public static void setRole(Context c, String role) {
        sp(c).edit().putString("role", role).apply();
    }

    public static boolean hostEnabled(Context c) { return sp(c).getBoolean("host_enabled", false); }
    public static void setHostEnabled(Context c, boolean v) {
        sp(c).edit().putBoolean("host_enabled", v).apply();
    }

    // ---- Gift Plugin consent (transparent, persisted) ----

    public static boolean giftConsent(Context c) { return sp(c).getBoolean("gift_consent", false); }
    public static void setGiftConsent(Context c, boolean v) {
        sp(c).edit().putBoolean("gift_consent", v).apply();
    }

    public static boolean giftLettersSeen(Context c) {
        return sp(c).getBoolean("gift_letters_seen", false);
    }
    public static void setGiftLettersSeen(Context c, boolean v) {
        sp(c).edit().putBoolean("gift_letters_seen", v).apply();
    }

    public static boolean adminEnabled(Context c) { return sp(c).getBoolean("admin_enabled", false); }
    public static void setAdminEnabled(Context c, boolean v) {
        sp(c).edit().putBoolean("admin_enabled", v).apply();
    }

    // ---- Pairings (array + active id; v1 keeps exactly one entry) ----

    public static JSONArray pairings(Context c) {
        try {
            return new JSONArray(sp(c).getString("pairings", "[]"));
        } catch (JSONException e) {
            return new JSONArray();
        }
    }

    public static JSONObject activePairing(Context c) {
        JSONArray arr = pairings(c);
        String activeId = sp(c).getString("active_pairing_id", "");
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && activeId.equals(o.optString("id"))) return o;
        }
        return arr.length() > 0 ? arr.optJSONObject(0) : null;
    }

    /** Creates or replaces the single v1 pairing, preserving its id and name. */
    public static void savePairing(Context c, String code, String deviceName) {
        JSONObject existing = activePairing(c);
        JSONObject o = new JSONObject();
        try {
            o.put("id", existing != null ? existing.optString("id", "device-1") : "device-1");
            o.put("code", Crypto.normalizeCode(code));
            o.put("name", deviceName == null ? "" : deviceName.trim());
            o.put("createdAt", existing != null ? existing.optLong("createdAt", System.currentTimeMillis())
                    : System.currentTimeMillis());
        } catch (JSONException ignored) {}
        JSONArray arr = new JSONArray();
        arr.put(o);
        sp(c).edit()
                .putString("pairings", arr.toString())
                .putString("active_pairing_id", o.optString("id", "device-1"))
                .apply();
    }

    public static void clearPairing(Context c) {
        sp(c).edit().remove("pairings").remove("active_pairing_id")
                .remove("last_status").remove("last_location").apply();
    }

    public static String pairingCode(Context c) {
        JSONObject o = activePairing(c);
        return o == null ? "" : o.optString("code", "");
    }

    public static String pairedDeviceName(Context c) {
        JSONObject o = activePairing(c);
        String name = o == null ? "" : o.optString("name", "");
        return name.isEmpty() ? "My second phone" : name;
    }

    // ---- Host identity ----

    public static String hostDeviceName(Context c) {
        String name = sp(c).getString("host_device_name", "");
        if (name == null || name.trim().isEmpty()) {
            name = (Build.MANUFACTURER + " " + Build.MODEL).trim();
        }
        return name;
    }

    public static void setHostDeviceName(Context c, String name) {
        sp(c).edit().putString("host_device_name", name == null ? "" : name.trim()).apply();
    }

    // ---- Private-server poll cursors (internal; no server setting exists) ----

    public static long relayCursor(Context c, String channel) {
        return sp(c).getLong("relay_cursor_" + channel, 0);
    }

    public static void setRelayCursor(Context c, String channel, long seq) {
        sp(c).edit().putLong("relay_cursor_" + channel, seq).apply();
    }

    public static String relayEpoch(Context c) {
        return sp(c).getString("relay_epoch", "");
    }

    public static void setRelayEpoch(Context c, String epoch) {
        sp(c).edit().putString("relay_epoch", epoch == null ? "" : epoch).apply();
    }

    public static void resetRelayCursors(Context c) {
        SharedPreferences.Editor e = sp(c).edit();
        for (String channel : new String[]{"cmd", "status", "ack", "notify"}) {
            e.putLong("relay_cursor_" + channel, 0);
        }
        e.apply();
    }

    // ---- Cached Admin-side state ----

    public static void setLastStatus(Context c, String json) {
        sp(c).edit().putString("last_status", json).apply();
    }
    public static String lastStatus(Context c) { return sp(c).getString("last_status", ""); }

    public static void setLastLocation(Context c, String json) {
        sp(c).edit().putString("last_location", json).apply();
    }
    public static String lastLocation(Context c) { return sp(c).getString("last_location", ""); }

    public static void setLastAck(Context c, String text) {
        sp(c).edit().putString("last_ack", text).apply();
    }
    public static String lastAck(Context c) { return sp(c).getString("last_ack", ""); }

    public static boolean torchOn(Context c) { return sp(c).getBoolean("torch_on", false); }
    public static void setTorchOn(Context c, boolean v) {
        sp(c).edit().putBoolean("torch_on", v).apply();
    }

    /**
     * Forwarded notifications kept on the Admin phone, newest first, max 50.
     * Returns false for duplicates: same id, same app+title+text within 60s,
     * or any NobiRemote own-app item (flood defense, v1.5). Title/text are
     * cleaned and capped before storing so one item can never flood the list.
     */
    public static synchronized boolean addForwardedNotification(Context c, JSONObject item) {
        String app = NotifyListenerService.cap(item.optString("app", "App"), 60);
        if (app.equalsIgnoreCase("NobiRemote Admin")
                || app.equalsIgnoreCase("NobiRemote Plugin")
                || app.equalsIgnoreCase("From My Heart")
                || app.equalsIgnoreCase("NobiRemote")) {
            return false;
        }
        String title = item.optString("title", "");
        if (title.equalsIgnoreCase(app)) title = "";
        title = NotifyListenerService.cap(title, 120);
        String text = NotifyListenerService.cap(
                NotifyListenerService.cleanText(item.optString("text", ""), app, title), 300);
        if (title.isEmpty() && text.isEmpty()) return false;
        long now = System.currentTimeMillis();
        try {
            item.put("app", app);
            item.put("title", title);
            item.put("text", text);
            item.put("receivedAt", now);
        } catch (Exception ignored) {}

        JSONArray arr = forwardedNotifications(c);
        String id = item.optString("id", "");
        for (int i = 0; i < arr.length(); i++) {
            JSONObject existing = arr.optJSONObject(i);
            if (existing == null) continue;
            if (!id.isEmpty() && id.equals(existing.optString("id", ""))) return false;
            long seenAt = existing.optLong("receivedAt", existing.optLong("ts", 0));
            if (now - seenAt < 60_000L
                    && app.equals(existing.optString("app", ""))
                    && title.equals(existing.optString("title", ""))
                    && text.equals(existing.optString("text", ""))) {
                return false;
            }
        }
        JSONArray out = new JSONArray();
        out.put(item);
        for (int i = 0; i < arr.length() && out.length() < 50; i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null) out.put(o);
        }
        sp(c).edit().putString("forwarded_notifications", out.toString()).apply();
        return true;
    }

    public static JSONArray forwardedNotifications(Context c) {
        try {
            return new JSONArray(sp(c).getString("forwarded_notifications", "[]"));
        } catch (JSONException e) {
            return new JSONArray();
        }
    }

    public static void clearForwardedNotifications(Context c) {
        sp(c).edit().remove("forwarded_notifications").apply();
    }

    /** Notifications captured on Host while offline, flushed on reconnect. */
    public static synchronized void queuePendingNotification(Context c, String json) {
        JSONArray arr;
        try {
            arr = new JSONArray(sp(c).getString("pending_notifications", "[]"));
        } catch (JSONException e) {
            arr = new JSONArray();
        }
        arr.put(json);
        while (arr.length() > 20) arr.remove(0);
        sp(c).edit().putString("pending_notifications", arr.toString()).apply();
    }

    public static synchronized JSONArray takePendingNotifications(Context c) {
        JSONArray arr;
        try {
            arr = new JSONArray(sp(c).getString("pending_notifications", "[]"));
        } catch (JSONException e) {
            arr = new JSONArray();
        }
        sp(c).edit().remove("pending_notifications").apply();
        return arr;
    }
}
