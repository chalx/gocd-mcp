package io.gocd.mcp.gocd;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * JDK {@link HttpClient}-backed implementation of {@link GoCdApiClient}.
 * Uses zero external HTTP dependencies to stay conflict-free inside GoCD's OSGi container.
 */
public final class HttpGoCdApiClient implements GoCdApiClient {
    private static final Gson GSON = new Gson();

    private static final String ACCEPT_V1 = "application/vnd.go.cd.v1+json";
    private static final String ACCEPT_V2 = "application/vnd.go.cd.v2+json";
    private static final String ACCEPT_V3 = "application/vnd.go.cd.v3+json";
    private static final String ACCEPT_V4 = "application/vnd.go.cd.v4+json";
    private static final String ACCEPT_V7 = "application/vnd.go.cd.v7+json";
    private static final String ACCEPT_V11 = "application/vnd.go.cd.v11+json";

    private final String baseUrl;
    private final Duration requestTimeout;
    private final HttpClient httpClient;

    public HttpGoCdApiClient(String baseUrl, int timeoutSeconds) {
        this(baseUrl, timeoutSeconds, HttpClient.Redirect.NORMAL);
    }

    public HttpGoCdApiClient(String baseUrl, int timeoutSeconds, HttpClient.Redirect redirects) {
        this.baseUrl = normalizeGoBaseUrl(baseUrl);
        this.requestTimeout = Duration.ofSeconds(Math.max(5, timeoutSeconds));
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(Math.min(10, Math.max(3, timeoutSeconds))))
                .followRedirects(redirects)
                .build();
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    @Override
    public String currentLogin(GoCdAuth auth) throws GoCdApiException {
        String path = "/api/current_user";
        JsonElement profile = sendJson("GET", path, ACCEPT_V1, null, false, auth);
        if (profile.isJsonObject()) {
            JsonElement name = profile.getAsJsonObject().get("login_name");
            JsonElement enabled = profile.getAsJsonObject().get("enabled");
            if (name != null && name.isJsonPrimitive() && name.getAsJsonPrimitive().isString()
                    && !name.getAsString().isBlank() && !"anonymous".equalsIgnoreCase(name.getAsString().trim())
                    && enabled != null && enabled.isJsonPrimitive() && enabled.getAsJsonPrimitive().isBoolean()) {
                if (enabled.getAsBoolean()) return name.getAsString();
                throw new GoCdApiException(403, "GET", path, "");
            }
        }
        throw new GoCdApiException(502, "GET", path, "Invalid GoCD profile response");
    }

    @Override
    public JsonElement getVersion(GoCdAuth auth) throws GoCdApiException {
        return sendJson("GET", "/api/version", ACCEPT_V1, null, false, auth);
    }

    @Override
    public JsonElement getServerHealth(GoCdAuth auth) throws GoCdApiException {
        return sendJson("GET", "/api/v1/health", "application/json", null, false, auth);
    }

    @Override
    public JsonElement getServerHealthMessages(GoCdAuth auth) throws GoCdApiException {
        return sendJson("GET", "/api/server_health_messages", ACCEPT_V1, null, false, auth);
    }

    @Override
    public JsonElement getDashboard(GoCdAuth auth) throws GoCdApiException {
        return sendJson("GET", "/api/dashboard", ACCEPT_V4, null, false, auth);
    }

    @Override
    public JsonElement getPipelineStatus(String pipelineName, GoCdAuth auth) throws GoCdApiException {
        String path = "/api/pipelines/" + encodeSegment(pipelineName, "pipeline_name") + "/status";
        return sendJson("GET", path, ACCEPT_V1, null, false, auth);
    }

    @Override
    public JsonElement getPipelineHistory(String pipelineName, Long after, Long before, Integer pageSize, GoCdAuth auth) throws GoCdApiException {
        String path = "/api/pipelines/" + encodeSegment(pipelineName, "pipeline_name") + "/history"
                + buildPaginationQuery(after, before, pageSize);
        return sendJson("GET", path, ACCEPT_V1, null, false, auth);
    }

    @Override
    public JsonElement getPipelineInstance(String pipelineName, long counter, GoCdAuth auth) throws GoCdApiException {
        String path = "/api/pipelines/" + encodeSegment(pipelineName, "pipeline_name") + "/" + counter;
        return sendJson("GET", path, ACCEPT_V1, null, false, auth);
    }

