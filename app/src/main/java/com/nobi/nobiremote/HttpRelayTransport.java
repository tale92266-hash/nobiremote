package com.nobi.nobiremote;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Transport to Sam's private server. The server address is baked in below —
 * it is never shown in the UI and there is no setting for it, and there is
 * no other relay. HTTPS only; the server only ever sees AES-GCM ciphertext,
 * never the pairing code or plaintext.
 *
 * Host registers token hashes on connect (and again if the server restarted
 * and forgot the registry). Both roles long-poll their channels. The server
 * holds a single-pair lock (one registered device), so the Host unregisters
 * its old code before a new code registers.
 */
public final class HttpRelayTransport implements Transport {
    /** Sam's private server. Baked in; never user-visible or editable. */
    public static final String SERVER_URL = "https://nobiremote-relay.onrender.com";

    private final Context context;
    private final String baseUrl = SERVER_URL;
    private final String role;
    private final String code;
    private final List<String> subscribeChannels;
    private final Listener listener;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final ExecutorService publishExecutor = Executors.newSingleThreadExecutor();
    private volatile boolean connected = false;
    private Thread pollThread;

    public HttpRelayTransport(Context context, String role, String code,
                              List<String> subscribeChannels, Listener listener) {
        this.context = context.getApplicationContext();
        this.role = role;
        this.code = code;
        this.subscribeChannels = subscribeChannels;
        this.listener = listener;
    }

