package io.gocd.mcp.server;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import io.gocd.mcp.gocd.GoCdApiException;
import io.gocd.mcp.plugin.EventStore;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Registry of all GoCD MCP tools (read-only inspection + optional operational mutations).
 */
public final class GoCdToolRegistry {
    private static final int DEFAULT_LOG_TAIL_LINES = 200;
    private static final int MAX_LOG_TAIL_LINES = 5000;
    private static final int DEFAULT_LOG_MAX_CHARS = 32_000;
    private static final int MAX_LOG_MAX_CHARS = 150_000;

    private final Map<String, ToolDefinition> tools = new LinkedHashMap<>();

    public GoCdToolRegistry() {
        registerServerAndEventTools();
        registerPipelineReadTools();
        registerStageAndJobReadTools();
        registerInfrastructureReadTools();
        registerMutationTools();
    }

    public List<ToolDefinition> listTools(boolean readOnlyMode) {
        List<ToolDefinition> out = new ArrayList<>();
        for (ToolDefinition tool : tools.values()) {
            if (readOnlyMode && tool.isMutating()) {
                continue;
            }
            out.add(tool);
        }
        return Collections.unmodifiableList(out);
    }

    public ToolDefinition find(String name) {
        return name == null ? null : tools.get(name);
    }

    private void register(ToolDefinition def) {
        tools.put(def.getName(), def);
    }

    private void registerServerAndEventTools() {
        register(new ToolDefinition(
                "gocd_server_info",
                "Get GoCD server metadata, version, health status, server health messages, and MCP plugin status.",
                McpProtocol.schema().build(),
                false, false, true,
                (args, ctx) -> {
                    JsonObject out = new JsonObject();
                    out.addProperty("plugin_id", ctx.pluginId);
                    out.addProperty("plugin_version", ctx.pluginVersion);
                    out.addProperty("read_only_mode", ctx.settings.isReadOnly());
                    out.addProperty("effective_gocd_url", ctx.settings.resolveEffectiveGoCdUrl(ctx.serverInfo));
                    out.addProperty("buffered_stage_events", ctx.eventStore.stageEventCount());
                    out.addProperty("buffered_agent_events", ctx.eventStore.agentEventCount());

                    JsonObject info = new JsonObject();
                    if (ctx.serverInfo != null) {
                        if (ctx.serverInfo.getServerId() != null) info.addProperty("server_id", ctx.serverInfo.getServerId());
                        if (ctx.serverInfo.getSiteUrl() != null) info.addProperty("site_url", ctx.serverInfo.getSiteUrl());
                        if (ctx.serverInfo.getSecureSiteUrl() != null) info.addProperty("secure_site_url", ctx.serverInfo.getSecureSiteUrl());
                    }
                    out.add("server_info", info);

                    try {
                        out.add("version", ctx.apiClient.getVersion(ctx.auth));
                    } catch (GoCdApiException e) {
                        out.addProperty("version_error", e.getMessage());
                    }
                    try {
                        out.add("health", ctx.apiClient.getServerHealth(ctx.auth));
                    } catch (GoCdApiException e) {
                        out.addProperty("health_error", e.getMessage());
                    }
                    try {
                        out.add("server_health_messages", ctx.apiClient.getServerHealthMessages(ctx.auth));
                    } catch (GoCdApiException e) {
                        out.addProperty("server_health_messages_error", e.getMessage());
                    }
                    return McpProtocol.toolJsonResult(out);
                }
        ));

        register(new ToolDefinition(
                "gocd_list_recent_events",
                "List real-time stage-status and agent-status notifications pushed directly by GoCD Server to this plugin.",
                McpProtocol.schema()
                        .enumProp("type", "Event stream filter.", List.of("all", "stage-status", "agent-status"), false)
                        .stringProp("pipeline", "Filter stage-status events by exact pipeline name.", false)
                        .stringProp("state", "Filter by stage or agent state (e.g., Building, Passed, Failed, Cancelled, Idle, LostContact).", false)
                        .intProp("limit", "Max events to return (default 25, max 200).", false)
                        .boolProp("include_payload", "Include full raw GoCD notification JSON payload (default false).", false)
                        .build(),
                false, false, true,
                (args, ctx) -> {
                    String type = optString(args, "type", "all");
                    String pipeline = optString(args, "pipeline", null);
                    String state = optString(args, "state", null);
                    int limit = clamp(optInt(args, "limit", 25), 1, 200);
                    boolean includePayload = optBool(args, "include_payload", false);

                    List<EventStore.RecordedEvent> events = ctx.eventStore.getRecentEvents(
                            "all".equalsIgnoreCase(type) ? null : type,
                            pipeline,
                            state,
                            limit
                    );

                    JsonObject out = new JsonObject();
                    out.addProperty("count", events.size());
                    out.addProperty("total_buffered", ctx.eventStore.totalBufferedCount());
                    JsonArray arr = new JsonArray();
                    for (EventStore.RecordedEvent e : events) {
                        arr.add(e.toJson(includePayload));
                    }
                    out.add("events", arr);
                    return McpProtocol.toolJsonResult(out);
                }
        ));
    }

