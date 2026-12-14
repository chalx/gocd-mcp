---
name: "gocd-run-and-watch"
description: "Trigger a GoCD pipeline, rerun failed jobs or run a stage through the GoCD MCP tools, then follow the run to its final state. Also pause/unpause/unlock a pipeline or cancel a running stage. Use when the user asks to start, trigger, schedule, run or rerun something in GoCD: \"pornește pipeline-ul\", \"dă un build\", \"rerun la joburile picate\", \"run pipeline X and tell me if it passes\", \"anulează stage-ul\", \"pune pipeline-ul pe pauză\"."
version: 2
created: "2026-12-14"
updated: "2026-12-14"
---
## When to Use
The user wants to start a GoCD pipeline, rerun the failed jobs of a stage, or run a stage manually, usually followed by the outcome. Also covers pause, unpause, unlock and cancel stage. Requires the GoCD MCP tools (gocd_*) and a plugin that is not in read-only mode. Not for finding out why something failed (use gocd-diagnose-failure).

## Procedure
1. Confirmă operația: spune exact ce vei porni (pipeline, stage, job-uri) și așteaptă acordul utilizatorului înainte de orice tool care modifică (schedule, rerun, run_stage, cancel, pause, unpause, unlock).
2. Verifică starea cu `gocd_get_pipeline_status` (`pipeline_name`). Dacă `paused: true`, întreabă dacă se pornește oricum (`gocd_unpause_pipeline`) sau se renunță. Dacă `locked: true`, un alt run e în curs; oferă `gocd_unlock_pipeline` doar la cerere.
3. Notează counter-ul curent: `gocd_get_pipeline_history` (`page_size: 1`) și ia ultimul `counter`. Run-ul nou va avea `counter + 1`.
4. Pornește: `gocd_schedule_pipeline` (`pipeline_name`, opțional `environment_variables`, `materials`); pentru rerun `gocd_rerun_failed_jobs` (`pipeline_name`, `pipeline_counter`, `stage_name`, `stage_counter`, opțional `jobs`); pentru stage manual `gocd_run_stage` (`pipeline_name`, `pipeline_counter`, `stage_name`). Răspunsul `accepted` (202) înseamnă doar că a fost programat, nu că a trecut.
5. Urmărește rezultatul la interval de circa 30 de secunde (de exemplu `sleep 30` între apeluri): `gocd_get_pipeline_history` (`page_size: 1`) pentru noul counter și statusul stage-urilor, sau `gocd_get_stage_history` pentru stage-ul rerunat (prima intrare e counter-ul cel mai nou și are `rerun_of_counter`). Alternativ, evenimente live: `gocd_list_recent_events` (`type: stage-status`, `pipeline: <nume>`).
6. Oprește urmărirea la stare finală (`Passed`, `Failed`, `Cancelled`) sau după circa 20 de minute. Raportează starea și counter-ele; dacă a picat, treci la skill-ul gocd-diagnose-failure.

## Pitfalls
- Nu face polling strâns: fiecare apel lovește API-ul GoCD. 30 de secunde e suficient pentru majoritatea stage-urilor.
- Nu confunda pipeline counter cu stage counter: un rerun nu schimbă pipeline counter-ul, creează un stage counter nou (`rerun_of_counter`).
- Nu porni de două ori același pipeline cât un run e în desfășurare: GoCD poate refuza (pipeline locked) sau crea coadă.
- Rerun-ul ascunde flakiness: dacă același job a picat și a trecut în istoric (`gocd_get_job_history`), spune asta în raport.
- În modul read-only al pluginului tool-urile de scriere sunt ascunse și blocate. Nu căuta ocolișuri: cere schimbarea setării `read_only` în GoCD Admin, Plugins, Settings.
- După un restart de GoCD, buffer-ul de evenimente (`gocd_list_recent_events`, resursele `gocd://events/*`) e gol. Folosește tool-urile de istoric.
- Cancel și pause se aplică imediat și afectează alți utilizatori: confirmă de fiecare dată, chiar dacă utilizatorul a mai aprobat o operație anterior în conversație.
## Verification
1. Înainte de operație, utilizatorul a confirmat explicit ce se pornește.
2. După operație, `gocd_get_pipeline_history` arată noul run (sau `gocd_get_stage_history` noul stage counter) cu o stare finală raportată.