    @Override
    public JsonElement comparePipelineInstances(String pipelineName, long fromCounter, long toCounter, GoCdAuth auth) throws GoCdApiException {
        String path = "/api/pipelines/" + encodeSegment(pipelineName, "pipeline_name")
                + "/compare/" + fromCounter + "/" + toCounter;
        return sendJson("GET", path, ACCEPT_V2, null, false, auth);
    }

    @Override
    public JsonElement getPipelineConfig(String pipelineName, GoCdAuth auth) throws GoCdApiException {
        String path = "/api/admin/pipelines/" + encodeSegment(pipelineName, "pipeline_name");
        return sendJson("GET", path, ACCEPT_V11, null, false, auth);
    }

    @Override
    public JsonElement schedulePipeline(String pipelineName, JsonObject requestBody, GoCdAuth auth) throws GoCdApiException {
        String path = "/api/pipelines/" + encodeSegment(pipelineName, "pipeline_name") + "/schedule";
        String body = (requestBody == null || requestBody.size() == 0) ? null : GSON.toJson(requestBody);
        return sendJson("POST", path, ACCEPT_V1, body, true, auth);
    }

    @Override
    public JsonElement pausePipeline(String pipelineName, String pauseCause, GoCdAuth auth) throws GoCdApiException {
        String path = "/api/pipelines/" + encodeSegment(pipelineName, "pipeline_name") + "/pause";
        JsonObject payload = new JsonObject();
        if (pauseCause != null && !pauseCause.isBlank()) {
            payload.addProperty("pause_cause", pauseCause);
        }
        String body = payload.size() == 0 ? null : GSON.toJson(payload);
        return sendJson("POST", path, ACCEPT_V1, body, true, auth);
    }

    @Override
    public JsonElement unpausePipeline(String pipelineName, GoCdAuth auth) throws GoCdApiException {
        String path = "/api/pipelines/" + encodeSegment(pipelineName, "pipeline_name") + "/unpause";
        return sendJson("POST", path, ACCEPT_V1, null, true, auth);
    }

    @Override
    public JsonElement unlockPipeline(String pipelineName, GoCdAuth auth) throws GoCdApiException {
        String path = "/api/pipelines/" + encodeSegment(pipelineName, "pipeline_name") + "/unlock";
        return sendJson("POST", path, ACCEPT_V1, null, true, auth);
    }

    @Override
    public JsonElement getStageInstance(String pipelineName, long pipelineCounter, String stageName, long stageCounter, GoCdAuth auth) throws GoCdApiException {
        String path = "/api/stages/" + encodeSegment(pipelineName, "pipeline_name")
                + "/" + pipelineCounter
                + "/" + encodeSegment(stageName, "stage_name")
                + "/" + stageCounter;
        return sendJson("GET", path, ACCEPT_V3, null, false, auth);
    }

    @Override
    public JsonElement getStageHistory(String pipelineName, String stageName, Long after, Long before, Integer pageSize, GoCdAuth auth) throws GoCdApiException {
        String path = "/api/stages/" + encodeSegment(pipelineName, "pipeline_name")
                + "/" + encodeSegment(stageName, "stage_name")
                + "/history" + buildPaginationQuery(after, before, pageSize);
        return sendJson("GET", path, ACCEPT_V3, null, false, auth);
    }

    @Override
    public JsonElement runStage(String pipelineName, long pipelineCounter, String stageName, GoCdAuth auth) throws GoCdApiException {
        String path = "/api/stages/" + encodeSegment(pipelineName, "pipeline_name")
                + "/" + pipelineCounter
                + "/" + encodeSegment(stageName, "stage_name") + "/run";
        return sendJson("POST", path, ACCEPT_V2, null, true, auth);
    }

    @Override
    public JsonElement cancelStage(String pipelineName, long pipelineCounter, String stageName, long stageCounter, GoCdAuth auth) throws GoCdApiException {
        String path = "/api/stages/" + encodeSegment(pipelineName, "pipeline_name")
                + "/" + pipelineCounter
                + "/" + encodeSegment(stageName, "stage_name")
                + "/" + stageCounter + "/cancel";
        return sendJson("POST", path, ACCEPT_V3, null, true, auth);
    }

