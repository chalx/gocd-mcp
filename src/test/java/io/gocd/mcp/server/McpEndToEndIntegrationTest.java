package io.gocd.mcp.server;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.thoughtworks.go.plugin.api.GoApplicationAccessor;
import com.thoughtworks.go.plugin.api.request.DefaultGoPluginApiRequest;
import com.thoughtworks.go.plugin.api.request.GoApiRequest;
import com.thoughtworks.go.plugin.api.response.DefaultGoApiResponse;
import com.thoughtworks.go.plugin.api.response.GoApiResponse;
import com.thoughtworks.go.plugin.api.response.GoPluginApiResponse;
import io.gocd.mcp.plugin.GoCdAccessorBridge;
import io.gocd.mcp.plugin.GoCdMcpPlugin;
import io.gocd.mcp.plugin.PluginSettings;
import io.gocd.mcp.plugin.ServerInfo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end integration test exercising the real {@link GoCdMcpPlugin} + embedded
 * {@link McpHttpServer} against a local mock GoCD REST API over real HTTP & SSE.
 */
class McpEndToEndIntegrationTest {
    private static final Gson GSON = new Gson();
    private static final String MCP_SECRET = "mcp-top-secret";
    private final CompletableFuture<Void> limitedAgentCheck = new CompletableFuture<>();
    private static final String DEFAULT_PAT = "default-gocd-pat";

    private HttpServer mockGoCd;
    private GoCdMcpPlugin plugin;
    private HttpClient httpClient;
    private String mcpBaseUrl;
    private String healthUrl;
    private final AtomicReference<String> lastGoCdAuthHeader = new AtomicReference<>();

