package io.gocd.mcp.server;

import com.google.gson.JsonObject;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Tracks MCP Streamable HTTP sessions, resource subscriptions, and active SSE streams.
 */
public final class McpSessionManager {
    private static final long SESSION_TTL_MILLIS = 60L * 60L * 1000L; // 60 minutes

    private final Map<String, McpSession> sessions = new ConcurrentHashMap<>();
    private final AtomicLong sseEventId = new AtomicLong(0);

    public McpSession createSession(String protocolVersion) {
        evictExpired();
        String id = UUID.randomUUID().toString();
        McpSession session = new McpSession(id, protocolVersion);
        sessions.put(id, session);
        return session;
    }

    public McpSession getSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return null;
        }
        McpSession session = sessions.get(sessionId);
        if (session != null) {
            session.touch();
        }
        return session;
    }

    public boolean removeSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return false;
        }
        McpSession removed = sessions.remove(sessionId);
        if (removed != null) {
            removed.closeStreams();
            return true;
        }
        return false;
    }

    public int activeSessionCount() {
        evictExpired();
        return sessions.size();
    }

    public void notifyResourceUpdated(String resourceUri) {
        JsonObject params = new JsonObject();
        params.addProperty("uri", resourceUri);
        JsonObject notification = McpProtocol.notification("notifications/resources/updated", params);
        String json = McpProtocol.COMPACT_GSON.toJson(notification);
        long eventId = sseEventId.incrementAndGet();

        for (McpSession session : sessions.values()) {
            if (session.isSubscribed(resourceUri)) {
                session.sendSseEvent(eventId, json);
            }
        }
    }

    public void broadcastKeepAlive() {
        for (McpSession session : sessions.values()) {
            session.sendSseComment("keepalive");
        }
    }

    public void closeAll() {
        for (McpSession session : sessions.values()) {
            session.closeStreams();
        }
        sessions.clear();
    }

    private void evictExpired() {
        long cutoff = System.currentTimeMillis() - SESSION_TTL_MILLIS;
        for (Map.Entry<String, McpSession> entry : sessions.entrySet()) {
            McpSession s = entry.getValue();
            if (!s.hasActiveStreams() && s.getLastAccessedMillis() < cutoff) {
                if (sessions.remove(entry.getKey(), s)) {
                    s.closeStreams();
                }
            }
        }
    }

    public static final class McpSession {
        private final String id;
        private final String protocolVersion;
        private final Instant createdAt;
        private volatile long lastAccessedMillis;
        private volatile boolean initialized;
        private final Set<String> subscriptions = ConcurrentHashMap.newKeySet();
        private final CopyOnWriteArrayList<SseChannel> streams = new CopyOnWriteArrayList<>();

        public McpSession(String id, String protocolVersion) {
            this.id = id;
            this.protocolVersion = protocolVersion;
            this.createdAt = Instant.now();
            this.lastAccessedMillis = System.currentTimeMillis();
        }

        public String getId() {
            return id;
        }

        public String getProtocolVersion() {
            return protocolVersion;
        }

        public Instant getCreatedAt() {
            return createdAt;
        }

        public long getLastAccessedMillis() {
            return lastAccessedMillis;
        }

        public void touch() {
            this.lastAccessedMillis = System.currentTimeMillis();
        }

        public boolean isInitialized() {
            return initialized;
        }

        public void markInitialized() {
            this.initialized = true;
            touch();
        }

        public void subscribe(String uri) {
            if (uri != null && !uri.isBlank()) {
                subscriptions.add(uri);
            }
        }

        public void unsubscribe(String uri) {
            if (uri != null) {
                subscriptions.remove(uri);
            }
        }

        public boolean isSubscribed(String uri) {
            return subscriptions.contains(uri);
        }

        public SseChannel attachStream(OutputStream outputStream) {
            SseChannel channel = new SseChannel(outputStream);
            streams.add(channel);
            touch();
            return channel;
        }

        public void detachStream(SseChannel channel) {
            streams.remove(channel);
            channel.close();
        }

        public boolean hasActiveStreams() {
            return !streams.isEmpty();
        }

        public void sendSseEvent(long eventId, String jsonData) {
            String frame = "id: " + eventId + "\nevent: message\ndata: " + jsonData + "\n\n";
            for (SseChannel ch : streams) {
                if (!ch.write(frame)) {
                    streams.remove(ch);
                    ch.close();
                }
            }
        }

        public void sendSseComment(String comment) {
            String frame = ": " + comment + "\n\n";
            for (SseChannel ch : streams) {
                if (!ch.write(frame)) {
                    streams.remove(ch);
                    ch.close();
                }
            }
        }

        public void closeStreams() {
            for (SseChannel ch : streams) {
                ch.close();
            }
            streams.clear();
        }
    }

    public static final class SseChannel {
        private final OutputStream out;
        private volatile boolean open = true;

        public SseChannel(OutputStream out) {
            this.out = out;
        }

        public synchronized boolean write(String frame) {
            if (!open) {
                return false;
            }
            try {
                out.write(frame.getBytes(StandardCharsets.UTF_8));
                out.flush();
                return true;
            } catch (IOException e) {
                open = false;
                return false;
            }
        }

        public boolean isOpen() {
            return open;
        }

        public synchronized void close() {
            open = false;
            try {
                out.close();
            } catch (IOException ignored) {
                // Ignore close error
            }
        }
    }
}
