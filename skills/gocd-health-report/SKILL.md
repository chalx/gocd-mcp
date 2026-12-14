---
name: "gocd-health-report"
description: "Produce an operational health report for a GoCD server using the GoCD MCP tools: failing pipelines, agents that are lost, missing or disabled, server health messages and recent build events. Use when the user asks how the CI looks or whether something is broken in GoCD: \"GoCD health\", \"daily CI check\", \"which pipelines are failing\", \"agents down\", \"cum arată CI-ul\", \"ce agenți sunt pierduți\", \"e ceva stricat pe GoCD\"."
version: 2
created: "2026-12-14"
updated: "2026-12-14"
---
## When to Use
The user wants a quick overview of a GoCD server: is anything broken, which pipelines fail, which agents are unreachable or disabled, server health messages, recent activity. Good as a daily or weekly check or at the start of an incident. Read-only: no tool that changes anything is needed. Not for the root cause of one failure (use gocd-diagnose-failure).

## Procedure
1. `gocd_server_info`: version, health, `server_health_messages` and the MCP plugin state (`read_only_mode`, `effective_gocd_url`). An `*_error` field shows which call failed (401 means token).
2. `gocd_list_pipelines` (`only_failing: true`): pipelines whose latest stage is `Failed` or `Failing`. For each, call `gocd_get_pipeline_status` to see whether it is also paused.
3. `gocd_list_agents` (`compact: true`): count by `agent_state` (`LostContact`, `Missing`, `Building`, `Idle`) and by `agent_config_state` (`Disabled`, `Pending`).
4. `gocd_list_recent_events` (`limit: 25`): what happened recently (stage-status and agent-status).
5. Optional context: `gocd_list_environments` and `gocd_list_config_repos`.
6. Write a short report in four sections: Server (version, health messages), Failing pipelines (name and counter), Agents (lost, missing, disabled), Recent events, plus recommended actions. Do not perform any action (disable agent, rerun, pause) without confirmation.

## Pitfalls
- The event buffer lives in memory (200 per stream by default) and is cleared when GoCD restarts. "No events" does not mean "nothing happened".
- `only_failing` is based on the latest instance on the dashboard. A pipeline that never ran does not show up.
- Long-time `Missing` agents are normal (machines that were removed). Ask before proposing to disable or delete them.
- An `*_error` field in `gocd_server_info` means that call failed, not that the server is down. Check the code: 401 or 403 = token, 5xx = server.
- Do not look for or print tokens from the plugin settings.

## Verification
1. The report has the Server, Failing pipelines, Agents and Recent events sections, and every statement names the tool it came from.
2. The number of agents in the report matches `count` from `gocd_list_agents`.