    private void registerPipelineReadTools() {
        register(new ToolDefinition(
                "gocd_list_pipelines",
                "List GoCD pipelines and current build states from the GoCD Dashboard API.",
                McpProtocol.schema()
                        .stringProp("group", "Filter by pipeline group name (case-insensitive substring).", false)
                        .stringProp("search", "Filter by pipeline name (case-insensitive substring).", false)
                        .boolProp("only_failing", "If true, return only pipelines whose latest instance has a Failed or Failing stage.", false)
                        .boolProp("compact", "Return compact summary instead of full raw HAL JSON (default true).", false)
                        .build(),
                false, false, true,
                (args, ctx) -> {
                    JsonElement raw = ctx.apiClient.getDashboard(ctx.auth);
                    boolean compact = optBool(args, "compact", true);
                    if (!compact || !raw.isJsonObject()) {
                        return McpProtocol.toolJsonResult(raw);
                    }
                    String groupFilter = optString(args, "group", null);
                    String searchFilter = optString(args, "search", null);
                    boolean onlyFailing = optBool(args, "only_failing", false);
                    return McpProtocol.toolJsonResult(summarizeDashboard(raw.getAsJsonObject(), groupFilter, searchFilter, onlyFailing));
                }
        ));

        register(new ToolDefinition(
                "gocd_get_pipeline_status",
                "Get pause, lock, and schedulable status for a specific GoCD pipeline.",
                McpProtocol.schema()
                        .stringProp("pipeline_name", "GoCD pipeline name.", true)
                        .build(),
                false, false, true,
                (args, ctx) -> {
                    String pipeline = reqString(args, "pipeline_name");
                    return McpProtocol.toolJsonResult(ctx.apiClient.getPipelineStatus(pipeline, ctx.auth));
                }
        ));

        register(new ToolDefinition(
                "gocd_get_pipeline_history",
                "Get recent run history for a GoCD pipeline.",
                McpProtocol.schema()
                        .stringProp("pipeline_name", "GoCD pipeline name.", true)
                        .intProp("page_size", "Number of pipeline runs per page (default 10, max 100).", false)
                        .intProp("after", "Cursor: fetch runs with counter after this value.", false)
                        .intProp("before", "Cursor: fetch runs with counter before this value.", false)
                        .build(),
                false, false, true,
                (args, ctx) -> {
                    String pipeline = reqString(args, "pipeline_name");
                    Integer pageSize = optIntObj(args, "page_size");
                    if (pageSize != null) {
                        pageSize = clamp(pageSize, 1, 100);
                    }
                    Long after = optLongObj(args, "after");
                    Long before = optLongObj(args, "before");
                    return McpProtocol.toolJsonResult(ctx.apiClient.getPipelineHistory(pipeline, after, before, pageSize, ctx.auth));
                }
        ));

        register(new ToolDefinition(
                "gocd_get_pipeline_instance",
                "Get detailed information about a single pipeline run (counter), including build cause, stages, and jobs.",
                McpProtocol.schema()
                        .stringProp("pipeline_name", "GoCD pipeline name.", true)
                        .intProp("pipeline_counter", "Pipeline run counter (positive integer).", true)
                        .build(),
                false, false, true,
                (args, ctx) -> {
                    String pipeline = reqString(args, "pipeline_name");
                    long counter = reqLong(args, "pipeline_counter");
                    return McpProtocol.toolJsonResult(ctx.apiClient.getPipelineInstance(pipeline, counter, ctx.auth));
                }
        ));

        register(new ToolDefinition(
                "gocd_compare_pipelines",
                "Compare two runs of a pipeline to see commits and material changes between them.",
                McpProtocol.schema()
                        .stringProp("pipeline_name", "GoCD pipeline name.", true)
                        .intProp("from_counter", "Starting pipeline counter.", true)
                        .intProp("to_counter", "Ending pipeline counter.", true)
                        .build(),
                false, false, true,
                (args, ctx) -> {
                    String pipeline = reqString(args, "pipeline_name");
                    long from = reqLong(args, "from_counter");
                    long to = reqLong(args, "to_counter");
                    return McpProtocol.toolJsonResult(ctx.apiClient.comparePipelineInstances(pipeline, from, to, ctx.auth));
                }
        ));

        register(new ToolDefinition(
                "gocd_get_pipeline_config",
                "Get the full pipeline configuration (materials, stages, jobs, tasks, parameters, environment variables).",
                McpProtocol.schema()
                        .stringProp("pipeline_name", "GoCD pipeline name.", true)
                        .build(),
                false, false, true,
                (args, ctx) -> {
                    String pipeline = reqString(args, "pipeline_name");
                    return McpProtocol.toolJsonResult(ctx.apiClient.getPipelineConfig(pipeline, ctx.auth));
                }
        ));
    }

