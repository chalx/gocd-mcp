package io.gocd.mcp.plugin;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.thoughtworks.go.plugin.api.exceptions.UnhandledRequestTypeException;
import com.thoughtworks.go.plugin.api.request.DefaultGoPluginApiRequest;
import com.thoughtworks.go.plugin.api.response.GoPluginApiResponse;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.*;

class GoCdMcpAnalyticsExtensionTest {

    @Test
    void returnsValidSvgIconUnderGoCdSizeLimit() throws Exception {
        GoCdMcpAnalyticsExtension ext = new GoCdMcpAnalyticsExtension();
        assertEquals("analytics", ext.pluginIdentifier().getExtension());
        assertEquals(List.of("2.0"), ext.pluginIdentifier().getSupportedExtensionVersions());

        GoPluginApiResponse resp = ext.handle(req(GoCdMcpAnalyticsExtension.REQUEST_GET_PLUGIN_ICON));
        assertEquals(200, resp.responseCode());

        JsonObject json = JsonParser.parseString(resp.responseBody()).getAsJsonObject();
        assertEquals("image/svg+xml", json.get("content_type").getAsString());

        String base64 = json.get("data").getAsString();
        assertFalse(base64.isBlank());
        assertTrue(base64.length() <= 100 * 1024, "GoCD recommends base64 icon <= 100 KB");

        String decodedSvg = new String(Base64.getDecoder().decode(base64), StandardCharsets.UTF_8);
        assertTrue(decodedSvg.trim().startsWith("<svg"));
        assertTrue(decodedSvg.contains("viewBox=\"0 0 256 256\""));
        assertTrue(decodedSvg.contains("</svg>"));
    }

    @Test
    void declaresEmptyCapabilitiesAndValidStaticAssetsZip() throws Exception {
        GoCdMcpAnalyticsExtension ext = new GoCdMcpAnalyticsExtension();

        GoPluginApiResponse capResp = ext.handle(req(GoCdMcpAnalyticsExtension.REQUEST_GET_CAPABILITIES));
        assertEquals(200, capResp.responseCode());
        JsonArray supported = JsonParser.parseString(capResp.responseBody())
                .getAsJsonObject()
                .getAsJsonArray("supported_analytics");
        assertNotNull(supported);
        assertEquals(0, supported.size());

        GoPluginApiResponse assetsResp = ext.handle(req(GoCdMcpAnalyticsExtension.REQUEST_GET_STATIC_ASSETS));
        assertEquals(200, assetsResp.responseCode());
        String b64Zip = JsonParser.parseString(assetsResp.responseBody())
                .getAsJsonObject()
                .get("assets")
                .getAsString();
        byte[] zipBytes = Base64.getDecoder().decode(b64Zip);
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
            ZipEntry entry = zis.getNextEntry();
            assertNotNull(entry, "Static assets payload must be a valid non-empty ZIP archive");
            assertEquals("README.txt", entry.getName());
        }
    }

    @Test
    void leavesPluginSettingsUnhandledSoNotificationRemainsSoleSettingsHandler() {
        GoCdMcpAnalyticsExtension ext = new GoCdMcpAnalyticsExtension();
        assertThrows(UnhandledRequestTypeException.class,
                () -> ext.handle(req(GoCdMcpPlugin.REQUEST_GET_PLUGIN_SETTINGS_CONFIGURATION)));
        assertThrows(UnhandledRequestTypeException.class,
                () -> ext.handle(req(GoCdMcpPlugin.REQUEST_GET_PLUGIN_SETTINGS_VIEW)));
    }

    private static DefaultGoPluginApiRequest req(String name) {
        return new DefaultGoPluginApiRequest("analytics", "2.0", name);
    }
}
