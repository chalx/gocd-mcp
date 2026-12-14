package io.gocd.mcp.plugin;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import com.thoughtworks.go.plugin.api.GoApplicationAccessor;
import com.thoughtworks.go.plugin.api.GoPluginIdentifier;
import com.thoughtworks.go.plugin.api.request.DefaultGoApiRequest;
import com.thoughtworks.go.plugin.api.response.GoApiResponse;

import java.lang.reflect.Type;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Helper for plugin-to-GoCD-server processor messages via {@link GoApplicationAccessor}.
 */
public final class GoCdAccessorBridge {
    private static final PluginLogger LOG = PluginLogger.getLogger(GoCdAccessorBridge.class);
    private static final Gson GSON = new Gson();
    private static final Type STRING_MAP_TYPE = new TypeToken<Map<String, String>>() {}.getType();

    public static final String PROCESSOR_GET_PLUGIN_SETTINGS = "go.processor.plugin-settings.get";
    public static final String PROCESSOR_GET_SERVER_INFO = "go.processor.server-info.get";
    public static final String PROCESSOR_ADD_SERVER_HEALTH_MESSAGES = "go.processor.server-health.add-messages";

    private final GoApplicationAccessor accessor;
    private final GoPluginIdentifier pluginIdentifier;
    private final String pluginId;

    public GoCdAccessorBridge(GoApplicationAccessor accessor, GoPluginIdentifier pluginIdentifier, String pluginId) {
        this.accessor = accessor;
        this.pluginIdentifier = pluginIdentifier;
        this.pluginId = pluginId;
    }

    public PluginSettings fetchPluginSettings() {
        if (accessor == null) {
            return PluginSettings.defaults();
        }
        try {
            DefaultGoApiRequest request = new DefaultGoApiRequest(PROCESSOR_GET_PLUGIN_SETTINGS, "1.0", pluginIdentifier);
            request.setRequestBody(GSON.toJson(Collections.singletonMap("plugin-id", pluginId)));
            GoApiResponse response = accessor.submit(request);
            if (response != null && response.responseCode() == 200 && response.responseBody() != null && !response.responseBody().isBlank()) {
                Map<String, String> settingsMap = GSON.fromJson(response.responseBody(), STRING_MAP_TYPE);
                return PluginSettings.fromMap(settingsMap);
            }
            if (response != null && response.responseCode() != 200) {
                LOG.warn("Failed to fetch GoCD plugin settings (HTTP " + response.responseCode() + "): " + response.responseBody());
            }
        } catch (Exception e) {
            LOG.warn("Unable to fetch GoCD plugin settings; using defaults: " + e.getMessage());
        }
        return PluginSettings.defaults();
    }

    public ServerInfo fetchServerInfo() {
        if (accessor == null) {
            return ServerInfo.empty();
        }
        for (String version : List.of("2.0", "1.0")) {
            try {
                DefaultGoApiRequest request = new DefaultGoApiRequest(PROCESSOR_GET_SERVER_INFO, version, pluginIdentifier);
                GoApiResponse response = accessor.submit(request);
                if (response != null && response.responseCode() == 200 && response.responseBody() != null && !response.responseBody().isBlank()) {
                    ServerInfo info = GSON.fromJson(response.responseBody(), ServerInfo.class);
                    if (info != null) {
                        return info;
                    }
                }
            } catch (Exception e) {
                LOG.debug("Server info processor v" + version + " failed: " + e.getMessage());
            }
        }
        return ServerInfo.empty();
    }

    public void publishHealthMessages(List<HealthMessage> messages) {
        if (accessor == null) {
            return;
        }
        try {
            DefaultGoApiRequest request = new DefaultGoApiRequest(PROCESSOR_ADD_SERVER_HEALTH_MESSAGES, "1.0", pluginIdentifier);
            List<Map<String, String>> payload = messages.stream().map(m -> {
                Map<String, String> map = new LinkedHashMap<>();
                map.put("type", m.type);
                map.put("message", m.message);
                return map;
            }).toList();
            request.setRequestBody(GSON.toJson(payload));
            GoApiResponse response = accessor.submit(request);
            if (response != null && response.responseCode() != 200) {
                LOG.warn("Failed to publish GoCD server health messages (HTTP " + response.responseCode() + "): " + response.responseBody());
            }
        } catch (Exception e) {
            LOG.warn("Unable to publish GoCD server health messages: " + e.getMessage());
        }
    }

    public void clearHealthMessages() {
        publishHealthMessages(Collections.emptyList());
    }

    public static final class HealthMessage {
        public final String type;
        public final String message;

        private HealthMessage(String type, String message) {
            this.type = type;
            this.message = message;
        }

        public static HealthMessage warning(String message) {
            return new HealthMessage("warning", message);
        }

        public static HealthMessage error(String message) {
            return new HealthMessage("error", message);
        }
    }
}
