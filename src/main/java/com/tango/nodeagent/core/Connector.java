package com.tango.nodeagent.core;

import com.tango.nodeagent.config.AgentConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

public final class Connector implements Protocol.MessageSender, AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(Connector.class);
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final long SEND_TIMEOUT_SECONDS = 10L;

    private final URI coordinatorUri;
    private final String token;
    private final String nodeName;
    private final long initialBackoffMs;
    private final long maxBackoffMs;
    private final HttpClient httpClient;

    private final Runnable onConnected;
    private final Consumer<Protocol.Envelope> onMessage;
    private final Runnable onDisconnected;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicReference<WebSocket> activeSocket = new AtomicReference<>();
    private final Object sendLock = new Object();

    private volatile Thread loopThread;

    public Connector(
            AgentConfig config,
            Runnable onConnected,
            Consumer<Protocol.Envelope> onMessage,
            Runnable onDisconnected
    ) {
        this(
                URI.create(config.coordinator().url()),
                config.coordinator().token(),
                config.node().name(),
                config.coordinator().reconnectInitialMs(),
                config.coordinator().reconnectMaxMs(),
                HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build(),
                onConnected,
                onMessage,
                onDisconnected
        );
    }

    public Connector(
            URI coordinatorUri,
            String token,
            String nodeName,
            long initialBackoffMs,
            long maxBackoffMs,
            HttpClient httpClient,
            Runnable onConnected,
            Consumer<Protocol.Envelope> onMessage,
            Runnable onDisconnected
    ) {
        this.coordinatorUri = coordinatorUri;
        this.token = token;
        this.nodeName = nodeName;
        this.initialBackoffMs = initialBackoffMs;
        this.maxBackoffMs = maxBackoffMs;
        this.httpClient = httpClient;
        this.onConnected = onConnected;
        this.onMessage = onMessage;
        this.onDisconnected = onDisconnected;
    }

    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        Thread thread = new Thread(this::connectionLoop, "coordinator-connector");
        thread.setDaemon(false);
        this.loopThread = thread;
        thread.start();
    }

    public boolean isConnected() {
        WebSocket ws = activeSocket.get();
        return ws != null && !ws.isOutputClosed() && !ws.isInputClosed();
    }

    @Override
    public boolean send(Protocol.Envelope message) {
        WebSocket ws = activeSocket.get();
        if (ws == null || ws.isOutputClosed()) {
            LOG.debug("Skipping send of {} - not connected", message.type());
            return false;
        }
        String payload = Protocol.encode(message);
        synchronized (sendLock) {
            WebSocket current = activeSocket.get();
            if (current == null || current.isOutputClosed()) {
                return false;
            }
            try {
                current.sendText(payload, true).get(SEND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                return true;
            } catch (Exception e) {
                LOG.warn("Failed to send {} to coordinator: {}", message.type(), e.getMessage());
                return false;
            }
        }
    }

    private void connectionLoop() {
        long backoffMs = initialBackoffMs;

        while (running.get()) {
            CountDownLatch disconnectLatch = new CountDownLatch(1);
            try {
                LOG.info("Dialing coordinator at {}", coordinatorUri);
                WebSocket.Builder builder = httpClient.newWebSocketBuilder()
                        .connectTimeout(CONNECT_TIMEOUT)
                        .header("Authorization", "Bearer " + token)
                        .header("X-API-KEY", token)
                        .header("X-Node-Name", nodeName);

                SocketListener listener = new SocketListener(disconnectLatch);
                WebSocket ws = builder.buildAsync(coordinatorUri, listener).join();
                activeSocket.set(ws);
                backoffMs = initialBackoffMs;
                LOG.info("Connected to coordinator at {}", coordinatorUri);

                try {
                    if (onConnected != null) {
                        onConnected.run();
                    }
                } catch (Exception e) {
                    LOG.error("Error in onConnected handler: {}", e.getMessage(), e);
                }

                disconnectLatch.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                Throwable root = unwrap(e);
                if (root instanceof WebSocketHandshakeException wse) {
                    LOG.warn("Coordinator rejected handshake ({}): HTTP {} {}",
                            coordinatorUri, wse.getResponse().statusCode(), wse.getResponse().body());
                } else {
                    LOG.warn("Coordinator connection failed ({}): {}", coordinatorUri, root.getMessage());
                }
            } finally {
                WebSocket previous = activeSocket.getAndSet(null);
                if (previous != null) {
                    try {
                        if (onDisconnected != null) {
                            onDisconnected.run();
                        }
                    } catch (Exception e) {
                        LOG.debug("Error in onDisconnected handler: {}", e.getMessage());
                    }
                }
            }

            if (!running.get()) {
                break;
            }

            long sleepMs = jittered(backoffMs);
            LOG.info("Reconnecting to coordinator in {} ms", sleepMs);
            try {
                Thread.sleep(sleepMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            backoffMs = Math.min(maxBackoffMs, backoffMs * 2L);
        }
        LOG.info("Connector loop stopped");
    }

    private static long jittered(long baseMs) {
        double factor = ThreadLocalRandom.current().nextDouble(0.8, 1.2);
        return Math.max(100L, Math.round(baseMs * factor));
    }

    private static Throwable unwrap(Throwable t) {
        Throwable cur = t;
        while (cur.getCause() != null && cur != cur.getCause()) {
            cur = cur.getCause();
        }
        return cur;
    }

    @Override
    public void close() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        WebSocket ws = activeSocket.getAndSet(null);
        if (ws != null) {
            try {
                ws.sendClose(WebSocket.NORMAL_CLOSURE, "agent shutting down")
                        .get(3, TimeUnit.SECONDS);
            } catch (Exception e) {
                ws.abort();
            }
        }
        Thread t = loopThread;
        if (t != null) {
            t.interrupt();
            try {
                t.join(3_000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private final class SocketListener implements WebSocket.Listener {
        private final CountDownLatch disconnectLatch;
        private final StringBuilder textBuffer = new StringBuilder();

        SocketListener(CountDownLatch disconnectLatch) {
            this.disconnectLatch = disconnectLatch;
        }

        @Override
        public void onOpen(WebSocket webSocket) {
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            textBuffer.append(data);
            if (last) {
                String json = textBuffer.toString();
                textBuffer.setLength(0);
                dispatchMessage(json);
            }
            webSocket.request(1);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            LOG.info("Coordinator closed WebSocket (status={}, reason='{}')", statusCode, reason);
            disconnectLatch.countDown();
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            LOG.warn("Coordinator WebSocket error: {}", error.getMessage());
            disconnectLatch.countDown();
        }

        private void dispatchMessage(String json) {
            try {
                Protocol.Envelope message = Protocol.decode(json);
                if (onMessage != null) {
                    onMessage.accept(message);
                }
            } catch (Exception e) {
                LOG.warn("Failed to decode coordinator message: {}", e.getMessage());
            }
        }
    }
}
