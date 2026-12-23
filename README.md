# GoCD MCP Server Plugin (`gocd-mcp-plugin`)

<p align="center">
  <img src="src/main/resources/plugin-icon.svg" alt="GoCD MCP Server Plugin" width="96" height="96"/>
</p>

An external [GoCD](https://www.gocd.org/) server plugin (JAR) that embeds a **Model Context Protocol (MCP) Streamable HTTP** server directly inside the GoCD Server JVM.

AI clients (Claude Code, Cursor, Pi, Windsurf, custom MCP clients) can inspect pipelines, stages, jobs, console logs, artifacts, agents, environments, materials, config repos, receive **real-time stage & agent status notifications**, and optionally run pipeline/stage operations.

---

## Architecture

GoCD's official [Plugin API](https://plugin-api.gocd.org/current/) exposes 10 extension points (`analytics`, `artifacts`, `authorization`, `config-repo`, `elastic-agents`, `notifications`, `package-repo`, `scm`, `tasks`, `secrets`) and does not provide a generic HTTP route extension point on GoCD's main Jetty server.

This plugin implements the **`notification` v4.0** extension point (`@Extension`, `@Load`, `@UnLoad`) alongside a lightweight **`analytics` v2.0** companion extension (`GoCdMcpAnalyticsExtension`) that registers the plugin's SVG icon (`src/main/resources/plugin-icon.svg`) in GoCD's **Admin → Plugins** UI without adding empty analytics widgets:

1. **Native GoCD Lifecycle & Admin UI**: Loads from `<gocd-server>/plugins/external/`, configures in **Admin → Plugins → GoCD MCP Server Plugin → Settings**, and supports live settings reload (`go.plugin-settings.plugin-settings-changed`) without restarting GoCD.
2. **Embedded MCP Streamable HTTP Server**: Uses the JDK's built-in `com.sun.net.httpserver.HttpServer` (and `java.net.http.HttpClient` for GoCD REST calls), bundling only `gson` (~360 KB total JAR) to avoid OSGi classloader conflicts.
3. **Real-Time GoCD Push Events**: Subscribes to GoCD `stage-status` and `agent-status` notifications, stores them in a bounded ring buffer, exposes them via tools/resources, and pushes `notifications/resources/updated` over active MCP SSE streams (`GET /mcp`).
4. **GoCD Server Health Integration**: Reports bind failures or insecure non-loopback configurations directly in GoCD's **Server Health Messages** banner (`go.processor.server-health.add-messages`).

---

## Requirements

- **GoCD Server**: `23.1.0+` (Java 17 bytecode, tested against GoCD Plugin API `25.2.0`)
- **Build JDK**: Java 17 or 21

---

## Build

```bash
./gradlew clean check jar
```

Output plugin JAR:

```text
build/libs/gocd-mcp-plugin-1.0.0.jar
```

Verify packaging structure:

```bash
jar tf build/libs/gocd-mcp-plugin-1.0.0.jar
```

Expected layout: `plugin.xml`, `plugin-icon.svg`, `plugin-settings.template.html`, `io/gocd/mcp/**.class`, and `lib/gson-*.jar` (`go-plugin-api` is `compileOnly` and provided by GoCD Server).

---

## Installation in GoCD

Follow the [GoCD Plugin User Guide](https://docs.gocd.org/current/extension_points/plugin_user_guide.html):

1. Copy the JAR to your GoCD Server external plugins directory:
   ```bash
   cp build/libs/gocd-mcp-plugin-1.0.0.jar <gocd-server-dir>/plugins/external/
   ```
   *(Docker / Kubernetes image default path: `/godata/plugins/external/`)*
2. Restart the GoCD Server.
3. Open **Admin → Plugins** and verify **GoCD MCP Server Plugin** (`io.gocd.mcp.plugin`) is loaded.
4. Click the settings gear icon next to the plugin to choose the authentication mode, bind address and read-only setting.
5. Verify liveness:
   ```bash
   curl http://127.0.0.1:8155/health
   ```

> **Note:** Saving settings in GoCD Admin UI takes effect immediately. Changing `read_only`, tokens, URL, or timeout hot-reloads in place without restarting the listener; changing `enabled`, `bind_host`, `bind_port`, or `endpoint_path` cleanly restarts the embedded HTTP server.

---

## Plugin Settings

| Key | Default | Secure | Description |
| --- | --- | --- | --- |
| `enabled` | `true` | No | Start/stop the embedded MCP HTTP server. |
| `bind_host` | `127.0.0.1` | No | Interface to bind (`127.0.0.1` for local/proxy, `0.0.0.0` for remote). External binds require direct PAT mode or a configured MCP secret. |
| `bind_port` | `8155` | No | TCP port for MCP Streamable HTTP + `/health`. |
| `endpoint_path` | `/mcp` | No | HTTP path for MCP Streamable HTTP (`POST`/`GET`/`DELETE`). |
| `auth_mode` | `default` | No | Select `gocd_pat` to authenticate each user with their own GoCD PAT. |
| `mcp_auth_token` | *(empty)* | **Yes** | In default mode, required for non-loopback binds or a stored PAT. Leave empty in direct PAT mode. |
| `gocd_server_url` | *(auto)* | No | Optional GoCD base URL override (e.g. `http://127.0.0.1:8153/go`). Defaults to GoCD `server-info` `site_url` / `secure_site_url` or `http://127.0.0.1:8153/go`. |
| `gocd_api_token` | *(empty)* | **Yes** | Shared PAT in default mode. Leave empty in direct PAT mode. |
| `allow_token_passthrough` | `true` | No | Default mode only. Allow per-request GoCD PAT override via `X-GoCD-Token` (or `Authorization: Bearer` when `mcp_auth_token` is unset). |
| `read_only` | `true` | No | Set to `false` to enable write operations. When `true`, hides and blocks all mutating tools (`schedule`, `pause`, `unpause`, `unlock`, `run_stage`, `cancel_stage`, `rerun`, `update_agent`, `trigger_config_repo_update`). |
| `max_event_history` | `200` | No | Ring buffer capacity per notification stream (`10`–`10000`). |
| `request_timeout_seconds` | `30` | No | Timeout for GoCD REST API requests (`5`–`300`). |
| `allowed_origins` | *(empty)* | No | Comma-separated browser origins allowed to call `/mcp` (e.g. `https://app.example.com`). Requests with any other `Origin` header get `403`. Clients that send no `Origin` header, such as CLIs, are unaffected. |

### Security Model

GoCD does not sandbox plugins: this plugin runs inside the GoCD Server JVM with the server's privileges and opens its own port. Install it only if you trust the code, and prefer a GoCD PAT from a user with minimal permissions.

### Individual GoCD PAT authentication

1. Enable authentication on GoCD. Configure a trusted, direct GoCD URL that accepts Bearer tokens without redirects. Use HTTPS for remote connections and forward the Authorization header unchanged.
2. In Admin → Plugins → Settings select **Individual GoCD PAT** (`auth_mode=gocd_pat`). Clear both stored tokens in the same save. Leave `read_only=true` unless operations are required.
3. Each user [generates a personal token](https://docs.gocd.org/current/configuration/access_tokens.html) and sends only `Authorization: Bearer <PAT>` on every MCP request, including SSE GET. Store secrets in the client's secret manager. The plugin rejects additional `X-GoCD-Token` or `X-MCP-Token` headers.

Any enabled GoCD user with a valid PAT who can reach the endpoint can connect. Restrict network access if only a subset of users should reach MCP. The plugin verifies [the current user](https://api.gocd.org/current/#get-current-user) for every MCP POST, GET and DELETE. It binds sessions to the returned login and uses the same PAT for GoCD calls. CORS preflight and the separate health probe remain unauthenticated.

Open streams recheck the account before each batch and roughly every 25 seconds while idle. Authentication failures close the stream. An unavailable or malformed identity response returns HTTP 503 for new requests. Changing authentication modes invalidates sessions.

### Event visibility and session lifetime

Event tools, resource reads and subscriptions require a GoCD PAT. The plugin checks pipeline names against the GoCD dashboard and agent UUIDs against the agents API on each read. Missing or unrecognized identifiers are excluded. The configured GoCD URL must point to the instance producing the notifications.

In default mode, for per-user permissions leave `gocd_api_token` empty, enable passthrough and send `X-GoCD-Token` on both POST and SSE GET. A shared default PAT gives every MCP client that omits its own PAT the permissions of that shared account.

SSE batches changes every 500 ms and checks each affected resource against GoCD using the stream's PAT. Bursts above 1024 distinct identifiers per resource per batch can drop update hints. Read the resource again after reconnecting. Changing either configured token, passthrough, allowed origins or the effective GoCD URL closes sessions and streams. Clients must initialize again.

**Upgrade note** — Event IDs are opaque UUID strings. Global event counters are no longer returned by the event tool, server info or health endpoint.

### Authentication precedence in default mode

1. **MCP Endpoint Access**: If `mcp_auth_token` is set, every `/mcp` call must supply it via `Authorization: Bearer <mcp_auth_token>` or `X-MCP-Token: <mcp_auth_token>`. Without this secret, external binds fail and loopback requests with a stored PAT return HTTP 401.
2. **GoCD API Token Resolution** (when calling GoCD REST endpoints):
   - `X-GoCD-Token` request header (if `allow_token_passthrough=true`)
   - `Authorization: Bearer <token>` request header (if `allow_token_passthrough=true` AND `mcp_auth_token` is not set)
   - Configured `gocd_api_token` from Plugin Settings
   - Anonymous (if GoCD Server has authentication disabled)

---

## Nginx Reverse Proxy

Keep the plugin bound to `127.0.0.1:8155` (default) and expose `/mcp` over HTTPS alongside GoCD through Nginx.

> **Important for MCP SSE (`GET /mcp`)**: disable proxy buffering (`proxy_buffering off`) and increase `proxy_read_timeout` so live `notifications/resources/updated` Server-Sent Events stream immediately and are not closed after Nginx's default 60s timeout.

```nginx
upstream gocd_server {
    server 127.0.0.1:8153;
    keepalive 16;
}

upstream gocd_mcp {
    server 127.0.0.1:8155;
    keepalive 16;
}

server {
    listen 443 ssl http2;
    server_name gocd.example.com;

    ssl_certificate     /etc/nginx/certs/gocd.example.com.crt;
    ssl_certificate_key /etc/nginx/certs/gocd.example.com.key;

    # GoCD Web UI & REST API
    location / {
        proxy_pass http://gocd_server;
        proxy_http_version 1.1;
        proxy_set_header Host $host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;
        proxy_set_header Connection "";
    }

    # GoCD MCP Streamable HTTP endpoint (POST JSON-RPC, GET SSE, DELETE session)
    location = /mcp {
        proxy_pass http://gocd_mcp/mcp;
        proxy_http_version 1.1;
        proxy_pass_request_headers on;

        proxy_set_header Host $host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;
        proxy_set_header Connection "";

        # Required for SSE streaming (GET /mcp)
        proxy_buffering off;
        proxy_cache off;
        chunked_transfer_encoding on;
        proxy_read_timeout 3600s;
        proxy_send_timeout 3600s;

        # Matches plugin 2 MiB JSON-RPC body limit
        client_max_body_size 2m;

        # Optional: restrict to internal/VPN CIDRs
        # allow 10.0.0.0/8;
        # deny all;
    }

    # Optional: internal health probe
    location = /mcp/health {
        allow 127.0.0.1;
        allow 10.0.0.0/8;
        deny all;

        proxy_pass http://gocd_mcp/health;
        proxy_http_version 1.1;
        proxy_set_header Connection "";
    }
}
```

Recommended GoCD Plugin Settings when running behind Nginx:

- **GoCD directly on host**: `bind_host`: `127.0.0.1`
- **GoCD in Docker** *(with Nginx on host or another container)*: `bind_host`: `0.0.0.0` and bind the published Docker port to host loopback (`ports: ["127.0.0.1:8155:8155"]`). Keeping `127.0.0.1` inside a Docker container causes `Connection reset by peer` / `502 Bad Gateway` through `docker-proxy`.
- `bind_port`: `8155`
- `endpoint_path`: `/mcp`
- `gocd_server_url`: `http://127.0.0.1:8153/go` *(local loopback inside the GoCD server/container — avoids hairpinning back through TLS/Nginx)*
- Use `auth_mode=gocd_pat` with both secrets empty, or configure a strong random `mcp_auth_token` in default mode.

---

## Connecting an MCP Client

### Individual PAT mode (Streamable HTTP)

```json
{
  "mcpServers": {
    "gocd": {
      "url": "https://gocd.example.com/mcp",
      "headers": { "Authorization": "Bearer YOUR_PERSONAL_GOCD_PAT" }
    }
  }
}
```

### Default mode (Streamable HTTP)

```json
{
  "mcpServers": {
    "gocd": {
      "url": "http://127.0.0.1:8155/mcp",
      "headers": {
        "Authorization": "Bearer YOUR_MCP_AUTH_TOKEN",
        "X-GoCD-Token": "OPTIONAL_PER_USER_GOCD_PAT"
      }
    }
  }
}
```

### Quick `curl` Smoke Test

For direct PAT mode, substitute your own GoCD PAT for `YOUR_MCP_AUTH_TOKEN`.

```bash
# 1. Initialize MCP session
curl -i -X POST http://127.0.0.1:8155/mcp \
  -H 'Authorization: Bearer YOUR_MCP_AUTH_TOKEN' \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","clientInfo":{"name":"curl","version":"1.0"}}}'

# 2. List tools (use Mcp-Session-Id from step 1)
curl -X POST http://127.0.0.1:8155/mcp \
  -H 'Authorization: Bearer YOUR_MCP_AUTH_TOKEN' \
  -H 'Content-Type: application/json' \
  -H 'Mcp-Session-Id: <SESSION_ID>' \
  -d '{"jsonrpc":"2.0","id":2,"method":"tools/list"}'
```

---

## Agent Skills

`skills/` holds four procedural skills for the Pi coding agent. Pi exposes only MCP tools and resources (not MCP prompts), so the step-by-step procedures live in skills. The skill bodies are written in English; each `description` carries the trigger phrases in English plus a few Romanian ones, so the skill loads for users of either language.

| Skill | Use it when | Main tools |
| --- | --- | --- |
| `gocd-diagnose-failure` | A pipeline/build is red and the user wants the cause (failing job, log error, suspect commit). | `gocd_list_pipelines` → `gocd_get_pipeline_instance` → `gocd_get_stage_instance` → `gocd_get_job_console_log` → `gocd_compare_pipelines` |
| `gocd-run-and-watch` | Start a pipeline, rerun failed jobs or run a stage, then follow it to the final state. Also pause/unpause/unlock/cancel. | `gocd_get_pipeline_status` → `gocd_schedule_pipeline` / `gocd_rerun_failed_jobs` → `gocd_get_pipeline_history`, `gocd_list_recent_events` |
| `gocd-health-report` | Quick operational overview: failing pipelines, lost/missing/disabled agents, server health messages, recent events. | `gocd_server_info`, `gocd_list_pipelines(only_failing)`, `gocd_list_agents`, `gocd_list_recent_events` |
| `gocd-mcp-plugin-ops` | Install/upgrade the plugin, configure Nginx, or debug 502 / 401 / connection reset on port 8155. | build, `plugins/external`, plugin settings, `curl /health`, `initialize` smoke test |

### Set up

```bash
# 1. Register the GoCD MCP server in Pi. Keep the token in an env var, never in chat.
export GOCD_MCP_TOKEN='<your personal GoCD PAT in direct mode or the shared MCP secret in default mode>'
pi mcp add gocd --url https://gocd.example.com/mcp --bearer-token-env-var GOCD_MCP_TOKEN

# 2. Install the skills into Pi's global skills directory (available in every project)
./scripts/install-skills.sh
```

The repository copy under `skills/` is the source of truth. After editing a `SKILL.md`, run `./scripts/install-skills.sh` again (set `PI_SKILLS_DIR` to install somewhere other than `~/.pi/agent/pi-hermes-memory/skills`).

Mutating tools (`schedule`, `rerun`, `run_stage`, `cancel`, `pause`, `unpause`, `update_agent`) always require an explicit confirmation in the conversation; the skills enforce it.

---

## Exposed MCP Capabilities

### Read-Only Tools (18)

| Tool | Description |
| --- | --- |
| `gocd_server_info` | GoCD version, server info, health status, server health messages, and plugin status. |
| `gocd_list_recent_events` | Real-time `stage-status` and `agent-status` notifications pushed directly by GoCD Server. |
| `gocd_list_pipelines` | Pipeline groups and latest build states (`group`, `search`, `only_failing`, `compact` filters). |
| `gocd_get_pipeline_status` | Pause, lock, and schedulable status of a pipeline. |
| `gocd_get_pipeline_history` | Paginated run history of a pipeline (`after`, `before`, `page_size`). |
| `gocd_get_pipeline_instance` | Detailed pipeline run (build cause, stages, jobs). |
| `gocd_compare_pipelines` | Diff commits/material changes between two pipeline counters. |
| `gocd_get_pipeline_config` | Full pipeline configuration (materials, stages, jobs, tasks, parameters). |
| `gocd_get_stage_instance` | Stage run details and jobs. |
| `gocd_get_stage_history` | Historical runs of a stage. |
| `gocd_get_job_instance` | Job state, result, assigned agent, and transitions. |
| `gocd_get_job_history` | Historical runs of a job. |
| `gocd_get_job_console_log` | Fetch `cruise-output/console.log` with `grep`, `tail_lines`, and `max_chars` limits. |
| `gocd_list_job_artifacts` | List artifacts published by a job. |
| `gocd_list_agents` | List agents (or fetch one by `agent_uuid`) with `state`, `config_state`, `environment` filters. |
| `gocd_list_environments` | List all environments or inspect a single environment. |
| `gocd_list_materials` | List materials or fetch recent modifications for a `fingerprint`. |
| `gocd_list_config_repos` | List GoCD configuration repositories. |

### Write / Operational Tools (9 — hidden & blocked when `read_only=true`)

| Tool | Description |
| --- | --- |
| `gocd_schedule_pipeline` | Trigger a pipeline run (supports `environment_variables`, `materials`, `update_materials_before_scheduling`). |
| `gocd_pause_pipeline` | Pause a pipeline with an optional `pause_cause`. |
| `gocd_unpause_pipeline` | Unpause a paused pipeline. |
| `gocd_unlock_pipeline` | Release a pipeline lock. |
| `gocd_run_stage` | Manually run or re-run a stage on a pipeline counter. |
| `gocd_cancel_stage` | Cancel a running stage instance. |
| `gocd_rerun_failed_jobs` | Rerun failed jobs (or a specific list of `jobs`) in a stage. |
| `gocd_update_agent` | Enable/disable an agent or update its `resources`, `environments`, or `hostname`. |
| `gocd_trigger_config_repo_update` | Trigger immediate sync/parse of a config repository. |

### Resources (with SSE Subscription Support)

- `gocd://server/info` — Server metadata and plugin runtime counters
- `gocd://events/stages` — Real-time GoCD `stage-status` notification buffer *(pushes `notifications/resources/updated` over SSE)*
- `gocd://events/agents` — Real-time GoCD `agent-status` notification buffer *(pushes `notifications/resources/updated` over SSE)*
- `gocd://dashboard` — Compact pipeline dashboard snapshot

### Prompts

- `diagnose_failed_stage` — Step-by-step workflow to diagnose a failing pipeline stage from instance metadata, console logs, and commit diffs.
- `pipeline_health_overview` — Operational report across server health, failing pipelines, agents, and live events.

---

## License

Distributed under the **Apache License, Version 2.0** — the same license as [GoCD](https://github.com/gocd/gocd/blob/master/LICENSE) itself. See [LICENSE](LICENSE) for the full text.

Copyright 2026 Alexandru Chelariu

Unless required by applicable law or agreed to in writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the License for the specific language governing permissions and limitations under the License.

The dependencies bundled in the plugin JAR — [`gson`](https://github.com/google/gson/blob/main/LICENSE) and its transitive dependency `error_prone_annotations` — are also Apache-2.0-licensed. `go-plugin-api` is Apache-2.0 as well and is provided by the GoCD Server at runtime (not bundled).
