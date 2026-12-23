package io.gocd.mcp.server;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import io.gocd.mcp.gocd.GoCdApiException;
import io.gocd.mcp.plugin.EventStore;
import io.gocd.mcp.plugin.PluginLogger;

import java.util.List;

/**
 * Transport-agnostic JSON-RPC 2.0 + Model Context Protocol (MCP) message dispatcher.
 */
public final class McpJsonRpcHandler {
    private static final PluginLogger LOG = PluginLogger.getLogger(McpJsonRpcHandler.class);

    public static final String URI_SERVER_INFO = "gocd://server/info";
    public static final String URI_EVENTS_STAGES = "gocd://events/stages";
    public static final String URI_EVENTS_AGENTS = "gocd://events/agents";
    public static final String URI_DASHBOARD = "gocd://dashboard";

    private final GoCdToolRegistry toolRegistry;
    private final McpSessionManager sessionManager;
    private final String pluginName;
    private final String pluginVersion;

    public McpJsonRpcHandler(
            GoCdToolRegistry toolRegistry,
            McpSessionManager sessionManager,
            String pluginName,
            String pluginVersion
    ) {
        this.toolRegistry = toolRegistry;
        this.sessionManager = sessionManager;
        this.pluginName = pluginName;
        this.pluginVersion = pluginVersion;
    }

    public DispatchOutcome handleMessage(
            JsonObject message,
            McpSessionManager.McpSession session,
            ToolDefinition.RequestContext ctx
    ) {
        if (message == null || !message.has("method") || !message.get("method").isJsonPrimitive()) {
            JsonElement id = message != null && message.has("id") ? message.get("id") : null;
            return DispatchOutcome.reply(McpProtocol.errorResponse(id, McpProtocol.ERROR_INVALID_REQUEST, "Missing or invalid 'method' field."), session);
        }

        String method = message.get("method").getAsString();
        boolean isNotification = !message.has("id") || message.get("id").isJsonNull();
        JsonElement id = isNotification ? null : message.get("id");
        JsonObject params = (message.has("params") && message.get("params").isJsonObject())
                ? message.getAsJsonObject("params")
                : new JsonObject();

        // Handle notifications (no JSON-RPC response body expected)
        if (isNotification) {
            if ("notifications/initialized".equals(method) && session != null) {
                session.markInitialized();
            }
            return DispatchOutcome.accepted(session);
        }

        try {
            return switch (method) {
                case "initialize" -> handleInitialize(id, params, ctx.auth.getLogin());
                case "ping" -> DispatchOutcome.reply(McpProtocol.successResponse(id, new JsonObject()), session);
                case "tools/list" -> DispatchOutcome.reply(handleToolsList(id, ctx), session);
                case "tools/call" -> DispatchOutcome.reply(handleToolsCall(id, params, ctx), session);
                case "resources/list" -> DispatchOutcome.reply(handleResourcesList(id), session);
                case "resources/read" -> DispatchOutcome.reply(handleResourcesRead(id, params, ctx), session);
                case "resources/subscribe" -> DispatchOutcome.reply(handleResourcesSubscribe(id, params, session, ctx), session);
                case "resources/unsubscribe" -> DispatchOutcome.reply(handleResourcesUnsubscribe(id, params, session), session);
                case "prompts/list" -> DispatchOutcome.reply(handlePromptsList(id), session);
                case "prompts/get" -> DispatchOutcome.reply(handlePromptsGet(id, params), session);
                default -> DispatchOutcome.reply(
                        McpProtocol.errorResponse(id, McpProtocol.ERROR_METHOD_NOT_FOUND, "Unsupported method: " + method),
                        session
                );
            };
        } catch (IllegalArgumentException e) {
            return DispatchOutcome.reply(
                    McpProtocol.errorResponse(id, McpProtocol.ERROR_INVALID_PARAMS, e.getMessage()),
                    session
            );
        } catch (Exception e) {
            LOG.error("Unhandled error while processing MCP method " + method, e);
            return DispatchOutcome.reply(
                    McpProtocol.errorResponse(id, McpProtocol.ERROR_INTERNAL, "Internal error: " + e.getMessage()),
                    session
            );
        }
    }