    private void registerStageAndJobReadTools() {
        register(new ToolDefinition(
                "gocd_get_stage_instance",
                "Get details and job outcomes for a specific stage run.",
                McpProtocol.schema()
                        .stringProp("pipeline_name", "GoCD pipeline name.", true)
                        .intProp("pipeline_counter", "Pipeline run counter.", true)
                        .stringProp("stage_name", "Stage name.", true)
                        .intProp("stage_counter", "Stage counter (default 1).", false)
                        .build(),
                false, false, true,
                (args, ctx) -> {
                    String pipeline = reqString(args, "pipeline_name");
                    long pc = reqLong(args, "pipeline_counter");
                    String stage = reqString(args, "stage_name");
                    long sc = optLong(args, "stage_counter", 1L);
                    return McpProtocol.toolJsonResult(ctx.apiClient.getStageInstance(pipeline, pc, stage, sc, ctx.auth));
                }
        ));

        register(new ToolDefinition(
                "gocd_get_stage_history",
                "Get historical runs of a stage in a pipeline.",
                McpProtocol.schema()
                        .stringProp("pipeline_name", "GoCD pipeline name.", true)
                        .stringProp("stage_name", "Stage name.", true)
                        .intProp("page_size", "Page size (1-100).", false)
                        .intProp("after", "Pagination cursor after.", false)
                        .intProp("before", "Pagination cursor before.", false)
                        .build(),
                false, false, true,
                (args, ctx) -> {
                    String pipeline = reqString(args, "pipeline_name");
                    String stage = reqString(args, "stage_name");
                    Integer pageSize = optIntObj(args, "page_size");
                    if (pageSize != null) pageSize = clamp(pageSize, 1, 100);
                    return McpProtocol.toolJsonResult(
                            ctx.apiClient.getStageHistory(pipeline, stage, optLongObj(args, "after"), optLongObj(args, "before"), pageSize, ctx.auth)
                    );
                }
        ));

        register(new ToolDefinition(
                "gocd_get_job_instance",
                "Get details for a specific job instance (state, result, agent UUID, state transitions).",
                McpProtocol.schema()
                        .stringProp("pipeline_name", "GoCD pipeline name.", true)
                        .intProp("pipeline_counter", "Pipeline run counter.", true)
                        .stringProp("stage_name", "Stage name.", true)
                        .intProp("stage_counter", "Stage counter (default 1).", false)
                        .stringProp("job_name", "Job name.", true)
                        .build(),
                false, false, true,
                (args, ctx) -> {
                    String pipeline = reqString(args, "pipeline_name");
                    long pc = reqLong(args, "pipeline_counter");
                    String stage = reqString(args, "stage_name");
                    long sc = optLong(args, "stage_counter", 1L);
                    String job = reqString(args, "job_name");
                    return McpProtocol.toolJsonResult(ctx.apiClient.getJobInstance(pipeline, pc, stage, sc, job, ctx.auth));
                }
        ));

        register(new ToolDefinition(
                "gocd_get_job_history",
                "Get run history for a specific job.",
                McpProtocol.schema()
                        .stringProp("pipeline_name", "GoCD pipeline name.", true)
                        .stringProp("stage_name", "Stage name.", true)
                        .stringProp("job_name", "Job name.", true)
                        .intProp("page_size", "Page size (1-100).", false)
                        .intProp("after", "Pagination cursor after.", false)
                        .intProp("before", "Pagination cursor before.", false)
                        .build(),
                false, false, true,
                (args, ctx) -> {
                    String pipeline = reqString(args, "pipeline_name");
                    String stage = reqString(args, "stage_name");
                    String job = reqString(args, "job_name");
                    Integer pageSize = optIntObj(args, "page_size");
                    if (pageSize != null) pageSize = clamp(pageSize, 1, 100);
                    return McpProtocol.toolJsonResult(
                            ctx.apiClient.getJobHistory(pipeline, stage, job, optLongObj(args, "after"), optLongObj(args, "before"), pageSize, ctx.auth)
                    );
                }
        ));

        register(new ToolDefinition(
                "gocd_get_job_console_log",
                "Fetch a job's console output (cruise-output/console.log) with tailing, grep filtering, and size safeguards.",
                McpProtocol.schema()
                        .stringProp("pipeline_name", "GoCD pipeline name.", true)
                        .intProp("pipeline_counter", "Pipeline run counter.", true)
                        .stringProp("stage_name", "Stage name.", true)
                        .intProp("stage_counter", "Stage counter (default 1).", false)
                        .stringProp("job_name", "Job name.", true)
                        .intProp("tail_lines", "Return only the last N lines (default 200, max 5000).", false)
                        .intProp("max_chars", "Maximum characters to return (default 32000, max 150000).", false)
                        .stringProp("grep", "Optional case-insensitive substring filter applied before tailing.", false)
                        .build(),
                false, false, true,
                (args, ctx) -> {
                    String pipeline = reqString(args, "pipeline_name");
                    long pc = reqLong(args, "pipeline_counter");
                    String stage = reqString(args, "stage_name");
                    long sc = optLong(args, "stage_counter", 1L);
                    String job = reqString(args, "job_name");
                    int tailLines = clamp(optInt(args, "tail_lines", DEFAULT_LOG_TAIL_LINES), 1, MAX_LOG_TAIL_LINES);
                    int maxChars = clamp(optInt(args, "max_chars", DEFAULT_LOG_MAX_CHARS), 500, MAX_LOG_MAX_CHARS);
                    String grep = optString(args, "grep", null);

                    String rawLog = ctx.apiClient.getJobConsoleLog(pipeline, pc, stage, sc, job, ctx.auth);
                    String formatted = formatConsoleLog(pipeline + "/" + pc + "/" + stage + "/" + sc + "/" + job, rawLog, grep, tailLines, maxChars);
                    return McpProtocol.toolTextResult(formatted, false);
                }
        ));

        register(new ToolDefinition(
                "gocd_list_job_artifacts",
                "List all artifacts produced by a job instance.",
                McpProtocol.schema()
                        .stringProp("pipeline_name", "GoCD pipeline name.", true)
                        .intProp("pipeline_counter", "Pipeline run counter.", true)
                        .stringProp("stage_name", "Stage name.", true)
                        .intProp("stage_counter", "Stage counter (default 1).", false)
                        .stringProp("job_name", "Job name.", true)
                        .build(),
                false, false, true,
                (args, ctx) -> {
                    String pipeline = reqString(args, "pipeline_name");
                    long pc = reqLong(args, "pipeline_counter");
                    String stage = reqString(args, "stage_name");
                    long sc = optLong(args, "stage_counter", 1L);
                    String job = reqString(args, "job_name");
                    return McpProtocol.toolJsonResult(ctx.apiClient.listJobArtifacts(pipeline, pc, stage, sc, job, ctx.auth));
                }
        ));
    }

