package io.gocd.mcp.plugin;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.reflect.TypeToken;
import com.thoughtworks.go.plugin.api.GoApplicationAccessor;
import com.thoughtworks.go.plugin.api.GoPlugin;
import com.thoughtworks.go.plugin.api.GoPluginIdentifier;
import com.thoughtworks.go.plugin.api.annotation.Extension;
import com.thoughtworks.go.plugin.api.annotation.Load;
import com.thoughtworks.go.plugin.api.annotation.UnLoad;
import com.thoughtworks.go.plugin.api.exceptions.UnhandledRequestTypeException;
import com.thoughtworks.go.plugin.api.info.PluginContext;
import com.thoughtworks.go.plugin.api.request.GoPluginApiRequest;
import com.thoughtworks.go.plugin.api.response.DefaultGoPluginApiResponse;
import com.thoughtworks.go.plugin.api.response.GoPluginApiResponse;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;

/**
 * GoCD external plugin implementing the {@code notification} v4.0 extension point
 * to host an embedded Model Context Protocol (MCP) Streamable HTTP server inside
 * the GoCD Server JVM.
 */
@Extension
public class GoCdMcpPlugin implements GoPlugin {
    public static final String PLUGIN_ID = "io.gocd.mcp.plugin";
    public static final String EXTENSION_NAME = "notification";
    public static final List<String> SUPPORTED_VERSIONS = List.of("4.0");

    public static final String REQUEST_NOTIFICATIONS_INTERESTED_IN = "notifications-interested-in";
    public static final String REQUEST_STAGE_STATUS = "stage-status";
    public static final String REQUEST_AGENT_STATUS = "agent-status";
    public static final String REQUEST_GET_PLUGIN_SETTINGS_CONFIGURATION = "go.plugin-settings.get-configuration";
    public static final String REQUEST_GET_PLUGIN_SETTINGS_VIEW = "go.plugin-settings.get-view";
    public static final String REQUEST_VALIDATE_PLUGIN_SETTINGS = "go.plugin-settings.validate-configuration";
    public static final String REQUEST_PLUGIN_SETTINGS_CHANGED = "go.plugin-settings.plugin-settings-changed";

    private static final PluginLogger LOG = PluginLogger.getLogger(GoCdMcpPlugin.class);
    private static final Gson GSON = new Gson();
    private static final Type STRING_MAP_TYPE = new TypeToken<Map<String, String>>() {}.getType();

    private final EventStore eventStore;
    private final String pluginVersion;
    private final McpRuntime runtime;

    private final Object lifecycleLock = new Object();
    private volatile GoCdAccessorBridge accessorBridge;
    private volatile PluginSettings currentSettings = PluginSettings.defaults();
    private volatile ServerInfo serverInfo = ServerInfo.empty();
    private volatile boolean started = false;

    /**
     * Default constructor invoked by GoCD's OSGi plugin loader.
     */
    public GoCdMcpPlugin() {
        this(new io.gocd.mcp.server.DefaultMcpRuntimeFactory());
    }

    /**
     * Injectable constructor for tests and custom runtimes.
     */
    public GoCdMcpPlugin(McpRuntime.Factory runtimeFactory) {
        this.pluginVersion = loadPluginVersion();
        this.eventStore = new EventStore(PluginSettings.DEFAULT_MAX_EVENT_HISTORY);
        this.runtime = Objects.requireNonNull(runtimeFactory, "runtimeFactory")
                .create(eventStore, PLUGIN_ID, pluginVersion);
    }

    @Load
    public void onLoad(PluginContext context) {
        LOG.info("GoCD MCP Server plugin v" + pluginVersion + " loaded.");
        synchronized (lifecycleLock) {
            if (accessorBridge != null && !started) {
                bootstrapFromGoCd();
            }
        }
    }

    @UnLoad
    public void onUnload(PluginContext context) {
        LOG.info("Unloading GoCD MCP Server plugin v" + pluginVersion + "...");
        synchronized (lifecycleLock) {
            runtime.stop();
            started = false;
            if (accessorBridge != null) {
                accessorBridge.clearHealthMessages();
            }
        }
        LOG.info("GoCD MCP Server plugin unloaded.");
    }

    @Override
    public void initializeGoApplicationAccessor(GoApplicationAccessor goApplicationAccessor) {
        synchronized (lifecycleLock) {
            this.accessorBridge = new GoCdAccessorBridge(goApplicationAccessor, pluginIdentifier(), PLUGIN_ID);
            bootstrapFromGoCd();
        }
    }

