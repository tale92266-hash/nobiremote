package com.nobi.nobiremote;

import android.app.Notification;
import android.content.pm.ApplicationInfo;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import org.json.JSONObject;

import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * On the Host phone, forwards new notifications (app, title, text, time) to
 * the paired Admin phone over the encrypted channel.
 *
 * Flood-proofing (v1.5): notifications from any NobiRemote package are never
 * forwarded (forwarding the Admin app's own local notifications created a
 * self-amplifying loop), ongoing/foreground-service and group-summary
 * notifications are skipped, title/text are capped and de-duplicated, and
 * identical notifications within 60 seconds are suppressed.
 */
public class NotifyListenerService extends NotificationListenerService {

    /** Packages whose notifications must NEVER be forwarded. */
    private static final Set<String> EXCLUDED_PACKAGES = new HashSet<>();
    static {
        EXCLUDED_PACKAGES.add("com.nobi.nobiremote.plugin");
        EXCLUDED_PACKAGES.add("com.nobi.nobiremote.admin");
        EXCLUDED_PACKAGES.add("com.nobi.nobiremote");
    }

    private static final int MAX_TITLE_CHARS = 120;
    private static final int MAX_TEXT_CHARS = 300;
    private static final long DEDUPE_WINDOW_MS = 60_000L;
    private static final int DEDUPE_CACHE_MAX = 200;

    /** content hash -> first-seen time, bounded. */
    private static final LinkedHashMap<String, Long> RECENT = new LinkedHashMap<>();

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        try {
            if (sbn == null) return;
            // Consent gate: never forward notifications without consent.
            if (Variant.IS_ADMIN || !Prefs.hostEnabled(this) || !Prefs.giftConsent(this)) return;
            String pkg = sbn.getPackageName();
            if (pkg == null || pkg.equals(getPackageName())
                    || EXCLUDED_PACKAGES.contains(pkg)) return;
            Notification n = sbn.getNotification();
            if (n == null) return;
            if ((n.flags & Notification.FLAG_GROUP_SUMMARY) != 0) return;
            if ((n.flags & Notification.FLAG_ONGOING_EVENT) != 0) return;
            if ((n.flags & Notification.FLAG_FOREGROUND_SERVICE) != 0) return;
            if (sbn.isOngoing()) return;
            Bundle extras = n.extras;
            if (extras == null) return;

            String appLabel = pkg;
            try {
                ApplicationInfo info = getPackageManager().getApplicationInfo(pkg, 0);
                appLabel = String.valueOf(getPackageManager().getApplicationLabel(info));
            } catch (Exception ignored) {}

            String title = charSeq(extras.getCharSequence(Notification.EXTRA_TITLE));
            // Prefer EXTRA_TEXT; EXTRA_BIG_TEXT often repeats the title/app
            // label line after line and caused the flood text to grow.
            String text = charSeq(extras.getCharSequence(Notification.EXTRA_TEXT));
            if (text.isEmpty()) {
                text = charSeq(extras.getCharSequence(Notification.EXTRA_BIG_TEXT));
            }
            if (title.equalsIgnoreCase(appLabel)) title = "";
            text = cleanText(text, appLabel, title);
            title = cap(title, MAX_TITLE_CHARS);
            text = cap(text, MAX_TEXT_CHARS);
            if (title.isEmpty() && text.isEmpty()) return;

            if (isDuplicate(pkg, title, text)) return;

            JSONObject item = new JSONObject();
            item.put("type", "notification");
            item.put("id", java.util.UUID.randomUUID().toString());
            item.put("app", cap(appLabel, 60));
            item.put("title", title);
            item.put("text", text);
            item.put("ts", sbn.getPostTime());

            RemoteService svc = RemoteService.instance();
            if (svc == null) {
                Prefs.queuePendingNotification(this, item.toString());
                RemoteService.start(this);
            } else if (!svc.publishNotification(item)) {
                Prefs.queuePendingNotification(this, item.toString());
            }
        } catch (Exception ignored) {}
    }

    /** Suppress identical package+title+text repeats within 60 seconds. */
    private static synchronized boolean isDuplicate(String pkg, String title, String text) {
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<String, Long>> it = RECENT.entrySet().iterator();
        while (it.hasNext()) {
            if (now - it.next().getValue() > DEDUPE_WINDOW_MS) it.remove();
        }
        String key = pkg + "|" + title + "|" + text;
        if (RECENT.containsKey(key)) return true;
        RECENT.put(key, now);
        while (RECENT.size() > DEDUPE_CACHE_MAX) {
            Iterator<String> keys = RECENT.keySet().iterator();
            if (!keys.hasNext()) break;
            keys.next();
            keys.remove();
        }
        return false;
    }

    /**
     * Strip repeated prefix lines (app label / title repeated at line starts,
     * the flood signature) and collapse duplicate consecutive lines.
     */
    static String cleanText(String text, String appLabel, String title) {
        if (text == null) return "";
        StringBuilder out = new StringBuilder();
        String prev = null;
        for (String rawLine : text.split("\n")) {
            String line = rawLine.trim();
            if (line.isEmpty()) continue;
            line = stripPrefix(line, appLabel);
            line = stripPrefix(line, title);
            if (line.isEmpty() || line.equals(prev)) continue;
            if (out.length() > 0) out.append("\n");
            out.append(line);
            prev = line;
        }
        return out.toString().trim();
    }

    private static String stripPrefix(String line, String prefix) {
        if (prefix == null || prefix.isEmpty()) return line;
        String result = line;
        while (result.length() > prefix.length()
                && result.regionMatches(true, 0, prefix, 0, prefix.length())) {
            char next = result.charAt(prefix.length());
            if (next == ':' || next == '-' || next == '\u2014' || next == ' ') {
                result = result.substring(prefix.length()).trim();
                while (result.startsWith(":") || result.startsWith("-")
                        || result.startsWith("\u2014")) {
                    result = result.substring(1).trim();
                }
            } else {
                break;
            }
        }
        return result.equalsIgnoreCase(prefix) ? "" : result;
    }

    static String cap(String s, int max) {
        if (s == null) return "";
        s = s.trim();
        return s.length() <= max ? s : s.substring(0, max - 1).trim() + "\u2026";
    }

    private String charSeq(CharSequence cs) {
        return cs == null ? "" : cs.toString().trim();
    }
}