    private DispatchOutcome handleInitialize(JsonElement id, JsonObject params, String owner) {
        String requestedVersion = params.has("protocolVersion") && params.get("protocolVersion").isJsonPrimitive()
                ? params.get("protocolVersion").getAsString()
                : null;
        String negotiatedVersion = McpProtocol.negotiateVersion(requestedVersion);
        McpSessionManager.McpSession newSession = sessionManager.createSession(negotiatedVersion, owner);

        JsonObject result = new JsonObject();
        result.addProperty("protocolVersion", negotiatedVersion);

        JsonObject capabilities = new JsonObject();
        JsonObject toolsCap = new JsonObject();
        toolsCap.addProperty("listChanged", false);
        capabilities.add("tools", toolsCap);

        JsonObject resourcesCap = new JsonObject();
        resourcesCap.addProperty("subscribe", true);
        resourcesCap.addProperty("listChanged", false);
        capabilities.add("resources", resourcesCap);

        JsonObject promptsCap = new JsonObject();
        promptsCap.addProperty("listChanged", false);
        capabilities.add("prompts", promptsCap);

        result.add("capabilities", capabilities);

        JsonObject serverInfo = new JsonObject();
        serverInfo.addProperty("name", pluginName);
        serverInfo.addProperty("version", pluginVersion);
        result.add("serverInfo", serverInfo);

        result.addProperty(
                "instructions",
                "Embedded GoCD MCP Server plugin. Use gocd_list_pipelines and gocd_list_recent_events to inspect build status, "
                        + "gocd_get_job_console_log to diagnose failures, and subscribe to gocd://events/stages or gocd://events/agents for live updates."
        );

        return DispatchOutcome.reply(McpProtocol.successResponse(id, result), newSession);
    }

    private JsonObject handleToolsList(JsonElement id, ToolDefinition.RequestContext ctx) {
        boolean readOnly = ctx.settings != null && ctx.settings.isReadOnly();
        JsonArray arr = new JsonArray();
        for (ToolDefinition tool : toolRegistry.listTools(readOnly)) {
            arr.add(tool.toMcpJson());
        }
        JsonObject result = new JsonObject();
        result.add("tools", arr);
        return McpProtocol.successResponse(id, result);
    }

    private JsonObject handleToolsCall(JsonElement id, JsonObject params, ToolDefinition.RequestContext ctx) {
        if (!params.has("name") || !params.get("name").isJsonPrimitive()) {
            return McpProtocol.errorResponse(id, McpProtocol.ERROR_INVALID_PARAMS, "Missing required parameter: name");
        }
        String toolName = params.get("name").getAsString();
        ToolDefinition tool = toolRegistry.find(toolName);
        if (tool == null) {
            return McpProtocol.errorResponse(id, McpProtocol.ERROR_INVALID_PARAMS, "Unknown tool: " + toolName);
        }

        if (tool.isMutating() && ctx.settings != null && ctx.settings.isReadOnly()) {
            JsonObject denied = McpProtocol.toolTextResult(
                    "Tool '" + toolName + "' is disabled because the GoCD MCP plugin is running in Read-Only mode. "
                            + "Update 'Read-Only Mode' in GoCD Admin -> Plugins -> Settings to enable write operations.",
                    true
            );
            return McpProtocol.successResponse(id, denied);
        }

        JsonObject args = (params.has("arguments") && params.get("arguments").isJsonObject())
                ? params.getAsJsonObject("arguments")
                : new JsonObject();

        try {
            JsonObject toolResult = tool.execute(args, ctx);
            return McpProtocol.successResponse(id, toolResult);
        } catch (IllegalArgumentException e) {
            return McpProtocol.successResponse(id, McpProtocol.toolTextResult("Invalid arguments: " + e.getMessage(), true));
        } catch (GoCdApiException e) {
            return McpProtocol.successResponse(id, McpProtocol.toolTextResult(e.getMessage(), true));
        } catch (Exception e) {
            LOG.error("Tool execution failed for " + toolName, e);
            return McpProtocol.successResponse(id, McpProtocol.toolTextResult("Tool execution failed: " + e.getMessage(), true));
        }
    }

