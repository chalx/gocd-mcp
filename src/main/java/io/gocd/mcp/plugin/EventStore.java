package io.gocd.mcp.plugin;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Thread-safe bounded ring buffer holding live GoCD {@code stage-status} and
 * {@code agent-status} notifications received directly from GoCD Server.
 */
public final class EventStore {
    public static final String TYPE_STAGE_STATUS = "stage-status";
    public static final String TYPE_AGENT_STATUS = "agent-status";

    private final Deque<RecordedEvent> stageEvents = new ArrayDeque<>();
    private final Deque<RecordedEvent> agentEvents = new ArrayDeque<>();
    private final AtomicLong sequence = new AtomicLong(0);
    private final List<Consumer<RecordedEvent>> listeners = new CopyOnWriteArrayList<>();
    private volatile int maxCapacity;

    public EventStore(int maxCapacity) {
        this.maxCapacity = Math.max(10, maxCapacity);
    }

    public synchronized void setMaxCapacity(int maxCapacity) {
        this.maxCapacity = Math.max(10, maxCapacity);
        trim(stageEvents, this.maxCapacity);
        trim(agentEvents, this.maxCapacity);
    }

    public void addListener(Consumer<RecordedEvent> listener) {
        if (listener != null) {
            listeners.add(listener);
        }
    }

    public void removeListener(Consumer<RecordedEvent> listener) {
        listeners.remove(listener);
    }

    public RecordedEvent recordStageEvent(String rawJson) {
        JsonObject payload = parseObject(rawJson);
        String pipeline = null;
        String counter = null;
        String stage = null;
        String state = null;
        String result = null;

        if (payload != null && payload.has("pipeline") && payload.get("pipeline").isJsonObject()) {
            JsonObject p = payload.getAsJsonObject("pipeline");
            pipeline = getString(p, "name");
            counter = getString(p, "counter");
            if (p.has("stage") && p.get("stage").isJsonObject()) {
                JsonObject s = p.getAsJsonObject("stage");
                stage = getString(s, "name");
                state = getString(s, "state");
                result = getString(s, "result");
            }
        }

        RecordedEvent event = new RecordedEvent(
                sequence.incrementAndGet(),
                TYPE_STAGE_STATUS,
                Instant.now().toString(),
                pipeline,
                counter,
                stage,
                state,
                result,
                null,
                null,
                payload
        );
        synchronized (this) {
            stageEvents.addFirst(event);
            trim(stageEvents, maxCapacity);
        }
        notifyListeners(event);
        return event;
    }

    public RecordedEvent recordAgentEvent(String rawJson) {
        JsonObject payload = parseObject(rawJson);
        String agentUuid = payload != null ? getString(payload, "uuid") : null;
        String hostname = payload != null ? getString(payload, "host_name") : null;
        String agentState = payload != null ? getString(payload, "agent_state") : null;
        String buildState = payload != null ? getString(payload, "build_state") : null;

        RecordedEvent event = new RecordedEvent(
                sequence.incrementAndGet(),
                TYPE_AGENT_STATUS,
                Instant.now().toString(),
                null,
                null,
                null,
                agentState,
                buildState,
                agentUuid,
                hostname,
                payload
        );
        synchronized (this) {
            agentEvents.addFirst(event);
            trim(agentEvents, maxCapacity);
        }
        notifyListeners(event);
        return event;
    }

    public synchronized List<RecordedEvent> getStageEvents(String pipelineFilter, String stateFilter, int limit) {
        int effectiveLimit = Math.max(1, limit);
        List<RecordedEvent> result = new ArrayList<>();
        for (RecordedEvent e : stageEvents) {
            if (pipelineFilter != null && !pipelineFilter.isBlank()
                    && (e.pipelineName == null || !e.pipelineName.equalsIgnoreCase(pipelineFilter.trim()))) {
                continue;
            }
            if (stateFilter != null && !stateFilter.isBlank()
                    && (e.state == null || !e.state.equalsIgnoreCase(stateFilter.trim()))) {
                continue;
            }
            result.add(e);
            if (result.size() >= effectiveLimit) {
                break;
            }
        }
        return result;
    }