    @BeforeEach
    void setUp() throws Exception {
        mockGoCd = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockGoCd.createContext("/go/", this::handleMockGoCd);
        mockGoCd.start();
        int mockPort = mockGoCd.getAddress().getPort();

        Map<String, String> initialSettings = new LinkedHashMap<>();
        initialSettings.put(PluginSettings.KEY_ENABLED, "true");
        initialSettings.put(PluginSettings.KEY_BIND_HOST, "127.0.0.1");
        initialSettings.put(PluginSettings.KEY_BIND_PORT, "0"); // ephemeral port
        initialSettings.put(PluginSettings.KEY_ENDPOINT_PATH, "/mcp");
        initialSettings.put(PluginSettings.KEY_MCP_AUTH_TOKEN, MCP_SECRET);
        initialSettings.put(PluginSettings.KEY_GOCD_SERVER_URL, "http://127.0.0.1:" + mockPort + "/go");
        initialSettings.put(PluginSettings.KEY_GOCD_API_TOKEN, DEFAULT_PAT);
        initialSettings.put(PluginSettings.KEY_ALLOW_TOKEN_PASSTHROUGH, "true");
        initialSettings.put(PluginSettings.KEY_READ_ONLY, "false");

        plugin = new GoCdMcpPlugin();
        plugin.onLoad(null);
        plugin.initializeGoApplicationAccessor(new TestAccessor(initialSettings, mockPort));

        int mcpPort = plugin.getRuntime().getBoundPort();
        assertTrue(mcpPort > 0, "Embedded MCP HTTP server must bind to an ephemeral port");
        mcpBaseUrl = "http://127.0.0.1:" + mcpPort + "/mcp";
        healthUrl = "http://127.0.0.1:" + mcpPort + "/health";
        httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    @AfterEach
    void tearDown() {
        if (plugin != null) {
            plugin.onUnload(null);
        }
        if (mockGoCd != null) {
            mockGoCd.stop(0);
        }
    }

    @Test
    void fullMcpStreamableHttpFlowAuthToolsLiveReloadEventsAndSse() throws Exception {
        // 1. Health endpoint
        HttpResponse<String> healthResp = httpClient.send(
                HttpRequest.newBuilder(URI.create(healthUrl)).GET().build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, healthResp.statusCode());
        JsonObject healthJson = JsonParser.parseString(healthResp.body()).getAsJsonObject();
        assertEquals("ok", healthJson.get("status").getAsString());
        assertTrue(healthJson.get("auth_required").getAsBoolean());

        // 2. Unauthorized MCP call rejected with 401
        HttpResponse<String> unauth = httpClient.send(
                HttpRequest.newBuilder(URI.create(mcpBaseUrl))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(401, unauth.statusCode());

        // 3. Initialize session
        HttpResponse<String> initResp = postMcp(
                null,
                null,
                """
                {
                  "jsonrpc": "2.0",
                  "id": 1,
                  "method": "initialize",
                  "params": {
                    "protocolVersion": "2025-03-26",
                    "clientInfo": { "name": "test-client", "version": "1.0" }
                  }
                }
                """
        );
        assertEquals(200, initResp.statusCode());
        String sessionId = initResp.headers().firstValue(McpHttpServer.HEADER_MCP_SESSION_ID).orElseThrow();
        assertEquals("2025-03-26", initResp.headers().firstValue(McpHttpServer.HEADER_MCP_PROTOCOL_VERSION).orElseThrow());
        JsonObject initJson = JsonParser.parseString(initResp.body()).getAsJsonObject();
        assertEquals("gocd-mcp-plugin", initJson.getAsJsonObject("result").getAsJsonObject("serverInfo").get("name").getAsString());

        // 4. Send notifications/initialized -> 202 Accepted
        HttpResponse<String> notifResp = postMcp(sessionId, null, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
        assertEquals(202, notifResp.statusCode());

        // 5. List tools -> includes both read and write tools
        JsonObject toolsListResp = postMcpJson(sessionId, null, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}");
        JsonArray tools = toolsListResp.getAsJsonObject("result").getAsJsonArray("tools");
        assertTrue(tools.size() >= 25, "Expected full GoCD tool catalog");
        assertTrue(hasTool(tools, "gocd_list_pipelines"));
        assertTrue(hasTool(tools, "gocd_schedule_pipeline"));

        // 6. Call gocd_list_pipelines with only_failing=true
        JsonObject listPipesResp = postMcpJson(sessionId, null, """
                {
                  "jsonrpc": "2.0",
                  "id": 3,
                  "method": "tools/call",
                  "params": {
                    "name": "gocd_list_pipelines",
                    "arguments": { "only_failing": true }
                  }
                }
                """);
        String pipesText = extractToolText(listPipesResp);
        assertTrue(pipesText.contains("checkout-service"));
        assertFalse(pipesText.contains("billing-service"));
        assertEquals("bearer " + DEFAULT_PAT, lastGoCdAuthHeader.get());

        // 7. Call gocd_get_job_console_log with grep & tail_lines
        JsonObject logResp = postMcpJson(sessionId, null, """
                {
                  "jsonrpc": "2.0",
                  "id": 4,
                  "method": "tools/call",
                  "params": {
                    "name": "gocd_get_job_console_log",
                    "arguments": {
                      "pipeline_name": "checkout-service",
                      "pipeline_counter": 12,
                      "stage_name": "test",
                      "job_name": "unit",
                      "grep": "ERROR",
                      "tail_lines": 5
                    }
                  }
                }
                """);
        String logText = extractToolText(logResp);
        assertTrue(logText.contains("ERROR: NullPointerException in PaymentTest"));
        assertFalse(logText.contains("INFO: compiling"));

        // 8. Call gocd_schedule_pipeline with per-request X-GoCD-Token passthrough
        JsonObject schedResp = postMcpJson(sessionId, "user-personal-pat", """
                {
                  "jsonrpc": "2.0",
                  "id": 5,
                  "method": "tools/call",
                  "params": {
                    "name": "gocd_schedule_pipeline",
                    "arguments": {
                      "pipeline_name": "checkout-service",
                      "update_materials_before_scheduling": true
                    }
                  }
                }
                """);
        assertTrue(extractToolText(schedResp).contains("Request to schedule pipeline checkout-service accepted"));
        assertEquals("bearer user-personal-pat", lastGoCdAuthHeader.get());

        // 9. Subscribe to gocd://events/stages and verify real-time SSE push when GoCD emits stage-status
        JsonObject subResp = postMcpJson(sessionId, null, """
                {
                  "jsonrpc": "2.0",
                  "id": 6,
                  "method": "resources/subscribe",
                  "params": { "uri": "gocd://events/stages" }
                }
                """);
        assertTrue(subResp.has("result"));

        CompletableFuture<String> sseDataLine = new CompletableFuture<>();
        CompletableFuture<Void> sseConnected = new CompletableFuture<>();
        HttpRequest sseRequest = HttpRequest.newBuilder(URI.create(mcpBaseUrl))
                .header("Authorization", "Bearer " + MCP_SECRET)
                .header("Accept", "text/event-stream")
                .header(McpHttpServer.HEADER_MCP_SESSION_ID, sessionId)
                .GET()
                .build();

        Thread sseReader = new Thread(() -> {
            try {
                HttpResponse<InputStream> streamResp = httpClient.send(sseRequest, HttpResponse.BodyHandlers.ofInputStream());
                try (BufferedReader br = new BufferedReader(new InputStreamReader(streamResp.body(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        if (line.equals(": connected")) {
                            sseConnected.complete(null);
                        } else if (line.startsWith("data: ")) {
                            sseDataLine.complete(line.substring("data: ".length()));
                            return;
                        }
                    }
                }
            } catch (Exception e) {
                sseDataLine.completeExceptionally(e);
            }
        });
        sseReader.setDaemon(true);
        sseReader.start();

        sseConnected.get(5, TimeUnit.SECONDS);

        // Simulate GoCD Server pushing a stage-status notification into our plugin
        DefaultGoPluginApiRequest stageNotif = new DefaultGoPluginApiRequest("notification", "4.0", GoCdMcpPlugin.REQUEST_STAGE_STATUS);
        stageNotif.setRequestBody("""
                {
                  "pipeline": {
                    "name": "checkout-service",
                    "counter": "13",
                    "stage": { "name": "test", "state": "Passed", "result": "Passed" }
                  }
                }
                """);
        GoPluginApiResponse notifOutcome = plugin.handle(stageNotif);
        assertEquals(200, notifOutcome.responseCode());

        String receivedNotification = sseDataLine.get(5, TimeUnit.SECONDS);
        assertTrue(receivedNotification.contains("notifications/resources/updated"));
        assertTrue(receivedNotification.contains("gocd://events/stages"));

        // 10. Read gocd://events/stages resource & call gocd_list_recent_events tool
        JsonObject resRead = postMcpJson(sessionId, null, """
                {
                  "jsonrpc": "2.0",
                  "id": 7,
                  "method": "resources/read",
                  "params": { "uri": "gocd://events/stages" }
                }
                """);
        String stageResText = resRead.getAsJsonObject("result")
                .getAsJsonArray("contents").get(0).getAsJsonObject()
                .get("text").getAsString();
        assertTrue(stageResText.contains("checkout-service"));
        assertTrue(stageResText.contains("\"state\": \"Passed\""));

        // 11. Hot-reload Read-Only mode via GoCD plugin-settings-changed (no port change / no restart!)
        int portBefore = plugin.getRuntime().getBoundPort();
        Map<String, String> readOnlySettings = new LinkedHashMap<>();
        readOnlySettings.put(PluginSettings.KEY_ENABLED, "true");
        readOnlySettings.put(PluginSettings.KEY_BIND_HOST, "127.0.0.1");
        readOnlySettings.put(PluginSettings.KEY_BIND_PORT, "0");
        readOnlySettings.put(PluginSettings.KEY_ENDPOINT_PATH, "/mcp");
        readOnlySettings.put(PluginSettings.KEY_MCP_AUTH_TOKEN, MCP_SECRET);
        readOnlySettings.put(PluginSettings.KEY_GOCD_SERVER_URL, "http://127.0.0.1:" + mockGoCd.getAddress().getPort() + "/go");
        readOnlySettings.put(PluginSettings.KEY_GOCD_API_TOKEN, DEFAULT_PAT);
        readOnlySettings.put(PluginSettings.KEY_READ_ONLY, "true");

        DefaultGoPluginApiRequest settingsChange = new DefaultGoPluginApiRequest(
                "notification", "4.0", GoCdMcpPlugin.REQUEST_PLUGIN_SETTINGS_CHANGED
        );
        settingsChange.setRequestBody(GSON.toJson(readOnlySettings));
        assertEquals(200, plugin.handle(settingsChange).responseCode());
        assertEquals(portBefore, plugin.getRuntime().getBoundPort(), "Hot-reloading read_only must not restart listener");

        JsonObject roToolsResp = postMcpJson(sessionId, null, "{\"jsonrpc\":\"2.0\",\"id\":8,\"method\":\"tools/list\"}");
        JsonArray roTools = roToolsResp.getAsJsonObject("result").getAsJsonArray("tools");
        assertTrue(hasTool(roTools, "gocd_list_pipelines"));
        assertFalse(hasTool(roTools, "gocd_schedule_pipeline"));

        JsonObject blockedWrite = postMcpJson(sessionId, null, """
                {
                  "jsonrpc": "2.0",
                  "id": 9,
                  "method": "tools/call",
                  "params": {
                    "name": "gocd_schedule_pipeline",
                    "arguments": { "pipeline_name": "checkout-service" }
                  }
                }
                """);
        assertTrue(blockedWrite.getAsJsonObject("result").get("isError").getAsBoolean());
        assertTrue(extractToolText(blockedWrite).contains("Read-Only mode"));

        // 12. Batch JSON-RPC request & prompt fetch
        HttpResponse<String> batchResp = postMcp(sessionId, null, """
                [
                  {"jsonrpc":"2.0","id":10,"method":"ping"},
                  {"jsonrpc":"2.0","id":11,"method":"prompts/get","params":{"name":"diagnose_failed_stage","arguments":{"pipeline_name":"checkout-service"}}}
                ]
                """);
        assertEquals(200, batchResp.statusCode());
        JsonArray batchArr = JsonParser.parseString(batchResp.body()).getAsJsonArray();
        assertEquals(2, batchArr.size());
        assertTrue(batchArr.get(1).toString().contains("checkout-service"));

        // 13. Terminate session with DELETE -> subsequent use returns 404
        HttpResponse<String> deleteResp = httpClient.send(
                HttpRequest.newBuilder(URI.create(mcpBaseUrl))
                        .header("Authorization", "Bearer " + MCP_SECRET)
                        .header(McpHttpServer.HEADER_MCP_SESSION_ID, sessionId)
                        .DELETE()
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(204, deleteResp.statusCode());

        HttpResponse<String> afterDelete = postMcp(sessionId, null, "{\"jsonrpc\":\"2.0\",\"id\":12,\"method\":\"ping\"}");
        assertEquals(404, afterDelete.statusCode());
    }

    @Test
    void rejectsUnknownBrowserOriginsAndUnauthenticatedUseOfStoredPat() throws Exception {
        String allowed = "https://app.example.com";
        Map<String, String> settings = new LinkedHashMap<>();
        settings.put(PluginSettings.KEY_BIND_PORT, "0");
        settings.put(PluginSettings.KEY_MCP_AUTH_TOKEN, MCP_SECRET);
        settings.put(PluginSettings.KEY_GOCD_API_TOKEN, DEFAULT_PAT);
        settings.put(PluginSettings.KEY_ALLOWED_ORIGINS, allowed);
        changeSettings(settings);

        for (String method : new String[]{"POST", "OPTIONS"}) {
            HttpResponse<String> evil = sendFromOrigin(method, "https://evil.example");
            assertEquals(403, evil.statusCode());
            assertTrue(evil.headers().firstValue("Access-Control-Allow-Origin").isEmpty());
        }
        assertEquals(204, sendFromOrigin("OPTIONS", allowed).statusCode());
        HttpResponse<String> ok = sendFromOrigin("POST", allowed);
        assertEquals(200, ok.statusCode());
        assertEquals(allowed, ok.headers().firstValue("Access-Control-Allow-Origin").orElseThrow());

        // Stored PAT without an MCP token: fail closed even for clients that send no Origin
        settings.remove(PluginSettings.KEY_MCP_AUTH_TOKEN);
        changeSettings(settings);
        HttpResponse<String> rejected = postMcp(null, null, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}");
        assertEquals(401, rejected.statusCode());
        assertTrue(rejected.body().contains("mcp_auth_token"));

        // No stored PAT: callers may still bring their own GoCD token
        settings.remove(PluginSettings.KEY_GOCD_API_TOKEN);
        changeSettings(settings);
        assertEquals(200, postMcp(null, "user-pat", "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}").statusCode());
    }

    private void emit(String type, String payload) throws Exception {
        DefaultGoPluginApiRequest request = new DefaultGoPluginApiRequest("notification", "4.0", type);
        request.setRequestBody(payload);
        assertEquals(200, plugin.handle(request).responseCode());
    }

    @Test
    void filtersBeforeLimitingAndUsesTheCurrentPatForToolsAndResources() throws Exception {
        emit("stage-status", """
                {"pipeline":{"name":"checkout-service"}}""");
        emit("agent-status", """
                {"uuid":"visible-agent"}""");
        emit("agent-status", """
                {"uuid":"hidden-agent"}""");
        emit("stage-status", """
                {"pipeline":{"name":"hidden-pipeline"}}""");
        emit("stage-status", "{}");
        String tool = """
                {"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"gocd_list_recent_events",
                "arguments":{"limit":2,"include_payload":true}}}""";
        String result = extractToolText(postMcpJson(null, null, tool));
        assertTrue(result.contains("checkout-service"), result);
        assertTrue(result.contains("visible-agent"));
        assertFalse(result.contains("hidden"));
        assertFalse(result.contains("total_buffered"));

        String limited = extractToolText(postMcpJson(null, "limited", tool));
        assertTrue(limited.contains("checkout-service"), limited);
        assertFalse(limited.contains("agent-status"));
        assertFalse(limited.contains("hidden"));
        for (String resource : new String[]{"stages", "agents"}) {
            String read = """
                    {"jsonrpc":"2.0","id":2,"method":"resources/read","params":{"uri":"gocd://events/%s"}}""".formatted(resource);
            String data = postMcpJson(null, null, read).getAsJsonObject("result").toString();
            assertTrue(data.contains(resource.equals("stages") ? "checkout-service" : "visible-agent"));
            assertFalse(data.contains("hidden"));
            assertTrue(postMcpJson(null, "revoked", read).has("error"));
        }
        changeSettings(Map.of("bind_port", "0", "mcp_auth_token", MCP_SECRET));
        assertTrue(postMcpJson(null, null, tool).getAsJsonObject("result").get("isError").getAsBoolean());
        assertTrue(postMcpJson(null, null, """
                {"jsonrpc":"2.0","id":3,"method":"resources/read","params":{"uri":"gocd://events/stages"}}""").has("error"));
    }

    @Test
    void checksStreamPatAndClosesStreamsAndSessionsOnTokenRotation() throws Exception {
        String id = postMcp(null, null, """
                {"jsonrpc":"2.0","id":1,"method":"initialize"}""")
                .headers().firstValue(McpHttpServer.HEADER_MCP_SESSION_ID).orElseThrow();
        for (String resource : new String[]{"agents", "stages"}) {
            assertTrue(postMcpJson(id, null, """
                    {"jsonrpc":"2.0","id":2,"method":"resources/subscribe","params":{"uri":"gocd://events/%s"}}"""
                    .formatted(resource)).has("result"));
        }
        HttpRequest request = HttpRequest.newBuilder(URI.create(mcpBaseUrl))
                .header("Authorization", "Bearer " + MCP_SECRET)
                .header("X-GoCD-Token", "limited")
                .header("Accept", "text/event-stream")
                .header(McpHttpServer.HEADER_MCP_SESSION_ID, id).GET().build();
        try (InputStream stream = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream()).body();
             BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            assertEquals(": connected", reader.readLine());
            emit("agent-status", """
                    {"uuid":"visible-agent"}""");
            limitedAgentCheck.get(5, TimeUnit.SECONDS);
            emit("stage-status", """
                    {"pipeline":{"name":"checkout-service"}}""");
            CompletableFuture<String> first = CompletableFuture.supplyAsync(() ->
                    reader.lines().filter(line -> line.startsWith("data:")).findFirst().orElseThrow());
            assertTrue(first.get(5, TimeUnit.SECONDS).contains("events/stages"));
            changeSettings(Map.of("bind_port", "0", "mcp_auth_token", "new-secret",
                    "gocd_api_token", DEFAULT_PAT, "gocd_server_url", "http://127.0.0.1:" + mockGoCd.getAddress().getPort() + "/go"));
            assertFalse(CompletableFuture.supplyAsync(() -> reader.lines().anyMatch(line -> line.startsWith("data:")))
                    .get(5, TimeUnit.SECONDS));
        }
        String ping = """
                {"jsonrpc":"2.0","id":3,"method":"ping"}""";
        assertEquals(401, postMcp(id, null, ping).statusCode());
        HttpRequest fresh = HttpRequest.newBuilder(URI.create(mcpBaseUrl))
                .header("Authorization", "Bearer new-secret").header(McpHttpServer.HEADER_MCP_SESSION_ID, id)
                .POST(HttpRequest.BodyPublishers.ofString(ping)).build();
        assertEquals(404, httpClient.send(fresh, HttpResponse.BodyHandlers.ofString()).statusCode());
    }

    @Test
    void externalBindRequiresMcpSecretEvenWithoutStoredPat() throws Exception {
        Map<String, String> values = new LinkedHashMap<>(Map.of("bind_host", "0.0.0.0",
                "bind_port", "8155", "endpoint_path", "/mcp"));
        com.sun.net.httpserver.Headers headers = new com.sun.net.httpserver.Headers();
        headers.set("Authorization", "Bearer user-pat");
        assertEquals("mcp_auth_token", PluginSettings.validate(values).get(0).get("key"));
        assertFalse(McpHttpServer.isAuthorizedForMcp(headers, PluginSettings.fromMap(values)));
        changeSettings(values);
        assertFalse(plugin.getRuntime().isRunning());
        values.put("mcp_auth_token", MCP_SECRET);
        assertTrue(PluginSettings.validate(values).isEmpty());
        assertFalse(McpHttpServer.isAuthorizedForMcp(headers, PluginSettings.fromMap(values)));
        headers.set("Authorization", "Bearer " + MCP_SECRET);
        assertTrue(McpHttpServer.isAuthorizedForMcp(headers, PluginSettings.fromMap(values)));
    }

    private final AtomicReference<String> revokedPat = new AtomicReference<>();

    private void directMode() throws Exception {
        changeSettings(Map.of("bind_port", "0", "auth_mode", "gocd_pat", "allow_token_passthrough", "false",
                "gocd_server_url", "http://127.0.0.1:" + mockGoCd.getAddress().getPort() + "/go"));
    }

    private HttpRequest.Builder directRequest(String token, String sessionId) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(mcpBaseUrl))
                .timeout(Duration.ofSeconds(5)).header("Accept", "text/event-stream, application/json")
                .header("Content-Type", "application/json");
        if (token != null) builder.header("Authorization", "Bearer " + token);
        if (sessionId != null) builder.header(McpHttpServer.HEADER_MCP_SESSION_ID, sessionId);
        return builder;
    }

    private HttpResponse<String> directPost(String token, String sessionId, String method) throws IOException, InterruptedException {
        String body = """
                {"jsonrpc":"2.0","id":1,"method":"%s","params":{"uri":"gocd://events/stages","name":"gocd_list_pipelines"}}"""
                .formatted(method);
        return httpClient.send(directRequest(token, sessionId).POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void directPatRequiresEnabledUserAndRejectsFallbackCredentials() throws Exception {
        directMode();
        assertEquals(401, directPost(null, null, "initialize").statusCode());
        assertEquals(401, directPost("invalid", null, "ping").statusCode());
        assertEquals(403, directPost("disabled", null, "ping").statusCode());
        for (String token : new String[]{"outage", "malformed", "anonymous", "redirect"}) {
            HttpResponse<String> response = directPost(token, null, "initialize");
            assertEquals(503, response.statusCode(), token);
            assertFalse(response.body().contains("private-error"));
        }
        for (String header : new String[]{"X-GoCD-Token", "X-MCP-Token"}) {
            HttpRequest ambiguous = directRequest("alice", null).header(header, "bob").GET().build();
            assertEquals(401, httpClient.send(ambiguous, HttpResponse.BodyHandlers.ofString()).statusCode());
        }
        assertEquals(200, directPost("alice", null, "tools/call").statusCode());
        assertEquals("bearer alice", lastGoCdAuthHeader.get());
    }

    @Test
    void directPatBindsSessionToLoginAndRechecksOpenStreams() throws Exception {
        directMode();
        String id = directPost("alice", null, "initialize").headers()
                .firstValue(McpHttpServer.HEADER_MCP_SESSION_ID).orElseThrow();
        assertEquals(404, directPost("bob", id, "ping").statusCode());
        assertEquals(400, httpClient.send(directRequest("bob", id).GET().build(), HttpResponse.BodyHandlers.ofString()).statusCode());
        assertEquals(404, httpClient.send(directRequest("bob", id).DELETE().build(), HttpResponse.BodyHandlers.ofString()).statusCode());
        assertEquals(200, directPost("alice", id, "resources/subscribe").statusCode());
        try (InputStream stream = httpClient.send(directRequest("alice", id).GET().build(),
                HttpResponse.BodyHandlers.ofInputStream()).body();
             BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            assertEquals(": connected", reader.readLine());
            revokedPat.set("bearer alice");
            emit("stage-status", """
                    {"pipeline":{"name":"checkout-service"}}""");
            assertFalse(CompletableFuture.supplyAsync(() -> reader.lines().anyMatch(line -> line.startsWith("data:")))
                    .get(5, TimeUnit.SECONDS));
            assertEquals(401, directPost("alice", id, "ping").statusCode());
            assertEquals(401, httpClient.send(directRequest("alice", id).DELETE().build(),
                    HttpResponse.BodyHandlers.ofString()).statusCode());
        }
    }

    @Test
    void directModeWorksWithoutSharedSecretAndRejectsInconsistentSettings() throws Exception {
        Map<String, String> settings = new LinkedHashMap<>(Map.of("auth_mode", "gocd_pat",
                "bind_host", "0.0.0.0", "bind_port", "8155", "endpoint_path", "/mcp"));
        assertTrue(PluginSettings.validate(settings).isEmpty());
        assertFalse(PluginSettings.fromMap(settings).isMissingRequiredAuthToken());
        settings.put("bind_host", "127.0.0.1");
        for (String key : new String[]{"mcp_auth_token", "gocd_api_token"}) {
            settings.put(key, "old-secret");
            assertEquals(key, PluginSettings.validate(settings).get(0).get("key"));
            changeSettings(settings);
            assertFalse(plugin.getRuntime().isRunning());
            settings.remove(key);
        }
        settings.put("auth_mode", "unknown");
        assertFalse(PluginSettings.validate(settings).isEmpty());
        changeSettings(settings);
        assertFalse(plugin.getRuntime().isRunning());
    }

    private void changeSettings(Map<String, String> settings) throws Exception {
        DefaultGoPluginApiRequest request = new DefaultGoPluginApiRequest(
                "notification", "4.0", GoCdMcpPlugin.REQUEST_PLUGIN_SETTINGS_CHANGED
        );
        request.setRequestBody(GSON.toJson(settings));
        assertEquals(200, plugin.handle(request).responseCode());
    }

    private HttpResponse<String> sendFromOrigin(String method, String origin) throws Exception {
        return httpClient.send(
                HttpRequest.newBuilder(URI.create(mcpBaseUrl))
                        .header("Origin", origin)
                        .header("Authorization", "Bearer " + MCP_SECRET)
                        .method(method, HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
    }

    private HttpResponse<String> postMcp(String sessionId, String goCdToken, String body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(mcpBaseUrl))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("Authorization", "Bearer " + MCP_SECRET)
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (sessionId != null) {
            b.header(McpHttpServer.HEADER_MCP_SESSION_ID, sessionId);
        }
        if (goCdToken != null) {
            b.header(McpHttpServer.HEADER_GOCD_TOKEN, goCdToken);
        }
        return httpClient.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonObject postMcpJson(String sessionId, String goCdToken, String body) throws Exception {
        HttpResponse<String> resp = postMcp(sessionId, goCdToken, body);
        assertEquals(200, resp.statusCode(), "Unexpected status " + resp.statusCode() + ": " + resp.body());
        return JsonParser.parseString(resp.body()).getAsJsonObject();
    }

    private static boolean hasTool(JsonArray tools, String name) {
        for (var el : tools) {
            if (name.equals(el.getAsJsonObject().get("name").getAsString())) {
                return true;
            }
        }
        return false;
    }

    private static String extractToolText(JsonObject rpcResponse) {
        return rpcResponse.getAsJsonObject("result")
                .getAsJsonArray("content").get(0).getAsJsonObject()
                .get("text").getAsString();
    }

    private void handleMockGoCd(HttpExchange exchange) throws IOException {
        lastGoCdAuthHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
        String path = exchange.getRequestURI().getPath();

        String auth = exchange.getRequestHeaders().getFirst("Authorization");
        if (path.equals("/go/api/current_user")) {
            assertEquals("application/vnd.go.cd.v1+json", exchange.getRequestHeaders().getFirst("Accept"));
            if (auth == null || auth.equals(revokedPat.get())) {
                respond(exchange, 401, "application/json", "{}");
                return;
            }
            switch (auth) {
                case "bearer alice", "bearer bob", "bearer disabled", "bearer anonymous" ->
                        respond(exchange, 200, "application/json", """
                                {"login_name":"%s","enabled":%s}""".formatted(auth.substring(7), !auth.endsWith("disabled")));
                case "bearer outage" -> respond(exchange, 500, "text/plain", "private-error");
                case "bearer malformed" -> respond(exchange, 200, "text/html", "<html>private-error</html>");
                case "bearer redirect" -> {
                    exchange.getResponseHeaders().set("Location", "/go/api/dashboard");
                    respond(exchange, 302, "text/plain", "");
                }
                default -> respond(exchange, 401, "application/json", "{}");
            }
            return;
        }
        if ("bearer revoked".equalsIgnoreCase(auth)) {
            respond(exchange, 401, "application/json", "{}");
            return;
        }
        if (path.equals("/go/api/agents")) {
            if ("bearer limited".equalsIgnoreCase(auth)) {
                respond(exchange, 403, "application/json", "{}");
                limitedAgentCheck.complete(null);
            } else {
                respond(exchange, 200, "application/json", """
                        {"_embedded":{"agents":[{"uuid":"visible-agent"}]}}""");
            }
            return;
        }
        if (path.equals("/go/api/dashboard")) {
            respond(exchange, 200, "application/json", """
                    {
                      "_embedded": {
                        "pipeline_groups": [
                          { "name": "core", "pipelines": ["checkout-service", "billing-service"] }
                        ],
                        "pipelines": [
                          {
                            "name": "checkout-service",
                            "locked": false,
                            "pause_info": { "paused": false },
                            "_embedded": {
                              "instances": [
                                {
                                  "label": "12",
                                  "triggered_by": "changes",
                                  "_embedded": {
                                    "stages": [
                                      { "name": "build", "status": "Passed" },
                                      { "name": "test", "status": "Failed" }
                                    ]
                                  }
                                }
                              ]
                            }
                          },
                          {
                            "name": "billing-service",
                            "locked": false,
                            "pause_info": { "paused": false },
                            "_embedded": {
                              "instances": [
                                {
                                  "label": "7",
                                  "_embedded": {
                                    "stages": [
                                      { "name": "build", "status": "Passed" }
                                    ]
                                  }
                                }
                              ]
                            }
                          }
                        ]
                      }
                    }
                    """);
            return;
        }
        if (path.endsWith("/schedule")) {
            respond(exchange, 202, "application/json", "{\"message\":\"Request to schedule pipeline checkout-service accepted\"}");
            return;
        }
        if (path.endsWith("/cruise-output/console.log")) {
            respond(exchange, 200, "text/plain",
                    "INFO: compiling\nINFO: running tests\nERROR: NullPointerException in PaymentTest\nERROR: 1 test failed\n");
            return;
        }
        if (path.equals("/go/api/version")) {
            respond(exchange, 200, "application/json", "{\"version\":\"26.2.0\",\"full_version\":\"26.2.0-12345\"}");
            return;
        }
        if (path.equals("/go/api/v1/health")) {
            respond(exchange, 200, "application/json", "{\"health\":\"OK\"}");
            return;
        }
        if (path.equals("/go/api/server_health_messages")) {
            respond(exchange, 200, "application/json", "[]");
            return;
        }
        respond(exchange, 200, "application/json", "{\"ok\":true}");
    }

    private static void respond(HttpExchange exchange, int code, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(code, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static final class TestAccessor extends GoApplicationAccessor {
        private final Map<String, String> settings;
        private final int mockPort;

        TestAccessor(Map<String, String> settings, int mockPort) {
            this.settings = settings;
            this.mockPort = mockPort;
        }

        @Override
        public GoApiResponse submit(GoApiRequest request) {
            DefaultGoApiResponse resp = new DefaultGoApiResponse(200);
            switch (request.api()) {
                case GoCdAccessorBridge.PROCESSOR_GET_PLUGIN_SETTINGS -> resp.setResponseBody(GSON.toJson(settings));
                case GoCdAccessorBridge.PROCESSOR_GET_SERVER_INFO -> resp.setResponseBody(
                        GSON.toJson(new ServerInfo("srv-e2e", "http://127.0.0.1:" + mockPort + "/go", null))
                );
                case GoCdAccessorBridge.PROCESSOR_ADD_SERVER_HEALTH_MESSAGES -> resp.setResponseBody("");
                default -> resp.setResponseBody("{}");
            }
            return resp;
        }
    }
}
