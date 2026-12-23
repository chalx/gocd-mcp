package io.gocd.mcp.server;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonSyntaxException;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.gocd.mcp.gocd.GoCdApiClient;
import io.gocd.mcp.gocd.GoCdAuth;
import io.gocd.mcp.gocd.HttpGoCdApiClient;
import io.gocd.mcp.plugin.EventStore;
import io.gocd.mcp.plugin.McpRuntime;
import io.gocd.mcp.plugin.PluginLogger;
import io.gocd.mcp.plugin.PluginSettings;
import io.gocd.mcp.plugin.ServerInfo;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

/**
 * Embedded MCP Streamable HTTP server powered by the JDK's built-in {@link HttpServer}.
 *
 * <p>Supports MCP {@code POST} (JSON-RPC 2.0 single & batch), {@code GET} (SSE live resource
 * notification stream), {@code DELETE} (session termination), {@code OPTIONS} (CORS preflight),
 * and {@code GET /health} (readiness/liveness probe).</p>
 */
public final class McpHttpServer implements McpRuntime {
    private static final PluginLogger LOG = PluginLogger.getLogger(McpHttpServer.class);

    public static final String HEADER_MCP_SESSION_ID = "Mcp-Session-Id";
    public static final String HEADER_MCP_PROTOCOL_VERSION = "MCP-Protocol-Version";
    public static final String HEADER_GOCD_TOKEN = "X-GoCD-Token";
    public static final String HEADER_MCP_TOKEN = "X-MCP-Token";

    private static final int MAX_REQUEST_BODY_BYTES = 2 * 1024 * 1024; // 2 MiB
    private static final int SSE_KEEPALIVE_SECONDS = 25;

    private final EventStore eventStore;
    private final String pluginId;
    private final String pluginVersion;
    private final BiFunction<String, Integer, GoCdApiClient> apiClientFactory;
    private final McpSessionManager sessionManager = new McpSessionManager();
    private final McpJsonRpcHandler rpcHandler;

    private final Object lock = new Object();
    private volatile PluginSettings settings = PluginSettings.defaults();
    private volatile ServerInfo serverInfo = ServerInfo.empty();
    private volatile GoCdApiClient apiClient;
    private volatile HttpServer httpServer;
    private volatile ExecutorService workerPool;
    private volatile ScheduledExecutorService keepAlivePool;
    private volatile int boundPort = -1;

    public McpHttpServer(EventStore eventStore, String pluginId, String pluginVersion) {
        this(eventStore, pluginId, pluginVersion, HttpGoCdApiClient::new);
    }

    public McpHttpServer(
            EventStore eventStore,
            String pluginId,
            String pluginVersion,
            BiFunction<String, Integer, GoCdApiClient> apiClientFactory
    ) {
        this.eventStore = eventStore;
        this.pluginId = pluginId;
        this.pluginVersion = pluginVersion;
        this.apiClientFactory = apiClientFactory;
        this.rpcHandler = new McpJsonRpcHandler(
                new GoCdToolRegistry(),
                sessionManager,
                "gocd-mcp-plugin",
                pluginVersion
        );
    }

    @Override
    public void applyConfiguration(PluginSettings newSettings, ServerInfo newServerInfo) throws IOException {
        synchronized (lock) {
            PluginSettings previous = this.settings;
            boolean wasRunning = isRunning();

            this.settings = newSettings;
            this.serverInfo = newServerInfo == null ? ServerInfo.empty() : newServerInfo;
            String effectiveUrl = newSettings.resolveEffectiveGoCdUrl(this.serverInfo);
            this.apiClient = apiClientFactory.apply(effectiveUrl, newSettings.getRequestTimeoutSeconds());

            if (!newSettings.isEnabled()) {
                if (wasRunning) {
                    LOG.info("MCP server disabled in plugin settings; stopping embedded HTTP server.");
                    stopInternal();
                }
                return;
            }

            if (wasRunning && !newSettings.requiresServerRestartComparedTo(previous)) {
                LOG.info("Hot-reloaded GoCD MCP plugin settings without restarting HTTP listener (effective GoCD URL: "
                        + effectiveUrl + ", readOnly=" + newSettings.isReadOnly() + ").");
                return;
            }

            stopInternal();
            startInternal(newSettings);
        }
    }