    private void registerInfrastructureReadTools() {
        register(new ToolDefinition(
                "gocd_list_agents",
                "List GoCD build agents or fetch a single agent by UUID, with optional state/environment filters.",
                McpProtocol.schema()
                        .stringProp("agent_uuid", "Optional agent UUID to fetch a single agent.", false)
                        .stringProp("state", "Filter by agent_state (e.g., Idle, Building, LostContact, Missing).", false)
                        .stringProp("config_state", "Filter by agent_config_state (Enabled, Disabled, Pending).", false)
                        .stringProp("environment", "Filter by assigned environment name.", false)
                        .boolProp("compact", "Return compact agent summaries (default true).", false)
                        .build(),
                false, false, true,
                (args, ctx) -> {
                    String uuid = optString(args, "agent_uuid", null);
                    if (uuid != null) {
                        return McpProtocol.toolJsonResult(ctx.apiClient.getAgent(uuid, ctx.auth));
                    }
                    JsonElement raw = ctx.apiClient.getAgents(ctx.auth);
                    boolean compact = optBool(args, "compact", true);
                    if (!compact || !raw.isJsonObject()) {
                        return McpProtocol.toolJsonResult(raw);
                    }
                    String state = optString(args, "state", null);
                    String configState = optString(args, "config_state", null);
                    String env = optString(args, "environment", null);
                    return McpProtocol.toolJsonResult(summarizeAgents(raw.getAsJsonObject(), state, configState, env));
                }
        ));

        register(new ToolDefinition(
                "gocd_list_environments",
                "List GoCD environments or inspect a specific environment's pipelines and variables.",
                McpProtocol.schema()
                        .stringProp("environment_name", "Optional environment name to inspect a single environment.", false)
                        .build(),
                false, false, true,
                (args, ctx) -> {
                    String envName = optString(args, "environment_name", null);
                    if (envName != null) {
                        return McpProtocol.toolJsonResult(ctx.apiClient.getEnvironment(envName, ctx.auth));
                    }
                    return McpProtocol.toolJsonResult(ctx.apiClient.getEnvironments(ctx.auth));
                }
        ));

        register(new ToolDefinition(
                "gocd_list_materials",
                "List configured GoCD materials, or fetch recent modifications/commits for a specific material fingerprint.",
                McpProtocol.schema()
                        .stringProp("fingerprint", "Optional material fingerprint to fetch its recent modifications instead of listing all materials.", false)
                        .intProp("offset", "Optional pagination offset when querying material modifications.", false)
                        .build(),
                false, false, true,
                (args, ctx) -> {
                    String fp = optString(args, "fingerprint", null);
                    if (fp != null) {
                        Integer offset = optIntObj(args, "offset");
                        return McpProtocol.toolJsonResult(ctx.apiClient.getMaterialModifications(fp, offset, ctx.auth));
                    }
                    return McpProtocol.toolJsonResult(ctx.apiClient.getMaterials(ctx.auth));
                }
        ));

        register(new ToolDefinition(
                "gocd_list_config_repos",
                "List GoCD configuration repositories (pipelines-as-code sources).",
                McpProtocol.schema().build(),
                false, false, true,
                (args, ctx) -> McpProtocol.toolJsonResult(ctx.apiClient.getConfigRepos(ctx.auth))
        ));
    }

