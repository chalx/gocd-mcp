---
name: "gocd-diagnose-failure"
description: "Diagnose why a GoCD pipeline, stage or job failed using the GoCD MCP tools (gocd_*). Use when the user says a pipeline or build is red, broken or failing, asks why it failed or which job/commit broke it: \"a picat pipeline-ul\", \"e roșu buildul\", \"de ce a eșuat\", \"why did it fail\", \"root cause\", \"failing job\"."
version: 1
created: "2026-12-14"
updated: "2026-12-14"
---
## When to Use
A GoCD pipeline, stage or job failed (or the user only knows that a build is "red") and the user wants the cause: the failing job, the error in the console log, or the commit that broke it. Works for the latest run or a specific pipeline counter. Not for starting reruns (use gocd-run-and-watch) or for general server status (use gocd-health-report). Requires the GoCD MCP server (tools named gocd_*).

## Procedure
1. Identifică pipeline-ul: `gocd_list_pipelines` cu `search` (sau `only_failing: true` dacă utilizatorul nu știe numele). Notează numele exact.
2. Găsește run-ul: `gocd_get_pipeline_history` (`pipeline_name`, `page_size: 10`) și ia cel mai recent `counter`, sau counter-ul dat de utilizator.
3. Localizează stage-ul picat: `gocd_get_pipeline_instance` (`pipeline_name`, `pipeline_counter`). În `stages[]` caută status/result `Failed` și notează `name` și `counter` (stage counter; nu e 1 dacă stage-ul a fost rerunat).
4. Ia job-urile picate: `gocd_get_stage_instance` (`pipeline_name`, `pipeline_counter`, `stage_name`, `stage_counter`). Din `jobs[]` ia toate cu `result: Failed` și notează `name`.
5. Citește logul fiecărui job picat cu `gocd_get_job_console_log` (`pipeline_name`, `pipeline_counter`, `stage_name`, `stage_counter`, `job_name`). Începe cu `tail_lines: 150-300` fără `grep`; dacă e nevoie, folosește `grep` cu un singur cuvânt ("error", "exception", "failed").
6. Dacă vina pare a fi o schimbare recentă: găsește în istoric ultimul counter la care același stage a fost `Passed` și rulează `gocd_compare_pipelines` (`from_counter` = trecut, `to_counter` = picat) pentru commit-urile dintre ele.
7. Raportează: pipeline / counter / stage / job, prima eroare relevantă din log (citată exact), commit-urile suspecte, cauza probabilă și următorul pas. Nu rula rerun decât la cerere (skill-ul gocd-run-and-watch).

## Pitfalls
- `stage_counter` nu e mereu 1: fiecare rerun creează un counter nou de stage. Ia-l din `stages[].counter` sau din `gocd_get_stage_history`, nu-l presupune.
- `Cancelled` nu e failure: un stage anulat intenționat nu are eroare în log. Spune asta și nu căuta cauze false.
- Logurile pot fi foarte mari. Tool-ul întoarce implicit doar ultimele 200 de linii și 32 000 de caractere; pentru mai mult mărește `tail_lines` (max 5000) și `max_chars` (max 150000).
- `grep` primește un singur substring case-insensitive, nu regex și nu alternativă (`error|exception` nu merge). Fă apeluri separate.
- Un pipeline pe pauză nu rulează, deci nu e roșu. Verifică `paused` înainte să concluzionezi că a picat.
- Dacă un tool întoarce `GoCD API returned HTTP 401` sau `403`, tokenul GoCD lipsește sau nu are drepturi. Nu încerca ocolișuri: cere un Personal Access Token valid (header `X-GoCD-Token` sau setarea `gocd_api_token` a pluginului).
- Nu copia în răspuns secrete din log (token-uri, parole). Citează doar liniile cu eroarea.

## Verification
1. Raportul conține pipeline, pipeline counter, stage cu stage counter și numele job-ului picat, toate luate din răspunsurile tool-urilor.
2. Eroarea citată există literal în output-ul `gocd_get_job_console_log`.
3. Dacă s-a folosit `gocd_compare_pipelines`, `from_counter` are stage-ul `Passed` și `to_counter` este run-ul picat.