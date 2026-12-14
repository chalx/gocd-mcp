package io.gocd.mcp.server;

import com.google.gson.JsonObject;
import io.gocd.mcp.gocd.GoCdApiClient;
import io.gocd.mcp.gocd.GoCdAuth;
import io.gocd.mcp.plugin.EventStore;
import io.gocd.mcp.plugin.PluginSettings;
import io.gocd.mcp.plugin.ServerInfo;

/**
 * Definition and handler contract for an MCP tool exposed by the GoCD MCP plugin.
 */
public final class ToolDefinition {
    private final String name;
    private final String description;
    private final JsonObject inputSchema;
    private final boolean mutating;
    private final boolean destructive;
    private final boolean idempotent;
    private final Handler handler;

    public ToolDefinition(
            String name,
            String description,
            JsonObject inputSchema,
            boolean mutating,
            boolean destructive,
            boolean idempotent,
            Handler handler
    ) {
        this.name = name;
        this.description = description;
        this.inputSchema = inputSchema;
        this.mutating = mutating;
        this.destructive = destructive;
        this.idempotent = idempotent;
        this.handler = handler;
    }

    public String getName() {
        return name;
    }

    public String getDescription() {
        return description;
    }

    public JsonObject getInputSchema() {
        return inputSchema;
    }

    public boolean isMutating() {
        return mutating;
    }

    public JsonObject toMcpJson() {
        JsonObject obj = new JsonObject();
        obj.addProperty("name", name);
        obj.addProperty("description", description);
        obj.add("inputSchema", inputSchema);

        JsonObject annotations = new JsonObject();
        annotations.addProperty("readOnlyHint", !mutating);
        annotations.addProperty("destructiveHint", destructive);
        annotations.addProperty("idempotentHint", idempotent);
        annotations.addProperty("openWorldHint", false);
        obj.add("annotations", annotations);
        return obj;
    }

    public JsonObject execute(JsonObject arguments, RequestContext context) throws Exception {
        return handler.handle(arguments == null ? new JsonObject() : arguments, context);
    }

    @FunctionalInterface
    public interface Handler {
        JsonObject handle(JsonObject arguments, RequestContext context) throws Exception;
    }

    public static final class RequestContext {
        public final GoCdApiClient apiClient;
        public final GoCdAuth auth;
        public final PluginSettings settings;
        public final ServerInfo serverInfo;
        public final EventStore eventStore;
        public final String pluginId;
        public final String pluginVersion;

        public RequestContext(
                GoCdApiClient apiClient,
                GoCdAuth auth,
                PluginSettings settings,
                ServerInfo serverInfo,
                EventStore eventStore,
                String pluginId,
                String pluginVersion
        ) {
            this.apiClient = apiClient;
            this.auth = auth;
            this.settings = settings;
            this.serverInfo = serverInfo;
            this.eventStore = eventStore;
            this.pluginId = pluginId;
            this.pluginVersion = pluginVersion;
        }
    }
}