    private void registerMutationTools() {
        JsonObject envVarItem = McpProtocol.schema()
                .stringProp("name", "Environment variable name.", true)
                .stringProp("value", "Environment variable value.", true)
                .boolProp("secure", "Whether the variable is secure (default false).", false)
                .build();
        JsonObject materialItem = McpProtocol.schema()
                .stringProp("fingerprint", "Material fingerprint.", true)
                .stringProp("revision", "Specific revision/commit SHA to build.", true)
                .build();

        register(new ToolDefinition(
                "gocd_schedule_pipeline",
                "Trigger/schedule a new run of a GoCD pipeline, optionally specifying environment variables or material revisions.",
                McpProtocol.schema()
                        .stringProp("pipeline_name", "GoCD pipeline name.", true)
                        .boolProp("update_materials_before_scheduling", "Whether to poll materials before scheduling (default true).", false)
                        .objectArrayProp("environment_variables", "Optional environment variable overrides.", envVarItem, false)
                        .objectArrayProp("materials", "Optional pinned material revisions.", materialItem, false)
                        .build(),
                true, false, false,
                (args, ctx) -> {
                    String pipeline = reqString(args, "pipeline_name");
                    JsonObject body = new JsonObject();
                    if (args.has("update_materials_before_scheduling") && !args.get("update_materials_before_scheduling").isJsonNull()) {
                        body.addProperty("update_materials_before_scheduling", args.get("update_materials_before_scheduling").getAsBoolean());
                    }
                    if (args.has("environment_variables") && args.get("environment_variables").isJsonArray()) {
                        body.add("environment_variables", args.getAsJsonArray("environment_variables"));
                    }
                    if (args.has("materials") && args.get("materials").isJsonArray()) {
                        body.add("materials", args.getAsJsonArray("materials"));
                    }
                    return McpProtocol.toolJsonResult(ctx.apiClient.schedulePipeline(pipeline, body, ctx.auth));
                }
        ));

        register(new ToolDefinition(
                "gocd_pause_pipeline",
                "Pause a GoCD pipeline with an optional reason.",
                McpProtocol.schema()
                        .stringProp("pipeline_name", "GoCD pipeline name.", true)
                        .stringProp("pause_cause", "Optional human-readable reason for pausing.", false)
                        .build(),
                true, false, true,
                (args, ctx) -> {
                    String pipeline = reqString(args, "pipeline_name");
                    String cause = optString(args, "pause_cause", null);
                    return McpProtocol.toolJsonResult(ctx.apiClient.pausePipeline(pipeline, cause, ctx.auth));
                }
        ));

        register(new ToolDefinition(
                "gocd_unpause_pipeline",
                "Unpause a paused GoCD pipeline.",
                McpProtocol.schema()
                        .stringProp("pipeline_name", "GoCD pipeline name.", true)
                        .build(),
                true, false, true,
                (args, ctx) -> {
                    String pipeline = reqString(args, "pipeline_name");
                    return McpProtocol.toolJsonResult(ctx.apiClient.unpausePipeline(pipeline, ctx.auth));
                }
        ));

        register(new ToolDefinition(
                "gocd_unlock_pipeline",
                "Release an active lock on a GoCD pipeline.",
                McpProtocol.schema()
                        .stringProp("pipeline_name", "GoCD pipeline name.", true)
                        .build(),
                true, false, true,
                (args, ctx) -> {
                    String pipeline = reqString(args, "pipeline_name");
                    return McpProtocol.toolJsonResult(ctx.apiClient.unlockPipeline(pipeline, ctx.auth));
                }
        ));

        register(new ToolDefinition(
                "gocd_run_stage",
                "Manually run (or re-run) a stage for an existing pipeline counter.",
                McpProtocol.schema()
                        .stringProp("pipeline_name", "GoCD pipeline name.", true)
                        .intProp("pipeline_counter", "Pipeline run counter.", true)
                        .stringProp("stage_name", "Stage name to run.", true)
                        .build(),
                true, false, false,
                (args, ctx) -> {
                    String pipeline = reqString(args, "pipeline_name");
                    long pc = reqLong(args, "pipeline_counter");
                    String stage = reqString(args, "stage_name");
                    return McpProtocol.toolJsonResult(ctx.apiClient.runStage(pipeline, pc, stage, ctx.auth));
                }
        ));

        register(new ToolDefinition(
                "gocd_cancel_stage",
                "Cancel an active running stage instance.",
                McpProtocol.schema()
                        .stringProp("pipeline_name", "GoCD pipeline name.", true)
                        .intProp("pipeline_counter", "Pipeline run counter.", true)
                        .stringProp("stage_name", "Stage name.", true)
                        .intProp("stage_counter", "Stage counter (default 1).", false)
                        .build(),
                true, true, true,
                (args, ctx) -> {
                    String pipeline = reqString(args, "pipeline_name");
                    long pc = reqLong(args, "pipeline_counter");
                    String stage = reqString(args, "stage_name");
                    long sc = optLong(args, "stage_counter", 1L);
                    return McpProtocol.toolJsonResult(ctx.apiClient.cancelStage(pipeline, pc, stage, sc, ctx.auth));
                }
        ));

        register(new ToolDefinition(
                "gocd_rerun_failed_jobs",
                "Rerun failed jobs in a completed stage, or rerun a specific list of job names.",
                McpProtocol.schema()
                        .stringProp("pipeline_name", "GoCD pipeline name.", true)
                        .intProp("pipeline_counter", "Pipeline run counter.", true)
                        .stringProp("stage_name", "Stage name.", true)
                        .intProp("stage_counter", "Stage counter (default 1).", false)
                        .stringArrayProp("jobs", "Optional explicit list of job names to rerun; omit to rerun all failed jobs.", false)
                        .build(),
                true, false, false,
                (args, ctx) -> {
                    String pipeline = reqString(args, "pipeline_name");
                    long pc = reqLong(args, "pipeline_counter");
                    String stage = reqString(args, "stage_name");
                    long sc = optLong(args, "stage_counter", 1L);
                    List<String> jobs = optStringList(args, "jobs");
                    if (jobs != null && !jobs.isEmpty()) {
                        return McpProtocol.toolJsonResult(ctx.apiClient.rerunSelectedJobs(pipeline, pc, stage, sc, jobs, ctx.auth));
                    }
                    return McpProtocol.toolJsonResult(ctx.apiClient.rerunFailedJobs(pipeline, pc, stage, sc, ctx.auth));
                }
        ));

        register(new ToolDefinition(
                "gocd_update_agent",
                "Update a GoCD agent's configuration (enable/disable, resources, environments, hostname).",
                McpProtocol.schema()
                        .stringProp("agent_uuid", "Agent UUID.", true)
                        .enumProp("agent_config_state", "Enable or disable the agent.", List.of("Enabled", "Disabled"), false)
                        .stringProp("hostname", "Optional hostname override.", false)
                        .stringArrayProp("resources", "Optional replacement list of agent resources.", false)
                        .stringArrayProp("environments", "Optional replacement list of agent environments.", false)
                        .build(),
                true, false, true,
                (args, ctx) -> {
                    String uuid = reqString(args, "agent_uuid");
                    JsonObject patch = new JsonObject();
                    String cfgState = optString(args, "agent_config_state", null);
                    if (cfgState != null) patch.addProperty("agent_config_state", cfgState);
                    String hostname = optString(args, "hostname", null);
                    if (hostname != null) patch.addProperty("hostname", hostname);
                    if (args.has("resources") && args.get("resources").isJsonArray()) {
                        patch.add("resources", args.getAsJsonArray("resources"));
                    }
                    if (args.has("environments") && args.get("environments").isJsonArray()) {
                        patch.add("environments", args.getAsJsonArray("environments"));
                    }
                    if (patch.size() == 0) {
                        throw new IllegalArgumentException("At least one field (agent_config_state, hostname, resources, environments) must be specified.");
                    }
                    return McpProtocol.toolJsonResult(ctx.apiClient.updateAgent(uuid, patch, ctx.auth));
                }
        ));

        register(new ToolDefinition(
                "gocd_trigger_config_repo_update",
                "Trigger an immediate parse/sync of a GoCD config repository.",
                McpProtocol.schema()
                        .stringProp("config_repo_id", "Config repository ID.", true)
                        .build(),
                true, false, false,
                (args, ctx) -> {
                    String repoId = reqString(args, "config_repo_id");
                    return McpProtocol.toolJsonResult(ctx.apiClient.triggerConfigRepoUpdate(repoId, ctx.auth));
                }
        ));
    }

