package io.gocd.mcp.server;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

import java.util.List;

/**
 * JSON-RPC 2.0 and Model Context Protocol (MCP) wire helpers.
 */
public final class McpProtocol {
    public static final String JSONRPC_VERSION = "2.0";
    public static final String DEFAULT_PROTOCOL_VERSION = "2025-03-26";
    public static final List<String> SUPPORTED_PROTOCOL_VERSIONS = List.of(
            "2025-11-25",
            "2025-06-18",
            "2025-03-26",
            "2024-11-05"
    );

    public static final int ERROR_PARSE = -32700;
    public static final int ERROR_INVALID_REQUEST = -32600;
    public static final int ERROR_METHOD_NOT_FOUND = -32601;
    public static final int ERROR_INVALID_PARAMS = -32602;
    public static final int ERROR_INTERNAL = -32603;

    public static final Gson COMPACT_GSON = new Gson();
    public static final Gson PRETTY_GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private McpProtocol() {
    }

    public static String negotiateVersion(String requestedVersion) {
        if (requestedVersion != null && SUPPORTED_PROTOCOL_VERSIONS.contains(requestedVersion.trim())) {
            return requestedVersion.trim();
        }
        return DEFAULT_PROTOCOL_VERSION;
    }

    public static JsonObject successResponse(JsonElement id, JsonObject result) {
        JsonObject resp = new JsonObject();
        resp.addProperty("jsonrpc", JSONRPC_VERSION);
        resp.add("id", id == null ? JsonNull.INSTANCE : id);
        resp.add("result", result == null ? new JsonObject() : result);
        return resp;
    }

    public static JsonObject errorResponse(JsonElement id, int code, String message) {
        return errorResponse(id, code, message, null);
    }

    public static JsonObject errorResponse(JsonElement id, int code, String message, JsonElement data) {
        JsonObject resp = new JsonObject();
        resp.addProperty("jsonrpc", JSONRPC_VERSION);
        resp.add("id", id == null ? JsonNull.INSTANCE : id);
        JsonObject err = new JsonObject();
        err.addProperty("code", code);
        err.addProperty("message", message == null ? "Unknown error" : message);
        if (data != null && !data.isJsonNull()) {
            err.add("data", data);
        }
        resp.add("error", err);
        return resp;
    }

    public static JsonObject notification(String method, JsonObject params) {
        JsonObject msg = new JsonObject();
        msg.addProperty("jsonrpc", JSONRPC_VERSION);
        msg.addProperty("method", method);
        if (params != null) {
            msg.add("params", params);
        }
        return msg;
    }

    public static JsonObject toolTextResult(String text, boolean isError) {
        JsonObject result = new JsonObject();
        JsonArray content = new JsonArray();
        JsonObject block = new JsonObject();
        block.addProperty("type", "text");
        block.addProperty("text", text == null ? "" : text);
        content.add(block);
        result.add("content", content);
        if (isError) {
            result.addProperty("isError", true);
        }
        return result;
    }

    public static JsonObject toolJsonResult(JsonElement payload) {
        String pretty = PRETTY_GSON.toJson(payload == null ? new JsonObject() : payload);
        return toolTextResult(pretty, false);
    }

    public static SchemaBuilder schema() {
        return new SchemaBuilder();
    }

    public static final class SchemaBuilder {
        private final JsonObject properties = new JsonObject();
        private final JsonArray required = new JsonArray();

        public SchemaBuilder stringProp(String name, String description, boolean isRequired) {
            JsonObject prop = new JsonObject();
            prop.addProperty("type", "string");
            prop.addProperty("description", description);
            properties.add(name, prop);
            if (isRequired) {
                required.add(name);
            }
            return this;
        }

        public SchemaBuilder enumProp(String name, String description, List<String> values, boolean isRequired) {
            JsonObject prop = new JsonObject();
            prop.addProperty("type", "string");
            prop.addProperty("description", description);
            JsonArray enumArr = new JsonArray();
            for (String v : values) {
                enumArr.add(v);
            }
            prop.add("enum", enumArr);
            properties.add(name, prop);
            if (isRequired) {
                required.add(name);
            }
            return this;
        }

        public SchemaBuilder intProp(String name, String description, boolean isRequired) {
            JsonObject prop = new JsonObject();
            prop.addProperty("type", "integer");
            prop.addProperty("description", description);
            properties.add(name, prop);
            if (isRequired) {
                required.add(name);
            }
            return this;
        }

        public SchemaBuilder boolProp(String name, String description, boolean isRequired) {
            JsonObject prop = new JsonObject();
            prop.addProperty("type", "boolean");
            prop.addProperty("description", description);
            properties.add(name, prop);
            if (isRequired) {
                required.add(name);
            }
            return this;
        }

        public SchemaBuilder stringArrayProp(String name, String description, boolean isRequired) {
            JsonObject prop = new JsonObject();
            prop.addProperty("type", "array");
            prop.addProperty("description", description);
            JsonObject items = new JsonObject();
            items.addProperty("type", "string");
            prop.add("items", items);
            properties.add(name, prop);
            if (isRequired) {
                required.add(name);
            }
            return this;
        }

        public SchemaBuilder objectArrayProp(String name, String description, JsonObject itemSchema, boolean isRequired) {
            JsonObject prop = new JsonObject();
            prop.addProperty("type", "array");
            prop.addProperty("description", description);
            prop.add("items", itemSchema);
            properties.add(name, prop);
            if (isRequired) {
                required.add(name);
            }
            return this;
        }

        public JsonObject build() {
            JsonObject root = new JsonObject();
            root.addProperty("type", "object");
            root.add("properties", properties);
            if (required.size() > 0) {
                root.add("required", required);
            }
            root.addProperty("additionalProperties", false);
            return root;
        }
    }
}
