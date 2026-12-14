package io.gocd.mcp.gocd;

/**
 * Per-request authentication credentials sent to GoCD REST API.
 */
public final class GoCdAuth {
    private static final GoCdAuth ANONYMOUS = new GoCdAuth(null);

    private final String bearerToken;

    private GoCdAuth(String bearerToken) {
        this.bearerToken = (bearerToken == null || bearerToken.isBlank()) ? null : bearerToken.trim();
    }

    public static GoCdAuth anonymous() {
        return ANONYMOUS;
    }

    public static GoCdAuth bearer(String token) {
        return (token == null || token.isBlank()) ? ANONYMOUS : new GoCdAuth(token);
    }

    public String getBearerToken() {
        return bearerToken;
    }

    public boolean hasToken() {
        return bearerToken != null;
    }
}
