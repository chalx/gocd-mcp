package io.gocd.mcp.server;

import io.gocd.mcp.plugin.EventStore;
import io.gocd.mcp.plugin.McpRuntime;

/**
 * Default {@link McpRuntime.Factory} instantiated by {@link io.gocd.mcp.plugin.GoCdMcpPlugin}.
 */
public final class DefaultMcpRuntimeFactory implements McpRuntime.Factory {
    @Override
    public McpRuntime create(EventStore eventStore, String pluginId, String pluginVersion) {
        return new McpHttpServer(eventStore, pluginId, pluginVersion);
    }
}
