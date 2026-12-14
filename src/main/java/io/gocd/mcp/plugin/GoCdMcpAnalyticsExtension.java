package io.gocd.mcp.plugin;

import com.google.gson.Gson;
import com.thoughtworks.go.plugin.api.GoApplicationAccessor;
import com.thoughtworks.go.plugin.api.GoPlugin;
import com.thoughtworks.go.plugin.api.GoPluginIdentifier;
import com.thoughtworks.go.plugin.api.annotation.Extension;
import com.thoughtworks.go.plugin.api.exceptions.UnhandledRequestTypeException;
import com.thoughtworks.go.plugin.api.request.GoPluginApiRequest;
import com.thoughtworks.go.plugin.api.response.DefaultGoPluginApiResponse;
import com.thoughtworks.go.plugin.api.response.GoPluginApiResponse;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Companion {@code analytics} v2.0 extension registering the plugin's SVG icon with GoCD.
 *
 * <p>GoCD's {@code notification} extension point does not query plugins for an icon
 * ({@code NotificationPluginInfoBuilder} leaves {@code image} null), whereas
 * {@code CombinedPluginInfo#getImage()} surfaces the first non-null image from any
 * extension in the same plugin JAR. Declaring zero {@code supported_analytics} keeps
 * GoCD's Analytics dashboard/widgets untouched, and leaving {@code go.plugin-settings.*}
 * unhandled guarantees {@link GoCdMcpPlugin} remains the sole settings handler.</p>
 */
@Extension
public class GoCdMcpAnalyticsExtension implements GoPlugin {
    public static final String EXTENSION_NAME = "analytics";
    public static final List<String> SUPPORTED_VERSIONS = List.of("2.0");

    public static final String REQUEST_GET_PLUGIN_ICON = "go.cd.analytics.get-icon";
    public static final String REQUEST_GET_CAPABILITIES = "go.cd.analytics.get-capabilities";
    public static final String REQUEST_GET_STATIC_ASSETS = "go.cd.analytics.get-static-assets";

    private static final String ICON_RESOURCE_PATH = "/plugin-icon.svg";
    private static final String ICON_CONTENT_TYPE = "image/svg+xml";
    private static final Gson GSON = new Gson();

    private final String cachedIconResponseJson;
    private final String cachedStaticAssetsResponseJson;

    public GoCdMcpAnalyticsExtension() {
        this.cachedIconResponseJson = buildIconResponseJson();
        this.cachedStaticAssetsResponseJson = buildStaticAssetsResponseJson();
    }

    @Override
    public void initializeGoApplicationAccessor(GoApplicationAccessor goApplicationAccessor) {
        // Icon-only companion extension; plugin settings and lifecycle are managed by GoCdMcpPlugin.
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
            case REQUEST_GET_PLUGIN_ICON -> DefaultGoPluginApiResponse.success(cachedIconResponseJson);
            case REQUEST_GET_CAPABILITIES -> DefaultGoPluginApiResponse.success(
                    GSON.toJson(Collections.singletonMap("supported_analytics", Collections.emptyList()))
            );
            case REQUEST_GET_STATIC_ASSETS -> DefaultGoPluginApiResponse.success(cachedStaticAssetsResponseJson);
            default -> throw new UnhandledRequestTypeException(request.requestName());
        };
    }

    private static String buildIconResponseJson() {
        byte[] svgBytes = loadResourceBytes(ICON_RESOURCE_PATH);
        Map<String, String> payload = new LinkedHashMap<>();
        payload.put("content_type", ICON_CONTENT_TYPE);
        payload.put("data", Base64.getEncoder().encodeToString(svgBytes));
        return GSON.toJson(payload);
    }

    private static String buildStaticAssetsResponseJson() {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            zos.putNextEntry(new ZipEntry("README.txt"));
            zos.write("GoCD MCP Server Plugin icon companion assets.\n".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        } catch (IOException e) {
            throw new IllegalStateException("Failed to build empty static assets ZIP", e);
        }
        return GSON.toJson(Collections.singletonMap("assets", Base64.getEncoder().encodeToString(baos.toByteArray())));
    }

    private static byte[] loadResourceBytes(String resourcePath) {
        try (InputStream in = GoCdMcpAnalyticsExtension.class.getResourceAsStream(resourcePath)) {
            if (in == null) {
                throw new IllegalStateException("Missing classpath resource: " + resourcePath);
            }
            return in.readAllBytes();
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read resource: " + resourcePath, e);
        }
    }
}
