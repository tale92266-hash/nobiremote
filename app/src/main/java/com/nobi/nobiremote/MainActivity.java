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
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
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
 * Single-activity UI with three screens: role choice, Host ("This phone — be
 * controlled") and Admin dashboard ("Admin — control another phone").
 * Views are built in code with the Ui design system; the root uses exactly one
 * inset mechanism (fitsSystemWindows) so the header stays below the status bar.
 */
public class MainActivity extends Activity implements RemoteService.UiListener {
    private LinearLayout content;
    private String renderedSignature = "";

    // Dynamic view refs (Admin)
    private TextView adminConnText, adminHostStateText, batteryBigText, batterySubText;
    private TextView wifiSubText, hotspotSubText, torchSubText, lastResultText, testResultText;
    private TextView deviceInfoText, locationText, notificationsText;
    private Switch wifiSwitch, hotspotSwitch, torchSwitch;
    private SeekBar mediaSeek, ringSeek, brightnessSeek;
    private TextView mediaValText, ringValText, brightnessValText;
    private Button ringerSilentBtn, ringerVibrateBtn, ringerRingBtn, mapsBtn;
    private final List<View> adminControls = new ArrayList<>();
    private boolean suppressSwitchEvents = false;
    private boolean sliderTracking = false;
    private String pendingPingId = null;
    private long pendingPingSentAt = 0;

    // Dynamic view refs (Host)
    private LinearLayout hostConnContainer, checklistContainer;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ScrollView scroll = new ScrollView(this);
        scroll.setFitsSystemWindows(true);
        scroll.setBackgroundColor(Ui.BG);
        scroll.setFillViewport(true);
        content = Ui.column(this);
        int pad = Ui.dp(this, 20);
        content.setPadding(pad, pad, pad, pad);
        scroll.addView(content, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(scroll);
        render();
    }

    @Override
    protected void onResume() {
        super.onResume();
        RemoteService.addUiListener(this);
        if (!signature().equals(renderedSignature)) render();
        else refreshDynamic();
    }

    @Override
    protected void onPause() {
        RemoteService.removeUiListener(this);
        super.onPause();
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
            if (!ack.optBoolean("ok")) {
                toast(ack.optString("message", "Command failed."));
            }
            refreshDynamic();
        });
    }

    private String signature() {
        return Prefs.role(this) + "|" + (Prefs.pairingCode(this).isEmpty() ? 0 : 1)
                + "|" + Prefs.hostEnabled(this) + "|" + Prefs.adminEnabled(this);
    }

    private void render() {
        renderedSignature = signature();
        content.removeAllViews();
        adminControls.clear();
        String role = Prefs.role(this);
        if (Prefs.ROLE_HOST.equals(role)) renderHost();
        else if (Prefs.ROLE_ADMIN.equals(role)) renderAdmin();
        else renderRoleChoice();
        refreshDynamic();
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    // ================= Role choice =================

    private void renderRoleChoice() {
        content.addView(Ui.text(this, "NobiRemote", 30, Ui.TEXT, true));
        Ui.spacer(content, this, 6);
        content.addView(Ui.text(this,
                "Control your second phone from your main phone — battery, Wi-Fi, "
                        + "hotspot, torch, ringing, location and more. No screen sharing.",
                15, Ui.TEXT_SECONDARY, false));
        Ui.spacer(content, this, 24);
        content.addView(Ui.sectionTitle(this, "What is this phone?"));
        Ui.spacer(content, this, 12);

        LinearLayout adminCard = roleCard(R.drawable.ic_phone,
                "Admin — control another phone",
                "This is your main phone. Manage the other phone from here.");
        adminCard.setOnClickListener(v -> {
            Prefs.setRole(this, Prefs.ROLE_ADMIN);
            render();
        });
        content.addView(adminCard, Ui.cardParams(this));

        LinearLayout hostCard = roleCard(R.drawable.ic_wifi,
                "This phone — be controlled",
                "This is the second phone you leave behind. It will show a pairing code.");
        hostCard.setOnClickListener(v -> {
            Prefs.setRole(this, Prefs.ROLE_HOST);
            if (Prefs.pairingCode(this).isEmpty()) {
                Prefs.savePairing(this, Crypto.generateCode(), Prefs.hostDeviceName(this));
            }
            render();
        });
        content.addView(hostCard, Ui.cardParams(this));

        Ui.spacer(content, this, 8);
        content.addView(Ui.text(this,
                "Install NobiRemote on both phones. Pick Admin on your main phone and "
                        + "\"This phone\" on the second phone, then enter the pairing code "
                        + "from the second phone into the Admin phone.",
                13, Ui.TEXT_SECONDARY, false));
    }

    private LinearLayout roleCard(int icon, String title, String desc) {
        LinearLayout card = Ui.card(this);
        LinearLayout row = Ui.row(this);
        row.addView(Ui.iconChip(this, icon, Ui.ACCENT));
        LinearLayout texts = Ui.column(this);
        LinearLayout.LayoutParams tp = Ui.weight(1);
        tp.leftMargin = Ui.dp(this, 14);
        texts.addView(Ui.text(this, title, 17, Ui.TEXT, true));
        Ui.spacer(texts, this, 4);
        texts.addView(Ui.text(this, desc, 14, Ui.TEXT_SECONDARY, false));
        row.addView(texts, tp);
        card.addView(row);
        return card;
    }

    // ================= Host screen =================

    private void renderHost() {
        content.addView(Ui.text(this, "NobiRemote Host", 26, Ui.TEXT, true));
        Ui.spacer(content, this, 4);
        content.addView(Ui.text(this, "This phone — be controlled by your Admin phone.",
                14, Ui.TEXT_SECONDARY, false));
        Ui.spacer(content, this, 20);

        // Connection status
        LinearLayout connCard = Ui.card(this);
        connCard.addView(Ui.sectionTitle(this, "Connection"));
        Ui.spacer(connCard, this, 10);
        hostConnContainer = Ui.column(this);
        connCard.addView(hostConnContainer);
        Ui.spacer(connCard, this, 14);
        boolean enabled = Prefs.hostEnabled(this);
        Button toggleBtn = enabled
                ? Ui.ghostButton(this, "Stop Host")
                : Ui.primaryButton(this, "Start Host");
        toggleBtn.setOnClickListener(v -> {
            if (Prefs.hostEnabled(this)) {
                Prefs.setHostEnabled(this, false);
                RemoteService.stop(this);
            } else {
                if (Prefs.pairingCode(this).isEmpty()) {
                    Prefs.savePairing(this, Crypto.generateCode(), Prefs.hostDeviceName(this));
                }
                Prefs.setHostEnabled(this, true);
                requestNotificationPermission();
                RemoteService.start(this);
            }
            render();
        });
        connCard.addView(toggleBtn, Ui.matchWrap());
        content.addView(connCard, Ui.cardParams(this));

        // Pairing
        LinearLayout pairCard = Ui.card(this);
        pairCard.addView(Ui.sectionTitle(this, "Pairing"));
        Ui.spacer(pairCard, this, 12);
        pairCard.addView(Ui.text(this, "Device name", 13, Ui.TEXT_SECONDARY, true));
        Ui.spacer(pairCard, this, 6);
        EditText nameInput = editText(Prefs.hostDeviceName(this), "Device name");
        pairCard.addView(nameInput, Ui.matchWrap());
        Ui.spacer(pairCard, this, 8);
        Button saveNameBtn = Ui.ghostButton(this, "Save device name");
        saveNameBtn.setOnClickListener(v -> {
            Prefs.setHostDeviceName(this, nameInput.getText().toString());
            toast("Device name saved.");
            RemoteService svc = RemoteService.instance();
            if (svc != null) svc.publishStatus();
        });
        pairCard.addView(saveNameBtn, Ui.matchWrap());
        Ui.spacer(pairCard, this, 16);
        pairCard.addView(Ui.text(this, "Pairing code — enter this in the Admin app",
                13, Ui.TEXT_SECONDARY, true));
        Ui.spacer(pairCard, this, 6);
        TextView codeText = Ui.text(this, Crypto.formatCode(Prefs.pairingCode(this)),
                26, Ui.TEXT, true);
        codeText.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        codeText.setGravity(Gravity.CENTER);
        codeText.setBackground(Ui.rounded(Ui.SURFACE_VARIANT, Ui.OUTLINE, 12, this));
        codeText.setPadding(0, Ui.dp(this, 14), 0, Ui.dp(this, 14));
        pairCard.addView(codeText, Ui.matchWrap());
        Ui.spacer(pairCard, this, 10);
        LinearLayout codeBtns = Ui.row(this);
        Button copyBtn = Ui.primaryButton(this, "Copy code");
        copyBtn.setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("NobiRemote pairing code",
                        Crypto.formatCode(Prefs.pairingCode(this))));
                toast("Pairing code copied.");
            }
        });
        Button regenBtn = Ui.ghostButton(this, "Generate new code");
        regenBtn.setOnClickListener(v -> new AlertDialog.Builder(this)
                .setTitle("Generate new code?")
                .setMessage("The old code will stop working immediately. "
                        + "You will need to enter the new code in the Admin app.")
                .setPositiveButton("Generate", (d, w) -> {
                    Prefs.savePairing(this, Crypto.generateCode(), Prefs.hostDeviceName(this));
                    if (Prefs.hostEnabled(this)) RemoteService.restart(this);
                    render();
                    toast("New pairing code generated.");
                })
                .setNegativeButton("Cancel", null)
                .show());
        LinearLayout.LayoutParams half = Ui.weight(1);
        half.rightMargin = Ui.dp(this, 8);
        codeBtns.addView(copyBtn, half);
        codeBtns.addView(regenBtn, Ui.weight(1));
        pairCard.addView(codeBtns, Ui.matchWrap());
        Ui.spacer(pairCard, this, 10);
        pairCard.addView(Ui.text(this,
                "Keep this code secret — anyone who has it can control this phone.",
                13, Ui.WARNING, false));
        content.addView(pairCard, Ui.cardParams(this));

        LinearLayout serverCard = Ui.card(this);
        addServerUrlSection(serverCard, () -> {
            if (Prefs.hostEnabled(this)) RemoteService.restart(this);
        });
        content.addView(serverCard, Ui.cardParams(this));

        // Permissions
        LinearLayout permCard = Ui.card(this);
        permCard.addView(Ui.sectionTitle(this, "Permissions on this phone"));
        Ui.spacer(permCard, this, 6);
        permCard.addView(Ui.text(this,
                "Each feature needs its permission. Tap Open to grant it.",
                13, Ui.TEXT_SECONDARY, false));
        Ui.spacer(permCard, this, 8);
        checklistContainer = Ui.column(this);
        permCard.addView(checklistContainer);
        content.addView(permCard, Ui.cardParams(this));

        // Notes
        LinearLayout noteCard = Ui.card(this);
        noteCard.addView(Ui.sectionTitle(this, "Important"));
        Ui.spacer(noteCard, this, 8);
        noteCard.addView(Ui.text(this,
                "• Keep mobile data ON on this phone. If Wi-Fi is turned off remotely "
                        + "and mobile data is also off, commands cannot reach this phone.\n"
                        + "• Keep this phone charged and connected to the internet.\n"
                        + "• Wi-Fi and Hotspot toggling opens Settings and taps the switch, "
                        + "because Android blocks direct toggling. The phone must be unlocked "
                        + "for that to work.",
                13, Ui.TEXT_SECONDARY, false));
        content.addView(noteCard, Ui.cardParams(this));

        Button switchRoleBtn = Ui.ghostButton(this, "Change this phone's role");
        switchRoleBtn.setOnClickListener(v -> confirmSwitchRole());
        content.addView(switchRoleBtn, Ui.matchWrap());
    }

    private void buildChecklist() {
        if (checklistContainer == null) return;
        checklistContainer.removeAllViews();
        addChecklistRow("Notifications", "Shows the Host running notice.",
                notificationsGranted(), () -> {
                    if (Build.VERSION.SDK_INT >= 33) requestNotificationPermission();
                    else openAppSettings();
                });
        addChecklistRow("Location", "For the location command. Choose \"Allow all the time\".",
                locationGranted(), () -> {
                    if (!fineLocationGranted()) {
                        requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION,
                                Manifest.permission.ACCESS_COARSE_LOCATION}, 11);
                    } else {
                        openAppSettings();
                    }
                });
        addChecklistRow("Accessibility helper", "Taps Wi-Fi/Hotspot switches and locks the screen.",
                accessibilityGranted(), () ->
                        startActivitySafe(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        addChecklistRow("Notification access", "Forwards this phone's notifications to Admin.",
                notificationListenerGranted(), () ->
                        startActivitySafe(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)));
        addChecklistRow("Modify system settings", "For remote brightness control.",
                writeSettingsGranted(), () -> startActivitySafe(new Intent(
                        Settings.ACTION_MANAGE_WRITE_SETTINGS,
                        Uri.parse("package:" + getPackageName()))));
        addChecklistRow("Do Not Disturb access", "For silent mode from Admin.",
                dndGranted(), () -> startActivitySafe(
                        new Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)));
        addChecklistRow("Ignore battery optimization", "Keeps the connection alive in background.",
                batteryExempt(), () -> startActivitySafe(new Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:" + getPackageName()))));
        addChecklistRow("Full-screen intent", "Opens Settings for Wi-Fi/Hotspot toggling.",
                fullScreenIntentGranted(), () -> {
                    if (Build.VERSION.SDK_INT >= 34) {
                        startActivitySafe(new Intent(
                                Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                                Uri.parse("package:" + getPackageName())));
                    } else {
                        toast("Not needed on this Android version.");
                    }
                });
    }

    private void addChecklistRow(String name, String desc, boolean granted, Runnable openAction) {
        LinearLayout row = Ui.row(this);
        row.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 8));
        row.addView(Ui.iconChip(this,
                granted ? R.drawable.ic_check : R.drawable.ic_warning,
                granted ? Ui.ACCENT : Ui.WARNING));
        LinearLayout texts = Ui.column(this);
        LinearLayout.LayoutParams tp = Ui.weight(1);
        tp.leftMargin = Ui.dp(this, 12);
        tp.rightMargin = Ui.dp(this, 8);
        texts.addView(Ui.text(this, name, 15, Ui.TEXT, true));
        texts.addView(Ui.text(this, desc, 12, Ui.TEXT_SECONDARY, false));
        texts.addView(Ui.text(this, granted ? "Granted" : "Not granted", 12,
                granted ? Ui.ACCENT : Ui.WARNING, true));
        row.addView(texts, tp);
        if (!granted) {
            Button openBtn = Ui.ghostButton(this, "Open");
            openBtn.setOnClickListener(v -> openAction.run());
            row.addView(openBtn);
        }
        checklistContainer.addView(row);
    }

    // ================= Admin screen =================

    private void renderAdmin() {
        content.addView(Ui.text(this, "NobiRemote Admin", 26, Ui.TEXT, true));
        Ui.spacer(content, this, 4);
        content.addView(Ui.text(this, "Admin — control another phone from here.",
                14, Ui.TEXT_SECONDARY, false));
        Ui.spacer(content, this, 20);

        if (Prefs.pairingCode(this).isEmpty()) {
            renderAdminPairing();
            return;
        }
        renderAdminDashboard();
    }

    private void renderAdminPairing() {
        LinearLayout card = Ui.card(this);
        card.addView(Ui.sectionTitle(this, "Connect to your other phone"));
        Ui.spacer(card, this, 10);
        card.addView(Ui.text(this,
                "On the other phone, open NobiRemote, choose \"This phone — be controlled\", "
                        + "start the Host and copy its pairing code. Enter it here.",
                14, Ui.TEXT_SECONDARY, false));
        Ui.spacer(card, this, 14);
        card.addView(Ui.text(this, "Device name", 13, Ui.TEXT_SECONDARY, true));
        Ui.spacer(card, this, 6);
        EditText nameInput = editText("", "e.g. Second phone");
        card.addView(nameInput, Ui.matchWrap());
        Ui.spacer(card, this, 12);
        card.addView(Ui.text(this, "Pairing code", 13, Ui.TEXT_SECONDARY, true));
        Ui.spacer(card, this, 6);
        EditText codeInput = editText("", "XXXX-XXXX-XXXX-XXXX");
        codeInput.setTypeface(Typeface.MONOSPACE);
        codeInput.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
        card.addView(codeInput, Ui.matchWrap());
        Ui.spacer(card, this, 12);
        card.addView(Ui.text(this, "Server URL (optional)", 13, Ui.TEXT_SECONDARY, true));
        Ui.spacer(card, this, 6);
        EditText serverInput = editText(Prefs.serverUrl(this),
                "https://your-server.onrender.com");
        serverInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        card.addView(serverInput, Ui.matchWrap());
        card.addView(Ui.text(this,
                "Leave empty to use the public relay. If you deployed your own "
                        + "NobiRemote server, paste its https URL here and on the Host phone.",
                12, Ui.TEXT_SECONDARY, false));
        Ui.spacer(card, this, 14);
        Button connectBtn = Ui.primaryButton(this, "Connect");
        connectBtn.setOnClickListener(v -> {
            String code = codeInput.getText().toString();
            if (!Crypto.isValidCode(code)) {
                toast("Enter the full 16-character pairing code.");
                return;
            }
            String serverUrl = HttpRelayTransport.normalizeServerUrl(
                    serverInput.getText().toString());
            if (serverUrl == null) {
                toast("Server URL must be a valid https URL, or empty.");
                return;
            }
            Prefs.setServerUrl(this, serverUrl);
            String name = nameInput.getText().toString().trim();
            Prefs.savePairing(this, code, name.isEmpty() ? "Paired phone" : name);
            Prefs.setAdminEnabled(this, true);
            requestNotificationPermission();
            RemoteService.start(this);
            render();
        });
        card.addView(connectBtn, Ui.matchWrap());
        content.addView(card, Ui.cardParams(this));

        Button switchRoleBtn = Ui.ghostButton(this, "Change this phone's role");
        switchRoleBtn.setOnClickListener(v -> confirmSwitchRole());
        content.addView(switchRoleBtn, Ui.matchWrap());
    }

    private void renderAdminDashboard() {
        // Status header
        LinearLayout header = Ui.card(this);
        header.addView(Ui.text(this, Prefs.pairedDeviceName(this), 20, Ui.TEXT, true));
        Ui.spacer(header, this, 8);
        adminConnText = Ui.text(this, "", 14, Ui.TEXT_SECONDARY, false);
        header.addView(adminConnText);
        adminHostStateText = Ui.text(this, "", 14, Ui.TEXT_SECONDARY, false);
        header.addView(adminHostStateText);
        Ui.spacer(header, this, 12);
        LinearLayout batteryRow = Ui.row(this);
        batteryRow.addView(Ui.iconChip(this, R.drawable.ic_battery, Ui.ACCENT));
        LinearLayout batteryTexts = Ui.column(this);
        LinearLayout.LayoutParams bp = Ui.weight(1);
        bp.leftMargin = Ui.dp(this, 14);
        batteryBigText = Ui.text(this, "Battery --%", 24, Ui.TEXT, true);
        batterySubText = Ui.text(this, "Waiting for the other phone...", 13,
                Ui.TEXT_SECONDARY, false);
        batteryTexts.addView(batteryBigText);
        batteryTexts.addView(batterySubText);
        batteryRow.addView(batteryTexts, bp);
        header.addView(batteryRow);
        Ui.spacer(header, this, 12);
        LinearLayout headerBtns = Ui.row(this);
        Button refreshBtn = Ui.ghostButton(this, "Refresh");
        refreshBtn.setOnClickListener(v -> send("refresh", null));
        Button testBtn = Ui.ghostButton(this, "Test connection");
        testBtn.setOnClickListener(v -> {
            RemoteService svc = RemoteService.instance();
            if (svc == null || !svc.isTransportConnected()) {
                if (testResultText != null) {
                    testResultText.setText("Not connected to the relay yet. Wait a few seconds.");
                }
                if (svc == null) RemoteService.start(this);
                return;
            }
            pendingPingSentAt = System.currentTimeMillis();
            pendingPingId = svc.sendCommand("ping", null);
            if (testResultText != null) {
                testResultText.setText(pendingPingId == null
                        ? "Could not send the test ping." : "Ping sent, waiting for reply...");
            }
        });
        LinearLayout.LayoutParams half = Ui.weight(1);
        half.rightMargin = Ui.dp(this, 8);
        headerBtns.addView(refreshBtn, half);
        headerBtns.addView(testBtn, Ui.weight(1));
        header.addView(headerBtns, Ui.matchWrap());
        Ui.spacer(header, this, 8);
        testResultText = Ui.text(this, "", 13, Ui.TEXT_SECONDARY, false);
        header.addView(testResultText);
        lastResultText = Ui.text(this, "", 13, Ui.TEXT_SECONDARY, false);
        header.addView(lastResultText);
        content.addView(header, Ui.cardParams(this));

        // Main controls
        LinearLayout controls = Ui.card(this);
        controls.addView(Ui.sectionTitle(this, "Controls"));
        Ui.spacer(controls, this, 6);
        wifiSwitch = addSwitchRow(controls, R.drawable.ic_wifi, "Wi-Fi",
                on -> send("set_wifi", params("on", on)));
        wifiSubText = subTextOf(controls);
        hotspotSwitch = addSwitchRow(controls, R.drawable.ic_hotspot, "Hotspot",
                on -> send("set_hotspot", params("on", on)));
        hotspotSubText = subTextOf(controls);
        torchSwitch = addSwitchRow(controls, R.drawable.ic_torch, "Torch",
                on -> send("set_torch", params("on", on)));
        torchSubText = subTextOf(controls);
        Ui.spacer(controls, this, 10);
        LinearLayout actionBtns1 = Ui.row(this);
        Button ringBtn = Ui.primaryButton(this, "Ring phone");
        ringBtn.setOnClickListener(v -> send("ring_start", null));
        Button stopRingBtn = Ui.ghostButton(this, "Stop ring");
        stopRingBtn.setOnClickListener(v -> send("ring_stop", null));
        LinearLayout.LayoutParams h1 = Ui.weight(1);
        h1.rightMargin = Ui.dp(this, 8);
        actionBtns1.addView(ringBtn, h1);
        actionBtns1.addView(stopRingBtn, Ui.weight(1));
        controls.addView(actionBtns1, Ui.matchWrap());
        adminControls.add(ringBtn);
        adminControls.add(stopRingBtn);
        Ui.spacer(controls, this, 8);
        LinearLayout actionBtns2 = Ui.row(this);
        Button lockBtn = Ui.ghostButton(this, "Lock screen");
        lockBtn.setOnClickListener(v -> send("lock", null));
        Button locationBtn = Ui.ghostButton(this, "Get location");
        locationBtn.setOnClickListener(v -> send("location", null));
        LinearLayout.LayoutParams h2 = Ui.weight(1);
        h2.rightMargin = Ui.dp(this, 8);
        actionBtns2.addView(lockBtn, h2);
        actionBtns2.addView(locationBtn, Ui.weight(1));
        controls.addView(actionBtns2, Ui.matchWrap());
        adminControls.add(lockBtn);
        adminControls.add(locationBtn);
        content.addView(controls, Ui.cardParams(this));

        // Sliders
        LinearLayout sliders = Ui.card(this);
        sliders.addView(Ui.sectionTitle(this, "Volume and brightness"));
        Ui.spacer(sliders, this, 10);
        mediaValText = Ui.text(this, "Media volume", 14, Ui.TEXT, true);
        sliders.addView(mediaValText);
        mediaSeek = addSeek(sliders, 15, level ->
                send("set_volume", volumeParams("media", level)));
        ringValText = Ui.text(this, "Ring volume", 14, Ui.TEXT, true);
        sliders.addView(ringValText);
        ringSeek = addSeek(sliders, 7, level ->
                send("set_volume", volumeParams("ring", level)));
        brightnessValText = Ui.text(this, "Brightness", 14, Ui.TEXT, true);
        sliders.addView(brightnessValText);
        brightnessSeek = addSeek(sliders, 255, value ->
                send("set_brightness", params("value", Math.max(1, value))));
        Ui.spacer(sliders, this, 6);
        sliders.addView(Ui.text(this, "Ringer mode", 14, Ui.TEXT, true));
        Ui.spacer(sliders, this, 8);
        LinearLayout ringerRow = Ui.row(this);
        ringerSilentBtn = Ui.ghostButton(this, "Silent");
        ringerSilentBtn.setOnClickListener(v -> send("set_ringer", params("mode", "silent")));
        ringerVibrateBtn = Ui.ghostButton(this, "Vibrate");
        ringerVibrateBtn.setOnClickListener(v -> send("set_ringer", params("mode", "vibrate")));
        ringerRingBtn = Ui.ghostButton(this, "Ring");
        ringerRingBtn.setOnClickListener(v -> send("set_ringer", params("mode", "ring")));
        LinearLayout.LayoutParams r1 = Ui.weight(1); r1.rightMargin = Ui.dp(this, 8);
        LinearLayout.LayoutParams r2 = Ui.weight(1); r2.rightMargin = Ui.dp(this, 8);
        ringerRow.addView(ringerSilentBtn, r1);
        ringerRow.addView(ringerVibrateBtn, r2);
        ringerRow.addView(ringerRingBtn, Ui.weight(1));
        sliders.addView(ringerRow, Ui.matchWrap());
        adminControls.add(ringerSilentBtn);
        adminControls.add(ringerVibrateBtn);
        adminControls.add(ringerRingBtn);
        content.addView(sliders, Ui.cardParams(this));

        // Device info
        LinearLayout info = Ui.card(this);
        info.addView(Ui.sectionTitle(this, "Device info"));
        Ui.spacer(info, this, 10);
        deviceInfoText = Ui.text(this, "No status received yet.", 14, Ui.TEXT_SECONDARY, false);
        info.addView(deviceInfoText);
        content.addView(info, Ui.cardParams(this));

        // Location
        LinearLayout locationCard = Ui.card(this);
        locationCard.addView(Ui.sectionTitle(this, "Location"));
        Ui.spacer(locationCard, this, 10);
        locationText = Ui.text(this, "Tap \"Get location\" to fetch it.", 14,
                Ui.TEXT_SECONDARY, false);
        locationCard.addView(locationText);
        Ui.spacer(locationCard, this, 10);
        mapsBtn = Ui.ghostButton(this, "Open in Maps");
        mapsBtn.setEnabled(false);
        mapsBtn.setOnClickListener(v -> openMaps());
        locationCard.addView(mapsBtn, Ui.matchWrap());
        content.addView(locationCard, Ui.cardParams(this));

        // Notifications
        LinearLayout notifCard = Ui.card(this);
        notifCard.addView(Ui.sectionTitle(this, "Forwarded notifications"));
        Ui.spacer(notifCard, this, 10);
        notificationsText = Ui.text(this, "No notifications yet.", 14, Ui.TEXT_SECONDARY, false);
        notifCard.addView(notificationsText);
        Ui.spacer(notifCard, this, 10);
        Button clearNotifBtn = Ui.ghostButton(this, "Clear notifications");
        clearNotifBtn.setOnClickListener(v -> {
            Prefs.clearForwardedNotifications(this);
            refreshDynamic();
        });
        notifCard.addView(clearNotifBtn, Ui.matchWrap());
        content.addView(notifCard, Ui.cardParams(this));

        // Pairing settings
        LinearLayout settings = Ui.card(this);
        settings.addView(Ui.sectionTitle(this, "Pairing"));
        Ui.spacer(settings, this, 12);
        settings.addView(Ui.text(this, "Device name", 13, Ui.TEXT_SECONDARY, true));
        Ui.spacer(settings, this, 6);
        EditText nameInput = editText(Prefs.pairedDeviceName(this), "Device name");
        settings.addView(nameInput, Ui.matchWrap());
        Ui.spacer(settings, this, 8);
        Button saveNameBtn = Ui.ghostButton(this, "Save device name");
        saveNameBtn.setOnClickListener(v -> {
            Prefs.savePairing(this, Prefs.pairingCode(this), nameInput.getText().toString());
            toast("Device name saved.");
            render();
        });
        settings.addView(saveNameBtn, Ui.matchWrap());
        Ui.spacer(settings, this, 16);
        addServerUrlSection(settings, () -> {
            if (Prefs.adminEnabled(this)) RemoteService.restart(this);
        });
        Ui.spacer(settings, this, 8);
        Button unpairBtn = Ui.ghostButton(this, "Unpair this device");
        unpairBtn.setTextColor(Ui.ERROR);
        unpairBtn.setOnClickListener(v -> new AlertDialog.Builder(this)
                .setTitle("Unpair device?")
                .setMessage("This Admin phone will forget the pairing code and stop "
                        + "receiving status and notifications.")
                .setPositiveButton("Unpair", (d, w) -> {
                    Prefs.clearPairing(this);
                    Prefs.setAdminEnabled(this, false);
                    RemoteService.stop(this);
                    render();
                })
                .setNegativeButton("Cancel", null)
                .show());
        settings.addView(unpairBtn, Ui.matchWrap());
        content.addView(settings, Ui.cardParams(this));

        Button switchRoleBtn = Ui.ghostButton(this, "Change this phone's role");
        switchRoleBtn.setOnClickListener(v -> confirmSwitchRole());
        content.addView(switchRoleBtn, Ui.matchWrap());
    }

    private interface SwitchAction { void onToggle(boolean on); }
    private interface SeekAction { void onApply(int value); }

    private TextView lastSubText;

    private Switch addSwitchRow(LinearLayout parent, int icon, String title, SwitchAction action) {
        LinearLayout row = Ui.row(this);
        row.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 8));
        row.addView(Ui.iconChip(this, icon, Ui.ACCENT));
        LinearLayout texts = Ui.column(this);
        LinearLayout.LayoutParams tp = Ui.weight(1);
        tp.leftMargin = Ui.dp(this, 14);
        texts.addView(Ui.text(this, title, 16, Ui.TEXT, true));
        lastSubText = Ui.text(this, "", 12, Ui.TEXT_SECONDARY, false);
        texts.addView(lastSubText);
        row.addView(texts, tp);
        Switch sw = new Switch(this);
        sw.setOnCheckedChangeListener((button, isChecked) -> {
            if (suppressSwitchEvents) return;
            // Revert visually until the Host confirms the real state.
            suppressSwitchEvents = true;
            sw.setChecked(!isChecked);
            suppressSwitchEvents = false;
            action.onToggle(isChecked);
        });
        row.addView(sw);
        parent.addView(row);
        adminControls.add(sw);
        return sw;
    }

    private TextView subTextOf(LinearLayout parent) {
        return lastSubText;
    }

    private SeekBar addSeek(LinearLayout parent, int max, SeekAction action) {
        SeekBar seek = new SeekBar(this);
        seek.setMax(max);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int progress, boolean fromUser) {}
            @Override public void onStartTrackingTouch(SeekBar s) { sliderTracking = true; }
            @Override public void onStopTrackingTouch(SeekBar s) {
                sliderTracking = false;
                action.onApply(s.getProgress());
            }
        });
        parent.addView(seek, Ui.matchWrap());
        Ui.spacer(parent, this, 10);
        adminControls.add(seek);
        return seek;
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

    // ================= Dynamic refresh =================

    private void refreshDynamic() {
        String role = Prefs.role(this);
        RemoteService svc = RemoteService.instance();
        String connState = svc == null ? "offline" : svc.connectionState();

        if (Prefs.ROLE_HOST.equals(role) && hostConnContainer != null) {
            hostConnContainer.removeAllViews();
            if (!Prefs.hostEnabled(this)) {
                hostConnContainer.addView(Ui.statusRow(this, Ui.TEXT_SECONDARY,
                        "Host is stopped. Tap Start Host."));
            } else if ("connected".equals(connState)) {
                hostConnContainer.addView(Ui.statusRow(this, Ui.ACCENT,
                        "Connected — Admin phone can control this phone."));
                Ui.spacer(hostConnContainer, this, 4);
                hostConnContainer.addView(Ui.text(this, "Relay: " + svc.transportDescription(),
                        12, Ui.TEXT_SECONDARY, false));
            } else if ("connecting".equals(connState)) {
                hostConnContainer.addView(Ui.statusRow(this, Ui.WARNING, "Connecting..."));
            } else {
                hostConnContainer.addView(Ui.statusRow(this, Ui.ERROR,
                        "Offline — check this phone's internet."));
            }
            buildChecklist();
            return;
        }

        if (!Prefs.ROLE_ADMIN.equals(role) || adminConnText == null) return;

        JSONObject status = null;
        try {
            String raw = Prefs.lastStatus(this);
            if (!raw.isEmpty()) status = new JSONObject(raw);
        } catch (Exception ignored) {}
        long statusTs = status == null ? 0 : status.optLong("ts", 0);
        boolean hostOnline = statusTs > 0
                && System.currentTimeMillis() - statusTs < 150000;

        if ("connected".equals(connState)) {
            adminConnText.setText("Admin connection: connected"
                    + (svc.transportDescription().isEmpty() ? "" : " via " + svc.transportDescription()));
        } else if ("connecting".equals(connState)) {
            adminConnText.setText("Admin connection: connecting...");
        } else {
            adminConnText.setText("Admin connection: offline");
        }
        if (status == null) {
            adminHostStateText.setText("Other phone: no status yet. Make sure Host is "
                    + "started there and the code matches.");
        } else if (hostOnline) {
            adminHostStateText.setText("Other phone: online, last seen " + timeAgo(statusTs) + ".");
        } else {
            adminHostStateText.setText("Other phone: offline, last seen " + timeAgo(statusTs)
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

            deviceInfoText.setText(
                    "Model: " + status.optString("model", "-") + "\n"
                    + "Android: " + status.optString("android", "-") + "\n"
                    + "Network: " + status.optString("networkType", "-") + "\n"
                    + "Storage free: " + formatBytes(status.optLong("storageFree"))
                    + " of " + formatBytes(status.optLong("storageTotal")) + "\n"
                    + "RAM free: " + formatBytes(status.optLong("ramFree"))
                    + " of " + formatBytes(status.optLong("ramTotal")) + "\n"
                    + "Uptime: " + formatUptime(status.optLong("uptimeMs")));
        }

        String ack = Prefs.lastAck(this);
        if (!ack.isEmpty() && lastResultText != null
                && !"Sending command...".equals(lastResultText.getText().toString())) {
            lastResultText.setText("Last result: " + ack);
        }

        // Location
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
            }
        } catch (Exception ignored) {}

        // Notifications
        JSONArray notifs = Prefs.forwardedNotifications(this);
        if (notifs.length() == 0) {
            notificationsText.setText("No notifications yet.");
        } else {
            StringBuilder sb = new StringBuilder();
            int show = Math.min(notifs.length(), 20);
            for (int i = 0; i < show; i++) {
                JSONObject n = notifs.optJSONObject(i);
                if (n == null) continue;
                if (sb.length() > 0) sb.append("\n\n");
                sb.append(n.optString("app", "App"));
                String title = n.optString("title", "");
                if (!title.isEmpty()) sb.append(" — ").append(title);
                String text = n.optString("text", "");
                if (!text.isEmpty()) sb.append("\n").append(text);
                sb.append("\n").append(new SimpleDateFormat("dd MMM, hh:mm a", Locale.US)
                        .format(new Date(n.optLong("ts", 0))));
            }
            if (notifs.length() > show) {
                sb.append("\n\n+ ").append(notifs.length() - show).append(" older");
            }
            notificationsText.setText(sb.toString());
        }
    }

    private void highlightRinger(Button btn, boolean active) {
        if (btn == null) return;
        btn.setBackground(Ui.rounded(active ? Ui.ACCENT_DARK : Ui.SURFACE_VARIANT,
                active ? Ui.ACCENT : Ui.OUTLINE, 12, this));
        btn.setTextColor(active ? Ui.ACCENT : Ui.TEXT);
    }

    // ================= Helpers =================

    private EditText editText(String value, String hint) {
        EditText et = new EditText(this);
        et.setText(value);
        et.setHint(hint);
        et.setTextColor(Ui.TEXT);
        et.setHintTextColor(Ui.TEXT_SECONDARY);
        et.setTextSize(16);
        et.setSingleLine(true);
        et.setBackground(Ui.rounded(Ui.SURFACE_VARIANT, Ui.OUTLINE, 12, this));
        int padH = Ui.dp(this, 14);
        int padV = Ui.dp(this, 12);
        et.setPadding(padH, padV, padH, padV);
        return et;
    }

    /** Server URL field + save button, shared by Host and Admin screens. */
    private void addServerUrlSection(LinearLayout parent, Runnable afterSave) {
        parent.addView(Ui.sectionTitle(this, "Relay server"));
        Ui.spacer(parent, this, 8);
        String current = Prefs.serverUrl(this);
        parent.addView(Ui.text(this,
                current.isEmpty()
                        ? "Currently using the public MQTT relay. Paste your own "
                                + "server URL to use it instead."
                        : "Currently using your server: " + current,
                13, Ui.TEXT_SECONDARY, false));
        Ui.spacer(parent, this, 10);
        EditText serverInput = editText(current, "https://your-server.onrender.com");
        serverInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        parent.addView(serverInput, Ui.matchWrap());
        Ui.spacer(parent, this, 8);
        Button saveBtn = Ui.ghostButton(this, "Save server URL");
        saveBtn.setOnClickListener(v -> {
            String normalized = HttpRelayTransport.normalizeServerUrl(
                    serverInput.getText().toString());
            if (normalized == null) {
                toast("Server URL must be a valid https URL, or empty for the public relay.");
                return;
            }
            Prefs.setServerUrl(this, normalized);
            // Cursors belong to the old relay; start fresh on the new one.
            Prefs.resetRelayCursors(this);
            Prefs.setRelayEpoch(this, "");
            toast(normalized.isEmpty()
                    ? "Using the public MQTT relay."
                    : "Using your server: " + normalized);
            afterSave.run();
            render();
        });
        parent.addView(saveBtn, Ui.matchWrap());
        parent.addView(Ui.text(this,
                "Set the same URL on both phones. Empty = public relay fallback.",
                12, Ui.TEXT_SECONDARY, false));
    }

    private void confirmSwitchRole() {
        new AlertDialog.Builder(this)
                .setTitle("Change role?")
                .setMessage("The connection on this phone will stop. "
                        + "You can pick Admin or Host again.")
                .setPositiveButton("Change role", (d, w) -> {
                    Prefs.setHostEnabled(this, false);
                    Prefs.setAdminEnabled(this, false);
                    RemoteService.stop(this);
                    Prefs.setRole(this, "");
                    render();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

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
