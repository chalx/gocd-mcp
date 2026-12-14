---
name: "gocd-mcp-plugin-ops"
description: "Install, upgrade, configure and troubleshoot the GoCD MCP Server plugin (gocd-mcp-plugin JAR with the embedded MCP Streamable HTTP server on port 8155) and its Nginx reverse proxy. Use for 502 Bad Gateway, 401 Unauthorized, \"Connection reset by peer\" or \"Connection refused\" on port 8155, missing SSE events, plugin icon not showing, or when asked to install or update the plugin: \"instalează pluginul MCP\", \"nginx pentru /mcp\", \"502 pe gocd\", \"MCP token\"."
version: 1
created: "2026-12-14"
updated: "2026-12-14"
---
## When to Use
Install, upgrade or troubleshoot the GoCD MCP Server plugin (JAR in plugins/external, embedded MCP Streamable HTTP server) or its Nginx reverse proxy. Symptoms: 502 Bad Gateway from nginx, 401 Unauthorized, "Connection reset by peer" or "Connection refused" on port 8155, no SSE events, plugin icon missing, plugin invalid in GoCD Admin, Plugins. Source repository: github.com/chalx/gocd-mcp.

## Procedure
1. Build: în repo-ul gocd-mcp rulează `./gradlew clean check jar`. Rezultatul `build/libs/gocd-mcp-plugin-<version>.jar` trebuie să conțină `plugin.xml`, `plugin-icon.svg`, `plugin-settings.template.html`, clasele din `io/gocd/mcp` și `lib/gson-*.jar`.
2. Instalare: copiază JAR-ul în directorul de plugin-uri externe (`<gocd-server>/plugins/external`; în Docker sau Kubernetes `/godata/plugins/external`) și repornește GoCD Server. Adăugarea sau înlocuirea JAR-ului cere restart; schimbarea setărilor nu.
3. Verifică în GoCD UI, Admin, Plugins: pluginul `io.gocd.mcp.plugin` e Valid și are icon. Apoi în Settings: `bind_host`, `bind_port` (8155), `endpoint_path` (/mcp), `mcp_auth_token`, `gocd_server_url`, `gocd_api_token`.
4. Dacă GoCD rulează în Docker: `bind_host` trebuie să fie `0.0.0.0` în container, iar portul publicat doar pe loopback-ul hostului (`ports: ["127.0.0.1:8155:8155"]`). Verifică din container: `curl -i http://127.0.0.1:8155/health` trebuie să dea 200 cu JSON.
5. Nginx: `location = /mcp` cu `proxy_pass http://127.0.0.1:8155/mcp`, `proxy_http_version 1.1`, `proxy_buffering off`, `proxy_cache off`, `proxy_read_timeout 3600s`, `client_max_body_size 2m`; opțional `location = /mcp/health` restricționat la rețeaua internă.
6. Smoke test prin nginx: `POST https://<host>/mcp` cu `Authorization: Bearer <token>`, `Content-Type: application/json`, `Accept: application/json, text/event-stream` și un mesaj `initialize` JSON-RPC. Răspunsul trebuie să fie 200 cu header `Mcp-Session-Id`; apoi `tools/list` cu acel header de sesiune.
7. Loguri: `<gocd>/logs/plugin-io.gocd.mcp.plugin.log` (pornirea serverului MCP, hot-reload de setări) și `go-server.log` pentru erori de încărcare a pluginului.

## Pitfalls
- `curl: (56) Recv failure: Connection reset by peer` de pe host = docker-proxy acceptă conexiunea, dar containerul ascultă doar pe 127.0.0.1. Soluție: `bind_host` = `0.0.0.0`.
- `Connection refused` = pluginul nu ascultă pe portul respectiv: e dezactivat, port greșit sau plugin invalid.
- `502 Bad Gateway` din nginx = nginx nu ajunge la upstream: host sau port greșit, port nepublicat, rețea de container diferită.
- `401 Unauthorized` cu `WWW-Authenticate: Bearer` = lipsește sau e greșit `mcp_auth_token`. Pluginul funcționează.
- `404 Unknown or expired MCP session` = sesiunea a expirat sau GoCD a repornit. Clientul trebuie să trimită din nou `initialize`.
- SSE fără evenimente = `proxy_buffering on` sau timeout prea scurt. Evenimentele vin doar la schimbări reale de stage sau agent.
- Icon-ul nu apare fără restart: informațiile pluginului, inclusiv icon-ul, se încarcă la pornirea GoCD.
- Setările se aplică live, dar schimbarea `enabled`, `bind_host`, `bind_port` sau `endpoint_path` repornește serverul MCP intern și sesiunile clienților expiră.
- Rotește token-ul din GoCD Admin, Plugins, Settings și actualizează configurația clienților MCP. Nu lipi token-ul în chat și nu-l scrie în fișiere din repo.
- Pluginul e extensie `notification` plus un companion `analytics` doar pentru icon. Nu implementa `go.plugin-settings.*` în companion: GoCD acceptă un singur handler de setări per plugin.

## Verification
1. `curl -i http://127.0.0.1:8155/health` (rulat în container, dacă GoCD e în Docker) întoarce 200 cu JSON care conține `"status": "ok"`.
2. `initialize` prin nginx întoarce 200 cu header-ele `Mcp-Session-Id` și `MCP-Protocol-Version`.
3. GoCD Admin, Plugins arată pluginul Valid, cu icon și fără mesaje de sănătate.