    static JsonObject summarizeDashboard(JsonObject dashboard, String groupFilter, String searchFilter, boolean onlyFailing) {
        JsonObject out = new JsonObject();
        JsonObject embedded = dashboard.has("_embedded") && dashboard.get("_embedded").isJsonObject()
                ? dashboard.getAsJsonObject("_embedded")
                : new JsonObject();

        Map<String, JsonObject> pipelineByName = new LinkedHashMap<>();
        if (embedded.has("pipelines") && embedded.get("pipelines").isJsonArray()) {
            for (JsonElement el : embedded.getAsJsonArray("pipelines")) {
                if (el.isJsonObject() && el.getAsJsonObject().has("name")) {
                    pipelineByName.put(el.getAsJsonObject().get("name").getAsString(), el.getAsJsonObject());
                }
            }
        }

        JsonArray groupsOut = new JsonArray();
        int totalMatched = 0;

        if (embedded.has("pipeline_groups") && embedded.get("pipeline_groups").isJsonArray()) {
            for (JsonElement grpEl : embedded.getAsJsonArray("pipeline_groups")) {
                if (!grpEl.isJsonObject()) continue;
                JsonObject grp = grpEl.getAsJsonObject();
                String grpName = getStr(grp, "name");
                if (groupFilter != null && !containsIgnoreCase(grpName, groupFilter)) {
                    continue;
                }
                JsonArray matchedPipelines = new JsonArray();
                if (grp.has("pipelines") && grp.get("pipelines").isJsonArray()) {
                    for (JsonElement pNameEl : grp.getAsJsonArray("pipelines")) {
                        String pName = pNameEl.getAsString();
                        if (searchFilter != null && !containsIgnoreCase(pName, searchFilter)) {
                            continue;
                        }
                        JsonObject pObj = pipelineByName.get(pName);
                        JsonObject summary = summarizePipeline(pName, pObj);
                        if (onlyFailing && !isPipelineFailing(summary)) {
                            continue;
                        }
                        matchedPipelines.add(summary);
                        totalMatched++;
                    }
                }
                if (matchedPipelines.size() > 0 || (searchFilter == null && !onlyFailing)) {
                    JsonObject gSummary = new JsonObject();
                    gSummary.addProperty("group", grpName);
                    gSummary.add("pipelines", matchedPipelines);
                    groupsOut.add(gSummary);
                }
            }
        }

        out.addProperty("pipeline_count", totalMatched);
        out.add("pipeline_groups", groupsOut);
        return out;
    }

