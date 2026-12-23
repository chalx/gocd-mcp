package io.gocd.mcp.server;

import com.google.gson.JsonElement;
import io.gocd.mcp.gocd.GoCdApiClient;
import io.gocd.mcp.gocd.GoCdApiException;
import io.gocd.mcp.gocd.GoCdAuth;
import io.gocd.mcp.plugin.EventStore;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Resolve visibility from GoCD for each read or SSE batch. Never cache PATs across requests. */
final class EventAccess {
    private EventAccess() {}

    static List<EventStore.RecordedEvent> recent(ToolDefinition.RequestContext ctx, String type,
                                                String pipeline, String state, int limit) throws GoCdApiException {
        boolean stages = !EventStore.TYPE_AGENT_STATUS.equalsIgnoreCase(type);
        boolean agents = !EventStore.TYPE_STAGE_STATUS.equalsIgnoreCase(type)
                && (!stages || pipeline == null || pipeline.isBlank());
        Set<String> names = stages ? visible(ctx.apiClient, ctx.auth, true) : Set.of();
        Set<String> uuids = agents ? visible(ctx.apiClient, ctx.auth, false) : Set.of();
        // Take a bounded snapshot before filtering so hidden events cannot consume the requested limit.
        return ctx.eventStore.getRecentEvents(type, pipeline, state, Integer.MAX_VALUE).stream()
                .filter(e -> EventStore.TYPE_STAGE_STATUS.equals(e.type)
                        ? e.pipelineName != null && names.contains(e.pipelineName)
                        : e.agentUuid != null && uuids.contains(e.agentUuid))
                .limit(limit).toList();
    }

    static Set<String> visible(GoCdApiClient api, GoCdAuth auth, boolean stages) throws GoCdApiException {
        if (!auth.hasToken()) {
            throw new IllegalArgumentException("A GoCD personal access token is required for events.");
        }
        JsonElement response;
        try {
            response = stages ? api.getDashboard(auth) : api.getAgents(auth);
        } catch (GoCdApiException e) {
            // A user may have dashboard access but no agent permissions.
            if (e.getStatusCode() == 403) return Set.of();
            throw e;
        }
        String collection = stages ? "pipelines" : "agents";
        String key = stages ? "name" : "uuid";
        if (!response.isJsonObject()) return Set.of();
        JsonElement embedded = response.getAsJsonObject().get("_embedded");
        if (embedded == null || !embedded.isJsonObject()) return Set.of();
        JsonElement items = embedded.getAsJsonObject().get(collection);
        if (items == null || !items.isJsonArray()) return Set.of();
        Set<String> ids = new HashSet<>();
        for (JsonElement item : items.getAsJsonArray()) {
            if (!item.isJsonObject()) continue;
            JsonElement value = item.getAsJsonObject().get(key);
            if (value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                    && !value.getAsString().isBlank()) {
                ids.add(value.getAsString());
            }
        }
        return ids;
    }
}
