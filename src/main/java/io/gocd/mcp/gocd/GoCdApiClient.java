package io.gocd.mcp.gocd;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.List;

/**
 * Typed client for the GoCD Server REST API.
 */
public interface GoCdApiClient {
    String currentLogin(GoCdAuth auth) throws GoCdApiException;

    JsonElement getVersion(GoCdAuth auth) throws GoCdApiException;

    JsonElement getServerHealth(GoCdAuth auth) throws GoCdApiException;

    JsonElement getServerHealthMessages(GoCdAuth auth) throws GoCdApiException;

    JsonElement getDashboard(GoCdAuth auth) throws GoCdApiException;

    JsonElement getPipelineStatus(String pipelineName, GoCdAuth auth) throws GoCdApiException;

    JsonElement getPipelineHistory(String pipelineName, Long after, Long before, Integer pageSize, GoCdAuth auth) throws GoCdApiException;

    JsonElement getPipelineInstance(String pipelineName, long counter, GoCdAuth auth) throws GoCdApiException;

    JsonElement comparePipelineInstances(String pipelineName, long fromCounter, long toCounter, GoCdAuth auth) throws GoCdApiException;

    JsonElement getPipelineConfig(String pipelineName, GoCdAuth auth) throws GoCdApiException;

    JsonElement schedulePipeline(String pipelineName, JsonObject requestBody, GoCdAuth auth) throws GoCdApiException;

    JsonElement pausePipeline(String pipelineName, String pauseCause, GoCdAuth auth) throws GoCdApiException;

    JsonElement unpausePipeline(String pipelineName, GoCdAuth auth) throws GoCdApiException;

    JsonElement unlockPipeline(String pipelineName, GoCdAuth auth) throws GoCdApiException;

    JsonElement getStageInstance(String pipelineName, long pipelineCounter, String stageName, long stageCounter, GoCdAuth auth) throws GoCdApiException;

    JsonElement getStageHistory(String pipelineName, String stageName, Long after, Long before, Integer pageSize, GoCdAuth auth) throws GoCdApiException;

    JsonElement runStage(String pipelineName, long pipelineCounter, String stageName, GoCdAuth auth) throws GoCdApiException;

    JsonElement cancelStage(String pipelineName, long pipelineCounter, String stageName, long stageCounter, GoCdAuth auth) throws GoCdApiException;

    JsonElement rerunFailedJobs(String pipelineName, long pipelineCounter, String stageName, long stageCounter, GoCdAuth auth) throws GoCdApiException;

    JsonElement rerunSelectedJobs(String pipelineName, long pipelineCounter, String stageName, long stageCounter, List<String> jobs, GoCdAuth auth) throws GoCdApiException;

    JsonElement getJobInstance(String pipelineName, long pipelineCounter, String stageName, long stageCounter, String jobName, GoCdAuth auth) throws GoCdApiException;

    JsonElement getJobHistory(String pipelineName, String stageName, String jobName, Long after, Long before, Integer pageSize, GoCdAuth auth) throws GoCdApiException;

    JsonElement listJobArtifacts(String pipelineName, long pipelineCounter, String stageName, long stageCounter, String jobName, GoCdAuth auth) throws GoCdApiException;

    String getJobConsoleLog(String pipelineName, long pipelineCounter, String stageName, long stageCounter, String jobName, GoCdAuth auth) throws GoCdApiException;

    JsonElement getAgents(GoCdAuth auth) throws GoCdApiException;

    JsonElement getAgent(String uuid, GoCdAuth auth) throws GoCdApiException;

    JsonElement updateAgent(String uuid, JsonObject patchBody, GoCdAuth auth) throws GoCdApiException;

    JsonElement getEnvironments(GoCdAuth auth) throws GoCdApiException;

    JsonElement getEnvironment(String environmentName, GoCdAuth auth) throws GoCdApiException;

    JsonElement getMaterials(GoCdAuth auth) throws GoCdApiException;

    JsonElement getMaterialModifications(String fingerprint, Integer offset, GoCdAuth auth) throws GoCdApiException;

    JsonElement getConfigRepos(GoCdAuth auth) throws GoCdApiException;

    JsonElement triggerConfigRepoUpdate(String configRepoId, GoCdAuth auth) throws GoCdApiException;
}
