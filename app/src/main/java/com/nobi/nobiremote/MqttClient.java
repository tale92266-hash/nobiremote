package com.nobi.nobiremote;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Minimal hand-written MQTT 3.1.1 client over TLS. No external library.
 * Supports CONNECT, SUBSCRIBE, PUBLISH QoS 0/1 (incl. retained), PUBACK,
 * PINGREQ/PINGRESP and reconnect with backoff across a broker list.
 * Pure Java so packet encode/decode can be tested on a desktop JVM.
 */
public final class MqttClient {
    public interface Listener {
        void onConnected(String broker);
        void onDisconnected(String reason);
        void onMessage(String topic, byte[] payload);
    }

    public static final String[][] DEFAULT_BROKERS = {
            {"broker.emqx.io", "8883"},
            {"broker.hivemq.com", "8883"},
    };

    private static final int KEEP_ALIVE_SECONDS = 60;

    private final String clientId;
    private final Listener listener;
    private final List<String> subscriptions = new CopyOnWriteArrayList<>();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicInteger packetIds = new AtomicInteger(1);
    private final Object writeLock = new Object();

    private volatile SSLSocket socket;
    private volatile OutputStream out;
    private volatile boolean connected = false;
    private volatile String currentBroker = "";
    private Thread worker;

    public MqttClient(String clientIdPrefix, Listener listener) {
        byte[] rand = new byte[6];
        new SecureRandom().nextBytes(rand);
        StringBuilder sb = new StringBuilder(clientIdPrefix);
        for (byte b : rand) sb.append(String.format("%02x", b & 0xff));
        this.clientId = sb.toString();
        this.listener = listener;
    }

    public boolean isConnected() { return connected; }
    public String currentBroker() { return currentBroker; }

    public synchronized void start() {
        if (running.get()) return;
        running.set(true);
        worker = new Thread(this::runLoop, "nobiremote-mqtt");
        worker.setDaemon(true);
        worker.start();
    }

    public synchronized void stop() {
        running.set(false);
        closeSocket();
        if (worker != null) worker.interrupt();
    }

    public void subscribe(String topic) {
        if (!subscriptions.contains(topic)) subscriptions.add(topic);
        if (connected) {
            try {
                writePacket(encodeSubscribe(nextPacketId(), topic));
            } catch (IOException ignored) {
                closeSocket();
            }
        }
    }

    /** QoS 1 publish. Returns false when not connected (caller decides to queue). */
    public boolean publish(String topic, byte[] payload, boolean retained) {
        if (!connected) return false;
        try {
            writePacket(encodePublish(topic, payload, 1, retained, nextPacketId()));
            return true;
        } catch (IOException e) {
            closeSocket();
            return false;
        }
    }

    private int nextPacketId() {
        int id = packetIds.getAndIncrement();
        if (id > 65535) {
            packetIds.set(2);
            return 1;
        }
        return id;
    }

    private void runLoop() {
        int brokerIndex = 0;
        long backoffMs = 2000;
        while (running.get()) {
            String host = DEFAULT_BROKERS[brokerIndex % DEFAULT_BROKERS.length][0];
            int port = Integer.parseInt(DEFAULT_BROKERS[brokerIndex % DEFAULT_BROKERS.length][1]);
            try {
                connectOnce(host, port);
                backoffMs = 2000;
                readLoop(); // blocks until the connection drops
            } catch (Exception e) {
                // fall through to reconnect
            }
            boolean wasConnected = connected;
            connected = false;
            currentBroker = "";
            closeSocket();
            if (running.get()) {
                if (wasConnected) listener.onDisconnected("connection lost");
                brokerIndex++;
                try {
                    Thread.sleep(backoffMs);
                } catch (InterruptedException e) {
                    if (!running.get()) break;
                }
                backoffMs = Math.min(backoffMs * 2, 60000);
            }
        }
    }

    private void connectOnce(String host, int port) throws IOException {
        SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
        SSLSocket s = (SSLSocket) factory.createSocket();
        s.connect(new InetSocketAddress(host, port), 15000);
        s.setSoTimeout(KEEP_ALIVE_SECONDS * 1500);
        s.startHandshake();
        socket = s;
        out = s.getOutputStream();
        writePacket(encodeConnect(clientId, KEEP_ALIVE_SECONDS));
        Packet connack = readPacket(s.getInputStream());
        if (connack.type != 2 || connack.body.length < 2 || connack.body[1] != 0) {
            throw new IOException("CONNACK refused");
        }
        connected = true;
        currentBroker = host;
        for (String topic : subscriptions) {
            writePacket(encodeSubscribe(nextPacketId(), topic));
        }
        listener.onConnected(host);
        startPinger(s);
    }

    private void startPinger(SSLSocket s) {
        Thread pinger = new Thread(() -> {
            while (running.get() && connected && socket == s) {
                try {
                    Thread.sleep(KEEP_ALIVE_SECONDS * 500L);
                    if (connected && socket == s) writePacket(encodePingReq());
                } catch (Exception e) {
                    closeSocket();
                    return;
                }
            }
        }, "nobiremote-mqtt-ping");
        pinger.setDaemon(true);
        pinger.start();
    }

