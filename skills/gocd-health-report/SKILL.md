---
name: "gocd-health-report"
description: "Produce an operational health report for a GoCD server using the GoCD MCP tools: failing pipelines, agents that are lost, missing or disabled, server health messages and recent build events. Use when the user asks how the CI looks or whether something is broken in GoCD: \"cum arată CI-ul\", \"ce agenți sunt pierduți\", \"e ceva stricat pe GoCD\", \"daily CI check\", \"GoCD health\", \"which pipelines are failing\", \"agents down\"."
version: 1
created: "2026-12-14"
updated: "2026-12-14"
---
## When to Use
The user wants a quick overview of a GoCD server: is anything broken, which pipelines fail, which agents are unreachable or disabled, server health messages, recent activity. Good as a daily or weekly check or at the start of an incident. Read-only: no tool that changes anything is needed. Not for the root cause of one failure (use gocd-diagnose-failure).

## Procedure
1. `gocd_server_info`: versiune, health, `server_health_messages` și starea pluginului MCP (`read_only_mode`, `effective_gocd_url`). Câmpurile `*_error` arată ce apel a eșuat (de exemplu 401 înseamnă token).
2. `gocd_list_pipelines` (`only_failing: true`): pipeline-urile al cărui ultim stage e `Failed` sau `Failing`. Pentru fiecare, `gocd_get_pipeline_status` ca să vezi dacă e și pe pauză.
3. `gocd_list_agents` (`compact: true`): numără pe `agent_state` (`LostContact`, `Missing`, `Building`, `Idle`) și pe `agent_config_state` (`Disabled`, `Pending`).
4. `gocd_list_recent_events` (`limit: 25`): ce s-a întâmplat recent (stage-status și agent-status).
5. Opțional, pentru context: `gocd_list_environments` și `gocd_list_config_repos`.
6. Raport scurt în patru secțiuni: Server (versiune, health messages), Pipeline-uri picate (nume și counter), Agenți (pierduți, missing, disabled), Evenimente recente, plus acțiuni recomandate. Nu executa acțiuni (disable agent, rerun, pause) fără confirmare.

## Pitfalls
- Buffer-ul de evenimente e în memorie (implicit 200 pe stream) și se golește la restartul GoCD. "Nu sunt evenimente" nu înseamnă "nu s-a întâmplat nimic".
- `only_failing` se bazează pe ultima instanță din dashboard. Un pipeline care nu a rulat niciodată nu apare.
- Agenții `Missing` de mult timp sunt normal să existe (mașini șterse). Întreabă înainte să propui disable sau delete.
- Câmpurile `*_error` din `gocd_server_info` înseamnă că acel apel a eșuat, nu că serverul e căzut. Verifică codul: 401 sau 403 = token, 5xx = server.
- Nu căuta și nu afișa token-uri din setările pluginului.

## Verification
1. Raportul are secțiunile Server, Pipeline-uri picate, Agenți și Evenimente recente, iar fiecare afirmație are ca sursă un tool.
2. Numărul de agenți din raport se potrivește cu `count` din `gocd_list_agents`.