    public synchronized List<RecordedEvent> getAgentEvents(String stateFilter, int limit) {
        int effectiveLimit = Math.max(1, limit);
        List<RecordedEvent> result = new ArrayList<>();
        for (RecordedEvent e : agentEvents) {
            if (stateFilter != null && !stateFilter.isBlank()
                    && (e.state == null || !e.state.equalsIgnoreCase(stateFilter.trim()))) {
                continue;
            }
            result.add(e);
            if (result.size() >= effectiveLimit) {
                break;
            }
        }
        return result;
    }

    public synchronized List<RecordedEvent> getRecentEvents(String typeFilter, String pipelineFilter, String stateFilter, int limit) {
        int effectiveLimit = Math.max(1, limit);
        if (TYPE_STAGE_STATUS.equalsIgnoreCase(typeFilter)) {
            return getStageEvents(pipelineFilter, stateFilter, effectiveLimit);
        }
        if (TYPE_AGENT_STATUS.equalsIgnoreCase(typeFilter)) {
            return getAgentEvents(stateFilter, effectiveLimit);
        }

        List<RecordedEvent> combined = new ArrayList<>();
        combined.addAll(getStageEvents(pipelineFilter, stateFilter, effectiveLimit));
        if (pipelineFilter == null || pipelineFilter.isBlank()) {
            combined.addAll(getAgentEvents(stateFilter, effectiveLimit));
        }
        combined.sort((a, b) -> Long.compare(b.id, a.id));
        if (combined.size() > effectiveLimit) {
            return new ArrayList<>(combined.subList(0, effectiveLimit));
        }
        return combined;
    }

    public synchronized int totalBufferedCount() {
        return stageEvents.size() + agentEvents.size();
    }

    public synchronized int stageEventCount() {
        return stageEvents.size();
    }

    public synchronized int agentEventCount() {
        return agentEvents.size();
    }

    private void notifyListeners(RecordedEvent event) {
        for (Consumer<RecordedEvent> listener : listeners) {
            try {
                listener.accept(event);
            } catch (Throwable ignored) {
                // Never let a listener failure affect notification handling
            }
        }
    }

    private static void trim(Deque<RecordedEvent> deque, int max) {
        while (deque.size() > max) {
            deque.removeLast();
        }
    }

    private static JsonObject parseObject(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            return new JsonObject();
        }
        try {
            JsonElement el = JsonParser.parseString(rawJson);
            return el.isJsonObject() ? el.getAsJsonObject() : new JsonObject();
        } catch (Exception e) {
            JsonObject err = new JsonObject();
            err.addProperty("raw", rawJson);
            return err;
        }
    }

    private static String getString(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) {
            return null;
        }
        return obj.get(key).getAsString();
    }

    public static final class RecordedEvent {
        // Keep the global ordering sequence internal so gaps cannot reveal other users' activity.
        private final String publicId = UUID.randomUUID().toString();
        public final long id;
        public final String type;
        public final String receivedAt;
        public final String pipelineName;
        public final String pipelineCounter;
        public final String stageName;
        public final String state;
        public final String result;
        public final String agentUuid;
        public final String agentHostname;
        public final JsonObject payload;

        public RecordedEvent(
                long id,
                String type,
                String receivedAt,
                String pipelineName,
                String pipelineCounter,
                String stageName,
                String state,
                String result,
                String agentUuid,
                String agentHostname,
                JsonObject payload
        ) {
            this.id = id;
            this.type = type;
            this.receivedAt = receivedAt;
            this.pipelineName = pipelineName;
            this.pipelineCounter = pipelineCounter;
            this.stageName = stageName;
            this.state = state;
            this.result = result;
            this.agentUuid = agentUuid;
            this.agentHostname = agentHostname;
            this.payload = payload;
        }

        public JsonObject toJson(boolean includePayload) {
            JsonObject obj = new JsonObject();
            obj.addProperty("id", publicId);
            obj.addProperty("type", type);
            obj.addProperty("received_at", receivedAt);
            if (pipelineName != null) obj.addProperty("pipeline", pipelineName);
            if (pipelineCounter != null) obj.addProperty("pipeline_counter", pipelineCounter);
            if (stageName != null) obj.addProperty("stage", stageName);
            if (state != null) obj.addProperty("state", state);
            if (result != null) obj.addProperty("result", result);
            if (agentUuid != null) obj.addProperty("agent_uuid", agentUuid);
            if (agentHostname != null) obj.addProperty("agent_hostname", agentHostname);
            if (includePayload && payload != null) {
                obj.add("payload", payload);
            }
            return obj;
        }
    }
}