    private void readLoop() throws IOException {
        InputStream in = socket.getInputStream();
        while (running.get() && connected) {
            Packet p = readPacket(in);
            switch (p.type) {
                case 3: { // PUBLISH
                    ParsedPublish parsed = parsePublish(p);
                    if (parsed.qos == 1) {
                        writePacket(encodePubAck(parsed.packetId));
                    }
                    listener.onMessage(parsed.topic, parsed.payload);
                    break;
                }
                default:
                    // PUBACK, SUBACK, PINGRESP: nothing to do.
                    break;
            }
        }
    }

    private void writePacket(byte[] packet) throws IOException {
        synchronized (writeLock) {
            OutputStream o = out;
            if (o == null) throw new IOException("not connected");
            o.write(packet);
            o.flush();
        }
    }

    private void closeSocket() {
        try {
            if (socket != null) socket.close();
        } catch (IOException ignored) {}
        socket = null;
        out = null;
    }

    // ---- Packet codec (static, JVM-testable) ----

    public static final class Packet {
        public final int type;
        public final int flags;
        public final byte[] body;
        Packet(int type, int flags, byte[] body) {
            this.type = type; this.flags = flags; this.body = body;
        }
    }

    public static final class ParsedPublish {
        public String topic;
        public byte[] payload;
        public int qos;
        public int packetId;
    }

    public static byte[] encodeConnect(String clientId, int keepAliveSeconds) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeUtf(body, "MQTT");
        body.write(4);          // protocol level 3.1.1
        body.write(0x02);       // clean session
        body.write((keepAliveSeconds >> 8) & 0xff);
        body.write(keepAliveSeconds & 0xff);
        writeUtf(body, clientId);
        return packet(0x10, body.toByteArray());
    }

    public static byte[] encodeSubscribe(int packetId, String topic) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write((packetId >> 8) & 0xff);
        body.write(packetId & 0xff);
        writeUtf(body, topic);
        body.write(1); // requested QoS 1
        return packet(0x82, body.toByteArray());
    }

    public static byte[] encodePublish(String topic, byte[] payload, int qos,
                                       boolean retained, int packetId) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeUtf(body, topic);
        if (qos > 0) {
            body.write((packetId >> 8) & 0xff);
            body.write(packetId & 0xff);
        }
        body.write(payload, 0, payload.length);
        int header = 0x30 | (qos << 1) | (retained ? 1 : 0);
        return packet(header, body.toByteArray());
    }

    public static byte[] encodePubAck(int packetId) {
        return packet(0x40, new byte[]{(byte) (packetId >> 8), (byte) packetId});
    }

    public static byte[] encodePingReq() {
        return new byte[]{(byte) 0xC0, 0};
    }

    public static Packet readPacket(InputStream in) throws IOException {
        int first = in.read();
        if (first < 0) throw new EOFException("stream closed");
        int remaining = 0;
        int multiplier = 1;
        int digit;
        do {
            digit = in.read();
            if (digit < 0) throw new EOFException("stream closed in length");
            remaining += (digit & 0x7f) * multiplier;
            multiplier *= 128;
            if (multiplier > 128 * 128 * 128) throw new IOException("malformed remaining length");
        } while ((digit & 0x80) != 0);
        byte[] body = new byte[remaining];
        int read = 0;
        while (read < remaining) {
            int n = in.read(body, read, remaining - read);
            if (n < 0) throw new EOFException("stream closed in body");
            read += n;
        }
        return new Packet((first >> 4) & 0x0f, first & 0x0f, body);
    }

    public static ParsedPublish parsePublish(Packet p) throws IOException {
        if (p.body.length < 2) throw new IOException("short publish");
        int topicLen = ((p.body[0] & 0xff) << 8) | (p.body[1] & 0xff);
        if (p.body.length < 2 + topicLen) throw new IOException("short topic");
        ParsedPublish parsed = new ParsedPublish();
        parsed.topic = new String(p.body, 2, topicLen, StandardCharsets.UTF_8);
        parsed.qos = (p.flags >> 1) & 0x03;
        int offset = 2 + topicLen;
        if (parsed.qos > 0) {
            if (p.body.length < offset + 2) throw new IOException("short packet id");
            parsed.packetId = ((p.body[offset] & 0xff) << 8) | (p.body[offset + 1] & 0xff);
            offset += 2;
        }
        parsed.payload = new byte[p.body.length - offset];
        System.arraycopy(p.body, offset, parsed.payload, 0, parsed.payload.length);
        return parsed;
    }

    private static byte[] packet(int headerByte, byte[] body) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(headerByte);
        int len = body.length;
        do {
            int digit = len % 128;
            len /= 128;
            if (len > 0) digit |= 0x80;
            out.write(digit);
        } while (len > 0);
        out.write(body, 0, body.length);
        return out.toByteArray();
    }

    private static void writeUtf(ByteArrayOutputStream out, String s) {
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        out.write((bytes.length >> 8) & 0xff);
        out.write(bytes.length & 0xff);
        out.write(bytes, 0, bytes.length);
    }

    /** Brokers as a display string for the UI/README. */
    public static List<String> brokerNames() {
        List<String> names = new ArrayList<>();
        for (String[] b : DEFAULT_BROKERS) names.add(b[0] + ":" + b[1]);
        return names;
    }
}
