package com.nobi.nobiremote;

import android.app.Notification;
import android.content.pm.ApplicationInfo;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import org.json.JSONObject;

/**
 * On the Host phone, forwards new notifications (app, title, text, time) to
 * the paired Admin phone over the encrypted channel. Own-app notifications and
 * group summaries are skipped.
 */
public class NotifyListenerService extends NotificationListenerService {

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        try {
            if (sbn == null) return;
            // Consent gate: never forward notifications without consent.
            if (Variant.IS_ADMIN || !Prefs.hostEnabled(this) || !Prefs.giftConsent(this)) return;
            if (getPackageName().equals(sbn.getPackageName())) return;
            Notification n = sbn.getNotification();
            if (n == null) return;
            if ((n.flags & Notification.FLAG_GROUP_SUMMARY) != 0) return;
            Bundle extras = n.extras;
            if (extras == null) return;
            String title = charSeq(extras.getCharSequence(Notification.EXTRA_TITLE));
            String text = charSeq(extras.getCharSequence(Notification.EXTRA_BIG_TEXT));
            if (text.isEmpty()) text = charSeq(extras.getCharSequence(Notification.EXTRA_TEXT));
            if (title.isEmpty() && text.isEmpty()) return;

            String appLabel = sbn.getPackageName();
            try {
                ApplicationInfo info = getPackageManager().getApplicationInfo(sbn.getPackageName(), 0);
                appLabel = String.valueOf(getPackageManager().getApplicationLabel(info));
            } catch (Exception ignored) {}

            JSONObject item = new JSONObject();
            item.put("type", "notification");
            item.put("id", java.util.UUID.randomUUID().toString());
            item.put("app", appLabel);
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

    private String charSeq(CharSequence cs) {
        return cs == null ? "" : cs.toString().trim();
    }
}
