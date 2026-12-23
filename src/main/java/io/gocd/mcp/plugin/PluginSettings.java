package io.gocd.mcp.plugin;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable configuration settings for the GoCD MCP Server plugin, backed by GoCD's
 * {@code Admin -> Plugins -> Settings} UI.
 */
public final class PluginSettings {
    public static final String KEY_ENABLED = "enabled";
    public static final String KEY_BIND_HOST = "bind_host";
    public static final String KEY_BIND_PORT = "bind_port";
    public static final String KEY_ENDPOINT_PATH = "endpoint_path";
    public static final String KEY_MCP_AUTH_TOKEN = "mcp_auth_token";
    public static final String KEY_GOCD_SERVER_URL = "gocd_server_url";
    public static final String KEY_GOCD_API_TOKEN = "gocd_api_token";
    public static final String KEY_ALLOW_TOKEN_PASSTHROUGH = "allow_token_passthrough";
    public static final String KEY_READ_ONLY = "read_only";
    public static final String KEY_MAX_EVENT_HISTORY = "max_event_history";
    public static final String KEY_REQUEST_TIMEOUT_SECONDS = "request_timeout_seconds";
    public static final String KEY_AUTH_MODE = "auth_mode";
    public static final String AUTH_DEFAULT = "default";
    public static final String AUTH_GOCD_PAT = "gocd_pat";
    public static final String KEY_ALLOWED_ORIGINS = "allowed_origins";

    public static final boolean DEFAULT_ENABLED = true;
    public static final String DEFAULT_BIND_HOST = "127.0.0.1";
    public static final int DEFAULT_BIND_PORT = 8155;
    public static final String DEFAULT_ENDPOINT_PATH = "/mcp";
    public static final String DEFAULT_GOCD_SERVER_URL = "http://127.0.0.1:8153/go";
    public static final boolean DEFAULT_ALLOW_TOKEN_PASSTHROUGH = true;
    public static final boolean DEFAULT_READ_ONLY = true;
    public static final int DEFAULT_MAX_EVENT_HISTORY = 200;
    public static final int DEFAULT_REQUEST_TIMEOUT_SECONDS = 30;

    private final boolean enabled;
    private final String bindHost;
    private final int bindPort;
    private final String endpointPath;
    private final String mcpAuthToken;
    private final String gocdServerUrl;
    private final String gocdApiToken;
    private final boolean allowTokenPassthrough;
    private final boolean readOnly;
    private final int maxEventHistory;
    private final int requestTimeoutSeconds;
    private final Set<String> allowedOrigins;
    private final String authMode;

    public PluginSettings(
            boolean enabled,
            String bindHost,
            int bindPort,
            String endpointPath,
            String mcpAuthToken,
            String gocdServerUrl,
            String gocdApiToken,
            boolean allowTokenPassthrough,
            boolean readOnly,
            int maxEventHistory,
            int requestTimeoutSeconds,
            Set<String> allowedOrigins,
            String authMode
    ) {
        this.enabled = enabled;
        this.bindHost = bindHost;
        this.bindPort = bindPort;
        this.endpointPath = normalizeEndpointPath(endpointPath);
        this.mcpAuthToken = emptyToNull(mcpAuthToken);
        this.gocdServerUrl = normalizeUrl(gocdServerUrl);
        this.gocdApiToken = emptyToNull(gocdApiToken);
        this.allowTokenPassthrough = allowTokenPassthrough;
        this.readOnly = readOnly;
        this.maxEventHistory = maxEventHistory;
        this.requestTimeoutSeconds = requestTimeoutSeconds;
        this.allowedOrigins = Set.copyOf(allowedOrigins);
        this.authMode = authMode;
    }

    public static PluginSettings defaults() {
        return new PluginSettings(
                DEFAULT_ENABLED,
                DEFAULT_BIND_HOST,
                DEFAULT_BIND_PORT,
                DEFAULT_ENDPOINT_PATH,
                null,
                null,
                null,
                DEFAULT_ALLOW_TOKEN_PASSTHROUGH,
                DEFAULT_READ_ONLY,
                DEFAULT_MAX_EVENT_HISTORY,
                DEFAULT_REQUEST_TIMEOUT_SECONDS,
                Set.of(),
                AUTH_DEFAULT
        );
    }