    @Override
    public GoPluginIdentifier pluginIdentifier() {
        return new GoPluginIdentifier(EXTENSION_NAME, SUPPORTED_VERSIONS);
    }

    @Override
    public GoPluginApiResponse handle(GoPluginApiRequest request) throws UnhandledRequestTypeException {
        if (request == null || request.requestName() == null) {
            throw new UnhandledRequestTypeException("null");
        }
        return switch (request.requestName()) {
            case REQUEST_NOTIFICATIONS_INTERESTED_IN -> handleNotificationsInterestedIn();
            case REQUEST_STAGE_STATUS -> handleStageStatus(request.requestBody());
            case REQUEST_AGENT_STATUS -> handleAgentStatus(request.requestBody());
            case REQUEST_GET_PLUGIN_SETTINGS_CONFIGURATION -> handleGetConfiguration();
            case REQUEST_GET_PLUGIN_SETTINGS_VIEW -> handleGetView();
            case REQUEST_VALIDATE_PLUGIN_SETTINGS -> handleValidateConfiguration(request.requestBody());
            case REQUEST_PLUGIN_SETTINGS_CHANGED -> handleSettingsChanged(request.requestBody());
            default -> throw new UnhandledRequestTypeException(request.requestName());
        };
    }

    public EventStore getEventStore() {
        return eventStore;
    }

    public McpRuntime getRuntime() {
        return runtime;
    }

    public PluginSettings getCurrentSettings() {
        return currentSettings;
    }

    public ServerInfo getServerInfo() {
        return serverInfo;
    }

    private void bootstrapFromGoCd() {
        PluginSettings settings = accessorBridge.fetchPluginSettings();
        ServerInfo info = accessorBridge.fetchServerInfo();
        this.serverInfo = info;
        applySettingsInternal(settings);
        this.started = true;
    }

    private void applySettingsInternal(PluginSettings settings) {
        this.currentSettings = settings;
        this.eventStore.setMaxCapacity(settings.getMaxEventHistory());
        List<GoCdAccessorBridge.HealthMessage> healthMessages = new ArrayList<>();

        try {
            runtime.applyConfiguration(settings, serverInfo);
            if (settings.isEnabled() && settings.isMissingRequiredAuthToken()) {
                healthMessages.add(GoCdAccessorBridge.HealthMessage.error(
                        "GoCD MCP Server is rejecting all MCP requests: a default GoCD Personal Access Token is configured"
                                + " without an MCP Auth Token. Set the MCP Auth Token in the plugin settings."
                ));
            } else if (settings.isEnabled() && !settings.isLoopbackBind() && settings.getMcpAuthToken() == null) {
                healthMessages.add(GoCdAccessorBridge.HealthMessage.warning(
                        "GoCD MCP Server is listening on non-loopback host "
                                + settings.getBindHost() + ":" + settings.getBindPort()
                                + " without an MCP Auth Token configured."
                ));
            }
        } catch (Exception e) {
            LOG.error("Failed to start/reconfigure embedded MCP server: " + e.getMessage(), e);
            healthMessages.add(GoCdAccessorBridge.HealthMessage.error(
                    "GoCD MCP Server failed to bind " + settings.getBindHost() + ":" + settings.getBindPort()
                            + " — " + e.getMessage()
            ));
        }

        if (accessorBridge != null) {
            accessorBridge.publishHealthMessages(healthMessages);
        }
    }

    private GoPluginApiResponse handleNotificationsInterestedIn() {
        Map<String, Object> body = Collections.singletonMap(
                "notifications",
                List.of(REQUEST_STAGE_STATUS, REQUEST_AGENT_STATUS)
        );
        return DefaultGoPluginApiResponse.success(GSON.toJson(body));
    }

    private GoPluginApiResponse handleStageStatus(String requestBody) {
        try {
            EventStore.RecordedEvent event = eventStore.recordStageEvent(requestBody);
            runtime.onGoCdEvent(event);
            return DefaultGoPluginApiResponse.success(GSON.toJson(Collections.singletonMap("status", "success")));
        } catch (Exception e) {
            LOG.error("Error processing stage-status notification", e);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("status", "failure");
            body.put("messages", List.of("Failed to process stage-status notification: " + e.getMessage()));
            return DefaultGoPluginApiResponse.success(GSON.toJson(body));
        }
    }