    private static JsonObject summarizePipeline(String name, JsonObject pObj) {
        JsonObject summary = new JsonObject();
        summary.addProperty("name", name);
        if (pObj == null) {
            return summary;
        }
        if (pObj.has("pause_info") && pObj.get("pause_info").isJsonObject()) {
            JsonObject pause = pObj.getAsJsonObject("pause_info");
            boolean paused = pause.has("paused") && pause.get("paused").getAsBoolean();
            summary.addProperty("paused", paused);
            if (paused) {
                if (pause.has("paused_by") && !pause.get("paused_by").isJsonNull()) {
                    summary.addProperty("paused_by", pause.get("paused_by").getAsString());
                }
                if (pause.has("pause_reason") && !pause.get("pause_reason").isJsonNull()) {
                    summary.addProperty("pause_reason", pause.get("pause_reason").getAsString());
                }
            }
        }
        if (pObj.has("locked")) {
            summary.addProperty("locked", pObj.get("locked").getAsBoolean());
        }
        if (pObj.has("_embedded") && pObj.get("_embedded").isJsonObject()) {
            JsonObject pEmb = pObj.getAsJsonObject("_embedded");
            if (pEmb.has("instances") && pEmb.get("instances").isJsonArray() && pEmb.getAsJsonArray("instances").size() > 0) {
                JsonObject latest = pEmb.getAsJsonArray("instances").get(0).getAsJsonObject();
                JsonObject latestOut = new JsonObject();
                if (latest.has("label")) latestOut.addProperty("label", latest.get("label").getAsString());
                if (latest.has("scheduled_at")) latestOut.addProperty("scheduled_at", latest.get("scheduled_at").getAsString());
                if (latest.has("triggered_by")) latestOut.addProperty("triggered_by", latest.get("triggered_by").getAsString());
                JsonArray stagesOut = new JsonArray();
                if (latest.has("_embedded") && latest.get("_embedded").isJsonObject()) {
                    JsonObject lEmb = latest.getAsJsonObject("_embedded");
                    if (lEmb.has("stages") && lEmb.get("stages").isJsonArray()) {
                        for (JsonElement sEl : lEmb.getAsJsonArray("stages")) {
                            if (!sEl.isJsonObject()) continue;
                            JsonObject s = sEl.getAsJsonObject();
                            JsonObject sOut = new JsonObject();
                            if (s.has("name")) sOut.addProperty("name", s.get("name").getAsString());
                            if (s.has("status")) sOut.addProperty("status", s.get("status").getAsString());
                            stagesOut.add(sOut);
                        }
                    }
                }
                latestOut.add("stages", stagesOut);
                summary.add("latest_instance", latestOut);
            }
        }
        return summary;
    }

    private static boolean isPipelineFailing(JsonObject pipelineSummary) {
        if (!pipelineSummary.has("latest_instance")) return false;
        JsonObject latest = pipelineSummary.getAsJsonObject("latest_instance");
        if (!latest.has("stages")) return false;
        for (JsonElement el : latest.getAsJsonArray("stages")) {
            String st = getStr(el.getAsJsonObject(), "status");
            if (st != null && (st.equalsIgnoreCase("Failed") || st.equalsIgnoreCase("Failing"))) {
                return true;
            }
        }
        return false;
    }

    static JsonObject summarizeAgents(JsonObject agentsResp, String stateFilter, String configStateFilter, String envFilter) {
        JsonArray outArr = new JsonArray();
        JsonObject embedded = agentsResp.has("_embedded") && agentsResp.get("_embedded").isJsonObject()
                ? agentsResp.getAsJsonObject("_embedded")
                : new JsonObject();
        if (embedded.has("agents") && embedded.get("agents").isJsonArray()) {
            for (JsonElement el : embedded.getAsJsonArray("agents")) {
                if (!el.isJsonObject()) continue;
                JsonObject a = el.getAsJsonObject();
                String state = getStr(a, "agent_state");
                String cfgState = getStr(a, "agent_config_state");
                if (stateFilter != null && (state == null || !state.equalsIgnoreCase(stateFilter))) continue;
                if (configStateFilter != null && (cfgState == null || !cfgState.equalsIgnoreCase(configStateFilter))) continue;
                if (envFilter != null && !agentInEnvironment(a, envFilter)) continue;

                JsonObject item = new JsonObject();
                copyIfPresent(a, item, "uuid");
                copyIfPresent(a, item, "hostname");
                copyIfPresent(a, item, "ip_address");
                copyIfPresent(a, item, "operating_system");
                copyIfPresent(a, item, "agent_config_state");
                copyIfPresent(a, item, "agent_state");
                copyIfPresent(a, item, "build_state");
                copyIfPresent(a, item, "resources");
                copyIfPresent(a, item, "environments");
                copyIfPresent(a, item, "build_details");
                outArr.add(item);
            }
        }
        JsonObject out = new JsonObject();
        out.addProperty("count", outArr.size());
        out.add("agents", outArr);
        return out;
    }