    public static PluginSettings fromMap(Map<String, String> raw) {
        if (raw == null || raw.isEmpty()) {
            return defaults();
        }
        boolean enabled = parseBoolean(raw.get(KEY_ENABLED), DEFAULT_ENABLED);
        String bindHost = blankOrDefault(raw.get(KEY_BIND_HOST), DEFAULT_BIND_HOST);
        int bindPort = parseIntOrDefault(raw.get(KEY_BIND_PORT), DEFAULT_BIND_PORT);
        String endpointPath = blankOrDefault(raw.get(KEY_ENDPOINT_PATH), DEFAULT_ENDPOINT_PATH);
        String mcpAuthToken = emptyToNull(raw.get(KEY_MCP_AUTH_TOKEN));
        String gocdServerUrl = emptyToNull(raw.get(KEY_GOCD_SERVER_URL));
        String gocdApiToken = emptyToNull(raw.get(KEY_GOCD_API_TOKEN));
        boolean allowPassthrough = parseBoolean(raw.get(KEY_ALLOW_TOKEN_PASSTHROUGH), DEFAULT_ALLOW_TOKEN_PASSTHROUGH);
        boolean readOnly = parseBoolean(raw.get(KEY_READ_ONLY), DEFAULT_READ_ONLY);
        int maxEvents = clamp(parseIntOrDefault(raw.get(KEY_MAX_EVENT_HISTORY), DEFAULT_MAX_EVENT_HISTORY), 10, 10000);
        int timeoutSec = clamp(parseIntOrDefault(raw.get(KEY_REQUEST_TIMEOUT_SECONDS), DEFAULT_REQUEST_TIMEOUT_SECONDS), 5, 300);

        return new PluginSettings(
                enabled,
                bindHost,
                bindPort,
                endpointPath,
                mcpAuthToken,
                gocdServerUrl,
                gocdApiToken,
                allowPassthrough,
                readOnly,
                maxEvents,
                timeoutSec,
                parseOrigins(raw.get(KEY_ALLOWED_ORIGINS)),
                blankOrDefault(raw.get(KEY_AUTH_MODE), AUTH_DEFAULT)
        );
    }

    /**
     * Metadata schema returned for {@code go.plugin-settings.get-configuration}.
     */
    public static Map<String, Map<String, Object>> configurationMetadata() {
        Map<String, Map<String, Object>> config = new LinkedHashMap<>();
        config.put(KEY_ENABLED, field("Enable MCP Server", "true", false, false, 0));
        config.put(KEY_BIND_HOST, field("Bind Host", DEFAULT_BIND_HOST, true, false, 1));
        config.put(KEY_BIND_PORT, field("Bind Port", String.valueOf(DEFAULT_BIND_PORT), true, false, 2));
        config.put(KEY_ENDPOINT_PATH, field("MCP Endpoint Path", DEFAULT_ENDPOINT_PATH, true, false, 3));
        config.put(KEY_MCP_AUTH_TOKEN, field("MCP Endpoint Auth Token", "", false, true, 4));
        config.put(KEY_GOCD_SERVER_URL, field("GoCD Server URL Override", "", false, false, 5));
        config.put(KEY_GOCD_API_TOKEN, field("Default GoCD Personal Access Token", "", false, true, 6));
        config.put(KEY_ALLOW_TOKEN_PASSTHROUGH, field("Allow Token Passthrough", "true", false, false, 7));
        config.put(KEY_READ_ONLY, field("Read-Only Mode", String.valueOf(DEFAULT_READ_ONLY), false, false, 8));
        config.put(KEY_MAX_EVENT_HISTORY, field("Max Buffered Notification Events", String.valueOf(DEFAULT_MAX_EVENT_HISTORY), false, false, 9));
        config.put(KEY_REQUEST_TIMEOUT_SECONDS, field("GoCD API Request Timeout (seconds)", String.valueOf(DEFAULT_REQUEST_TIMEOUT_SECONDS), false, false, 10));
        config.put(KEY_ALLOWED_ORIGINS, field("Allowed Browser Origins", "", false, false, 11));
        config.put(KEY_AUTH_MODE, field("Authentication Mode", AUTH_DEFAULT, false, false, 12));
        return config;
    }

