package com.nobi.nobiremote;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Anti-replay check for incoming commands: rejects stale timestamps and
 * repeated nonces. Pure Java so it can be unit-tested on a desktop JVM.
 * A relay (public MQTT or Sam's own server) that replays old ciphertext
 * cannot make the Host execute a command twice or after its window.
 */
public final class ReplayGuard {
    public static final long MAX_AGE_MS = 120_000;
    private static final int MAX_NONCES = 200;
    private final Set<String> seenNonces = new LinkedHashSet<>();

    /** Returns null if accepted, otherwise a human-readable rejection reason. */
    public synchronized String check(long timestampMs, String nonce, long nowMs) {
        if (Math.abs(nowMs - timestampMs) > MAX_AGE_MS) {
            return "Command expired (clock mismatch or delay).";
        }
        if (nonce == null || nonce.isEmpty()) {
            return "Duplicate command rejected.";
        }
        if (seenNonces.contains(nonce)) {
            return "Duplicate command rejected.";
        }
        seenNonces.add(nonce);
        while (seenNonces.size() > MAX_NONCES) {
            seenNonces.remove(seenNonces.iterator().next());
        }
        return null;
    }
}