    private GoPluginApiResponse handleAgentStatus(String requestBody) {
        try {
            EventStore.RecordedEvent event = eventStore.recordAgentEvent(requestBody);
            runtime.onGoCdEvent(event);
            return DefaultGoPluginApiResponse.success(GSON.toJson(Collections.singletonMap("status", "success")));
        } catch (Exception e) {
            LOG.error("Error processing agent-status notification", e);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("status", "failure");
            body.put("messages", List.of("Failed to process agent-status notification: " + e.getMessage()));
            return DefaultGoPluginApiResponse.success(GSON.toJson(body));
        }
    }

    private GoPluginApiResponse handleGetConfiguration() {
        return DefaultGoPluginApiResponse.success(GSON.toJson(PluginSettings.configurationMetadata()));
    }

    private GoPluginApiResponse handleGetView() {
        String template = loadResourceAsString("/plugin-settings.template.html");
        return DefaultGoPluginApiResponse.success(GSON.toJson(Collections.singletonMap("template", template)));
    }

    private GoPluginApiResponse handleValidateConfiguration(String requestBody) {
        Map<String, String> values = parseValidationPayload(requestBody);
        List<Map<String, String>> errors = PluginSettings.validate(values);
        return DefaultGoPluginApiResponse.success(GSON.toJson(errors));
    }

    private GoPluginApiResponse handleSettingsChanged(String requestBody) {
        synchronized (lifecycleLock) {
            Map<String, String> settingsMap = parseFlatSettingsMap(requestBody);
            if (accessorBridge != null && serverInfo.preferredBaseUrl() == null) {
                serverInfo = accessorBridge.fetchServerInfo();
            }
            PluginSettings newSettings = PluginSettings.fromMap(settingsMap);
            LOG.info("Applying updated GoCD MCP plugin settings (enabled=" + newSettings.isEnabled()
                    + ", host=" + newSettings.getBindHost()
                    + ", port=" + newSettings.getBindPort()
                    + ", readOnly=" + newSettings.isReadOnly() + ")");
            applySettingsInternal(newSettings);
            return DefaultGoPluginApiResponse.success("");
        }
    }

    private static Map<String, String> parseValidationPayload(String requestBody) {
        Map<String, String> values = new LinkedHashMap<>();
        if (requestBody == null || requestBody.isBlank()) {
            return values;
        }
        JsonElement rootEl = JsonParser.parseString(requestBody);
        if (!rootEl.isJsonObject()) {
            return values;
        }
        JsonObject root = rootEl.getAsJsonObject();
        JsonObject settingsObj = root.has("plugin-settings") && root.get("plugin-settings").isJsonObject()
                ? root.getAsJsonObject("plugin-settings")
                : root;
        for (Map.Entry<String, JsonElement> entry : settingsObj.entrySet()) {
            JsonElement val = entry.getValue();
            if (val == null || val.isJsonNull()) {
                values.put(entry.getKey(), null);
            } else if (val.isJsonObject()) {
                JsonObject fieldObj = val.getAsJsonObject();
                JsonElement inner = fieldObj.get("value");
                values.put(entry.getKey(), inner == null || inner.isJsonNull() ? null : inner.getAsString());
            } else if (val.isJsonPrimitive()) {
                values.put(entry.getKey(), val.getAsString());
            }
        }
        return values;
    }

    private static Map<String, String> parseFlatSettingsMap(String requestBody) {
        if (requestBody == null || requestBody.isBlank()) {
            return Collections.emptyMap();
        }
        Map<String, String> parsed = GSON.fromJson(requestBody, STRING_MAP_TYPE);
        return parsed == null ? Collections.emptyMap() : parsed;
    }

    private static String loadResourceAsString(String resourcePath) {
        try (InputStream in = GoCdMcpPlugin.class.getResourceAsStream(resourcePath)) {
            if (in == null) {
                throw new IllegalStateException("Missing classpath resource: " + resourcePath);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read resource: " + resourcePath, e);
        }
    }

    private static String loadPluginVersion() {
        try (InputStream in = GoCdMcpPlugin.class.getResourceAsStream("/plugin.properties")) {
            if (in != null) {
                Properties props = new Properties();
                props.load(in);
                String v = props.getProperty("plugin.version");
                if (v != null && !v.isBlank()) {
                    return v.trim();
                }
            }
        } catch (IOException ignored) {
            // Fall back
        }
        return "1.0.0";
    }
}
