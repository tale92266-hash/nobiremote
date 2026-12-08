package com.nobi.nobiremote;

import java.util.List;

/**
 * Transport to Sam's private server. It carries AES-GCM ciphertext payloads
 * on logical channels (cmd / status / ack / notify), so command handling is
 * shared. The only implementation is HttpRelayTransport; there is no public
 * relay and no server setting anywhere in the app.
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

    /** Human-readable description for the UI, e.g. "Private server". */
    String describe();

    static List<String> channelsForRole(String role) {
        if (Prefs.ROLE_HOST.equals(role)) {
            return java.util.Collections.singletonList("cmd");
        }
        return java.util.Arrays.asList("status", "ack", "notify");
    }
}
