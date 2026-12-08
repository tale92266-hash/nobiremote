package com.nobi.nobiremote;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.NotificationManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Single-activity UI, fixed per app at compile time (see Variant).
 * EVERY screen is defined in res/layout/*.xml; this class only binds views
 * and handles actions — no programmatic view building.
 *
 * Admin: XML pairing entry + XML dashboard (her phone details + controls).
 * Plugin ("From My Heart"): XML love letters -> clear consent screen ->
 * XML ready/setup screen. Nothing connects and no permission is requested
 * before "I agree"; after agreeing, runtime permissions are requested right
 * away, special access is guided step by step, and the Host auto-starts so
 * the phone is ready to connect. Stop / withdraw consent always visible.
 */
public class MainActivity extends Activity implements RemoteService.UiListener {
    private String renderedSignature = "";
    private int giftPage = -1;
    private boolean consentDeclined = false;

    // Admin bound views
    private TextView adminDeviceName, adminDeviceModel, adminConnText, adminHostStateText;
    private ImageView adminStatusDot;
    private TextView batteryBigText, batterySubText, wifiSubText, hotspotSubText, torchSubText;
    private TextView lastResultText, testResultText, locationText, notificationsText;
    private TextView detailModel, detailAndroid, detailNetwork, detailStorage, detailRam, detailUptime;
    private Switch wifiSwitch, hotspotSwitch, torchSwitch;
    private SeekBar mediaSeek, ringSeek, brightnessSeek;
    private TextView mediaValText, ringValText, brightnessValText;
    private Button ringerSilentBtn, ringerVibrateBtn, ringerRingBtn, mapsBtn;
    private final List<View> adminControls = new ArrayList<>();
    private boolean suppressSwitchEvents = false;
    private boolean sliderTracking = false;
    private String pendingPingId = null;
    private long pendingPingSentAt = 0;