    private JsonObject handleResourcesList(JsonElement id) {
        JsonArray resources = new JsonArray();
        resources.add(resourceDescriptor(
                URI_SERVER_INFO,
                "GoCD Server Info",
                "GoCD server metadata and plugin configuration status.",
                "application/json"
        ));
        resources.add(resourceDescriptor(
                URI_EVENTS_STAGES,
                "Recent GoCD Stage Events",
                "Real-time ring buffer of stage-status notifications pushed by GoCD Server.",
                "application/json"
        ));
        resources.add(resourceDescriptor(
                URI_EVENTS_AGENTS,
                "Recent GoCD Agent Events",
                "Real-time ring buffer of agent-status notifications pushed by GoCD Server.",
                "application/json"
        ));
        resources.add(resourceDescriptor(
                URI_DASHBOARD,
                "GoCD Pipeline Dashboard",
                "Compact snapshot of all GoCD pipeline groups and latest build states.",
                "application/json"
        ));

        JsonObject result = new JsonObject();
        result.add("resources", resources);
        return McpProtocol.successResponse(id, result);
    }

    private JsonObject handleResourcesRead(JsonElement id, JsonObject params, ToolDefinition.RequestContext ctx) throws GoCdApiException {
        if (!params.has("uri") || !params.get("uri").isJsonPrimitive()) {
            return McpProtocol.errorResponse(id, McpProtocol.ERROR_INVALID_PARAMS, "Missing required parameter: uri");
        }
        String uri = params.get("uri").getAsString();
        JsonElement payload;

        switch (uri) {
            case URI_SERVER_INFO -> {
                JsonObject obj = new JsonObject();
                obj.addProperty("plugin_id", ctx.pluginId);
                obj.addProperty("plugin_version", ctx.pluginVersion);
                obj.addProperty("read_only", ctx.settings.isReadOnly());
                obj.addProperty("effective_gocd_url", ctx.settings.resolveEffectiveGoCdUrl(ctx.serverInfo));
                if (ctx.serverInfo != null && ctx.serverInfo.getServerId() != null) {
                    obj.addProperty("server_id", ctx.serverInfo.getServerId());
                }
                payload = obj;
            }
            case URI_EVENTS_STAGES -> {
                JsonObject obj = new JsonObject();
                JsonArray arr = new JsonArray();
                for (EventStore.RecordedEvent e : EventAccess.recent(ctx, EventStore.TYPE_STAGE_STATUS, null, null, 100)) {
                    arr.add(e.toJson(true));
                }
                obj.addProperty("count", arr.size());
                obj.add("events", arr);
                payload = obj;
            }
            case URI_EVENTS_AGENTS -> {
                JsonObject obj = new JsonObject();
                JsonArray arr = new JsonArray();
                for (EventStore.RecordedEvent e : EventAccess.recent(ctx, EventStore.TYPE_AGENT_STATUS, null, null, 100)) {
                    arr.add(e.toJson(true));
                }
                obj.addProperty("count", arr.size());
                obj.add("events", arr);
                payload = obj;
            }
            case URI_DASHBOARD -> {
                JsonElement raw = ctx.apiClient.getDashboard(ctx.auth);
                payload = raw.isJsonObject()
                        ? GoCdToolRegistry.summarizeDashboard(raw.getAsJsonObject(), null, null, false)
                        : raw;
            }
            default -> {
                return McpProtocol.errorResponse(id, McpProtocol.ERROR_INVALID_PARAMS, "Unknown resource URI: " + uri);
            }
        }

        JsonObject contentItem = new JsonObject();
        contentItem.addProperty("uri", uri);
        contentItem.addProperty("mimeType", "application/json");
        contentItem.addProperty("text", McpProtocol.PRETTY_GSON.toJson(payload));

        JsonArray contents = new JsonArray();
        contents.add(contentItem);

        JsonObject result = new JsonObject();
        result.add("contents", contents);
        return McpProtocol.successResponse(id, result);
    }