    @Override
    public JsonElement rerunFailedJobs(String pipelineName, long pipelineCounter, String stageName, long stageCounter, GoCdAuth auth) throws GoCdApiException {
        String path = "/api/stages/" + encodeSegment(pipelineName, "pipeline_name")
                + "/" + pipelineCounter
                + "/" + encodeSegment(stageName, "stage_name")
                + "/" + stageCounter + "/run-failed-jobs";
        return sendJson("POST", path, ACCEPT_V3, null, true, auth);
    }

    @Override
    public JsonElement rerunSelectedJobs(String pipelineName, long pipelineCounter, String stageName, long stageCounter, List<String> jobs, GoCdAuth auth) throws GoCdApiException {
        String path = "/api/stages/" + encodeSegment(pipelineName, "pipeline_name")
                + "/" + pipelineCounter
                + "/" + encodeSegment(stageName, "stage_name")
                + "/" + stageCounter + "/run-selected-jobs";
        JsonObject payload = new JsonObject();
        JsonArray arr = new JsonArray();
        if (jobs != null) {
            for (String job : jobs) {
                if (job != null && !job.isBlank()) {
                    arr.add(job);
                }
            }
        }
        payload.add("jobs", arr);
        return sendJson("POST", path, ACCEPT_V3, GSON.toJson(payload), true, auth);
    }

    @Override
    public JsonElement getJobInstance(String pipelineName, long pipelineCounter, String stageName, long stageCounter, String jobName, GoCdAuth auth) throws GoCdApiException {
        String path = "/api/jobs/" + encodeSegment(pipelineName, "pipeline_name")
                + "/" + pipelineCounter
                + "/" + encodeSegment(stageName, "stage_name")
                + "/" + stageCounter
                + "/" + encodeSegment(jobName, "job_name");
        return sendJson("GET", path, ACCEPT_V1, null, false, auth);
    }

    @Override
    public JsonElement getJobHistory(String pipelineName, String stageName, String jobName, Long after, Long before, Integer pageSize, GoCdAuth auth) throws GoCdApiException {
        String path = "/api/jobs/" + encodeSegment(pipelineName, "pipeline_name")
                + "/" + encodeSegment(stageName, "stage_name")
                + "/" + encodeSegment(jobName, "job_name")
                + "/history" + buildPaginationQuery(after, before, pageSize);
        return sendJson("GET", path, ACCEPT_V1, null, false, auth);
    }

    @Override
    public JsonElement listJobArtifacts(String pipelineName, long pipelineCounter, String stageName, long stageCounter, String jobName, GoCdAuth auth) throws GoCdApiException {
        String path = "/files/" + encodeSegment(pipelineName, "pipeline_name")
                + "/" + pipelineCounter
                + "/" + encodeSegment(stageName, "stage_name")
                + "/" + stageCounter
                + "/" + encodeSegment(jobName, "job_name") + ".json";
        return sendJson("GET", path, "application/json", null, false, auth);
    }

    @Override
    public String getJobConsoleLog(String pipelineName, long pipelineCounter, String stageName, long stageCounter, String jobName, GoCdAuth auth) throws GoCdApiException {
        String path = "/files/" + encodeSegment(pipelineName, "pipeline_name")
                + "/" + pipelineCounter
                + "/" + encodeSegment(stageName, "stage_name")
                + "/" + stageCounter
                + "/" + encodeSegment(jobName, "job_name") + "/cruise-output/console.log";
        return sendText("GET", path, "text/plain, */*", null, false, auth);
    }

    @Override
    public JsonElement getAgents(GoCdAuth auth) throws GoCdApiException {
        return sendJson("GET", "/api/agents", ACCEPT_V7, null, false, auth);
    }

    @Override
    public JsonElement getAgent(String uuid, GoCdAuth auth) throws GoCdApiException {
        String path = "/api/agents/" + encodeSegment(uuid, "uuid");
        return sendJson("GET", path, ACCEPT_V7, null, false, auth);
    }

    @Override
    public JsonElement updateAgent(String uuid, JsonObject patchBody, GoCdAuth auth) throws GoCdApiException {
        String path = "/api/agents/" + encodeSegment(uuid, "uuid");
        return sendJson("PATCH", path, ACCEPT_V7, GSON.toJson(patchBody), false, auth);
    }

    @Override
    public JsonElement getEnvironments(GoCdAuth auth) throws GoCdApiException {
        return sendJson("GET", "/api/admin/environments", ACCEPT_V3, null, false, auth);
    }