    // Plugin bound views
    private ImageView pluginStatusDot;
    private TextView pluginStatusText, pluginStatusSub, pluginCodeText, setupProgressText;
    private Button pluginStartBtn, pluginStopBtn, continueSetupBtn;
    private final ImageView[] permIcons = new ImageView[8];
    private final TextView[] permStatuses = new TextView[8];
    private final Button[] permOpenBtns = new Button[8];
    private static final int[] PERM_ICON_IDS = {
            R.id.perm_notifications_icon, R.id.perm_location_icon,
            R.id.perm_accessibility_icon, R.id.perm_notification_access_icon,
            R.id.perm_write_settings_icon, R.id.perm_dnd_icon,
            R.id.perm_battery_icon, R.id.perm_fullscreen_icon};
    private static final int[] PERM_STATUS_IDS = {
            R.id.perm_notifications_status, R.id.perm_location_status,
            R.id.perm_accessibility_status, R.id.perm_notification_access_status,
            R.id.perm_write_settings_status, R.id.perm_dnd_status,
            R.id.perm_battery_status, R.id.perm_fullscreen_status};
    private static final int[] PERM_OPEN_IDS = {
            R.id.perm_notifications_open, R.id.perm_location_open,
            R.id.perm_accessibility_open, R.id.perm_notification_access_open,
            R.id.perm_write_settings_open, R.id.perm_dnd_open,
            R.id.perm_battery_open, R.id.perm_fullscreen_open};

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Prefs.setRole(this, Variant.ROLE);
        if (!Variant.IS_ADMIN && !Prefs.giftConsent(this)) {
            // Consent gate: before "I agree" nothing may connect. Covers
            // upgrades where a Host may have been left running.
            if (Prefs.hostEnabled(this)) {
                String oldCode = Prefs.pairingCode(this);
                Prefs.setHostEnabled(this, false);
                RemoteService.stop(this);
                if (!oldCode.isEmpty()) {
                    new Thread(() -> HttpRelayTransport.unregister(oldCode),
                            "nobiremote-unregister").start();
                }
            }
            if (!Prefs.giftLettersSeen(this)) giftPage = 0;
        }
        render();
    }

    @Override
    protected void onResume() {
        super.onResume();
        RemoteService.addUiListener(this);
        // Auto-resume: consent stands and Host was on -> make sure it runs.
        if (!Variant.IS_ADMIN && Prefs.giftConsent(this) && Prefs.hostEnabled(this)
                && RemoteService.instance() == null) {
            RemoteService.start(this);
        }
        if (Variant.IS_ADMIN && Prefs.adminEnabled(this)
                && !Prefs.pairingCode(this).isEmpty()
                && RemoteService.instance() == null) {
            RemoteService.start(this);
        }
        if (!signature().equals(renderedSignature)) render();
        else refreshDynamic();
    }

    @Override
    protected void onPause() {
        RemoteService.removeUiListener(this);
        super.onPause();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        refreshDynamic();
    }

    @Override
    public void onStateChanged() {
        runOnUiThread(this::refreshDynamic);
    }

    @Override
    public void onAck(JSONObject ack) {
        runOnUiThread(() -> {
            if (pendingPingId != null && pendingPingId.equals(ack.optString("id"))) {
                long latency = System.currentTimeMillis() - pendingPingSentAt;
                if (testResultText != null) {
                    testResultText.setText(ack.optBoolean("ok")
                            ? "Connection OK — reply in " + latency + " ms."
                            : "Test failed: " + ack.optString("message"));
                }
                pendingPingId = null;
            }
            if (!ack.optBoolean("ok")) toast(ack.optString("message", "Command failed."));
            refreshDynamic();
        });
    }

    private String signature() {
        return Variant.ROLE + "|" + (Prefs.pairingCode(this).isEmpty() ? 0 : 1)
                + "|" + Prefs.giftConsent(this) + "|" + giftPage + "|" + consentDeclined;
    }

    private void render() {
        renderedSignature = signature();
        if (!Variant.IS_ADMIN && giftPage >= 0) { renderGift(); return; }
        if (!Variant.IS_ADMIN && !Prefs.giftConsent(this)) { renderConsent(); return; }
        if (Variant.IS_ADMIN) renderAdmin();
        else renderPlugin();
        refreshDynamic();
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    // ================= Gift letters + consent (Plugin, XML) =================

    private static final int[] GIFT_TITLES = {
            R.string.gift_title_1, R.string.gift_title_2,
            R.string.gift_title_3, R.string.gift_title_4};
    private static final int[] GIFT_LETTERS = {
            R.string.gift_letter_1, R.string.gift_letter_2,
            R.string.gift_letter_3, R.string.gift_letter_4};

    private void renderGift() {
        setContentView(R.layout.activity_gift);
        int page = Math.min(giftPage, GIFT_TITLES.length - 1);
        ((TextView) findViewById(R.id.gift_title)).setText(GIFT_TITLES[page]);
        ((TextView) findViewById(R.id.gift_letter)).setText(GIFT_LETTERS[page]);
        StringBuilder dots = new StringBuilder();
        for (int i = 0; i < GIFT_TITLES.length; i++) {
            if (i > 0) dots.append("  ");
            dots.append(i == page ? "\u25CF" : "\u25CB");
        }
        ((TextView) findViewById(R.id.gift_dots)).setText(dots.toString());
        Button next = findViewById(R.id.gift_next);
        next.setText(page == GIFT_TITLES.length - 1
                ? R.string.gift_continue : R.string.gift_next);
        next.setOnClickListener(v -> {
            if (page < GIFT_TITLES.length - 1) giftPage = page + 1;
            else {
                giftPage = -1;
                Prefs.setGiftLettersSeen(this, true);
            }
            render();
        });
    }

    private void renderConsent() {
        setContentView(R.layout.activity_consent);
        TextView status = findViewById(R.id.consent_status);
        if (consentDeclined) {
            status.setText(R.string.consent_declined);
            status.setVisibility(View.VISIBLE);
        }
        findViewById(R.id.consent_agree).setOnClickListener(v -> {
            // The one consent point. Only now: pairing code, auto-start,
            // and permission requests may begin.
            consentDeclined = false;
            Prefs.setGiftConsent(this, true);
            Prefs.setGiftLettersSeen(this, true);
            if (Prefs.pairingCode(this).isEmpty()) {
                Prefs.savePairing(this, Crypto.generateCode(), Prefs.hostDeviceName(this));
            }
            Prefs.setHostEnabled(this, true);
            render();
            RemoteService.start(this);
            requestRuntimePermissions();
        });
        findViewById(R.id.consent_not_now).setOnClickListener(v -> {
            consentDeclined = true;
            Prefs.setGiftLettersSeen(this, true);
            render();
        });
        findViewById(R.id.consent_read_letters).setOnClickListener(v -> {
            giftPage = 0;
            render();
        });
    }

    private void withdrawConsent() {
        String oldCode = Prefs.pairingCode(this);
        Prefs.setHostEnabled(this, false);
        Prefs.setGiftConsent(this, false);
        consentDeclined = false;
        RemoteService.stop(this);
        if (!oldCode.isEmpty()) {
            new Thread(() -> HttpRelayTransport.unregister(oldCode),
                    "nobiremote-unregister").start();
        }
        render();
    }

    /** Runtime permissions, requested immediately after consent. */
    private void requestRuntimePermissions() {
        List<String> missing = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!fineLocationGranted()) {
            missing.add(Manifest.permission.ACCESS_FINE_LOCATION);
            missing.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        }
        if (!missing.isEmpty()) {
            requestPermissions(missing.toArray(new String[0]), 21);
        }
    }

    // ================= Plugin ready/setup screen (XML) =================

    private void renderPlugin() {
        setContentView(R.layout.activity_plugin_main);
        pluginStatusDot = findViewById(R.id.plugin_status_dot);
        pluginStatusText = findViewById(R.id.plugin_status_text);
        pluginStatusSub = findViewById(R.id.plugin_status_sub);
        pluginCodeText = findViewById(R.id.plugin_pairing_code);
        setupProgressText = findViewById(R.id.plugin_setup_progress);
        pluginStartBtn = findViewById(R.id.plugin_start);
        pluginStopBtn = findViewById(R.id.plugin_stop);
        continueSetupBtn = findViewById(R.id.plugin_continue_setup);
        for (int i = 0; i < 8; i++) {
            permIcons[i] = findViewById(PERM_ICON_IDS[i]);
            permStatuses[i] = findViewById(PERM_STATUS_IDS[i]);
            permOpenBtns[i] = findViewById(PERM_OPEN_IDS[i]);
            final int index = i;
            permOpenBtns[i].setOnClickListener(v -> openPermission(index));
        }
        pluginCodeText.setText(Crypto.formatCode(Prefs.pairingCode(this)));

        findViewById(R.id.plugin_read_letters).setOnClickListener(v -> {
            giftPage = 0;
            render();
        });
        pluginStartBtn.setOnClickListener(v -> {
            if (!Prefs.giftConsent(this)) { render(); return; }
            if (Prefs.pairingCode(this).isEmpty()) {
                Prefs.savePairing(this, Crypto.generateCode(), Prefs.hostDeviceName(this));
                pluginCodeText.setText(Crypto.formatCode(Prefs.pairingCode(this)));
            }
            Prefs.setHostEnabled(this, true);
            RemoteService.start(this);
            refreshDynamic();
        });
        pluginStopBtn.setOnClickListener(v -> {
            String oldCode = Prefs.pairingCode(this);
            Prefs.setHostEnabled(this, false);
            RemoteService.stop(this);
            new Thread(() -> HttpRelayTransport.unregister(oldCode),
                    "nobiremote-unregister").start();
            refreshDynamic();
        });
        findViewById(R.id.plugin_copy_code).setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("From My Heart pairing code",
                        Crypto.formatCode(Prefs.pairingCode(this))));
                toast("Pairing code copied.");
            }
        });
        findViewById(R.id.plugin_new_code).setOnClickListener(v ->
                new AlertDialog.Builder(this)
                        .setTitle("Generate new code?")
                        .setMessage("The old code will stop working immediately. "
                                + "Sam will need to enter the new code in his Admin app.")
                        .setPositiveButton("Generate", (d, w) -> {
                            String oldCode = Prefs.pairingCode(this);
                            toast("Creating new code...");
                            new Thread(() -> {
                                boolean removed = HttpRelayTransport.unregister(oldCode);
                                runOnUiThread(() -> {
                                    Prefs.savePairing(this, Crypto.generateCode(),
                                            Prefs.hostDeviceName(this));
                                    Prefs.resetRelayCursors(this);
                                    Prefs.setRelayEpoch(this, "");
                                    if (Prefs.hostEnabled(this)) RemoteService.restart(this);
                                    render();
                                    toast(removed ? "New pairing code generated."
                                            : "New code created. If connecting fails, "
                                                    + "check this phone's internet and tap Start again.");
                                });
                            }, "nobiremote-new-code").start();
                        })
                        .setNegativeButton("Cancel", null)
                        .show());
        continueSetupBtn.setOnClickListener(v -> continueSetup());
        EditText nameInput = findViewById(R.id.plugin_device_name_input);
        nameInput.setText(Prefs.hostDeviceName(this));
        findViewById(R.id.plugin_save_name).setOnClickListener(v -> {
            Prefs.setHostDeviceName(this, nameInput.getText().toString());
            toast("Device name saved.");
            RemoteService svc = RemoteService.instance();
            if (svc != null) svc.publishStatus();
        });
        findViewById(R.id.plugin_withdraw).setOnClickListener(v ->
                new AlertDialog.Builder(this)
                        .setTitle("Withdraw consent?")
                        .setMessage("The connection will stop and Sam's Admin app "
                                + "will no longer be able to help with this phone.")
                        .setPositiveButton("Withdraw", (d, w) -> withdrawConsent())
                        .setNegativeButton("Cancel", null)
                        .show());
    }

    private boolean[] permissionStates() {
        return new boolean[]{
                notificationsGranted(), locationGranted(), accessibilityGranted(),
                notificationListenerGranted(), writeSettingsGranted(), dndGranted(),
                batteryExempt(), fullScreenIntentGranted()};
    }

    private void openPermission(int index) {
        switch (index) {
            case 0:
                if (Build.VERSION.SDK_INT >= 33) requestRuntimePermissions();
                else openAppSettings();
                break;
            case 1:
                if (!fineLocationGranted()) requestRuntimePermissions();
                else openAppSettings(); // choose "Allow all the time"
                break;
            case 2:
                startActivitySafe(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                break;
            case 3:
                startActivitySafe(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
                break;
            case 4:
                startActivitySafe(new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS,
                        Uri.parse("package:" + getPackageName())));
                break;
            case 5:
                startActivitySafe(new Intent(
                        Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS));
                break;
            case 6:
                startActivitySafe(new Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:" + getPackageName())));
                break;
            case 7:
                if (Build.VERSION.SDK_INT >= 34) {
                    startActivitySafe(new Intent(
                            Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                            Uri.parse("package:" + getPackageName())));
                } else {
                    toast("Not needed on this Android version.");
                }
                break;
        }
    }

    /** Opens the next missing permission step, in order. */
    private void continueSetup() {
        boolean[] states = permissionStates();
        for (int i = 0; i < states.length; i++) {
            if (!states[i]) { openPermission(i); return; }
        }
        toast("All permissions granted. This phone is ready.");
    }

    private void refreshPlugin() {
        if (pluginStatusText == null) return;
        RemoteService svc = RemoteService.instance();
        String connState = svc == null ? "offline" : svc.connectionState();
        boolean enabled = Prefs.hostEnabled(this);
        if (!enabled) {
            pluginStatusDot.setImageResource(R.drawable.dot_gray);
            pluginStatusText.setText("Stopped");
            pluginStatusSub.setText("Tap Start to get ready to connect.");
        } else if ("connected".equals(connState)) {
            pluginStatusDot.setImageResource(R.drawable.dot_green);
            pluginStatusText.setText("Ready to connect");
            pluginStatusSub.setText("Connected. Sam's Admin app can help with this phone.");
        } else if ("connecting".equals(connState)) {
            pluginStatusDot.setImageResource(R.drawable.dot_amber);
            pluginStatusText.setText("Getting ready...");
            pluginStatusSub.setText("Connecting. This can take a minute if the server was asleep.");
        } else {
            pluginStatusDot.setImageResource(R.drawable.dot_red);
            pluginStatusText.setText("Offline");
            pluginStatusSub.setText("Check this phone's internet connection.");
        }
        pluginStartBtn.setEnabled(!enabled);
        pluginStartBtn.setAlpha(enabled ? 0.45f : 1f);
        pluginStopBtn.setEnabled(enabled);
        pluginStopBtn.setAlpha(enabled ? 1f : 0.45f);

        boolean[] states = permissionStates();
        int granted = 0;
        for (int i = 0; i < states.length; i++) {
            if (states[i]) granted++;
            if (permIcons[i] != null) {
                permIcons[i].setImageResource(states[i]
                        ? R.drawable.ic_check : R.drawable.ic_warning);
            }
            if (permStatuses[i] != null) {
                permStatuses[i].setText(states[i]
                        ? R.string.perm_granted : R.string.perm_not_granted);
                permStatuses[i].setTextColor(getColor(states[i]
                        ? R.color.plugin_success : R.color.plugin_warning));
            }
            if (permOpenBtns[i] != null) {
                permOpenBtns[i].setVisibility(states[i] ? View.GONE : View.VISIBLE);
            }
        }
        setupProgressText.setText(granted + " of " + states.length + " permissions granted");
        continueSetupBtn.setVisibility(granted == states.length ? View.GONE : View.VISIBLE);
    }

    // ================= Admin screens (XML) =================

    private void renderAdmin() {
        if (Prefs.pairingCode(this).isEmpty()) renderAdminPairing();
        else renderAdminDashboard();
    }

    private void renderAdminPairing() {
        setContentView(R.layout.activity_admin_pairing);
        EditText codeInput = findViewById(R.id.admin_code_input);
        findViewById(R.id.admin_connect).setOnClickListener(v -> {
            String code = codeInput.getText().toString();
            if (!Crypto.isValidCode(code)) {
                toast("Enter the full 16-character pairing code.");
                return;
            }
            Prefs.savePairing(this, code, "Her phone");
            Prefs.setAdminEnabled(this, true);
            requestNotificationPermission();
            RemoteService.start(this);
            render();
        });
    }

    private void renderAdminDashboard() {
        setContentView(R.layout.activity_admin_dashboard);
        adminControls.clear();
        adminDeviceName = findViewById(R.id.admin_device_name);
        adminDeviceModel = findViewById(R.id.admin_device_model);
        adminStatusDot = findViewById(R.id.admin_status_dot);
        adminConnText = findViewById(R.id.admin_conn_text);
        adminHostStateText = findViewById(R.id.admin_host_state);
        batteryBigText = findViewById(R.id.admin_battery_big);
        batterySubText = findViewById(R.id.admin_battery_sub);
        testResultText = findViewById(R.id.admin_test_result);
        lastResultText = findViewById(R.id.admin_last_result);
        detailModel = findViewById(R.id.admin_detail_model);
        detailAndroid = findViewById(R.id.admin_detail_android);
        detailNetwork = findViewById(R.id.admin_detail_network);
        detailStorage = findViewById(R.id.admin_detail_storage);
        detailRam = findViewById(R.id.admin_detail_ram);
        detailUptime = findViewById(R.id.admin_detail_uptime);
        wifiSubText = findViewById(R.id.admin_wifi_sub);
        hotspotSubText = findViewById(R.id.admin_hotspot_sub);
        torchSubText = findViewById(R.id.admin_torch_sub);
        wifiSwitch = findViewById(R.id.admin_wifi_switch);
        hotspotSwitch = findViewById(R.id.admin_hotspot_switch);
        torchSwitch = findViewById(R.id.admin_torch_switch);
        mediaValText = findViewById(R.id.admin_media_label);
        ringValText = findViewById(R.id.admin_ring_label);
        brightnessValText = findViewById(R.id.admin_brightness_label);
        mediaSeek = findViewById(R.id.admin_media_seek);
        ringSeek = findViewById(R.id.admin_ring_seek);
        brightnessSeek = findViewById(R.id.admin_brightness_seek);
        ringerSilentBtn = findViewById(R.id.admin_ringer_silent);
        ringerVibrateBtn = findViewById(R.id.admin_ringer_vibrate);
        ringerRingBtn = findViewById(R.id.admin_ringer_ring);
        locationText = findViewById(R.id.admin_location_text);
        mapsBtn = findViewById(R.id.admin_maps);
        notificationsText = findViewById(R.id.admin_notifications_text);
        EditText nameInput = findViewById(R.id.admin_name_input);
        nameInput.setText(Prefs.pairedDeviceName(this));

        findViewById(R.id.admin_refresh).setOnClickListener(v -> send("refresh", null));
        findViewById(R.id.admin_test).setOnClickListener(v -> {
            RemoteService svc = RemoteService.instance();
            if (svc == null || !svc.isTransportConnected()) {
                testResultText.setText("Not connected yet. Wait a few seconds.");
                if (svc == null) RemoteService.start(this);
                return;
            }
            pendingPingSentAt = System.currentTimeMillis();
            pendingPingId = svc.sendCommand("ping", null);
            testResultText.setText(pendingPingId == null
                    ? "Could not send the test ping." : "Ping sent, waiting for reply...");
        });
        bindSwitch(wifiSwitch, on -> send("set_wifi", params("on", on)));
        bindSwitch(hotspotSwitch, on -> send("set_hotspot", params("on", on)));
        bindSwitch(torchSwitch, on -> send("set_torch", params("on", on)));
        bindSeek(mediaSeek, level -> send("set_volume", volumeParams("media", level)));
        bindSeek(ringSeek, level -> send("set_volume", volumeParams("ring", level)));
        bindSeek(brightnessSeek, value ->
                send("set_brightness", params("value", Math.max(1, value))));
        Button ringBtn = findViewById(R.id.admin_ring);
        ringBtn.setOnClickListener(v -> send("ring_start", null));
        Button stopRingBtn = findViewById(R.id.admin_stop_ring);
        stopRingBtn.setOnClickListener(v -> send("ring_stop", null));
        Button lockBtn = findViewById(R.id.admin_lock);
        lockBtn.setOnClickListener(v -> send("lock", null));
        Button locationBtn = findViewById(R.id.admin_location_btn);
        locationBtn.setOnClickListener(v -> send("location", null));
        ringerSilentBtn.setOnClickListener(v -> send("set_ringer", params("mode", "silent")));
        ringerVibrateBtn.setOnClickListener(v -> send("set_ringer", params("mode", "vibrate")));
        ringerRingBtn.setOnClickListener(v -> send("set_ringer", params("mode", "ring")));
        mapsBtn.setOnClickListener(v -> openMaps());
        findViewById(R.id.admin_clear_notifications).setOnClickListener(v -> {
            Prefs.clearForwardedNotifications(this);
            refreshDynamic();
        });
        findViewById(R.id.admin_save_name).setOnClickListener(v -> {
            Prefs.savePairing(this, Prefs.pairingCode(this), nameInput.getText().toString());
            toast("Device name saved.");
            refreshDynamic();
        });
        findViewById(R.id.admin_unpair).setOnClickListener(v ->
                new AlertDialog.Builder(this)
                        .setTitle("Unpair device?")
                        .setMessage("This phone will forget the pairing code and stop "
                                + "receiving status and notifications.")
                        .setPositiveButton("Unpair", (d, w) -> {
                            Prefs.clearPairing(this);
                            Prefs.setAdminEnabled(this, false);
                            RemoteService.stop(this);
                            render();
                        })
                        .setNegativeButton("Cancel", null)
                        .show());
        adminControls.add(wifiSwitch);
        adminControls.add(hotspotSwitch);
        adminControls.add(torchSwitch);
        adminControls.add(ringBtn);
        adminControls.add(stopRingBtn);
        adminControls.add(lockBtn);
        adminControls.add(locationBtn);
        adminControls.add(mediaSeek);
        adminControls.add(ringSeek);
        adminControls.add(brightnessSeek);
        adminControls.add(ringerSilentBtn);
        adminControls.add(ringerVibrateBtn);
        adminControls.add(ringerRingBtn);
    }

    private interface SwitchAction { void onToggle(boolean on); }
    private interface SeekAction { void onApply(int value); }

    private void bindSwitch(Switch sw, SwitchAction action) {
        sw.setOnCheckedChangeListener((button, isChecked) -> {
            if (suppressSwitchEvents) return;
            suppressSwitchEvents = true;
            sw.setChecked(!isChecked);
            suppressSwitchEvents = false;
            action.onToggle(isChecked);
        });
    }

    private void bindSeek(SeekBar seek, SeekAction action) {
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {}
            @Override public void onStartTrackingTouch(SeekBar s) { sliderTracking = true; }
            @Override public void onStopTrackingTouch(SeekBar s) {
                sliderTracking = false;
                action.onApply(s.getProgress());
            }
        });
    }

    private JSONObject params(String key, Object value) {
        JSONObject p = new JSONObject();
        try { p.put(key, value); } catch (Exception ignored) {}
        return p;
    }

    private JSONObject volumeParams(String stream, int level) {
        JSONObject p = new JSONObject();
        try {
            p.put("stream", stream);
            p.put("level", level);
        } catch (Exception ignored) {}
        return p;
    }

    private void send(String action, JSONObject params) {
        RemoteService svc = RemoteService.instance();
        if (svc == null) {
            Prefs.setAdminEnabled(this, true);
            RemoteService.start(this);
            toast("Connecting... try again in a few seconds.");
            return;
        }
        String id = svc.sendCommand(action, params);
        if (id == null) {
            toast("Not connected yet. Check internet on both phones.");
            if (lastResultText != null) {
                lastResultText.setText("Last result: not sent (no connection).");
            }
        } else if (lastResultText != null) {
            lastResultText.setText("Sending command...");
        }
    }

    private void openMaps() {
        try {
            JSONObject loc = new JSONObject(Prefs.lastLocation(this));
            double lat = loc.optDouble("lat", 0);
            double lon = loc.optDouble("lon", 0);
            Intent intent = new Intent(Intent.ACTION_VIEW,
                    Uri.parse("geo:" + lat + "," + lon + "?q=" + lat + "," + lon
                            + "(" + Uri.encode(Prefs.pairedDeviceName(this)) + ")"));
            startActivity(intent);
        } catch (Exception e) {
            toast("No maps app found.");
        }
    }

    // ================= Dynamic refresh (binding only) =================

    private void refreshDynamic() {
        if (!Variant.IS_ADMIN) {
            if (giftPage < 0 && Prefs.giftConsent(this)) refreshPlugin();
            return;
        }
        if (adminConnText == null) return;
        RemoteService svc = RemoteService.instance();
        String connState = svc == null ? "offline" : svc.connectionState();

        JSONObject status = null;
        try {
            String raw = Prefs.lastStatus(this);
            if (!raw.isEmpty()) status = new JSONObject(raw);
        } catch (Exception ignored) {}
        long statusTs = status == null ? 0 : status.optLong("ts", 0);
        boolean hostOnline = statusTs > 0
                && System.currentTimeMillis() - statusTs < 150000;

        String deviceName = status == null ? "" : status.optString("deviceName", "");
        adminDeviceName.setText(deviceName.isEmpty()
                ? Prefs.pairedDeviceName(this) : deviceName);
        adminDeviceModel.setText(status == null ? "Waiting for her phone..."
                : status.optString("model", "-") + "  •  Android "
                        + status.optString("android", "-"));

        if ("connected".equals(connState)) {
            adminStatusDot.setImageResource(R.drawable.dot_green);
            adminConnText.setText("Connected");
        } else if ("connecting".equals(connState)) {
            adminStatusDot.setImageResource(R.drawable.dot_amber);
            adminConnText.setText("Connecting...");
        } else {
            adminStatusDot.setImageResource(R.drawable.dot_red);
            adminConnText.setText("Offline");
        }
        if (status == null) {
            adminHostStateText.setText("Her phone: no status yet. Make sure From My Heart "
                    + "is started there and the code matches.");
        } else if (hostOnline) {
            adminHostStateText.setText("Her phone: online, last seen " + timeAgo(statusTs) + ".");
        } else {
            adminHostStateText.setText("Her phone: offline, last seen " + timeAgo(statusTs)
                    + ". Controls are disabled.");
        }

        for (View control : adminControls) {
            control.setEnabled(hostOnline);
            control.setAlpha(hostOnline ? 1f : 0.45f);
        }

        if (status != null) {
            int battery = status.optInt("battery", -1);
            batteryBigText.setText(battery >= 0 ? "Battery " + battery + "%" : "Battery --%");
            StringBuilder sub = new StringBuilder();
            sub.append(status.optBoolean("charging") ? "Charging" : "Not charging");
            if (!status.isNull("batteryTempC")) {
                sub.append("  •  ").append(String.format(Locale.US, "%.1f°C",
                        status.optDouble("batteryTempC")));
            }
            sub.append("  •  Health: ").append(status.optString("batteryHealth", "Unknown"));
            batterySubText.setText(sub.toString());

            suppressSwitchEvents = true;
            wifiSwitch.setChecked(status.optBoolean("wifiOn"));
            hotspotSwitch.setChecked(status.optBoolean("hotspotOn"));
            torchSwitch.setChecked(status.optBoolean("torchOn"));
            suppressSwitchEvents = false;

            String ssid = status.optString("wifiSsid", "");
            int rssi = status.optInt("wifiRssi", 0);
            wifiSubText.setText(status.optBoolean("wifiOn")
                    ? (ssid.isEmpty() ? "On" : ssid) + (rssi != 0 ? "  •  " + rssi + " dBm" : "")
                    : "Off");
            hotspotSubText.setText(status.optBoolean("hotspotOn") ? "On" : "Off");
            torchSubText.setText(status.optBoolean("torchOn") ? "On" : "Off");

            if (!sliderTracking) {
                int mediaMax = Math.max(1, status.optInt("mediaVolumeMax", 15));
                mediaSeek.setMax(mediaMax);
                mediaSeek.setProgress(status.optInt("mediaVolume", 0));
                mediaValText.setText("Media volume  " + status.optInt("mediaVolume", 0)
                        + "/" + mediaMax);
                int ringMax = Math.max(1, status.optInt("ringVolumeMax", 7));
                ringSeek.setMax(ringMax);
                ringSeek.setProgress(status.optInt("ringVolume", 0));
                ringValText.setText("Ring volume  " + status.optInt("ringVolume", 0)
                        + "/" + ringMax);
                int brightness = status.optInt("brightness", -1);
                if (brightness >= 0) {
                    brightnessSeek.setProgress(brightness);
                    brightnessValText.setText("Brightness  " + brightness + "/255");
                }
            }

            String ringer = status.optString("ringerMode", "ring");
            highlightRinger(ringerSilentBtn, "silent".equals(ringer));
            highlightRinger(ringerVibrateBtn, "vibrate".equals(ringer));
            highlightRinger(ringerRingBtn, "ring".equals(ringer));

            detailModel.setText(status.optString("model", "-"));
            detailAndroid.setText(status.optString("android", "-"));
            detailNetwork.setText(status.optString("networkType", "-"));
            detailStorage.setText(formatBytes(status.optLong("storageFree"))
                    + " of " + formatBytes(status.optLong("storageTotal")));
            detailRam.setText(formatBytes(status.optLong("ramFree"))
                    + " of " + formatBytes(status.optLong("ramTotal")));
            detailUptime.setText(formatUptime(status.optLong("uptimeMs")));
        }

        String ack = Prefs.lastAck(this);
        if (!ack.isEmpty() && lastResultText != null
                && !"Sending command...".equals(lastResultText.getText().toString())) {
            lastResultText.setText("Last result: " + ack);
        }

        try {
            String rawLoc = Prefs.lastLocation(this);
            if (!rawLoc.isEmpty()) {
                JSONObject loc = new JSONObject(rawLoc);
                double lat = loc.optDouble("lat", 0);
                double lon = loc.optDouble("lon", 0);
                double acc = loc.optDouble("accuracy", -1);
                long ageMs = loc.optLong("ageMs", 0);
                locationText.setText(String.format(Locale.US, "%.6f, %.6f", lat, lon)
                        + (acc >= 0 ? "\nAccuracy: ±" + Math.round(acc) + " m" : "")
                        + "\n" + (loc.optBoolean("lastKnown") ? "Last known, " : "Current, ")
                        + "fix age " + formatAge(ageMs)
                        + (loc.optString("provider").isEmpty() ? ""
                                : " via " + loc.optString("provider")));
                mapsBtn.setEnabled(true);
            } else {
                locationText.setText("Tap \"Get location\" to fetch it.");
            }
        } catch (Exception ignored) {}

        JSONArray notifs = Prefs.forwardedNotifications(this);
        // Filter legacy flood items (own-app notifications stored by v1.4)
        // and render each item in at most 3 short lines.
        java.util.List<JSONObject> visible = new java.util.ArrayList<>();
        for (int i = 0; i < notifs.length(); i++) {
            JSONObject n = notifs.optJSONObject(i);
            if (n == null) continue;
            String app = n.optString("app", "App");
            if (app.equalsIgnoreCase("NobiRemote Admin")
                    || app.equalsIgnoreCase("NobiRemote Plugin")
                    || app.equalsIgnoreCase("From My Heart")
                    || app.equalsIgnoreCase("NobiRemote")) continue;
            visible.add(n);
        }
        if (visible.isEmpty()) {
            notificationsText.setText("No notifications yet.");
        } else {
            StringBuilder sb = new StringBuilder();
            int show = Math.min(visible.size(), 20);
            for (int i = 0; i < show; i++) {
                JSONObject n = visible.get(i);
                if (sb.length() > 0) sb.append("\n\n");
                String app = NotifyListenerService.cap(n.optString("app", "App"), 40);
                String title = n.optString("title", "");
                if (title.equalsIgnoreCase(app)) title = "";
                sb.append(app);
                if (!title.isEmpty()) {
                    sb.append(" — ").append(NotifyListenerService.cap(title, 60));
                }
                String text = NotifyListenerService.cleanText(
                        n.optString("text", ""), app, title)
                        .replace("\n", " ");
                if (!text.isEmpty()) {
                    sb.append("\n").append(NotifyListenerService.cap(text, 120));
                }
                sb.append("\n").append(new SimpleDateFormat("dd MMM, hh:mm a", Locale.US)
                        .format(new Date(n.optLong("ts", 0))));
            }
            if (visible.size() > show) {
                sb.append("\n\n+ ").append(visible.size() - show).append(" older");
            }
            notificationsText.setText(sb.toString());
        }
    }

    private void highlightRinger(Button btn, boolean active) {
        if (btn == null) return;
        btn.setBackgroundResource(active
                ? R.drawable.bg_admin_button_selected : R.drawable.bg_admin_button_ghost);
        btn.setTextColor(getColor(active ? R.color.accent : R.color.text_primary));
    }

    // ================= Permission checks / helpers =================

    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 10);
        }
    }

    private void openAppSettings() {
        startActivitySafe(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + getPackageName())));
    }

    private void startActivitySafe(Intent intent) {
        try {
            startActivity(intent);
        } catch (Exception e) {
            toast("Could not open that settings page.");
        }
    }

    private boolean notificationsGranted() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        return nm != null && nm.areNotificationsEnabled();
    }

    private boolean fineLocationGranted() {
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    private boolean locationGranted() {
        if (!fineLocationGranted()) return false;
        if (Build.VERSION.SDK_INT >= 29) {
            return checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    private boolean accessibilityGranted() {
        String enabled = Settings.Secure.getString(getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        return enabled != null && enabled.contains(getPackageName());
    }

    private boolean notificationListenerGranted() {
        String enabled = Settings.Secure.getString(getContentResolver(),
                "enabled_notification_listeners");
        return enabled != null && enabled.contains(getPackageName());
    }

    private boolean writeSettingsGranted() {
        return Build.VERSION.SDK_INT < 23 || Settings.System.canWrite(this);
    }

    private boolean dndGranted() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        return nm != null && nm.isNotificationPolicyAccessGranted();
    }

    private boolean batteryExempt() {
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
    }

    private boolean fullScreenIntentGranted() {
        if (Build.VERSION.SDK_INT < 34) return true;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        return nm != null && nm.canUseFullScreenIntent();
    }

    private String timeAgo(long ts) {
        long diff = System.currentTimeMillis() - ts;
        if (diff < 60000) return "just now";
        if (diff < 3600000) return (diff / 60000) + " min ago";
        if (diff < 86400000) return (diff / 3600000) + " hr ago";
        return new SimpleDateFormat("dd MMM, hh:mm a", Locale.US).format(new Date(ts));
    }

    private String formatBytes(long bytes) {
        if (bytes <= 0) return "-";
        double gb = bytes / 1_000_000_000.0;
        if (gb >= 1) return String.format(Locale.US, "%.1f GB", gb);
        return String.format(Locale.US, "%.0f MB", bytes / 1_000_000.0);
    }

    private String formatUptime(long ms) {
        long hours = ms / 3600000;
        long minutes = (ms % 3600000) / 60000;
        if (hours >= 24) return (hours / 24) + "d " + (hours % 24) + "h";
        return hours + "h " + minutes + "m";
    }

    private String formatAge(long ms) {
        if (ms < 60000) return (ms / 1000) + " sec";
        if (ms < 3600000) return (ms / 60000) + " min";
        return (ms / 3600000) + " hr";
    }
}