    /**
     * Removes this Host code's registration from the private server, freeing
     * the single-pair slot for a new code. Synchronous — call off the UI
     * thread. Returns true only if the server confirmed removal.
     */
    public static boolean unregister(String code) {
        if (code == null || code.isEmpty()) return false;
        try {
            JSONObject body = new JSONObject();
            body.put("deviceId", Crypto.deviceId(code));
            HttpURLConnection conn = (HttpURLConnection)
                    new URL(SERVER_URL + "/v1/unregister").openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(20000);
            // Generous read timeout: Render free tier can take ~1 minute to wake.
            conn.setReadTimeout(75000);
            conn.setRequestProperty("Authorization", "Bearer " + Crypto.hostToken(code));
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setDoOutput(true);
            byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(bytes);
            }
            int status = conn.getResponseCode();
            try {
                InputStream in = conn.getErrorStream();
                if (in == null) in = conn.getInputStream();
                if (in != null) in.close();
            } catch (Exception ignored) {}
            conn.disconnect();
            return status == 200;
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    public void start() {
        if (!running.compareAndSet(false, true)) return;
        pollThread = new Thread(this::pollLoop, "nobiremote-relay-poll");
        pollThread.setDaemon(true);
        pollThread.start();
    }

    @Override
    public void stop() {
        running.set(false);
        connected = false;
        if (pollThread != null) pollThread.interrupt();
        publishExecutor.shutdownNow();
    }

    @Override
    public boolean publish(String channel, String payload, boolean retained) {
        if (!running.get()) return false;
        // Queue on a background thread; HTTP must never run on the UI thread.
        // Retried a few times; command acks still report the real end result.
        try {
            publishExecutor.execute(() -> publishWithRetry(channel, payload));
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    @Override public boolean isConnected() { return connected; }

    @Override
    public String describe() {
        return "Private server";
    }

    private String token() {
        return Prefs.ROLE_HOST.equals(role) ? Crypto.hostToken(code) : Crypto.adminToken(code);
    }

    private void publishWithRetry(String channel, String payload) {
        for (int attempt = 0; attempt < 3 && running.get(); attempt++) {
            try {
                JSONObject body = new JSONObject();
                body.put("deviceId", Crypto.deviceId(code));
                body.put("channel", channel);
                body.put("payload", payload);
                int status = postJson("/v1/send", body, token());
                if (status == 200) {
                    markConnected();
                    return;
                }
                if (status == 401 && Prefs.ROLE_HOST.equals(role)) {
                    register();
                } else if (status >= 400 && status < 500 && status != 429) {
                    return; // permanent rejection; retrying will not help
                }
            } catch (Exception ignored) {}
            sleepQuietly(2000L * (attempt + 1));
        }
        markDisconnected();
    }

    private boolean register() {
        try {
            JSONObject body = new JSONObject();
            body.put("deviceId", Crypto.deviceId(code));
            body.put("hostTokenHash", Crypto.tokenHash(Crypto.hostToken(code)));
            body.put("adminTokenHash", Crypto.tokenHash(Crypto.adminToken(code)));
            int status = postJson("/v1/register", body, Crypto.hostToken(code));
            return status == 200;
        } catch (Exception e) {
            return false;
        }
    }

    private void pollLoop() {
        long backoffMs = 2000;
        boolean registered = !Prefs.ROLE_HOST.equals(role);
        while (running.get()) {
            try {
                if (!registered) {
                    registered = register();
                    if (!registered) {
                        markDisconnected();
                        sleepQuietly(backoffMs);
                        backoffMs = Math.min(backoffMs * 2, 60000);
                        continue;
                    }
                }
                JSONObject response = pollOnce();
                if (response == null) {
                    // 401 likely means the server restarted and forgot us.
                    if (Prefs.ROLE_HOST.equals(role)) registered = false;
                    markDisconnected();
                    sleepQuietly(backoffMs);
                    backoffMs = Math.min(backoffMs * 2, 60000);
                    continue;
                }
                backoffMs = 2000;
                markConnected();
                handlePollResponse(response);
            } catch (Exception e) {
                markDisconnected();
                sleepQuietly(backoffMs);
                backoffMs = Math.min(backoffMs * 2, 60000);
            }
        }
    }

    private JSONObject pollOnce() throws Exception {
        StringBuilder channels = new StringBuilder();
        StringBuilder since = new StringBuilder();
        for (String channel : subscribeChannels) {
            if (channels.length() > 0) { channels.append(','); since.append(','); }
            channels.append(channel);
            since.append(channel).append(':').append(Prefs.relayCursor(context, channel));
        }
        String url = baseUrl + "/v1/poll?deviceId=" + Crypto.deviceId(code)
                + "&channels=" + channels + "&since=" + since + "&wait=25";
        HttpURLConnection conn = open(url, "GET", token());
        int status = conn.getResponseCode();
        if (status != 200) {
            drainQuietly(conn);
            return null;
        }
        String text = readAll(conn.getInputStream());
        return new JSONObject(text);
    }

    private void handlePollResponse(JSONObject response) {
        String epoch = response.optString("epoch", "");
        String storedEpoch = Prefs.relayEpoch(context);
        boolean epochChanged = !epoch.isEmpty() && !storedEpoch.isEmpty()
                && !epoch.equals(storedEpoch);
        if (!epoch.isEmpty()) Prefs.setRelayEpoch(context, epoch);
        if (epochChanged) {
            // Server restarted; sequence numbers restarted from 1.
            Prefs.resetRelayCursors(context);
            return;
        }
        JSONArray messages = response.optJSONArray("messages");
        if (messages != null) {
            for (int i = 0; i < messages.length(); i++) {
                JSONObject msg = messages.optJSONObject(i);
                if (msg == null) continue;
                String channel = msg.optString("channel");
                long seq = msg.optLong("seq", 0);
                if (seq > Prefs.relayCursor(context, channel)) {
                    Prefs.setRelayCursor(context, channel, seq);
                }
                listener.onMessage(channel, msg.optString("payload", ""));
            }
        }
        JSONObject cursors = response.optJSONObject("cursors");
        if (cursors != null) {
            for (String channel : subscribeChannels) {
                long seq = cursors.optLong(channel, -1);
                if (seq > Prefs.relayCursor(context, channel)) {
                    Prefs.setRelayCursor(context, channel, seq);
                }
            }
        }
    }

    private int postJson(String path, JSONObject body, String bearer) throws Exception {
        HttpURLConnection conn = open(baseUrl + path, "POST", bearer);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setDoOutput(true);
        byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
        try (OutputStream out = conn.getOutputStream()) {
            out.write(bytes);
        }
        int status = conn.getResponseCode();
        drainQuietly(conn);
        return status;
    }

    private HttpURLConnection open(String url, String method, String bearer) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(20000);
        // Generous read timeout: Render free tier can take ~1 minute to wake.
        conn.setReadTimeout(75000);
        conn.setRequestProperty("Authorization", "Bearer " + bearer);
        conn.setRequestProperty("Accept", "application/json");
        return conn;
    }

    private String readAll(InputStream in) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) sb.append(line);
        }
        return sb.toString();
    }

    private void drainQuietly(HttpURLConnection conn) {
        try {
            InputStream in = conn.getErrorStream();
            if (in == null) in = conn.getInputStream();
            if (in != null) {
                byte[] buf = new byte[1024];
                while (in.read(buf) > 0) { /* discard */ }
                in.close();
            }
        } catch (Exception ignored) {}
        conn.disconnect();
    }

    private void markConnected() {
        if (!connected) {
            connected = true;
            listener.onConnected(describe());
        }
    }

    private void markDisconnected() {
        if (connected) {
            connected = false;
            listener.onDisconnected("server unreachable");
        }
    }

    private void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
