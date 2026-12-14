---
name: "gocd-diagnose-failure"
description: "Diagnose why a GoCD pipeline, stage or job failed using the GoCD MCP tools (gocd_*). Use when the user says a pipeline or build is red, broken or failing, asks why it failed or which job or commit broke it: \"why did it fail\", \"root cause\", \"failing job\", \"a picat pipeline-ul\", \"e roșu buildul\", \"de ce a eșuat\"."
version: 2
created: "2026-12-14"
updated: "2026-12-14"
---
## When to Use
A GoCD pipeline, stage or job failed, or the user only knows that a build is "red", and they want the cause: the failing job, the error in the console log, or the commit that broke it. Works for the latest run or a specific pipeline counter. Not for starting reruns (use gocd-run-and-watch) or for general server status (use gocd-health-report). Requires the GoCD MCP server (tools named gocd_*).

## Procedure
1. Identify the pipeline: call `gocd_list_pipelines` with `search` (or `only_failing: true` when the user does not know the name). Note the exact name.
2. Find the run: call `gocd_get_pipeline_history` (`pipeline_name`, `page_size: 10`) and take the latest `counter`, or the counter the user gave.
3. Locate the failed stage: call `gocd_get_pipeline_instance` (`pipeline_name`, `pipeline_counter`). In `stages[]` find the entry with status/result `Failed` and note its `name` and `counter` (the stage counter; it is not 1 when the stage was rerun).
4. List the failed jobs: call `gocd_get_stage_instance` (`pipeline_name`, `pipeline_counter`, `stage_name`, `stage_counter`). From `jobs[]` take every job with `result: Failed` and note its `name`.
5. Read each failed job's log with `gocd_get_job_console_log` (`pipeline_name`, `pipeline_counter`, `stage_name`, `stage_counter`, `job_name`). Start with `tail_lines: 150-300` and no `grep`; if needed, call again with `grep` set to a single word ("error", "exception", "failed").
6. If a recent change looks responsible: find the latest counter in history where the same stage was `Passed` and call `gocd_compare_pipelines` (`from_counter` = passed run, `to_counter` = failed run) to list the commits in between.
7. Report pipeline / counter / stage / job, the first relevant error from the log (quoted exactly), suspect commits, the likely cause and the next step. Do not rerun anything unless asked (skill gocd-run-and-watch).

## Pitfalls
- `stage_counter` is not always 1: every rerun creates a new stage counter. Take it from `stages[].counter` or `gocd_get_stage_history`; do not assume it.
- `Cancelled` is not a failure: a deliberately cancelled stage has no error in its log. Say so instead of hunting for a false cause.
- Logs can be very large. The tool returns only the last 200 lines and 32,000 characters by default; to see more raise `tail_lines` (max 5000) and `max_chars` (max 150000).
- `grep` takes a single case-insensitive substring, not a regex and not alternatives (`error|exception` does not work). Make separate calls.
- A paused pipeline does not run, so it is not red. Check `paused` before concluding that it failed.
- If a tool returns `GoCD API returned HTTP 401` or `403`, the GoCD token is missing or lacks permission. Do not look for workarounds: ask for a valid Personal Access Token (header `X-GoCD-Token` or the plugin setting `gocd_api_token`).
- Never copy secrets from the log (tokens, passwords) into the answer. Quote only the lines with the error.

## Verification
1. The report names the pipeline, pipeline counter, stage with stage counter and failed job, each taken from a tool response.
2. The quoted error appears literally in the `gocd_get_job_console_log` output.
3. When `gocd_compare_pipelines` was used, `from_counter` had the stage `Passed` and `to_counter` is the failed run.