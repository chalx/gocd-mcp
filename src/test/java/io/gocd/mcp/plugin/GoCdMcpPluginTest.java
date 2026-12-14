package io.gocd.mcp.plugin;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.thoughtworks.go.plugin.api.GoApplicationAccessor;
import com.thoughtworks.go.plugin.api.exceptions.UnhandledRequestTypeException;
import com.thoughtworks.go.plugin.api.request.DefaultGoPluginApiRequest;
import com.thoughtworks.go.plugin.api.request.GoApiRequest;
import com.thoughtworks.go.plugin.api.response.DefaultGoApiResponse;
import com.thoughtworks.go.plugin.api.response.GoApiResponse;
import com.thoughtworks.go.plugin.api.response.GoPluginApiResponse;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class GoCdMcpPluginTest {
    private static final Gson GSON = new Gson();

    @Test
    void pluginIdentifierAndInterestsMatchNotificationV4Spec() throws Exception {
        StubRuntime runtime = new StubRuntime();
        GoCdMcpPlugin plugin = new GoCdMcpPlugin((store, id, ver) -> runtime);

        assertEquals("notification", plugin.pluginIdentifier().getExtension());
        assertEquals(List.of("4.0"), plugin.pluginIdentifier().getSupportedExtensionVersions());

        GoPluginApiResponse resp = plugin.handle(req(GoCdMcpPlugin.REQUEST_NOTIFICATIONS_INTERESTED_IN, null));
        assertEquals(200, resp.responseCode());
        JsonObject body = JsonParser.parseString(resp.responseBody()).getAsJsonObject();
        JsonArray notifications = body.getAsJsonArray("notifications");
        assertEquals(2, notifications.size());
        assertEquals("stage-status", notifications.get(0).getAsString());
        assertEquals("agent-status", notifications.get(1).getAsString());
    }

    @Test
    void handlesSettingsLifecycleValidationAndHealthMessages() throws Exception {
        StubRuntime runtime = new StubRuntime();
        GoCdMcpPlugin plugin = new GoCdMcpPlugin((store, id, ver) -> runtime);
        RecordingAccessor accessor = new RecordingAccessor(
                Map.of(
                        PluginSettings.KEY_ENABLED, "true",
                        PluginSettings.KEY_BIND_HOST, "127.0.0.1",
                        PluginSettings.KEY_BIND_PORT, "8155"
                ),
                new ServerInfo("gocd-123", "http://gocd.local:8153/go", null)
        );

        plugin.onLoad(null);
        plugin.initializeGoApplicationAccessor(accessor);

        assertTrue(runtime.running);
        assertEquals("gocd-123", plugin.getServerInfo().getServerId());
        assertEquals("[]", accessor.lastHealthMessagesJson);

        // Validate configuration with nested GoCD payload format
        String badValidationReq = """
                {
                  "plugin-settings": {
                    "bind_host": { "value": "" },
                    "bind_port": { "value": "99999" },
                    "endpoint_path": { "value": "bad" }
                  }
                }
                """;
        GoPluginApiResponse valResp = plugin.handle(req(GoCdMcpPlugin.REQUEST_VALIDATE_PLUGIN_SETTINGS, badValidationReq));
        assertEquals(200, valResp.responseCode());
        JsonArray valErrors = JsonParser.parseString(valResp.responseBody()).getAsJsonArray();
        assertEquals(3, valErrors.size());

        // Settings changed to non-loopback without auth token -> emits GoCD health warning
        String nonLoopbackSettings = GSON.toJson(Map.of(
                PluginSettings.KEY_ENABLED, "true",
                PluginSettings.KEY_BIND_HOST, "0.0.0.0",
                PluginSettings.KEY_BIND_PORT, "8155",
                PluginSettings.KEY_ENDPOINT_PATH, "/mcp"
        ));
        GoPluginApiResponse changedResp = plugin.handle(req(GoCdMcpPlugin.REQUEST_PLUGIN_SETTINGS_CHANGED, nonLoopbackSettings));
        assertEquals(200, changedResp.responseCode());
        assertNotNull(accessor.lastHealthMessagesJson);
        assertTrue(accessor.lastHealthMessagesJson.contains("\"type\":\"warning\""));
        assertTrue(accessor.lastHealthMessagesJson.contains("without an MCP Auth Token"));

        // Bind error reports GoCD health error
        runtime.failOnApply = new IOException("Address already in use");
        plugin.handle(req(GoCdMcpPlugin.REQUEST_PLUGIN_SETTINGS_CHANGED, nonLoopbackSettings));
        assertTrue(accessor.lastHealthMessagesJson.contains("\"type\":\"error\""));
        assertTrue(accessor.lastHealthMessagesJson.contains("Address already in use"));

        // Unload cleanly stops runtime and clears health messages
        plugin.onUnload(null);
        assertFalse(runtime.running);
        assertEquals("[]", accessor.lastHealthMessagesJson);
    }

    @Test
    void recordsStageAndAgentNotificationsAndForwardsToRuntime() throws Exception {
        StubRuntime runtime = new StubRuntime();
        GoCdMcpPlugin plugin = new GoCdMcpPlugin((store, id, ver) -> runtime);

        String stagePayload = """
                {
                  "pipeline": {
                    "name": "payments-api",
                    "counter": "42",
                    "stage": {
                      "name": "test",
                      "state": "Failed",
                      "result": "Failed"
                    }
                  }
                }
                """;
        GoPluginApiResponse stageResp = plugin.handle(req(GoCdMcpPlugin.REQUEST_STAGE_STATUS, stagePayload));
        assertEquals(200, stageResp.responseCode());
        assertTrue(stageResp.responseBody().contains("\"success\""));

        String agentPayload = """
                {
                  "uuid": "agent-1",
                  "host_name": "build-node-01",
                  "agent_state": "LostContact",
                  "build_state": "Idle"
                }
                """;
        GoPluginApiResponse agentResp = plugin.handle(req(GoCdMcpPlugin.REQUEST_AGENT_STATUS, agentPayload));
        assertEquals(200, agentResp.responseCode());
        assertEquals(1, plugin.getEventStore().stageEventCount());
        assertEquals(1, plugin.getEventStore().agentEventCount());
        assertEquals(2, runtime.receivedEvents.size());
        assertEquals("payments-api", runtime.receivedEvents.get(0).pipelineName);
        assertEquals("build-node-01", runtime.receivedEvents.get(1).agentHostname);
    }

    @Test
    void rejectsUnknownRequestNames() {
        GoCdMcpPlugin plugin = new GoCdMcpPlugin((store, id, ver) -> new StubRuntime());
        assertThrows(UnhandledRequestTypeException.class, () -> plugin.handle(req("unknown.request", "{}")));
    }

    private static DefaultGoPluginApiRequest req(String name, String body) {
        DefaultGoPluginApiRequest r = new DefaultGoPluginApiRequest("notification", "4.0", name);
        r.setRequestBody(body);
        return r;
    }

    private static final class StubRuntime implements McpRuntime {
        boolean running;
        IOException failOnApply;
        final List<EventStore.RecordedEvent> receivedEvents = new ArrayList<>();

        @Override
        public void applyConfiguration(PluginSettings settings, ServerInfo serverInfo) throws Exception {
            if (failOnApply != null) {
                throw failOnApply;
            }
            this.running = settings.isEnabled();
        }

        @Override
        public void onGoCdEvent(EventStore.RecordedEvent event) {
            receivedEvents.add(event);
        }

        @Override
        public boolean isRunning() {
            return running;
        }

        @Override
        public int getBoundPort() {
            return running ? 8155 : -1;
        }

        @Override
        public void stop() {
            running = false;
        }
    }

    private static final class RecordingAccessor extends GoApplicationAccessor {
        private final Map<String, String> settings;
        private final ServerInfo serverInfo;
        String lastHealthMessagesJson;

        RecordingAccessor(Map<String, String> settings, ServerInfo serverInfo) {
            this.settings = settings;
            this.serverInfo = serverInfo;
        }

        @Override
        public GoApiResponse submit(GoApiRequest request) {
            DefaultGoApiResponse resp = new DefaultGoApiResponse(200);
            switch (request.api()) {
                case GoCdAccessorBridge.PROCESSOR_GET_PLUGIN_SETTINGS -> resp.setResponseBody(GSON.toJson(settings));
                case GoCdAccessorBridge.PROCESSOR_GET_SERVER_INFO -> resp.setResponseBody(GSON.toJson(serverInfo));
                case GoCdAccessorBridge.PROCESSOR_ADD_SERVER_HEALTH_MESSAGES -> {
                    this.lastHealthMessagesJson = request.requestBody();
                    resp.setResponseBody("");
                }
                default -> {
                    DefaultGoApiResponse notFound = new DefaultGoApiResponse(404);
                    notFound.setResponseBody("unsupported");
                    return notFound;
                }
            }
            return resp;
        }
    }
}