    @Override
    public JsonElement getEnvironment(String environmentName, GoCdAuth auth) throws GoCdApiException {
        String path = "/api/admin/environments/" + encodeSegment(environmentName, "environment_name");
        return sendJson("GET", path, ACCEPT_V3, null, false, auth);
    }

    @Override
    public JsonElement getMaterials(GoCdAuth auth) throws GoCdApiException {
        return sendJson("GET", "/api/config/materials", ACCEPT_V2, null, false, auth);
    }

    @Override
    public JsonElement getMaterialModifications(String fingerprint, Integer offset, GoCdAuth auth) throws GoCdApiException {
        String path = "/api/materials/" + encodeSegment(fingerprint, "fingerprint") + "/modifications";
        if (offset != null && offset > 0) {
            path = path + "/" + offset;
        }
        return sendJson("GET", path, ACCEPT_V2, null, false, auth);
    }

    @Override
    public JsonElement getConfigRepos(GoCdAuth auth) throws GoCdApiException {
        return sendJson("GET", "/api/admin/config_repos", ACCEPT_V4, null, false, auth);
    }

    @Override
    public JsonElement triggerConfigRepoUpdate(String configRepoId, GoCdAuth auth) throws GoCdApiException {
        String path = "/api/admin/config_repos/" + encodeSegment(configRepoId, "config_repo_id") + "/trigger_update";
        return sendJson("POST", path, ACCEPT_V4, null, true, auth);
    }

    private JsonElement sendJson(String method, String path, String accept, String jsonBody, boolean confirmHeader, GoCdAuth auth) throws GoCdApiException {
        String text = sendText(method, path, accept, jsonBody, confirmHeader, auth);
        if (text == null || text.isBlank()) {
            JsonObject ok = new JsonObject();
            ok.addProperty("status", "ok");
            return ok;
        }
        try {
            return JsonParser.parseString(text);
        } catch (Exception e) {
            JsonObject wrapper = new JsonObject();
            wrapper.addProperty("text", text);
            return wrapper;
        }
    }

    private String sendText(String method, String path, String accept, String jsonBody, boolean confirmHeader, GoCdAuth auth) throws GoCdApiException {
        URI uri = URI.create(baseUrl + path);
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(requestTimeout)
                .header("Accept", accept);

        if (confirmHeader) {
            builder.header("X-GoCD-Confirm", "true");
        }
        if (auth != null && auth.hasToken()) {
            builder.header("Authorization", "bearer " + auth.getBearerToken());
        }

        if (jsonBody != null) {
            builder.header("Content-Type", "application/json; charset=utf-8");
            builder.method(method, HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
        } else if ("GET".equals(method) || "DELETE".equals(method)) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        }

        HttpResponse<String> response;
        try {
            response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new GoCdApiException(method, path, e);
        } catch (IOException e) {
            throw new GoCdApiException(method, path, e);
        }

        int status = response.statusCode();
        if (status < 200 || status >= 300) {
            throw new GoCdApiException(status, method, path, response.body());
        }
        return response.body();
    }

    static String normalizeGoBaseUrl(String rawUrl) {
        Objects.requireNonNull(rawUrl, "baseUrl");
        String trimmed = rawUrl.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        if (trimmed.endsWith("/go")) {
            return trimmed;
        }
        return trimmed + "/go";
    }

    static String encodeSegment(String value, String fieldName) throws GoCdApiException {
        if (value == null || value.isBlank()) {
            throw new GoCdApiException(400, "CLIENT", fieldName, "Missing required parameter: " + fieldName);
        }
        String trimmed = value.trim();
        if (trimmed.contains("/") || trimmed.contains("\\") || trimmed.equals("..") || trimmed.equals(".")) {
            throw new GoCdApiException(400, "CLIENT", fieldName, "Invalid path segment for " + fieldName);
        }
        return URLEncoder.encode(trimmed, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String buildPaginationQuery(Long after, Long before, Integer pageSize) {
        List<String> params = new ArrayList<>();
        if (after != null) {
            params.add("after=" + after);
        }
        if (before != null) {
            params.add("before=" + before);
        }
        if (pageSize != null && pageSize > 0) {
            params.add("page_size=" + pageSize);
        }
        return params.isEmpty() ? "" : "?" + String.join("&", params);
    }
}