    private JsonObject handleResourcesSubscribe(JsonElement id, JsonObject params, McpSessionManager.McpSession session,
                                                ToolDefinition.RequestContext ctx) throws GoCdApiException {
        if (session == null) {
            return McpProtocol.errorResponse(id, McpProtocol.ERROR_INVALID_REQUEST, "Active MCP session required for resources/subscribe.");
        }
        if (!params.has("uri") || !params.get("uri").isJsonPrimitive()) {
            return McpProtocol.errorResponse(id, McpProtocol.ERROR_INVALID_PARAMS, "Missing required parameter: uri");
        }
        String uri = params.get("uri").getAsString();
        if (!isKnownResource(uri)) {
            return McpProtocol.errorResponse(id, McpProtocol.ERROR_INVALID_PARAMS, "Unknown resource URI: " + uri);
        }
        if (URI_EVENTS_STAGES.equals(uri) || URI_EVENTS_AGENTS.equals(uri)) {
            EventAccess.visible(ctx.apiClient, ctx.auth, URI_EVENTS_STAGES.equals(uri));
        }
        session.subscribe(uri);
        return McpProtocol.successResponse(id, new JsonObject());
    }

    private JsonObject handleResourcesUnsubscribe(JsonElement id, JsonObject params, McpSessionManager.McpSession session) {
        if (session == null) {
            return McpProtocol.errorResponse(id, McpProtocol.ERROR_INVALID_REQUEST, "Active MCP session required for resources/unsubscribe.");
        }
        if (!params.has("uri") || !params.get("uri").isJsonPrimitive()) {
            return McpProtocol.errorResponse(id, McpProtocol.ERROR_INVALID_PARAMS, "Missing required parameter: uri");
        }
        session.unsubscribe(params.get("uri").getAsString());
        return McpProtocol.successResponse(id, new JsonObject());
    }

    private JsonObject handlePromptsList(JsonElement id) {
        JsonArray prompts = new JsonArray();

        JsonObject diagnose = new JsonObject();
        diagnose.addProperty("name", "diagnose_failed_stage");
        diagnose.addProperty("description", "Investigate why a GoCD pipeline stage failed by inspecting stage details, failed job logs, and commit changes.");
        JsonArray diagArgs = new JsonArray();
        diagArgs.add(promptArg("pipeline_name", "GoCD pipeline name.", true));
        diagArgs.add(promptArg("pipeline_counter", "Pipeline counter (optional; defaults to latest).", false));
        diagArgs.add(promptArg("stage_name", "Stage name (optional; inspect all failed stages if omitted).", false));
        diagnose.add("arguments", diagArgs);
        prompts.add(diagnose);

        JsonObject health = new JsonObject();
        health.addProperty("name", "pipeline_health_overview");
        health.addProperty("description", "Produce an operational overview of GoCD server health, failing pipelines, offline agents, and recent build events.");
        health.add("arguments", new JsonArray());
        prompts.add(health);

        JsonObject result = new JsonObject();
        result.add("prompts", prompts);
        return McpProtocol.successResponse(id, result);
    }

