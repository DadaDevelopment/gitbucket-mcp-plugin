# Deploy to a GitBucket instance — verified runbook

Compatibility terms used in this document and in `README.md`:

- **Build compatibility** means the GitBucket API used to compile the plugin is available.
- **Reported support** means the plugin's documented compatibility range.
- **Explicit runtime validation** means the plugin was deployed and exercised on that GitBucket version.

The plugin is built against GitBucket 4.47.0, reports support for GitBucket 4.47.0–4.48.0,
and has explicit runtime validation against 4.48.0. GitBucket 4.46.1 has only a historical
validation record and is outside the reported support range.

Tested 2026-12-09 against a local GitBucket 4.48.0 instance (JDK 21).
Full round trip confirmed: build, hot-deploy, MCP handshake, read tool call, write tool call.

## 1. Build
```bash
./gradlew shadowJar
```
Produces `build/libs/gitbucket-mcp-plugin-<version>.jar`.

## 2. Deploy
Drop the jar into the target GitBucket's plugin directory:
```bash
cp build/libs/gitbucket-mcp-plugin-<version>.jar $GITBUCKET_HOME/plugins/
```
GitBucket runs a `PluginWatchThread` that watches that directory and **hot-reloads on file create** —
no GitBucket restart needed. Confirmed in logs:
```
INFO  g.core.plugin.PluginWatchThread - ENTRY_CREATE: gitbucket-mcp-plugin-<version>.jar
INFO  g.core.plugin.PluginWatchThread - Reloading plugins...
INFO  g.core.plugin.PluginRegistry - Initialize gitbucket-mcp-plugin-<version>.jar
INFO  g.core.plugin.PluginWatchThread - Reloading finished.
```
Reload took under 100ms in testing.

## 3. Verify
```bash
curl http://<host>/plugin-mcp/health
# {"status":"ok","protocol":"MCP","transport":"Streamable HTTP"}
```
This unauthenticated endpoint only confirms that the plugin route responds; it does not verify
credentials or MCP tool access. Use HTTPS when connecting over an untrusted network.

MCP JSON-RPC handshake (Basic auth; curl prompts for the password):
```bash
curl -u <user> -H "Content-Type: application/json" \
  -H "Accept: application/json, text/event-stream" \
  -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2024-11-05","capabilities":{},"clientInfo":{"name":"test","version":"1.0"}}}' \
  http://<host>/plugin-mcp/
```
The `serverInfo.version` value is generated from `version` in `build.gradle`. The response below
shows the current configured version (`0.1.2`):
```json
{"jsonrpc":"2.0","result":{"capabilities":{"tools":{"listChanged":false},"resources":{"subscribe":false,"listChanged":false},"prompts":{"listChanged":false}},"serverInfo":{"name":"gitbucket-mcp-plugin","version":"0.1.2"},"protocolVersion":"2024-11-05"},"id":1}
```

The GitBucket plugin version history also drives Solidbase migrations. Keep previously released
versions in `Plugin.scala` and append each new build version so existing installations can upgrade.
When a release has no schema changes, its version entry can have no migration steps.

The current `tools/list` response should include all 19 tools, including
`update_issue_custom_fields`. The historical GitBucket 4.46.1 validation above confirmed a read
(`list_repositories`) and a write (`create_issue`) against a test repository; it did not exercise
custom-field updates.

## 4. Verify issue custom-field updates

The target repository must have user-defined custom fields enabled for issues. Replace the example
field names with names configured in that repository. Values are sent as strings and checked against
the field type and constraints. Only supplied fields are updated; the response includes all
configured field values for the issue.

```bash
curl -u <user> -H "Content-Type: application/json" \
  -d '{"jsonrpc":"2.0","method":"tools/call","params":{"name":"update_issue_custom_fields","arguments":{"owner":"<owner>","repo":"<repo>","issue_number":42,"custom_fields":{"Status":"In Progress","Agent / Type":"assistant"}}},"id":2}' \
  http://<host>/plugin-mcp/
```

An empty string sets a field to an empty value; it does not delete the stored field value. The
returned `custom_fields` object will contain `""` for that field.

## 5. Known gaps / things to check on the target instance
- Auth tested here as HTTP Basic with the GitBucket account's own password (`root:root` only on the
  isolated local test instance). GitBucket's `/api/v3/user/access_tokens` endpoint returned 404 on
  4.46.1; whether a PAT works depends on the target instance's authentication setup.
- GitBucket version compatibility per this plugin's own README: 4.47.0–4.48.0, Java 17 or 21. The
  4.48.0 test instance is inside that range.
- Not tested: TLS termination in front of GitBucket, concurrent multi-plugin interaction beyond the
  bundled gist/emoji/notifications/pages plugins, or behavior under GitBucket's private-repo/LDAP auth
  modes.
