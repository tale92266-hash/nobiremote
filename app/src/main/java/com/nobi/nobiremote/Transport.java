package com.nobi.nobiremote;

import java.util.List;

/**
 * Relay transport abstraction. Both implementations carry the exact same
 * AES-GCM ciphertext payloads on the same logical channels
 * (cmd / status / ack / notify), so command handling is shared:
 *  - MqttTransport: public MQTT relay fallback (no setup needed).
 *  - HttpRelayTransport: Sam's own Render relay server (when a Server URL
 *    is configured in the app).
 */
public interface Transport {
    interface Listener {
        void onConnected(String description);
        void onDisconnected(String reason);
        void onMessage(String channel, String payload);
    }

    void start();
    void stop();

    /** Publish ciphertext on a channel. Returns false if not connected. */
    boolean publish(String channel, String payload, boolean retained);

    boolean isConnected();

    /** Human-readable description for the UI, e.g. "Your server (…onrender.com)". */
    String describe();

    static List<String> channelsForRole(String role) {
        if (Prefs.ROLE_HOST.equals(role)) {
            return java.util.Collections.singletonList("cmd");
        }
        return java.util.Arrays.asList("status", "ack", "notify");
    }
}
