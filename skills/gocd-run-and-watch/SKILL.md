---
name: "gocd-run-and-watch"
description: "Trigger a GoCD pipeline, rerun failed jobs or run a stage through the GoCD MCP tools, then follow the run to its final state. Also pause/unpause/unlock a pipeline or cancel a running stage. Use when the user asks to start, trigger, schedule, run or rerun something in GoCD: \"run pipeline X and tell me if it passes\", \"rerun the failed jobs\", \"cancel the stage\", \"pause the pipeline\", \"pornește pipeline-ul\", \"dă un build\", \"rerun la joburile picate\"."
version: 3
created: "2026-12-14"
updated: "2026-12-14"
---
## When to Use
The user wants to start a GoCD pipeline, rerun the failed jobs of a stage, or run a stage manually, usually followed by the outcome. Also covers pause, unpause, unlock and cancel stage. Requires the GoCD MCP tools (gocd_*) and a plugin that is not in read-only mode. Not for finding out why something failed (use gocd-diagnose-failure).

## Procedure
1. Confirm the operation: state exactly what you will start (pipeline, stage, jobs) and wait for the user's approval before any tool that changes something (schedule, rerun, run_stage, cancel, pause, unpause, unlock).
2. Check the state with `gocd_get_pipeline_status` (`pipeline_name`). If `paused: true`, ask whether to unpause it first (`gocd_unpause_pipeline`) or stop. If `locked: true`, another run is in progress; offer `gocd_unlock_pipeline` only on request.
3. Record the current counter: call `gocd_get_pipeline_history` (`page_size: 1`) and take the latest `counter`. The new run will get `counter + 1`.
4. Start it: `gocd_schedule_pipeline` (`pipeline_name`, optional `environment_variables`, `materials`); for a rerun `gocd_rerun_failed_jobs` (`pipeline_name`, `pipeline_counter`, `stage_name`, `stage_counter`, optional `jobs`); for a manual stage `gocd_run_stage` (`pipeline_name`, `pipeline_counter`, `stage_name`). An `accepted` (202) answer only means it was scheduled, not that it passed.
5. Follow the result about every 30 seconds (for example `sleep 30` between calls): `gocd_get_pipeline_history` (`page_size: 1`) for the new counter and its stage statuses, or `gocd_get_stage_history` for a rerun stage (the first entry is the newest counter and carries `rerun_of_counter`). For live updates use `gocd_list_recent_events` (`type: stage-status`, `pipeline: <name>`).
6. Stop at a final state (`Passed`, `Failed`, `Cancelled`) or after about 20 minutes. Report the state and the counters; if it failed, continue with the skill gocd-diagnose-failure.

## Pitfalls
- Do not poll tightly: every call hits the GoCD API. 30 seconds is enough for most stages.
- Do not confuse pipeline counter with stage counter: a rerun keeps the pipeline counter and creates a new stage counter (`rerun_of_counter`).
- Do not start the same pipeline twice while a run is in progress: GoCD may refuse (pipeline locked) or queue the run.
- A rerun hides flakiness: if the same job has both failed and passed in history (`gocd_get_job_history`), say so in the report.
- In the plugin's read-only mode the write tools are hidden and blocked. Do not look for workarounds: ask for the `read_only` setting to be changed in GoCD Admin, Plugins, Settings.
- After a GoCD restart the event buffer (`gocd_list_recent_events`, resources `gocd://events/*`) is empty. Use the history tools.
- Cancel and pause apply immediately and affect other users: confirm every time, even when the user approved an earlier operation in the same conversation.

## Verification
1. Before the operation, the user explicitly confirmed what gets started.
2. After the operation, `gocd_get_pipeline_history` shows the new run (or `gocd_get_stage_history` the new stage counter) with a final state that was reported.