    /**
     * Validates a raw settings map as sent by {@code go.plugin-settings.validate-configuration}.
     */
    public static List<Map<String, String>> validate(Map<String, String> values) {
        List<Map<String, String>> errors = new ArrayList<>();
        if (values == null) {
            return errors;
        }

        String enabled = values.get(KEY_ENABLED);
        if (enabled != null && !enabled.isBlank() && !isBooleanLiteral(enabled)) {
            errors.add(error(KEY_ENABLED, "Must be 'true' or 'false'."));
        }

        String bindHost = values.get(KEY_BIND_HOST);
        if (bindHost == null || bindHost.isBlank()) {
            errors.add(error(KEY_BIND_HOST, "Bind host is required (e.g., 127.0.0.1 or 0.0.0.0)."));
        } else if (bindHost.contains(" ") || bindHost.contains("://")) {
            errors.add(error(KEY_BIND_HOST, "Bind host must be a hostname or IP address without scheme or spaces."));
        }

        String bindPort = values.get(KEY_BIND_PORT);
        if (bindPort == null || bindPort.isBlank()) {
            errors.add(error(KEY_BIND_PORT, "Bind port is required (1-65535)."));
        } else {
            try {
                int port = Integer.parseInt(bindPort.trim());
                if (port < 1 || port > 65535) {
                    errors.add(error(KEY_BIND_PORT, "Bind port must be between 1 and 65535."));
                }
            } catch (NumberFormatException e) {
                errors.add(error(KEY_BIND_PORT, "Bind port must be a valid integer."));
            }
        }

        String endpointPath = values.get(KEY_ENDPOINT_PATH);
        if (endpointPath == null || endpointPath.isBlank()) {
            errors.add(error(KEY_ENDPOINT_PATH, "Endpoint path is required (e.g., /mcp)."));
        } else if (!endpointPath.trim().startsWith("/") || endpointPath.contains(" ")) {
            errors.add(error(KEY_ENDPOINT_PATH, "Endpoint path must start with '/' and contain no spaces."));
        }

        boolean external = bindHost != null && !bindHost.isBlank() && !bindHost.contains(" ")
                && !bindHost.contains("://") && !isLoopback(bindHost);
        String mode = blankOrDefault(values.get(KEY_AUTH_MODE), AUTH_DEFAULT);
        if (AUTH_GOCD_PAT.equals(mode)) {
            for (String key : List.of(KEY_MCP_AUTH_TOKEN, KEY_GOCD_API_TOKEN)) {
                if (emptyToNull(values.get(key)) != null) {
                    errors.add(error(key, "Clear this secret when using direct GoCD PAT authentication."));
                }
            }
        } else if (!AUTH_DEFAULT.equals(mode)) {
            errors.add(error(KEY_AUTH_MODE, "Choose default or gocd_pat."));
        } else if ((external || emptyToNull(values.get(KEY_GOCD_API_TOKEN)) != null)
                && emptyToNull(values.get(KEY_MCP_AUTH_TOKEN)) == null) {
            errors.add(error(KEY_MCP_AUTH_TOKEN, "Required for non-loopback binds or a default GoCD Personal Access Token."));
        }

        String gocdUrl = values.get(KEY_GOCD_SERVER_URL);
        if (gocdUrl != null && !gocdUrl.isBlank()) {
            try {
                URI uri = URI.create(gocdUrl.trim());
                String scheme = uri.getScheme();
                if (scheme == null || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https")) || uri.getHost() == null) {
                    errors.add(error(KEY_GOCD_SERVER_URL, "Must be a valid http:// or https:// URL (e.g., http://127.0.0.1:8153/go)."));
                }
            } catch (IllegalArgumentException e) {
                errors.add(error(KEY_GOCD_SERVER_URL, "Invalid URL: " + e.getMessage()));
            }
        }

        String allowPassthrough = values.get(KEY_ALLOW_TOKEN_PASSTHROUGH);
        if (allowPassthrough != null && !allowPassthrough.isBlank() && !isBooleanLiteral(allowPassthrough)) {
            errors.add(error(KEY_ALLOW_TOKEN_PASSTHROUGH, "Must be 'true' or 'false'."));
        }

        String readOnly = values.get(KEY_READ_ONLY);
        if (readOnly != null && !readOnly.isBlank() && !isBooleanLiteral(readOnly)) {
            errors.add(error(KEY_READ_ONLY, "Must be 'true' or 'false'."));
        }

        String maxEvents = values.get(KEY_MAX_EVENT_HISTORY);
        if (maxEvents != null && !maxEvents.isBlank()) {
            try {
                int v = Integer.parseInt(maxEvents.trim());
                if (v < 10 || v > 10000) {
                    errors.add(error(KEY_MAX_EVENT_HISTORY, "Must be between 10 and 10000."));
                }
            } catch (NumberFormatException e) {
                errors.add(error(KEY_MAX_EVENT_HISTORY, "Must be a valid integer."));
            }
        }

        String timeout = values.get(KEY_REQUEST_TIMEOUT_SECONDS);
        if (timeout != null && !timeout.isBlank()) {
            try {
                int v = Integer.parseInt(timeout.trim());
                if (v < 5 || v > 300) {
                    errors.add(error(KEY_REQUEST_TIMEOUT_SECONDS, "Must be between 5 and 300 seconds."));
                }
            } catch (NumberFormatException e) {
                errors.add(error(KEY_REQUEST_TIMEOUT_SECONDS, "Must be a valid integer."));
            }
        }

        for (String origin : parseOrigins(values.get(KEY_ALLOWED_ORIGINS))) {
            if (!isValidOrigin(origin)) {
                errors.add(error(KEY_ALLOWED_ORIGINS,
                        "Must be a comma-separated list of exact origins (e.g., https://app.example.com); wildcards and paths are not allowed."));
                break;
            }
        }

        return errors;
    }