    @Override
    public void onGoCdEvent(EventStore.RecordedEvent event) {
        if (event == null) {
            return;
        }
        if (EventStore.TYPE_STAGE_STATUS.equals(event.type)) {
            sessionManager.notifyResourceUpdated(McpJsonRpcHandler.URI_EVENTS_STAGES);
        } else if (EventStore.TYPE_AGENT_STATUS.equals(event.type)) {
            sessionManager.notifyResourceUpdated(McpJsonRpcHandler.URI_EVENTS_AGENTS);
        }
    }

    @Override
    public boolean isRunning() {
        return httpServer != null;
    }

    @Override
    public int getBoundPort() {
        return boundPort;
    }

    @Override
    public void stop() {
        synchronized (lock) {
            stopInternal();
        }
    }

    private void startInternal(PluginSettings cfg) throws IOException {
        InetSocketAddress bindAddress = new InetSocketAddress(cfg.getBindHost(), cfg.getBindPort());
        HttpServer server = HttpServer.create(bindAddress, 0);
        ExecutorService workers = Executors.newCachedThreadPool(daemonThreadFactory("gocd-mcp-http-"));
        ScheduledExecutorService keepAlive = Executors.newSingleThreadScheduledExecutor(daemonThreadFactory("gocd-mcp-sse-"));

        server.createContext(cfg.getEndpointPath(), this::handleMcpExchange);
        if (!"/health".equals(cfg.getEndpointPath())) {
            server.createContext("/health", this::handleHealthExchange);
        }
        server.setExecutor(workers);
        server.start();

        keepAlive.scheduleAtFixedRate(sessionManager::broadcastKeepAlive, SSE_KEEPALIVE_SECONDS, SSE_KEEPALIVE_SECONDS, TimeUnit.SECONDS);

        this.httpServer = server;
        this.workerPool = workers;
        this.keepAlivePool = keepAlive;
        this.boundPort = server.getAddress().getPort();

        LOG.info("GoCD MCP Streamable HTTP server started on http://" + cfg.getBindHost() + ":" + this.boundPort + cfg.getEndpointPath());
    }

    private void stopInternal() {
        sessionManager.closeAll();
        if (keepAlivePool != null) {
            keepAlivePool.shutdownNow();
            keepAlivePool = null;
        }
        if (httpServer != null) {
            try {
                httpServer.stop(1);
            } catch (Exception e) {
                LOG.warn("Error stopping embedded HTTP server: " + e.getMessage());
            }
            httpServer = null;
        }
        if (workerPool != null) {
            workerPool.shutdownNow();
            workerPool = null;
        }
        boundPort = -1;
    }

