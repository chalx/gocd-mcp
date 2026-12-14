package io.gocd.mcp.gocd;

/**
 * Exception raised when a GoCD REST API call fails or returns a non-2xx HTTP status.
 */
public class GoCdApiException extends Exception {
    private final int statusCode;
    private final String method;
    private final String path;
    private final String responseBody;

    public GoCdApiException(int statusCode, String method, String path, String responseBody) {
        super(buildMessage(statusCode, method, path, responseBody));
        this.statusCode = statusCode;
        this.method = method;
        this.path = path;
        this.responseBody = responseBody;
    }

    public GoCdApiException(String method, String path, Throwable cause) {
        super("GoCD API request failed (" + method + " " + path + "): " + cause.getMessage(), cause);
        this.statusCode = -1;
        this.method = method;
        this.path = path;
        this.responseBody = null;
    }

    public int getStatusCode() {
        return statusCode;
    }

    public String getMethod() {
        return method;
    }

    public String getPath() {
        return path;
    }

    public String getResponseBody() {
        return responseBody;
    }

    private static String buildMessage(int statusCode, String method, String path, String responseBody) {
        String snippet = responseBody == null ? "" : responseBody.trim();
        if (snippet.length() > 500) {
            snippet = snippet.substring(0, 500) + "...";
        }
        if (snippet.isEmpty()) {
            return "GoCD API returned HTTP " + statusCode + " for " + method + " " + path;
        }
        return "GoCD API returned HTTP " + statusCode + " for " + method + " " + path + ": " + snippet;
    }
}