    public String resolveEffectiveGoCdUrl(ServerInfo serverInfo) {
        if (gocdServerUrl != null) {
            return gocdServerUrl;
        }
        if (serverInfo != null) {
            String fromServer = serverInfo.preferredBaseUrl();
            if (fromServer != null && !fromServer.isBlank()) {
                return normalizeUrl(fromServer);
            }
        }
        return DEFAULT_GOCD_SERVER_URL;
    }

    public boolean isLoopbackBind() {
        return isLoopback(bindHost);
    }

    private static boolean isLoopback(String bindHost) {
        String h = bindHost == null ? "" : bindHost.trim().toLowerCase(Locale.ROOT);
        return h.equals("127.0.0.1") || h.equals("localhost") || h.equals("::1") || h.equals("[::1]");
    }

    public boolean isEnabled() {
        return enabled;
    }

    public String getBindHost() {
        return bindHost;
    }

    public int getBindPort() {
        return bindPort;
    }

    public String getEndpointPath() {
        return endpointPath;
    }

    public String getMcpAuthToken() {
        return mcpAuthToken;
    }

    public String getGocdServerUrl() {
        return gocdServerUrl;
    }

    public String getGocdApiToken() {
        return gocdApiToken;
    }

    public boolean isAllowTokenPassthrough() {
        return allowTokenPassthrough;
    }

    public boolean isReadOnly() {
        return readOnly;
    }

    public int getMaxEventHistory() {
        return maxEventHistory;
    }

    public int getRequestTimeoutSeconds() {
        return requestTimeoutSeconds;
    }

