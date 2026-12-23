---
name: "gocd-mcp-plugin-ops"
description: "Install, upgrade, configure and troubleshoot the GoCD MCP Server plugin (gocd-mcp-plugin JAR with the embedded MCP Streamable HTTP server on port 8155) and its Nginx reverse proxy. Use for 502 Bad Gateway, 401 Unauthorized, \"Connection reset by peer\" or \"Connection refused\" on port 8155, missing SSE events, plugin icon not showing, or when asked to install or update the plugin: \"install the MCP plugin\", \"nginx for /mcp\", \"MCP token\", \"instalează pluginul MCP\", \"502 pe gocd\"."
version: 2
created: "2026-12-14"
updated: "2026-12-14"
---
## When to Use
Install, upgrade or troubleshoot the GoCD MCP Server plugin (JAR in plugins/external, embedded MCP Streamable HTTP server) or its Nginx reverse proxy. Symptoms: 502 Bad Gateway from nginx, 401 Unauthorized, "Connection reset by peer" or "Connection refused" on port 8155, no SSE events, plugin icon missing, plugin invalid in GoCD Admin, Plugins. Source repository: github.com/chalx/gocd-mcp.

## Procedure
1. Build: in the gocd-mcp repository run `./gradlew clean check jar`. The result `build/libs/gocd-mcp-plugin-<version>.jar` must contain `plugin.xml`, `plugin-icon.svg`, `plugin-settings.template.html`, the classes under `io/gocd/mcp` and `lib/gson-*.jar`.
2. Install: copy the JAR into the external plugins directory (`<gocd-server>/plugins/external`; in Docker or Kubernetes `/godata/plugins/external`) and restart the GoCD server. Adding or replacing a JAR needs a restart; changing settings does not.
3. Check the GoCD UI under Admin, Plugins: the plugin `io.gocd.mcp.plugin` is Valid and shows its icon. Then open Settings: `bind_host`, `bind_port` (8155), `endpoint_path` (/mcp), `auth_mode`, `mcp_auth_token`, `gocd_server_url`, `gocd_api_token`, `read_only` (default `true`), `allowed_origins`.
4. When GoCD runs in Docker: `bind_host` must be `0.0.0.0` inside the container and the port must be published on the host loopback only (`ports: ["127.0.0.1:8155:8155"]`). Check from inside the container: `curl -i http://127.0.0.1:8155/health` must return 200 with JSON.
5. Nginx: `location = /mcp` with `proxy_pass http://127.0.0.1:8155/mcp`, `proxy_http_version 1.1`, `proxy_buffering off`, `proxy_cache off`, `proxy_read_timeout 3600s`, `client_max_body_size 2m`; optionally `location = /mcp/health` restricted to the internal network.
6. Smoke test through nginx: `POST https://<host>/mcp` with `Authorization: Bearer <token>`, `Content-Type: application/json`, `Accept: application/json, text/event-stream` and a JSON-RPC `initialize` message. Expect 200 with a `Mcp-Session-Id` header; then send `tools/list` with that session header.
7. Logs: `<gocd>/logs/plugin-io.gocd.mcp.plugin.log` (MCP server start, settings hot-reload) and `go-server.log` for plugin load errors.

## Pitfalls
- Missing event updates: send the GoCD PAT on both POST and SSE GET. Check the same user’s GoCD dashboard and agent visibility.
- `curl: (56) Recv failure: Connection reset by peer` from the host: docker-proxy accepts the connection but the container listens on 127.0.0.1 only. Fix: `bind_host` = `0.0.0.0`.
- `Connection refused`: the plugin does not listen on that port (disabled, wrong port, invalid plugin).
- `502 Bad Gateway` from nginx: nginx cannot reach the upstream (wrong host or port, port not published, different container network).
- In `gocd_pat` mode, clear both stored tokens. Send only `Authorization: Bearer <personal PAT>`. A 401 or 403 can indicate a revoked token or disabled account. For 503 check the direct GoCD URL and GET /go/api/current_user without redirects.
- In default mode, `401 Unauthorized` with `WWW-Authenticate: Bearer`: `mcp_auth_token` is missing or wrong. It must also be configured in the plugin settings for non-loopback binds or a stored `gocd_api_token`. After rotation, initialize a new session.
- `403 Forbidden` mentioning `allowed_origins`: a browser-based client sent an `Origin` header that is not listed in the `allowed_origins` setting.
- `404 Unknown or expired MCP session`: the session expired or GoCD restarted. The client must send `initialize` again.
- SSE with no events: `proxy_buffering on` or a timeout that is too short. Events arrive only on real stage or agent changes.
- The icon does not appear without a restart: plugin information, including the icon, is loaded at GoCD start.
- Settings apply live, but changing `enabled`, `bind_host`, `bind_port` or `endpoint_path` restarts the embedded MCP server and client sessions expire.
- Rotate individual tokens in Personal Access Tokens. Rotate the shared MCP secret in GoCD Admin, Plugins, Settings and update the MCP clients' configuration. Never paste the token into chat or write it into files in the repository.
- The plugin is a `notification` extension plus an `analytics` companion that only provides the icon. Do not implement `go.plugin-settings.*` in the companion: GoCD accepts a single settings handler per plugin.

## Verification
1. `curl -i http://127.0.0.1:8155/health` (run inside the container when GoCD is in Docker) returns 200 with JSON containing `"status": "ok"`.
2. `initialize` through nginx returns 200 with the `Mcp-Session-Id` and `MCP-Protocol-Version` headers.
3. GoCD Admin, Plugins shows the plugin as Valid, with its icon and no health messages.