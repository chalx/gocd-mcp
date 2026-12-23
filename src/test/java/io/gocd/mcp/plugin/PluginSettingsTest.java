package io.gocd.mcp.plugin;

import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class PluginSettingsTest {

    @Test
    void defaultsAreSaneAndSafe() {
        PluginSettings settings = PluginSettings.defaults();
        assertTrue(settings.isEnabled());
        assertEquals("127.0.0.1", settings.getBindHost());
        assertEquals(8155, settings.getBindPort());
        assertEquals("/mcp", settings.getEndpointPath());
        assertNull(settings.getMcpAuthToken());
        assertNull(settings.getGocdServerUrl());
        assertNull(settings.getGocdApiToken());
        assertTrue(settings.isAllowTokenPassthrough());
        assertTrue(settings.isReadOnly());
        assertFalse(settings.isOriginAllowed("http://127.0.0.1:8155"));
        assertEquals(200, settings.getMaxEventHistory());
        assertEquals(30, settings.getRequestTimeoutSeconds());
        assertTrue(settings.isLoopbackBind());
    }

    @Test
    void configurationMetadataMatchesAngularTemplateModels() throws Exception {
        String template;
        try (InputStream in = getClass().getResourceAsStream("/plugin-settings.template.html")) {
            assertNotNull(in, "plugin-settings.template.html must exist on classpath");
            template = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }

        Map<String, Map<String, Object>> metadata = PluginSettings.configurationMetadata();
        assertFalse(metadata.isEmpty());
        for (String key : metadata.keySet()) {
            assertTrue(template.contains("ng-model=\"" + key + "\""),
                    "Template must bind ng-model for setting key: " + key);
            assertTrue(template.contains("GOINPUTNAME[" + key + "]"),
                    "Template must render server validation errors for setting key: " + key);
        }

        assertEquals(Boolean.TRUE, metadata.get(PluginSettings.KEY_MCP_AUTH_TOKEN).get("secure"));
        assertEquals(Boolean.TRUE, metadata.get(PluginSettings.KEY_GOCD_API_TOKEN).get("secure"));
    }

    @Test
    void validationAcceptsValidSettingsAndRejectsInvalidValues() {
        Map<String, String> valid = new LinkedHashMap<>();
        valid.put(PluginSettings.KEY_ENABLED, "true");
        valid.put(PluginSettings.KEY_BIND_HOST, "127.0.0.1");
        valid.put(PluginSettings.KEY_BIND_PORT, "8155");
        valid.put(PluginSettings.KEY_ENDPOINT_PATH, "/mcp");
        valid.put(PluginSettings.KEY_GOCD_SERVER_URL, "https://gocd.example.com:8154/go");
        valid.put(PluginSettings.KEY_ALLOW_TOKEN_PASSTHROUGH, "true");
        valid.put(PluginSettings.KEY_READ_ONLY, "false");
        valid.put(PluginSettings.KEY_MAX_EVENT_HISTORY, "500");
        valid.put(PluginSettings.KEY_REQUEST_TIMEOUT_SECONDS, "45");

        assertTrue(PluginSettings.validate(valid).isEmpty());

        Map<String, String> invalid = new LinkedHashMap<>();
        invalid.put(PluginSettings.KEY_ENABLED, "maybe");
        invalid.put(PluginSettings.KEY_BIND_HOST, "http://127.0.0.1");
        invalid.put(PluginSettings.KEY_BIND_PORT, "70000");
        invalid.put(PluginSettings.KEY_ENDPOINT_PATH, "mcp");
        invalid.put(PluginSettings.KEY_GOCD_SERVER_URL, "ftp://gocd.example.com");
        invalid.put(PluginSettings.KEY_MAX_EVENT_HISTORY, "5");
        invalid.put(PluginSettings.KEY_REQUEST_TIMEOUT_SECONDS, "999");

        List<Map<String, String>> errors = PluginSettings.validate(invalid);
        assertEquals(7, errors.size());
    }

    @Test
    void storedPatRequiresMcpAuthToken() {
        Map<String, String> values = new LinkedHashMap<>(Map.of(
                PluginSettings.KEY_BIND_HOST, "127.0.0.1",
                PluginSettings.KEY_BIND_PORT, "8155",
                PluginSettings.KEY_ENDPOINT_PATH, "/mcp",
                PluginSettings.KEY_GOCD_API_TOKEN, "pat-123"
        ));
        List<Map<String, String>> errors = PluginSettings.validate(values);
        assertEquals(1, errors.size());
        assertEquals(PluginSettings.KEY_MCP_AUTH_TOKEN, errors.get(0).get("key"));
        assertTrue(PluginSettings.fromMap(values).isMissingRequiredAuthToken());

        values.put(PluginSettings.KEY_MCP_AUTH_TOKEN, "secret");
        assertTrue(PluginSettings.validate(values).isEmpty());
        assertFalse(PluginSettings.fromMap(values).isMissingRequiredAuthToken());
    }

    @Test
    void allowedOriginsAreExactAndValidated() {
        Map<String, String> values = new LinkedHashMap<>(Map.of(
                PluginSettings.KEY_BIND_HOST, "127.0.0.1",
                PluginSettings.KEY_BIND_PORT, "8155",
                PluginSettings.KEY_ENDPOINT_PATH, "/mcp",
                PluginSettings.KEY_ALLOWED_ORIGINS, "https://App.example.com/, http://localhost:3000"
        ));
        assertTrue(PluginSettings.validate(values).isEmpty());
        PluginSettings settings = PluginSettings.fromMap(values);
        assertTrue(settings.isOriginAllowed("https://app.example.com"));
        assertTrue(settings.isOriginAllowed("http://localhost:3000"));
        assertFalse(settings.isOriginAllowed("http://localhost:3001"));
        assertFalse(settings.isOriginAllowed("null"));

        for (String bad : List.of("*", "null", "app.example.com", "https://app.example.com/path", "mailto:a@b.c")) {
            values.put(PluginSettings.KEY_ALLOWED_ORIGINS, bad);
            assertEquals(1, PluginSettings.validate(values).size(), bad);
        }
    }

    @Test
    void resolvesEffectiveGoCdUrlWithExpectedPriority() {
        ServerInfo info = new ServerInfo("srv-1", "http://ci.internal:8153/go", "https://ci.internal:8154/go");
        PluginSettings withOverride = PluginSettings.fromMap(Map.of(
                PluginSettings.KEY_GOCD_SERVER_URL, "http://127.0.0.1:8153/go/"
        ));
        assertEquals("http://127.0.0.1:8153/go", withOverride.resolveEffectiveGoCdUrl(info));

        PluginSettings withoutOverride = PluginSettings.defaults();
        assertEquals("http://ci.internal:8153/go", withoutOverride.resolveEffectiveGoCdUrl(info));

        ServerInfo secureOnly = new ServerInfo("srv-1", "", "https://ci.internal:8154/go/");
        assertEquals("https://ci.internal:8154/go", withoutOverride.resolveEffectiveGoCdUrl(secureOnly));

        assertEquals(PluginSettings.DEFAULT_GOCD_SERVER_URL, withoutOverride.resolveEffectiveGoCdUrl(ServerInfo.empty()));
    }

    @Test
    void distinguishesHotReloadableSettingsFromRestartRequiredSettings() {
        PluginSettings base = PluginSettings.defaults();
        PluginSettings hotChange = PluginSettings.fromMap(Map.of(
                PluginSettings.KEY_READ_ONLY, "true",
                PluginSettings.KEY_GOCD_API_TOKEN, "pat-123"
        ));
        assertFalse(hotChange.requiresServerRestartComparedTo(base));

        PluginSettings portChange = PluginSettings.fromMap(Map.of(
                PluginSettings.KEY_BIND_PORT, "9000"
        ));
        assertTrue(portChange.requiresServerRestartComparedTo(base));
    }
}