    private static boolean agentInEnvironment(JsonObject agent, String envName) {
        if (!agent.has("environments") || !agent.get("environments").isJsonArray()) {
            return false;
        }
        for (JsonElement el : agent.getAsJsonArray("environments")) {
            if (el.isJsonPrimitive() && el.getAsString().equalsIgnoreCase(envName)) {
                return true;
            }
            if (el.isJsonObject() && envName.equalsIgnoreCase(getStr(el.getAsJsonObject(), "name"))) {
                return true;
            }
        }
        return false;
    }

    static String formatConsoleLog(String jobLocator, String rawLog, String grep, int tailLines, int maxChars) {
        String content = rawLog == null ? "" : rawLog;
        String[] allLines = content.isEmpty() ? new String[0] : content.split("\\r?\\n", -1);
        List<String> filtered = new ArrayList<>();
        String needle = (grep == null || grep.isBlank()) ? null : grep.toLowerCase(Locale.ROOT);
        for (String line : allLines) {
            if (needle == null || line.toLowerCase(Locale.ROOT).contains(needle)) {
                filtered.add(line);
            }
        }
        int totalMatched = filtered.size();
        int start = Math.max(0, totalMatched - tailLines);
        List<String> slice = filtered.subList(start, totalMatched);
        String joined = String.join("\n", slice);

        boolean truncatedChars = false;
        if (joined.length() > maxChars) {
            joined = joined.substring(joined.length() - maxChars);
            truncatedChars = true;
        }

        StringBuilder sb = new StringBuilder();
        sb.append("# Console log: ").append(jobLocator).append('\n');
        sb.append("# Total lines: ").append(allLines.length);
        if (needle != null) {
            sb.append(" | Matched '").append(grep).append("': ").append(totalMatched);
        }
        sb.append(" | Showing last ").append(slice.size()).append(" lines");
        if (truncatedChars) {
            sb.append(" (truncated to last ").append(maxChars).append(" chars)");
        }
        sb.append("\n\n").append(joined);
        return sb.toString();
    }

    private static void copyIfPresent(JsonObject src, JsonObject dst, String key) {
        if (src.has(key) && !src.get(key).isJsonNull()) {
            dst.add(key, src.get(key));
        }
    }

    private static String getStr(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) {
            return null;
        }
        return obj.get(key).getAsString();
    }

    private static boolean containsIgnoreCase(String haystack, String needle) {
        if (haystack == null || needle == null) return false;
        return haystack.toLowerCase(Locale.ROOT).contains(needle.toLowerCase(Locale.ROOT));
    }

    private static String reqString(JsonObject args, String key) {
        String v = optString(args, key, null);
        if (v == null || v.isBlank()) {
            throw new IllegalArgumentException("Missing required string parameter: " + key);
        }
        return v;
    }

    private static long reqLong(JsonObject args, String key) {
        Long v = optLongObj(args, key);
        if (v == null) {
            throw new IllegalArgumentException("Missing required integer parameter: " + key);
        }
        return v;
    }

    private static String optString(JsonObject args, String key, String defaultVal) {
        if (args == null || !args.has(key) || args.get(key).isJsonNull()) {
            return defaultVal;
        }
        String s = args.get(key).getAsString();
        return s.isBlank() ? defaultVal : s.trim();
    }

    private static int optInt(JsonObject args, String key, int defaultVal) {
        Integer v = optIntObj(args, key);
        return v == null ? defaultVal : v;
    }

    private static Integer optIntObj(JsonObject args, String key) {
        if (args == null || !args.has(key) || args.get(key).isJsonNull()) {
            return null;
        }
        return args.get(key).getAsInt();
    }

    private static long optLong(JsonObject args, String key, long defaultVal) {
        Long v = optLongObj(args, key);
        return v == null ? defaultVal : v;
    }

    private static Long optLongObj(JsonObject args, String key) {
        if (args == null || !args.has(key) || args.get(key).isJsonNull()) {
            return null;
        }
        return args.get(key).getAsLong();
    }

    private static boolean optBool(JsonObject args, String key, boolean defaultVal) {
        if (args == null || !args.has(key) || args.get(key).isJsonNull()) {
            return defaultVal;
        }
        return args.get(key).getAsBoolean();
    }

    private static List<String> optStringList(JsonObject args, String key) {
        if (args == null || !args.has(key) || !args.get(key).isJsonArray()) {
            return null;
        }
        List<String> list = new ArrayList<>();
        for (JsonElement el : args.getAsJsonArray(key)) {
            if (el != null && el.isJsonPrimitive()) {
                list.add(el.getAsString());
            }
        }
        return list;
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
