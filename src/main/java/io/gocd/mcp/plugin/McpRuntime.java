package io.gocd.mcp.plugin;

/**
 * Runtime abstraction for the embedded MCP server managed by {@link GoCdMcpPlugin}.
 */
public interface McpRuntime {
    void applyConfiguration(PluginSettings settings, ServerInfo serverInfo) throws Exception;

    void onGoCdEvent(EventStore.RecordedEvent event);

    boolean isRunning();

    int getBoundPort();

    void stop();

    @FunctionalInterface
    interface Factory {
        McpRuntime create(EventStore eventStore, String pluginId, String pluginVersion);
    }
}
