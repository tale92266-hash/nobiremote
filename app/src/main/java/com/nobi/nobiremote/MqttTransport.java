package com.nobi.nobiremote;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Public MQTT relay fallback transport. Topics are derived from the code hash. */
public final class MqttTransport implements Transport, MqttClient.Listener {
    private final MqttClient client;
    private final String code;
    private final Listener listener;
    private final Map<String, String> topicToChannel = new HashMap<>();
    private volatile String broker = "";

    public MqttTransport(String role, String code, List<String> subscribeChannels,
                         Listener listener) {
        this.code = code;
        this.listener = listener;
        this.client = new MqttClient(
                Prefs.ROLE_HOST.equals(role) ? "nobiremote-host-" : "nobiremote-admin-", this);
        for (String channel : subscribeChannels) {
            String topic = Crypto.topic(code, channel);
            topicToChannel.put(topic, channel);
            client.subscribe(topic);
        }
    }

    @Override public void start() { client.start(); }
    @Override public void stop() { client.stop(); }

    @Override
    public boolean publish(String channel, String payload, boolean retained) {
        return client.publish(Crypto.topic(code, channel),
                payload.getBytes(StandardCharsets.UTF_8), retained);
    }

    @Override public boolean isConnected() { return client.isConnected(); }

    @Override
    public String describe() {
        return broker.isEmpty() ? "Public MQTT relay" : "Public MQTT relay (" + broker + ")";
    }

    @Override
    public void onConnected(String brokerHost) {
        broker = brokerHost;
        listener.onConnected(describe());
    }

    @Override
    public void onDisconnected(String reason) {
        broker = "";
        listener.onDisconnected(reason);
    }

    @Override
    public void onMessage(String topic, byte[] payload) {
        String channel = topicToChannel.get(topic);
        if (channel == null) return;
        listener.onMessage(channel, new String(payload, StandardCharsets.UTF_8));
    }
}
