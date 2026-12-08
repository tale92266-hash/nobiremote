package com.nobi.nobiremote;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.provider.Settings;

/**
 * Launched through a full-screen intent when a Wi-Fi/Hotspot toggle command
 * arrives while the app is in the background (background activity starts are
 * blocked on Android 10+). Immediately opens the right Settings screen so the
 * accessibility helper can tap the switch, then finishes.
 */
public class TrampolineActivity extends Activity {
    public static final String EXTRA_KIND = "kind";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        String kind = getIntent() != null ? getIntent().getStringExtra(EXTRA_KIND) : null;
        Intent target;
        if ("hotspot".equals(kind)) {
            target = new Intent("android.settings.TETHER_SETTINGS");
            // Fall back to wireless settings if the OEM has no tether screen.
            if (target.resolveActivity(getPackageManager()) == null) {
                target = new Intent(Settings.ACTION_WIRELESS_SETTINGS);
            }
        } else {
            target = new Intent(Settings.ACTION_WIFI_SETTINGS);
        }
        target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(target);
        } catch (Exception e) {
            try {
                startActivity(new Intent(Settings.ACTION_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (Exception ignored) {}
        }
        finish();
    }
}