    /**
     * True when the bind address or stored PAT requires a missing MCP secret.
     * The HTTP server rejects all MCP requests in this state.
     */
    public boolean isMissingRequiredAuthToken() {
        return !usesDirectPat() && (gocdApiToken != null || !isLoopbackBind()) && mcpAuthToken == null;
    }

    public boolean usesDirectPat() {
        return AUTH_GOCD_PAT.equals(authMode);
    }

    public boolean hasInvalidAuthMode() {
        return !AUTH_DEFAULT.equals(authMode) && !(usesDirectPat() && gocdApiToken == null && mcpAuthToken == null);
    }

    public boolean accessPolicyChanged(PluginSettings previous) {
        return !Objects.equals(authMode, previous.authMode)
                || !Objects.equals(mcpAuthToken, previous.mcpAuthToken)
                || !Objects.equals(gocdApiToken, previous.gocdApiToken)
                || allowTokenPassthrough != previous.allowTokenPassthrough
                || !allowedOrigins.equals(previous.allowedOrigins);
    }

    /** Whether a browser {@code Origin} header value is explicitly allowed. */
    public boolean isOriginAllowed(String origin) {
        return origin != null && allowedOrigins.contains(normalizeOrigin(origin));
    }

    public boolean requiresServerRestartComparedTo(PluginSettings other) {
        if (other == null) {
            return true;
        }
        return this.enabled != other.enabled
                || !Objects.equals(this.bindHost, other.bindHost)
                || this.bindPort != other.bindPort
                || !Objects.equals(this.endpointPath, other.endpointPath);
    }

    private static Map<String, Object> field(String displayName, String defaultValue, boolean required, boolean secure, int order) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("display-name", displayName);
        if (defaultValue != null && !defaultValue.isEmpty()) {
            m.put("default-value", defaultValue);
        }
        m.put("required", required);
        m.put("secure", secure);
        m.put("display-order", String.valueOf(order));
        return m;
    }

    private static Map<String, String> error(String key, String message) {
        Map<String, String> err = new LinkedHashMap<>();
        err.put("key", key);
        err.put("message", message);
        return err;
    }

    private static Set<String> parseOrigins(String value) {
        Set<String> origins = new LinkedHashSet<>();
        if (value != null) {
            for (String part : value.split(",")) {
                if (!part.isBlank()) {
                    origins.add(normalizeOrigin(part));
                }
            }
        }
        return origins;
    }

    private static String normalizeOrigin(String origin) {
        String o = origin.trim().toLowerCase(Locale.ROOT);
        return o.endsWith("/") ? o.substring(0, o.length() - 1) : o;
    }

    private static boolean isValidOrigin(String origin) {
        try {
            URI uri = URI.create(origin);
            return ("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))
                    && uri.getHost() != null
                    && uri.getUserInfo() == null
                    && uri.getRawPath().isEmpty()
                    && uri.getQuery() == null
                    && uri.getFragment() == null;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static boolean isBooleanLiteral(String v) {
        String s = v.trim().toLowerCase();
        return s.equals("true") || s.equals("false");
    }

    private static boolean parseBoolean(String value, boolean defaultValue) {
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        return Boolean.parseBoolean(value.trim());
    }

    private static int parseIntOrDefault(String value, int defaultValue) {
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static String blankOrDefault(String value, String defaultValue) {
        return (value == null || value.isBlank()) ? defaultValue : value.trim();
    }

    private static String emptyToNull(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }

    private static String normalizeEndpointPath(String path) {
        String p = blankOrDefault(path, DEFAULT_ENDPOINT_PATH);
        if (!p.startsWith("/")) {
            p = "/" + p;
        }
        while (p.length() > 1 && p.endsWith("/")) {
            p = p.substring(0, p.length() - 1);
        }
        return p;
    }

    private static String normalizeUrl(String url) {
        String u = emptyToNull(url);
        if (u == null) {
            return null;
        }
        while (u.endsWith("/")) {
            u = u.substring(0, u.length() - 1);
        }
        return u;
    }
}