    private JsonObject handlePromptsGet(JsonElement id, JsonObject params) {
        if (!params.has("name") || !params.get("name").isJsonPrimitive()) {
            return McpProtocol.errorResponse(id, McpProtocol.ERROR_INVALID_PARAMS, "Missing required parameter: name");
        }
        String name = params.get("name").getAsString();
        JsonObject args = (params.has("arguments") && params.get("arguments").isJsonObject())
                ? params.getAsJsonObject("arguments")
                : new JsonObject();

        String promptText;
        String description;
        if ("diagnose_failed_stage".equals(name)) {
            String pipeline = args.has("pipeline_name") ? args.get("pipeline_name").getAsString() : "<pipeline_name>";
            String counter = args.has("pipeline_counter") ? args.get("pipeline_counter").getAsString() : "latest";
            String stage = args.has("stage_name") ? args.get("stage_name").getAsString() : "any failed stage";
            description = "Diagnose failed GoCD stage";
            promptText = "Investigate the failure in GoCD pipeline '" + pipeline + "' (counter: " + counter + ", stage: " + stage + ").\n"
                    + "1. Call gocd_get_pipeline_instance (or gocd_get_pipeline_history if counter is 'latest') to find the exact failing stage and job names.\n"
                    + "2. Call gocd_get_job_console_log on each failed job (start with tail_lines=200 or grep='error').\n"
                    + "3. Call gocd_compare_pipelines against the last passing counter to identify the commits that likely introduced the failure.\n"
                    + "4. Summarize root cause, failing commands/tests, suspect commits, and recommended next action.";
        } else if ("pipeline_health_overview".equals(name)) {
            description = "GoCD operational health overview";
            promptText = "Provide a concise operational health report for this GoCD server:\n"
                    + "1. Call gocd_server_info to check version and server health messages.\n"
                    + "2. Call gocd_list_pipelines with only_failing=true to list currently failing pipelines.\n"
                    + "3. Call gocd_list_agents to spot LostContact, Missing, or Disabled agents.\n"
                    + "4. Call gocd_list_recent_events to inspect recent real-time build and agent state transitions.\n"
                    + "5. Highlight urgent issues first.";
        } else {
            return McpProtocol.errorResponse(id, McpProtocol.ERROR_INVALID_PARAMS, "Unknown prompt: " + name);
        }

        JsonObject content = new JsonObject();
        content.addProperty("type", "text");
        content.addProperty("text", promptText);

        JsonObject msg = new JsonObject();
        msg.addProperty("role", "user");
        msg.add("content", content);

        JsonArray messages = new JsonArray();
        messages.add(msg);

        JsonObject result = new JsonObject();
        result.addProperty("description", description);
        result.add("messages", messages);
        return McpProtocol.successResponse(id, result);
    }

    private static boolean isKnownResource(String uri) {
        return URI_SERVER_INFO.equals(uri)
                || URI_EVENTS_STAGES.equals(uri)
                || URI_EVENTS_AGENTS.equals(uri)
                || URI_DASHBOARD.equals(uri);
    }

    private static JsonObject resourceDescriptor(String uri, String name, String description, String mimeType) {
        JsonObject obj = new JsonObject();
        obj.addProperty("uri", uri);
        obj.addProperty("name", name);
        obj.addProperty("description", description);
        obj.addProperty("mimeType", mimeType);
        return obj;
    }

    private static JsonObject promptArg(String name, String description, boolean required) {
        JsonObject obj = new JsonObject();
        obj.addProperty("name", name);
        obj.addProperty("description", description);
        obj.addProperty("required", required);
        return obj;
    }

    public static final class DispatchOutcome {
        public final JsonObject response; // null for notifications (HTTP 202)
        public final McpSessionManager.McpSession session;

        private DispatchOutcome(JsonObject response, McpSessionManager.McpSession session) {
            this.response = response;
            this.session = session;
        }

        public static DispatchOutcome reply(JsonObject response, McpSessionManager.McpSession session) {
            return new DispatchOutcome(response, session);
        }

        public static DispatchOutcome accepted(McpSessionManager.McpSession session) {
            return new DispatchOutcome(null, session);
        }
    }
}
