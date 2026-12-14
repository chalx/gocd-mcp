package io.gocd.mcp.plugin;

import com.google.gson.annotations.SerializedName;

/**
 * GoCD server metadata returned by {@code go.processor.server-info.get}.
 */
public final class ServerInfo {
    @SerializedName("server_id")
    private final String serverId;

    @SerializedName("site_url")
    private final String siteUrl;

    @SerializedName("secure_site_url")
    private final String secureSiteUrl;

    public ServerInfo(String serverId, String siteUrl, String secureSiteUrl) {
        this.serverId = serverId;
        this.siteUrl = siteUrl;
        this.secureSiteUrl = secureSiteUrl;
    }

    public static ServerInfo empty() {
        return new ServerInfo(null, null, null);
    }

    public String getServerId() {
        return serverId;
    }

    public String getSiteUrl() {
        return siteUrl;
    }

    public String getSecureSiteUrl() {
        return secureSiteUrl;
    }

    public String preferredBaseUrl() {
        if (siteUrl != null && !siteUrl.isBlank()) {
            return siteUrl.trim();
        }
        if (secureSiteUrl != null && !secureSiteUrl.isBlank()) {
            return secureSiteUrl.trim();
        }
        return null;
    }
}