    private void handleHealthExchange(HttpExchange exchange) throws IOException {
        try {
            addCorsHeaders(exchange, this.settings);
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(204, -1);
                return;
            }
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJson(exchange, 405, "{\"error\":\"Method Not Allowed\"}");
                return;
            }
            PluginSettings cfg = this.settings;
            JsonObject status = new JsonObject();
            status.addProperty("status", "ok");
            status.addProperty("plugin_id", pluginId);
            status.addProperty("version", pluginVersion);
            status.addProperty("endpoint", cfg.getEndpointPath());
            status.addProperty("read_only", cfg.isReadOnly());
            status.addProperty("auth_required", cfg.getMcpAuthToken() != null || cfg.isMissingRequiredAuthToken());
            status.addProperty("active_sessions", sessionManager.activeSessionCount());
            status.addProperty("buffered_stage_events", eventStore.stageEventCount());
            status.addProperty("buffered_agent_events", eventStore.agentEventCount());
            sendJson(exchange, 200, McpProtocol.COMPACT_GSON.toJson(status));
        } finally {
            exchange.close();
        }
    }

    private void handleMcpExchange(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod().toUpperCase();
        PluginSettings cfg = this.settings;
        addCorsHeaders(exchange, cfg);

        // Only browsers send Origin. Rejecting unknown ones blocks cross-site and DNS-rebinding calls.
        String origin = exchange.getRequestHeaders().getFirst("Origin");
        if (origin != null && !cfg.isOriginAllowed(origin)) {
            sendJson(exchange, 403, McpProtocol.COMPACT_GSON.toJson(
                    McpProtocol.errorResponse(null, McpProtocol.ERROR_INVALID_REQUEST, "Forbidden: Origin is not in allowed_origins.")
            ));
            exchange.close();
            return;
        }

        if ("OPTIONS".equals(method)) {
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
            return;
        }

        if (!isAuthorizedForMcp(exchange.getRequestHeaders(), cfg)) {
            exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer realm=\"gocd-mcp\"");
            sendJson(exchange, 401, McpProtocol.COMPACT_GSON.toJson(
                    McpProtocol.errorResponse(null, McpProtocol.ERROR_INVALID_REQUEST, cfg.isMissingRequiredAuthToken()
                            ? "Unauthorized: mcp_auth_token must be configured in the plugin settings when gocd_api_token is set."
                            : "Unauthorized: valid MCP Bearer token required.")
            ));
            exchange.close();
            return;
        }

        switch (method) {
            case "POST" -> handleMcpPost(exchange, cfg);
            case "GET" -> handleMcpSseGet(exchange);
            case "DELETE" -> handleMcpDelete(exchange);
            default -> {
                exchange.getResponseHeaders().set("Allow", "GET, POST, DELETE, OPTIONS");
                sendJson(exchange, 405, "{\"error\":\"Method Not Allowed\"}");
                exchange.close();
            }
        }
    }

    private void handleMcpPost(HttpExchange exchange, PluginSettings cfg) throws IOException {
        try {
            byte[] bodyBytes;
            try {
                bodyBytes = readBoundedBody(exchange.getRequestBody(), MAX_REQUEST_BODY_BYTES);
            } catch (BodyTooLargeException e) {
                sendJson(exchange, 413, McpProtocol.COMPACT_GSON.toJson(
                        McpProtocol.errorResponse(null, McpProtocol.ERROR_INVALID_REQUEST, "Request payload exceeds limit.")
                ));
                return;
            }

            String body = new String(bodyBytes, StandardCharsets.UTF_8).trim();
            if (body.isEmpty()) {
                sendJson(exchange, 400, McpProtocol.COMPACT_GSON.toJson(
                        McpProtocol.errorResponse(null, McpProtocol.ERROR_PARSE, "Empty JSON-RPC request body.")
                ));
                return;
            }

            JsonElement parsed;
            try {
                parsed = JsonParser.parseString(body);
            } catch (JsonSyntaxException e) {
                sendJson(exchange, 400, McpProtocol.COMPACT_GSON.toJson(
                        McpProtocol.errorResponse(null, McpProtocol.ERROR_PARSE, "Invalid JSON: " + e.getMessage())
                ));
                return;
            }

            String requestedSessionId = exchange.getRequestHeaders().getFirst(HEADER_MCP_SESSION_ID);
            boolean isInitializeRequest = parsed.isJsonObject()
                    && parsed.getAsJsonObject().has("method")
                    && "initialize".equals(parsed.getAsJsonObject().get("method").getAsString());

            McpSessionManager.McpSession session = null;
            if (requestedSessionId != null && !requestedSessionId.isBlank()) {
                session = sessionManager.getSession(requestedSessionId);
                if (session == null && !isInitializeRequest) {
                    sendJson(exchange, 404, McpProtocol.COMPACT_GSON.toJson(
                            McpProtocol.errorResponse(null, McpProtocol.ERROR_INVALID_REQUEST, "Unknown or expired MCP session. Re-initialize.")
                    ));
                    return;
                }
            }

            GoCdAuth goCdAuth = resolveGoCdAuth(exchange.getRequestHeaders(), cfg);
            ToolDefinition.RequestContext ctx = new ToolDefinition.RequestContext(
                    this.apiClient,
                    goCdAuth,
                    cfg,
                    this.serverInfo,
                    this.eventStore,
                    this.pluginId,
                    this.pluginVersion
            );

            if (parsed.isJsonObject()) {
                McpJsonRpcHandler.DispatchOutcome outcome = rpcHandler.handleMessage(parsed.getAsJsonObject(), session, ctx);
                attachSessionHeaders(exchange.getResponseHeaders(), outcome.session);
                if (outcome.response == null) {
                    exchange.sendResponseHeaders(202, -1);
                } else {
                    sendJson(exchange, 200, McpProtocol.COMPACT_GSON.toJson(outcome.response));
                }
                return;
            }

            if (parsed.isJsonArray()) {
                JsonArray batch = parsed.getAsJsonArray();
                if (batch.size() == 0) {
                    sendJson(exchange, 400, McpProtocol.COMPACT_GSON.toJson(
                            McpProtocol.errorResponse(null, McpProtocol.ERROR_INVALID_REQUEST, "Empty JSON-RPC batch.")
                    ));
                    return;
                }
                JsonArray responses = new JsonArray();
                McpSessionManager.McpSession currentSession = session;
                for (JsonElement item : batch) {
                    if (!item.isJsonObject()) {
                        responses.add(McpProtocol.errorResponse(null, McpProtocol.ERROR_INVALID_REQUEST, "Batch element must be a JSON object."));
                        continue;
                    }
                    McpJsonRpcHandler.DispatchOutcome outcome = rpcHandler.handleMessage(item.getAsJsonObject(), currentSession, ctx);
                    if (outcome.session != null) {
                        currentSession = outcome.session;
                    }
                    if (outcome.response != null) {
                        responses.add(outcome.response);
                    }
                }
                attachSessionHeaders(exchange.getResponseHeaders(), currentSession);
                if (responses.size() == 0) {
                    exchange.sendResponseHeaders(202, -1);
                } else {
                    sendJson(exchange, 200, McpProtocol.COMPACT_GSON.toJson(responses));
                }
                return;
            }

            sendJson(exchange, 400, McpProtocol.COMPACT_GSON.toJson(
                    McpProtocol.errorResponse(null, McpProtocol.ERROR_INVALID_REQUEST, "JSON-RPC payload must be an object or array.")
            ));
        } finally {
            exchange.close();
        }
    }

    private void handleMcpSseGet(HttpExchange exchange) throws IOException {
        String accept = exchange.getRequestHeaders().getFirst("Accept");
        if (accept == null || !accept.toLowerCase().contains("text/event-stream")) {
            sendJson(exchange, 406, "{\"error\":\"Accept header must include text/event-stream\"}");
            exchange.close();
            return;
        }

        String sessionId = exchange.getRequestHeaders().getFirst(HEADER_MCP_SESSION_ID);
        McpSessionManager.McpSession session = sessionManager.getSession(sessionId);
        if (session == null) {
            sendJson(exchange, 400, "{\"error\":\"Valid Mcp-Session-Id header is required for SSE stream\"}");
            exchange.close();
            return;
        }

        Headers respHeaders = exchange.getResponseHeaders();
        respHeaders.set("Content-Type", "text/event-stream; charset=utf-8");
        respHeaders.set("Cache-Control", "no-cache");
        respHeaders.set("Connection", "keep-alive");
        attachSessionHeaders(respHeaders, session);
        exchange.sendResponseHeaders(200, 0);

        OutputStream out = exchange.getResponseBody();
        McpSessionManager.SseChannel channel = session.attachStream(out);
        try {
            // Flush initial comment so clients immediately recognize the open stream
            if (!channel.write(": connected\n\n")) {
                return;
            }
            while (channel.isOpen() && isRunning() && !Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        } finally {
            session.detachStream(channel);
            exchange.close();
        }
    }

    private void handleMcpDelete(HttpExchange exchange) throws IOException {
        try {
            String sessionId = exchange.getRequestHeaders().getFirst(HEADER_MCP_SESSION_ID);
            if (sessionId == null || sessionId.isBlank()) {
                sendJson(exchange, 400, "{\"error\":\"Missing Mcp-Session-Id header\"}");
                return;
            }
            boolean removed = sessionManager.removeSession(sessionId);
            if (!removed) {
                sendJson(exchange, 404, "{\"error\":\"Session not found\"}");
                return;
            }
            exchange.sendResponseHeaders(204, -1);
        } finally {
            exchange.close();
        }
    }

    static boolean isAuthorizedForMcp(Headers headers, PluginSettings cfg) {
        String expected = cfg.getMcpAuthToken();
        if (expected == null) {
            // Never lend the stored GoCD PAT to unauthenticated callers.
            return !cfg.isMissingRequiredAuthToken();
        }
        String supplied = extractBearerToken(headers.getFirst("Authorization"));
        if (supplied == null) {
            supplied = headers.getFirst(HEADER_MCP_TOKEN);
        }
        if (supplied == null || supplied.isBlank()) {
            return false;
        }
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                supplied.trim().getBytes(StandardCharsets.UTF_8)
        );
    }

    static GoCdAuth resolveGoCdAuth(Headers headers, PluginSettings cfg) {
        if (cfg.isAllowTokenPassthrough()) {
            String explicitGoCdToken = headers.getFirst(HEADER_GOCD_TOKEN);
            if (explicitGoCdToken != null && !explicitGoCdToken.isBlank()) {
                return GoCdAuth.bearer(explicitGoCdToken);
            }
            // When no separate MCP auth secret is set, a client's Authorization: Bearer token
            // can pass straight through as their GoCD Personal Access Token.
            if (cfg.getMcpAuthToken() == null) {
                String bearer = extractBearerToken(headers.getFirst("Authorization"));
                if (bearer != null) {
                    return GoCdAuth.bearer(bearer);
                }
            }
        }
        if (cfg.getGocdApiToken() != null) {
            return GoCdAuth.bearer(cfg.getGocdApiToken());
        }
        return GoCdAuth.anonymous();
    }

    private static String extractBearerToken(String authorizationHeader) {
        if (authorizationHeader == null) {
            return null;
        }
        String trimmed = authorizationHeader.trim();
        if (trimmed.length() > 7 && trimmed.regionMatches(true, 0, "Bearer ", 0, 7)) {
            String token = trimmed.substring(7).trim();
            return token.isEmpty() ? null : token;
        }
        return null;
    }

    private static void attachSessionHeaders(Headers headers, McpSessionManager.McpSession session) {
        if (session != null) {
            headers.set(HEADER_MCP_SESSION_ID, session.getId());
            headers.set(HEADER_MCP_PROTOCOL_VERSION, session.getProtocolVersion());
        }
    }

    private static void addCorsHeaders(HttpExchange exchange, PluginSettings cfg) {
        Headers headers = exchange.getResponseHeaders();
        headers.set("Vary", "Origin");
        String origin = exchange.getRequestHeaders().getFirst("Origin");
        if (!cfg.isOriginAllowed(origin)) {
            return;
        }
        headers.set("Access-Control-Allow-Origin", origin);
        headers.set("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS");
        headers.set("Access-Control-Allow-Headers",
                "Content-Type, Accept, Authorization, Mcp-Session-Id, MCP-Protocol-Version, X-GoCD-Token, X-MCP-Token");
        headers.set("Access-Control-Expose-Headers", "Mcp-Session-Id, MCP-Protocol-Version");
    }

    private static void sendJson(HttpExchange exchange, int statusCode, String jsonBody) throws IOException {
        byte[] bytes = jsonBody.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(statusCode, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static byte[] readBoundedBody(InputStream in, int maxBytes) throws IOException, BodyTooLargeException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int total = 0;
        int read;
        while ((read = in.read(buf)) != -1) {
            total += read;
            if (total > maxBytes) {
                throw new BodyTooLargeException();
            }
            out.write(buf, 0, read);
        }
        return out.toByteArray();
    }

    private static ThreadFactory daemonThreadFactory(String prefix) {
        AtomicInteger counter = new AtomicInteger(1);
        return r -> {
            Thread t = new Thread(r, prefix + counter.getAndIncrement());
            t.setDaemon(true);
            return t;
        };
    }

    private static final class BodyTooLargeException extends Exception {
    }
}
