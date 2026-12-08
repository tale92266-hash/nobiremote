package com.nobi.nobiremote;

import android.accessibilityservice.AccessibilityService;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Acts only on the owner's remote commands: taps the Wi-Fi / Hotspot switch in
 * Settings (Android 10+ blocks direct toggling for normal apps) and locks the
 * screen. It never reads or sends screen content anywhere.
 */
public class RemoteAccessibilityService extends AccessibilityService {
    private static volatile RemoteAccessibilityService instance;

    // Pending toggle request set by RemoteService.
    private static volatile String pendingKind;      // "wifi" or "hotspot"
    private static volatile boolean pendingDesired;
    private static volatile long pendingUntilMs;
    private static volatile boolean pendingClicked;

    private final Handler handler = new Handler(Looper.getMainLooper());

    public static boolean isRunning() { return instance != null; }

    public static boolean lockScreen() {
        RemoteAccessibilityService svc = instance;
        if (svc == null || Build.VERSION.SDK_INT < 28) return false;
        return svc.performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN);
    }

    public static void requestToggle(String kind, boolean desired) {
        pendingKind = kind;
        pendingDesired = desired;
        pendingClicked = false;
        pendingUntilMs = System.currentTimeMillis() + 15000;
        RemoteAccessibilityService svc = instance;
        if (svc != null) svc.scheduleAttempts();
    }

    public static void clearPending() {
        pendingKind = null;
        pendingUntilMs = 0;
    }

    public static boolean pendingWasClicked() { return pendingClicked; }

    public static void goBack() {
        RemoteAccessibilityService svc = instance;
        if (svc != null) svc.performGlobalAction(GLOBAL_ACTION_BACK);
    }

    @Override
    protected void onServiceConnected() {
        instance = this;
    }

    @Override
    public void onDestroy() {
        if (instance == this) instance = null;
        super.onDestroy();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (pendingKind != null && System.currentTimeMillis() < pendingUntilMs) {
            tryToggleOnce();
        }
    }

    @Override
    public void onInterrupt() {}

    private void scheduleAttempts() {
        for (int delay : new int[]{600, 1400, 2400, 3800, 5600, 8000}) {
            handler.postDelayed(() -> {
                if (pendingKind != null && System.currentTimeMillis() < pendingUntilMs) {
                    tryToggleOnce();
                }
            }, delay);
        }
    }

    private void tryToggleOnce() {
        if (pendingClicked) return;
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return;
        List<AccessibilityNodeInfo> all = new ArrayList<>();
        collect(root, all, 0);
        String kind = pendingKind;
        if (kind == null) return;

        for (AccessibilityNodeInfo node : all) {
            String label = labelOf(node);
            if (label.isEmpty() || !matchesKind(label, kind)) continue;
            AccessibilityNodeInfo switchNode = findSwitchNear(node);
            if (switchNode == null) continue;
            if (switchNode.isCheckable() && switchNode.isChecked() == pendingDesired) {
                pendingClicked = true; // already in the desired state
                return;
            }
            AccessibilityNodeInfo clickable = clickableOf(switchNode);
            if (clickable == null) clickable = clickableOf(node);
            if (clickable != null && clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                pendingClicked = true;
                return;
            }
        }
    }

    private void collect(AccessibilityNodeInfo node, List<AccessibilityNodeInfo> out, int depth) {
        if (node == null || depth > 24 || out.size() > 600) return;
        out.add(node);
        for (int i = 0; i < node.getChildCount(); i++) {
            collect(node.getChild(i), out, depth + 1);
        }
    }

    private String labelOf(AccessibilityNodeInfo node) {
        StringBuilder sb = new StringBuilder();
        if (node.getText() != null) sb.append(node.getText()).append(' ');
        if (node.getContentDescription() != null) sb.append(node.getContentDescription());
        return sb.toString().trim().toLowerCase(Locale.US);
    }

    private boolean matchesKind(String label, String kind) {
        if ("wifi".equals(kind)) {
            boolean wifi = label.contains("wi-fi") || label.contains("wifi")
                    || label.contains("wi fi");
            boolean notHotspot = !label.contains("hotspot") && !label.contains("tethering");
            return wifi && notHotspot;
        } else {
            if (label.contains("usb") || label.contains("bluetooth")) return false;
            return label.contains("hotspot") || label.contains("tethering");
        }
    }

    /** Finds a switch/checkable node in the label's row (itself, parent subtree, siblings). */
    private AccessibilityNodeInfo findSwitchNear(AccessibilityNodeInfo node) {
        if (isSwitch(node)) return node;
        AccessibilityNodeInfo parent = node.getParent();
        for (int level = 0; level < 3 && parent != null; level++) {
            AccessibilityNodeInfo found = findSwitchIn(parent, 0);
            if (found != null) return found;
            parent = parent.getParent();
        }
        return null;
    }

    private AccessibilityNodeInfo findSwitchIn(AccessibilityNodeInfo node, int depth) {
        if (node == null || depth > 6) return null;
        if (isSwitch(node)) return node;
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo found = findSwitchIn(node.getChild(i), depth + 1);
            if (found != null) return found;
        }
        return null;
    }

    private boolean isSwitch(AccessibilityNodeInfo node) {
        CharSequence cls = node.getClassName();
        if (cls != null && cls.toString().endsWith("Switch")) return true;
        return node.isCheckable() && node.isClickable();
    }

    private AccessibilityNodeInfo clickableOf(AccessibilityNodeInfo node) {
        AccessibilityNodeInfo current = node;
        for (int i = 0; i < 4 && current != null; i++) {
            if (current.isClickable()) return current;
            current = current.getParent();
        }
        return null;
    }
}
