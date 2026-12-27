# gitbucket-mcp-plugin

[![License](https://img.shields.io/badge/license-Apache%202.0-blue)](LICENSE)

## Fork and extensions

This repository is a feature-extended fork of [DadaDevelopment/gitbucket-mcp-plugin](https://github.com/DadaDevelopment/gitbucket-mcp-plugin), maintained by [hide-san-45](https://github.com/hide-san-45). It builds on the original GitBucket MCP plugin with additional features. For the upstream project, see the [original repository](https://github.com/DadaDevelopment/gitbucket-mcp-plugin).

A [GitBucket](https://github.com/gitbucket/gitbucket) plugin that embeds a [Model Context Protocol (MCP)](https://modelcontextprotocol.io/) server directly inside GitBucket. AI coding assistants (Claude, Cursor, VS Code Copilot, etc.) can read and manage your GitBucket repositories, issues, and pull requests over MCP — no separate service or proxy required.

## Features

19 MCP tools covering the most common developer workflows:

### Repository tools

| Tool | Description |
|------|-------------|
| `list_repositories` | List repositories accessible to a user or organization |
| `get_repository` | Get repository metadata, branches, and tags |

### Issue tools

| Tool | Description |
|------|-------------|
| `list_issues` | List issues with custom fields, comments, labels, assignees, milestone, and priority (open / closed / all) |
| `get_issue` | Get all issue fields, including custom fields, comments, and related metadata |
| `create_issue` | Create a new issue |
| `update_issue_custom_fields` | Update one or more custom field values on an issue |
| `close_issue` | Close an issue with an optional comment |
| `reopen_issue` | Reopen a closed issue |
| `add_issue_comment` | Add a comment to an issue |

### Milestone tools

| Tool | Description |
|------|-------------|
| `get_milestone` | Get milestone details, state, due date, and open/closed issue counts |
| `list_milestones` | List repository milestones by state (open / closed / all) |
| `create_milestone` | Create a milestone with an optional description and due date |
| `update_milestone` | Update milestone details or open/close it |

### Pull request tools

| Tool | Description |
|------|-------------|
| `list_pull_requests` | List pull requests (open / closed / all) |
| `get_pull_request` | Get pull request details and comment count |
| `add_pr_comment` | Add a comment to a pull request |
| `close_pull_request` | Close a PR without merging, with an optional comment |
| `reopen_pull_request` | Reopen a closed pull request |
| `get_pr_diff` | List changed files and patches for a pull request |

## Requirements

- **GitBucket**: 4.47.0 – 4.48.0 (reported supported range)
- **Java**: 17 or 21 (required by GitBucket 4.42+)

## Compatibility

- **Build compatibility**: the plugin is compiled against GitBucket 4.47.0.
- **Reported support**: versions 4.47.0 through 4.48.0 are listed as supported.
- **Explicit runtime validation**: GitBucket 4.48.0 was tested on 2026-12-09.

Versions outside the reported support range are not supported, even if build or runtime
compatibility happens to work. See [DEPLOY.md](DEPLOY.md) for the documented validation and
known gaps.

## Installation

### Option A — Download a release JAR

1. Go to [Releases](https://github.com/hide-san-45/gitbucket-mcp-plugin/releases) and download the latest `.jar`.
2. Copy it to your GitBucket plugins directory:
   ```bash
   cp gitbucket-mcp-plugin-*.jar $GITBUCKET_HOME/plugins/
   ```
3. Restart GitBucket.

### Option B — Build from source

```bash
git clone https://github.com/hide-san-45/gitbucket-mcp-plugin.git
cd gitbucket-mcp-plugin
./gradlew shadowJar
cp build/libs/gitbucket-mcp-plugin-*.jar $GITBUCKET_HOME/plugins/
```

Restart GitBucket.

## MCP Endpoint

Once installed, the plugin exposes:

| Endpoint | Purpose |
|----------|---------|
| `POST http://<host>/plugin-mcp/` | MCP JSON-RPC (Streamable HTTP transport) |
| `GET  http://<host>/plugin-mcp/` | Streamable HTTP SSE capability check; returns `405` because server-to-client SSE streams are not provided |
| `DELETE http://<host>/plugin-mcp/` | Terminate an established MCP session |
| `GET  http://<host>/plugin-mcp/health` | Unauthenticated plugin liveness check |
| `GET  http://<host>/plugin-mcp/sse` | Legacy SSE endpoint discovery event; clients POST requests to the URL in the event |

MCP requests use **HTTP Basic Auth** with credentials accepted by your GitBucket instance.
Basic authentication only Base64-encodes credentials; it does not encrypt them. Use HTTPS for
connections beyond a trusted local machine, and use an account with only the repository permissions
it needs. The health endpoint does not require authentication and only confirms that the plugin
route is responding; it does not verify credentials, repository access, or MCP tool execution.

## MCP Client Configuration

For each client below, replace the example host and set the `GITBUCKET_MCP_BASIC_AUTH` environment
variable to the Base64 encoding of `username:password` (or another credential accepted by your
GitBucket authentication setup). Keep this value private: do not commit it or a populated
`Authorization` header to a shared configuration file. Generate the value without putting the
password in shell history:

```bash
python3 -c 'import base64, getpass; user = input("GitBucket username: "); password = getpass.getpass("GitBucket password: "); print(base64.b64encode(f"{user}:{password}".encode()).decode())'
```

Configure the environment variable in the environment from which the client is launched. The
printed value is still a credential; handle it as a secret. Do not use a plain `http://` URL over an
untrusted network.

### Claude Code

Add to `~/.claude.json` or your project's `.mcp.json`:

```json
{
  "mcpServers": {
    "gitbucket": {
      "type": "http",
      "url": "http://localhost:8080/plugin-mcp/",
      "headers": {
        "Authorization": "Basic ${GITBUCKET_MCP_BASIC_AUTH}"
      }
    }
  }
}
```

Claude Code supports `${NAME}` environment-variable expansion in MCP JSON. Keep credentials out of
shared project files. See the [Claude Code MCP documentation](https://code.claude.com/docs/en/mcp)
for configuration scopes and current setup options.

### Cursor

Create `.cursor/mcp.json` in the project or `~/.cursor/mcp.json` for a user-level configuration:

```json
{
  "mcpServers": {
    "gitbucket": {
      "url": "http://localhost:8080/plugin-mcp/",
      "headers": {
        "Authorization": "Basic ${env:GITBUCKET_MCP_BASIC_AUTH}"
      }
    }
  }
}
```

Cursor resolves `${env:NAME}` from the environment of the client. Avoid committing a
project-level configuration that contains a literal credential. See the
[Cursor MCP documentation](https://docs.cursor.com/context/mcp) for current setup options.

### VS Code with GitHub Copilot

Add the server from **Chat: Open Customizations** → **MCP Servers** and choose **HTTP**, or add it
to the Copilot user configuration at `~/.copilot/mcp-config.json` (or
`$COPILOT_HOME/mcp-config.json`):

```json
{
  "mcpServers": {
    "gitbucket": {
      "type": "http",
      "url": "http://localhost:8080/plugin-mcp/",
      "headers": {
        "Authorization": "Basic ${GITBUCKET_MCP_BASIC_AUTH}"
      }
    }
  }
}
```

VS Code and GitHub Copilot resolve the braced `${NAME}` form in HTTP header values. Do not use
`${env:NAME}` or bare `$NAME` in the native Copilot configuration: `${env:NAME}` is for the separate
Cursor configuration above, and bare `$NAME` is treated as literal text.

Set `GITBUCKET_MCP_BASIC_AUTH` in the environment of the host that runs or connects to the server.
For local VS Code, restart VS Code after changing the variable. For a remote session or container,
set it in the remote host or container rather than only on the local machine. A workspace-root
`.mcp.json` is supported, but do not commit a literal credential in it. The deprecated
`.vscode/mcp.json` format is not the native configuration for GitHub Copilot. See the
[VS Code MCP documentation](https://code.visualstudio.com/docs/agent-customization/mcp-servers)
and [MCP configuration reference](https://code.visualstudio.com/docs/agents/reference/mcp-configuration)
for configuration scope and setup details.

### Manual testing with curl

```bash
# List all tools
# curl prompts for the password when only the username is provided.
curl -s -u root \
  -H "Content-Type: application/json" \
  -d '{"jsonrpc":"2.0","method":"tools/list","id":1}' \
  http://localhost:8080/plugin-mcp/

# List issues in a repository
curl -s -u root \
  -H "Content-Type: application/json" \
  -d '{"jsonrpc":"2.0","method":"tools/call","params":{"name":"list_issues","arguments":{"owner":"root","repo":"myrepo","state":"open"}},"id":2}' \
  http://localhost:8080/plugin-mcp/

# Update custom fields on an issue
curl -s -u root \
  -H "Content-Type: application/json" \
  -d '{"jsonrpc":"2.0","method":"tools/call","params":{"name":"update_issue_custom_fields","arguments":{"owner":"root","repo":"myrepo","issue_number":42,"custom_fields":{"Status":"In Progress","Agent / Type":"assistant"}}},"id":3}' \
  http://localhost:8080/plugin-mcp/
```

Replace `root` with your GitBucket username. These examples use localhost; use HTTPS when connecting
over an untrusted network.

After a successful `initialize` request, the server returns `Mcp-Session-Id`. Send that header on
later JSON-RPC requests and notifications. Requests with a missing, unknown, or expired session ID
are rejected. Inactivity expires sessions after 30 minutes. The server supports client-initiated
termination with `DELETE` and the session header:

```bash
curl -i -s -u root \
  -H "Content-Type: application/json" \
  -H "Accept: application/json, text/event-stream" \
  -d '{"jsonrpc":"2.0","method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"curl","version":"1"}},"id":1}' \
  http://localhost:8080/plugin-mcp/

curl -i -s -u root \
  -X DELETE \
  -H "Mcp-Session-Id: <session-id-from-initialize>" \
  http://localhost:8080/plugin-mcp/
```

Replace the example field names with custom fields configured for the repository and enabled for
issues. Values must be strings; numeric, date, and enum fields are checked against their configured
types and constraints. Only fields present in `custom_fields` are updated, and the response returns
the current values of all configured fields for the issue. An empty string stores an empty value
(it does not remove the field); `get_issue` will return that value as `""`.

### Manual testing with MCP Inspector

```bash
npx @modelcontextprotocol/inspector \
  --transport http \
  --url http://localhost:8080/plugin-mcp/ \
  --header "Authorization: Basic ${GITBUCKET_MCP_BASIC_AUTH}"
```

Set `GITBUCKET_MCP_BASIC_AUTH` as described above before launching the Inspector. Its command-line
header contains the credential, so use it only in a trusted local environment.

## GitBucket Version Compatibility

| GitBucket | Status | Notes |
|-----------|--------|-------|
| 4.48.0 | ✅ Supported, runtime-tested | Tested on 2026-12-09 |
| 4.47.0 | ✅ Supported | Build target; runtime compatibility not explicitly validated |
| 4.46.1 | ⚠️ Historical validation only | Outside the reported support range; read/write behavior was validated historically |
| < 4.47.0 | ❌ Not supported | Unsupported by this release |

## Development

### Build

```bash
./gradlew shadowJar       # produces build/libs/gitbucket-mcp-plugin-*.jar
```

### Unit tests

```bash
./gradlew test
```

Unit tests cover JSON-RPC protocol parsing, tool registration, schema validation, argument parsing,
milestone serialization, and custom-field update execution. The custom-field execution tests verify
multiple updates, preservation of unspecified fields, updated response values, and that invalid
fields are rejected before any write.

### Integration tests

Requires a running GitBucket instance with the plugin installed:

```bash
./gradlew shadowJar
cp build/libs/gitbucket-mcp-plugin-*.jar $GITBUCKET_HOME/plugins/
# start GitBucket...
python3 scripts/integration_test.py --host localhost --port 8080 --user root --password root
```

The script creates a temporary repository and issue custom fields, verifies tool registration,
exercises the available integration flows (including a multi-field custom-field update whose
persisted values are checked through `get_issue`), and reports a pass/fail summary. It deletes the
temporary repository after the run, so the configured GitBucket user must be able to create and
delete repositories.

### Boundary value specification

The MCP integration API defines the following boundary values:

| Parameter or value | Boundary | Behavior |
|---|---|---|
| `list_issues.limit` / `list_pull_requests.limit` | Default `30`; minimum `1`; maximum `100` | A value from `1` through `100` is used. Values above `100` are capped at `100`; `0`, negative values, or non-integer values are rejected. |
| Resource `number` / `issue_number` | Minimum `1` | Issue, pull request, and milestone numbers must be positive integers. |
| Custom-field string value | Minimum `0`; maximum `200` characters | An empty string clears/stores an empty value. Values of `1` through `200` characters are accepted; values above `200` characters are rejected. |
| Milestone title | Minimum `1` non-whitespace character | Empty or whitespace-only titles are rejected. |
| Milestone `due_date` | ISO-8601 date or timestamp | `YYYY-MM-DD` and ISO-8601 timestamps are accepted; malformed values are rejected. An empty string clears the date. |
| Issue/PR/milestone state | Enumerated values | Issue and PR states are `open`, `closed`, or `all` where supported. Milestone update state is `open` or `closed`. |

The integration suite tests the lower and upper boundaries, the first value outside the limits,
empty values, and positive/invalid resource numbers.

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md).

## License

Apache 2.0 — see [LICENSE](LICENSE).
