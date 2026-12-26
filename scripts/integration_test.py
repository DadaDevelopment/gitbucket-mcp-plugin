#!/usr/bin/env python3
"""
Integration test suite for gitbucket-mcp-plugin.

Usage:
  python3 integration_test.py [--host HOST] [--port PORT] [--user USER] [--password PASSWORD]

Expects a running GitBucket instance with the plugin deployed.
Fresh GitBucket auto-creates root/root; pass --user/--password to match.
Creates test fixtures then exercises the MCP tools via JSON-RPC HTTP.
"""

import argparse
import json
import sys
import time
import urllib.request
import urllib.parse
import urllib.error
import base64
import uuid
import http.cookiejar
import re
import html

# ── Config ────────────────────────────────────────────────────────────────────

DEFAULT_HOST = "localhost"
DEFAULT_PORT = 8080
DEFAULT_USER = "root"
DEFAULT_PASSWORD = "root"

GITBUCKET_VERSIONS = None  # filled in from args
PASSED = []
FAILED = []
FIXTURE_ISSUE_BODY = "This is the issue body created by the integration test suite."
INITIAL_CUSTOM_FIELDS = {
    "agent": "planner",
    "status": "open",
    "priority": "medium",
}
EXPECTED_ISSUE_COMMENT_BODIES = (
    "Integration test comment one",
    "Integration test comment two",
)

# ── HTTP helpers ──────────────────────────────────────────────────────────────


def basic_auth(user: str, password: str) -> str:
    return "Basic " + base64.b64encode(f"{user}:{password}".encode()).decode()


def http_post(
    url: str,
    data: dict | str,
    headers: dict = None,
    auth: str = None,
    opener=None,
) -> tuple[int, str]:
    if isinstance(data, dict):
        body = urllib.parse.urlencode(data).encode()
        content_type = "application/x-www-form-urlencoded"
    else:
        body = data.encode() if isinstance(data, str) else data
        content_type = "application/json"

    req = urllib.request.Request(url, data=body, method="POST")
    req.add_header("Content-Type", content_type)
    if auth:
        req.add_header("Authorization", auth)
    if headers:
        for k, v in headers.items():
            req.add_header(k, v)

    try:
        with (opener.open(req) if opener else urllib.request.urlopen(req)) as resp:
            return resp.status, resp.read().decode()
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode()
    except urllib.error.URLError as e:
        return 0, str(e)


def http_get(url: str, auth: str = None, opener=None) -> tuple[int, str]:
    req = urllib.request.Request(url)
    if auth:
        req.add_header("Authorization", auth)
    try:
        with (opener.open(req) if opener else urllib.request.urlopen(req)) as resp:
            return resp.status, resp.read().decode()
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode()
    except urllib.error.URLError as e:
        return 0, str(e)


# ── GitBucket setup ───────────────────────────────────────────────────────────


def wait_for_gitbucket(base_url: str, user: str, password: str, timeout: int = 120) -> bool:
    """Wait until GitBucket's API accepts authentication.

    Fresh GitBucket auto-creates root/root with no install wizard.
    We poll /api/v3/user until we get a 200 (auth works) rather than
    accepting any HTTP response, which would race the DB initialisation.
    """
    print(f"  Waiting for GitBucket at {base_url} ...")
    auth = basic_auth(user, password)
    deadline = time.time() + timeout
    while time.time() < deadline:
        try:
            code, _ = http_get(f"{base_url}/api/v3/user", auth=auth)
            if code == 200:
                print("  GitBucket is up and authenticated.")
                return True
        except Exception:
            pass
        time.sleep(3)
    print("  ERROR: GitBucket did not become ready within timeout.")
    return False


def api_post(base_url: str, path: str, payload: dict, auth: str) -> tuple[int, object]:
    code, body = http_post(
        f"{base_url}/api/v3{path}",
        json.dumps(payload),
        auth=auth,
    )
    try:
        return code, json.loads(body)
    except Exception:
        return code, body


def api_get(base_url: str, path: str, auth: str) -> tuple[int, object]:
    code, body = http_get(f"{base_url}/api/v3{path}", auth=auth)
    try:
        return code, json.loads(body)
    except Exception:
        return code, body


def api_put(base_url: str, path: str, payload: dict, auth: str) -> tuple[int, object]:
    req = urllib.request.Request(
        f"{base_url}/api/v3{path}",
        data=json.dumps(payload).encode(),
        method="PUT",
        headers={
            "Content-Type": "application/json",
            "Authorization": auth,
        },
    )
    try:
        with urllib.request.urlopen(req) as resp:
            body = resp.read().decode()
            try:
                return resp.status, json.loads(body)
            except Exception:
                return resp.status, body
    except urllib.error.HTTPError as e:
        body = e.read().decode()
        try:
            return e.code, json.loads(body)
        except Exception:
            return e.code, body


def gitbucket_web_session(base_url: str, user: str, password: str):
    cookies = http.cookiejar.CookieJar()
    opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(cookies))
    code, signin_body = http_get(f"{base_url}/signin", opener=opener)
    if code != 200:
        raise RuntimeError(f"Failed to load GitBucket sign-in page: HTTP {code}")
    csrf_token = find_gitbucket_csrf_token(signin_body)
    form = {
        "userName": user,
        "password": password,
        "hash": "",
    }
    if csrf_token is not None:
        form["org.scalatra.CsrfTokenSupport.key"] = csrf_token
    code, body = http_post(f"{base_url}/signin", form, opener=opener)
    if not 200 <= code < 300:
        raise RuntimeError(f"GitBucket web sign-in failed: HTTP {code}: {body[:200]}")
    return opener


def find_gitbucket_csrf_token(page_body: str) -> str | None:
    for meta_tag in re.findall(r"<meta[^>]+>", page_body, flags=re.IGNORECASE):
        name_match = re.search(r'name=["\']([^"\']+)["\']', meta_tag, flags=re.IGNORECASE)
        content_match = re.search(r'content=["\']([^"\']+)["\']', meta_tag, flags=re.IGNORECASE)
        if name_match and content_match and name_match.group(1) == "csrf-token":
            return html.unescape(content_match.group(1))

    for input_tag in re.findall(r"<input[^>]+>", page_body, flags=re.IGNORECASE):
        name_match = re.search(r'name=["\']([^"\']+)["\']', input_tag, flags=re.IGNORECASE)
        value_match = re.search(r'value=["\']([^"\']*)["\']', input_tag, flags=re.IGNORECASE)
        if (
            name_match
            and value_match
            and name_match.group(1) == "org.scalatra.CsrfTokenSupport.key"
        ):
            return html.unescape(value_match.group(1))
    return None


def gitbucket_web_post(
    base_url: str,
    path: str,
    data: dict,
    opener,
    page_path: str = None,
) -> tuple[int, str]:
    action_url = f"{base_url}{path}"
    page_url = f"{base_url}{page_path or path}"
    code, page_body = http_get(page_url, opener=opener)
    if code != 200:
        return code, page_body

    csrf_token = find_gitbucket_csrf_token(page_body)
    form = dict(data)
    if csrf_token is not None:
        form["org.scalatra.CsrfTokenSupport.key"] = csrf_token
    return http_post(action_url, form, opener=opener)


def cleanup_test_repository(
    base_url: str,
    owner: str,
    repo: str,
    auth: str,
    field_ids: list[int],
    opener,
):
    for field_id in reversed(field_ids):
        code, body = gitbucket_web_post(
            base_url,
            f"/{owner}/{repo}/settings/issues/fields/{field_id}/delete",
            {},
            opener,
            page_path=f"/{owner}/{repo}/settings/issues",
        )
        if code != 200:
            raise RuntimeError(
                f"Failed to delete custom field {field_id} from {repo}: HTTP {code}: {body[:200]}"
            )

    code, body = gitbucket_web_post(
        base_url,
        f"/{owner}/{repo}/settings/delete",
        {},
        opener,
        page_path=f"/{owner}/{repo}/settings",
    )
    if not 200 <= code < 300:
        raise RuntimeError(f"Failed to delete test repository {repo}: HTTP {code}: {body[:200]}")

    code, body = http_get(f"{base_url}/api/v3/repos/{owner}/{repo}", auth=auth)
    if code != 404:
        raise RuntimeError(
            f"Test repository {repo} still exists after cleanup: HTTP {code}: {body[:200]}"
        )


def create_test_fixtures(base_url: str, user: str, password: str, opener) -> dict:
    auth = basic_auth(user, password)
    print("  Creating test fixtures ...")
    repo_name = f"mcp-test-{uuid.uuid4().hex[:12]}"
    private_repo_name = f"mcp-private-{uuid.uuid4().hex[:12]}"
    guest_user = f"mcp_guest_{uuid.uuid4().hex[:8]}"
    guest_password = "mcp-test-password"
    repo_created = False
    private_repo_created = False
    custom_field_ids = []

    try:
        code, guest = api_post(base_url, "/admin/users", {
            "login": guest_user,
            "password": guest_password,
            "email": f"{guest_user}@example.com",
            "fullName": "MCP Integration Guest",
            "isAdmin": False,
            "description": "Read-only integration test account",
            "url": None,
        }, auth)
        if code not in (200, 201):
            raise RuntimeError(f"Failed to create guest user {guest_user}: HTTP {code}: {guest}")

        code, _ = api_post(base_url, "/user/repos", {
            "name": repo_name,
            "description": "Temporary integration test repository",
            "private": False,
            "auto_init": True,
        }, auth)
        if code not in (200, 201):
            raise RuntimeError(f"Failed to create repository {repo_name}: HTTP {code}")
        repo_created = True
        print(f"  Repo {repo_name} created (HTTP {code}).")

        code, _ = api_put(
            base_url,
            f"/repos/{user}/{repo_name}/collaborators/{guest_user}",
            {"permission": "pull"},
            auth,
        )
        if not 200 <= code < 300:
            raise RuntimeError(
                f"Failed to add read-only collaborator {guest_user}: HTTP {code}"
            )

        code, _ = api_post(base_url, "/user/repos", {
            "name": private_repo_name,
            "description": "Private integration test repository",
            "private": True,
            "auto_init": True,
        }, auth)
        if code not in (200, 201):
            raise RuntimeError(f"Failed to create private repository {private_repo_name}: HTTP {code}")
        private_repo_created = True

        for field_name in INITIAL_CUSTOM_FIELDS:
            code, body = gitbucket_web_post(
                base_url,
                f"/{user}/{repo_name}/settings/issues/fields/new",
                {
                    "fieldName": field_name,
                    "fieldType": "string",
                    "constraints": "",
                    "enableForIssues": "true",
                    "enableForPullRequests": "false",
                },
                opener,
                page_path=f"/{user}/{repo_name}/settings/issues",
            )
            field_id_match = re.search(r'id="field-row-(\d+)"', body)
            if code == 200 and field_id_match:
                custom_field_ids.append(int(field_id_match.group(1)))
            if code != 200 or field_name not in body or not field_id_match:
                raise RuntimeError(
                    f"Failed to create issue custom field {field_name}: HTTP {code}: {body[:200]}"
                )

        code, issue = api_post(base_url, f"/repos/{user}/{repo_name}/issues", {
            "title": "Custom-field update integration test",
            "body": FIXTURE_ISSUE_BODY,
        }, auth)
        if code not in (200, 201) or not isinstance(issue.get("number"), int):
            raise RuntimeError(f"Failed to create test issue: HTTP {code}: {issue}")
        issue_number = issue["number"]
        print(f"  Issue #{issue_number} created with custom fields.")

        code, branches = api_get(base_url, f"/repos/{user}/{repo_name}/branches", auth)
        branch_list = branches if code == 200 and isinstance(branches, list) else []
        if not branch_list:
            raise RuntimeError(f"Failed to resolve a branch for pull request fixture: HTTP {code}: {branches}")

        code, repository = api_get(base_url, f"/repos/{user}/{repo_name}", auth)
        default_branch = (
            repository.get("default_branch")
            if code == 200 and isinstance(repository, dict)
            else None
        )
        base_branch = next(
            (branch for branch in branch_list if branch.get("name") == default_branch),
            branch_list[0],
        )
        default_branch = base_branch.get("name")
        base_sha = base_branch.get("commit", {}).get("sha")

        if base_sha:
            head_branch = f"mcp-pr-{uuid.uuid4().hex[:8]}"
            code, ref = api_post(base_url, f"/repos/{user}/{repo_name}/git/refs", {
                "ref": f"refs/heads/{head_branch}",
                "sha": base_sha,
            }, auth)
            if code not in (200, 201):
                raise RuntimeError(f"Failed to create pull request branch: HTTP {code}: {ref}")

            pr_issue_code, pr_issue = api_post(base_url, f"/repos/{user}/{repo_name}/issues", {
                "title": "Pull request target issue",
                "body": "Used to verify issue tools reject pull request numbers",
            }, auth)
            if pr_issue_code not in (200, 201) or not isinstance(pr_issue, dict):
                raise RuntimeError(
                    f"Failed to create pull request target issue: HTTP {pr_issue_code}: {pr_issue}"
                )

            pr_file = f"mcp-pr-{uuid.uuid4().hex[:8]}.txt"
            pr_file_content = base64.b64encode(
                b"This file creates a commit for the integration test pull request."
            ).decode()
            code, file_result = api_put(
                base_url,
                f"/repos/{user}/{repo_name}/contents/{pr_file}",
                {
                    "message": "Add pull request integration test file",
                    "content": pr_file_content,
                    "branch": head_branch,
                },
                auth,
            )
            if code not in (200, 201) or not isinstance(file_result, dict):
                raise RuntimeError(
                    f"Failed to create pull request head commit: HTTP {code}: {file_result}"
                )

            code, pull_request = api_post(base_url, f"/repos/{user}/{repo_name}/pulls", {
                "issue": pr_issue["number"],
                "head": head_branch,
                "base": default_branch,
            }, auth)
            if not isinstance(pull_request, dict):
                raise RuntimeError(
                    f"Failed to create test pull request: HTTP {code}: {pull_request}"
                )
            if code not in (200, 201) or not isinstance(pull_request.get("number"), int):
                raise RuntimeError(f"Failed to create test pull request: HTTP {code}: {pull_request}")
            pull_request_number = pull_request["number"]
            print(f"  Pull request #{pull_request_number} created.")
        else:
            raise RuntimeError("Failed to resolve the default branch SHA for pull request fixture")

        return {
            "repo": repo_name,
            "owner": user,
            "issue": issue_number,
            "pull_request": pull_request_number,
            "issue_body": FIXTURE_ISSUE_BODY,
            "custom_field_ids": custom_field_ids,
            "guest_user": guest_user,
            "guest_password": guest_password,
            "private_repo": private_repo_name,
        }
    except Exception as error:
        if repo_created:
            try:
                cleanup_test_repository(
                    base_url, user, repo_name, auth, custom_field_ids, opener
                )
            except RuntimeError as cleanup_error:
                raise RuntimeError(f"{error}; additionally, {cleanup_error}") from error
        if private_repo_created:
            try:
                cleanup_test_repository(
                    base_url, user, private_repo_name, auth, [], opener
                )
            except RuntimeError as cleanup_error:
                raise RuntimeError(f"{error}; additionally, {cleanup_error}") from error
        raise


# ── MCP client ────────────────────────────────────────────────────────────────


_rpc_id = 0
_mcp_session_id = None
_mcp_protocol_version = None


def mcp_post(
    mcp_url: str,
    auth: str,
    payload: str,
    include_session: bool = True,
) -> tuple[int, str, dict]:
    global _mcp_session_id

    req = urllib.request.Request(
        mcp_url,
        data=payload.encode(),
        method="POST",
        headers={
            "Content-Type": "application/json",
            "Authorization": auth,
        },
    )
    if include_session and _mcp_session_id:
        req.add_header("Mcp-Session-Id", _mcp_session_id)
    if include_session and _mcp_protocol_version:
        req.add_header("MCP-Protocol-Version", _mcp_protocol_version)

    try:
        with urllib.request.urlopen(req) as resp:
            headers = dict(resp.headers.items())
            return resp.status, resp.read().decode(), headers
    except urllib.error.HTTPError as e:
        headers = dict(e.headers.items())
        return e.code, e.read().decode(), headers


def mcp_call(mcp_url: str, auth: str, method: str, params: dict = None) -> dict:
    global _rpc_id, _mcp_session_id, _mcp_protocol_version
    _rpc_id += 1
    payload = json.dumps({
        "jsonrpc": "2.0",
        "method": method,
        "params": params or {},
        "id": _rpc_id,
    })
    is_initialize = method == "initialize"
    code, body, headers = mcp_post(
        mcp_url,
        auth,
        payload,
        include_session=not is_initialize,
    )
    session_id = headers.get("Mcp-Session-Id") or headers.get("mcp-session-id")
    if session_id:
        _mcp_session_id = session_id
    if code != 200:
        try:
            http_error = json.loads(body)
            if isinstance(http_error, dict) and "error" in http_error:
                return http_error
        except Exception:
            pass
        return {"error": {"code": code, "message": body[:200]}}
    try:
        response = json.loads(body)
    except Exception as e:
        return {"error": {"code": -1, "message": str(e)}}
    if is_initialize:
        negotiated = response.get("result", {}).get("protocolVersion")
        if negotiated:
            _mcp_protocol_version = negotiated
    return response


def mcp_notify(mcp_url: str, auth: str, method: str, params: dict = None) -> tuple[int, str]:
    payload = json.dumps({
        "jsonrpc": "2.0",
        "method": method,
        "params": params or {},
    })
    code, body, _ = mcp_post(mcp_url, auth, payload)
    return code, body


def tool_call(mcp_url: str, auth: str, name: str, arguments: dict = None) -> dict:
    return mcp_call(mcp_url, auth, "tools/call", {
        "name": name,
        "arguments": arguments or {},
    })


def extract_json(response: dict) -> dict | None:
    """Extract the parsed JSON from a tools/call MCP response."""
    result = response.get("result")
    if not result:
        return None
    content = result.get("content", [])
    if not content:
        return None
    text = content[0].get("text", "")
    try:
        return json.loads(text)
    except Exception:
        return {"_raw": text}


# ── Test runner ───────────────────────────────────────────────────────────────


def run_test(name: str, fn):
    try:
        fn()
        PASSED.append(name)
        print(f"  PASS  {name}")
    except AssertionError as e:
        FAILED.append(name)
        print(f"  FAIL  {name}: {e}")
    except Exception as e:
        FAILED.append(name)
        print(f"  ERROR {name}: {type(e).__name__}: {e}")


def assert_ok(response: dict, context: str = ""):
    assert "error" not in response, f"JSON-RPC error{' in ' + context if context else ''}: {response.get('error')}"
    assert "result" in response, f"No result{' in ' + context if context else ''}"


def assert_json(response: dict) -> dict:
    assert_ok(response)
    data = extract_json(response)
    assert data is not None, "Empty content in result"
    return data


def assert_authorization_error(response: dict, access: str):
    assert "error" in response, f"Expected authorization error: {response}"
    message = response["error"].get("message", "")
    assert access in message, f"Expected '{access}' authorization error, got: {message}"


# ── Tests ─────────────────────────────────────────────────────────────────────


def run_all_tests(base_url: str, mcp_url: str, auth: str, fixtures: dict):
    owner = fixtures["owner"]
    repo = fixtures["repo"]
    issue_no = fixtures["issue"]
    pull_request_no = fixtures["pull_request"]
    issue_body = fixtures["issue_body"]
    guest_auth = basic_auth(fixtures["guest_user"], fixtures["guest_password"])

    # ── Protocol ──────────────────────────────────────────────────────────────

    def test_initialize():
        resp = mcp_call(mcp_url, auth, "initialize", {
            "protocolVersion": "2025-03-26",
            "capabilities": {},
            "clientInfo": {"name": "integration-test", "version": "0.0.1"},
        })
        assert_ok(resp)
        r = resp["result"]
        assert "capabilities" in r, "Missing capabilities"
        assert r.get("protocolVersion") == "2025-03-26", f"Wrong protocol: {r.get('protocolVersion')}"

        resp = mcp_call(mcp_url, auth, "initialize", {
            "protocolVersion": "2024-11-05",
            "capabilities": {},
            "clientInfo": {"name": "integration-test", "version": "0.0.1"},
        })
        assert_ok(resp)
        assert resp["result"].get("protocolVersion") == "2024-11-05"

        resp = mcp_call(mcp_url, auth, "initialize", {
            "protocolVersion": "2023-01-01",
            "capabilities": {},
            "clientInfo": {"name": "integration-test", "version": "0.0.1"},
        })
        assert_ok(resp)
        assert resp["result"].get("protocolVersion") == "2025-03-26"

        code, _ = mcp_notify(mcp_url, auth, "notifications/initialized", {})
        assert code == 202, f"Initialized notification failed: HTTP {code}"

        resp = mcp_call(mcp_url, auth, "initialize", {
            "capabilities": {},
            "clientInfo": {"name": "integration-test", "version": "0.0.1"},
        })
        assert "error" in resp
        assert resp["error"].get("code") == -32602

    def test_tools_list():
        resp = mcp_call(mcp_url, auth, "tools/list")
        assert_ok(resp)
        tools = resp["result"].get("tools", [])
        names = {t["name"] for t in tools}
        expected = {
            "list_repositories", "get_repository",
            "list_issues", "get_issue", "create_issue", "update_issue_custom_fields",
            "close_issue", "reopen_issue", "add_issue_comment",
            "get_milestone", "list_milestones", "create_milestone", "update_milestone",
            "list_pull_requests", "get_pull_request", "add_pr_comment", "close_pull_request",
            "reopen_pull_request", "get_pr_diff",
        }
        missing = expected - names
        assert not missing, f"Missing tools: {missing}"

    def test_ping():
        resp = mcp_call(mcp_url, auth, "ping")
        assert_ok(resp)

    def test_health():
        host_port = mcp_url.split("/plugin-mcp")[0]
        code, body = http_get(f"{host_port}/plugin-mcp/health")
        assert code == 200, f"Health returned HTTP {code}"
        data = json.loads(body)
        assert data.get("status") == "ok", f"Unexpected health body: {data}"

    # ── Repository tools ──────────────────────────────────────────────────────

    def test_list_repositories():
        resp = tool_call(mcp_url, auth, "list_repositories", {"owner": owner})
        data = assert_json(resp)
        assert "repositories" in data, f"Missing repositories key: {data}"
        assert data["count"] >= 1, f"Expected at least 1 repo, got {data['count']}"

    def test_get_repository():
        resp = tool_call(mcp_url, auth, "get_repository", {"owner": owner, "repo": repo})
        data = assert_json(resp)
        assert data.get("name") == repo, f"Wrong repo name: {data.get('name')}"
        assert data.get("owner") == owner, f"Wrong owner: {data.get('owner')}"
        assert "branches" in data, "Missing branches"

    def test_get_repository_not_found():
        resp = tool_call(mcp_url, auth, "get_repository", {"owner": owner, "repo": "no-such-repo-xyz"})
        assert "error" in resp, "Expected error for non-existent repo"

    # ── Issue tools ───────────────────────────────────────────────────────────

    def test_list_issues():
        resp = tool_call(mcp_url, auth, "list_issues", {"owner": owner, "repo": repo, "state": "open"})
        data = assert_json(resp)
        assert "issues" in data, f"Missing issues key: {data}"
        issue = next((i for i in data["issues"] if i.get("number") == issue_no), None)
        assert issue is not None, f"Issue missing from list_issues: {data}"
        assert issue.get("body") == issue_body, f"Wrong issue body in list_issues: {issue}"

    def test_get_issue():
        resp = tool_call(mcp_url, auth, "get_issue", {"owner": owner, "repo": repo, "number": issue_no})
        data = assert_json(resp)
        assert data.get("number") == issue_no, f"Wrong issue number: {data}"
        assert "title" in data
        assert data.get("body") == issue_body, f"Wrong issue body in get_issue: {data}"
        assert data.get("comments") == [], f"Unexpected comments on new issue: {data}"
        assert data.get("comment_count") == 0, f"Unexpected comment_count on new issue: {data}"

    def test_update_issue_custom_fields():
        initial = assert_json(tool_call(mcp_url, auth, "get_issue", {
            "owner": owner, "repo": repo, "number": issue_no,
        }))
        initial_fields = initial.get("custom_fields")
        assert isinstance(initial_fields, dict), f"Missing custom_fields in get_issue: {initial}"
        for name, value in INITIAL_CUSTOM_FIELDS.items():
            assert initial_fields.get(name) == value, \
                f"Expected initial {name}={value!r}, got {initial_fields.get(name)!r}: {initial}"

        update_result = assert_json(tool_call(mcp_url, auth, "update_issue_custom_fields", {
            "owner": owner,
            "repo": repo,
            "issue_number": issue_no,
            "custom_fields": {
                "agent": "implementer",
                "status": "in_progress",
            },
        }))
        assert update_result.get("issue_number") == issue_no, \
            f"Update response referred to the wrong issue: {update_result}"

        persisted = assert_json(tool_call(mcp_url, auth, "get_issue", {
            "owner": owner, "repo": repo, "number": issue_no,
        }))
        persisted_fields = persisted.get("custom_fields")
        assert isinstance(persisted_fields, dict), f"Missing custom_fields in get_issue: {persisted}"
        assert persisted_fields.get("agent") == "implementer", \
            f"Updated agent was not persisted: {persisted}"
        assert persisted_fields.get("status") == "in_progress", \
            f"Updated status was not persisted: {persisted}"
        assert persisted_fields.get("priority") == "medium", \
            f"Unrequested priority was not preserved: {persisted}"

    def test_create_issue():
        resp = tool_call(mcp_url, auth, "create_issue", {
            "owner": owner, "repo": repo,
            "title": "MCP-created issue",
            "body": "Created by integration test",
        })
        data = assert_json(resp)
        assert "number" in data, f"Missing number in create_issue response: {data}"
        assert data.get("state") == "open"

    def test_add_issue_comment():
        for body in EXPECTED_ISSUE_COMMENT_BODIES:
            resp = tool_call(mcp_url, auth, "add_issue_comment", {
                "owner": owner, "repo": repo,
                "number": issue_no,
                "body": body,
            })
            data = assert_json(resp)
            assert "comment_id" in data, f"Missing comment_id: {data}"

        issue = assert_json(tool_call(mcp_url, auth, "get_issue", {
            "owner": owner, "repo": repo, "number": issue_no,
        }))
        comments = issue.get("comments", [])
        comment_bodies = [comment.get("body") for comment in comments]
        assert sorted(comment_bodies) == sorted(EXPECTED_ISSUE_COMMENT_BODIES), \
            f"get_issue did not return all comment bodies: {comments}"
        assert issue.get("body") == issue_body, f"Wrong issue body in get_issue: {issue}"
        assert issue.get("comment_count") == len(EXPECTED_ISSUE_COMMENT_BODIES), \
            f"Incorrect comment_count in get_issue: {issue}"
        assert issue.get("comment_count") == len(comments), f"Incorrect comment_count: {issue}"

        listed = assert_json(tool_call(mcp_url, auth, "list_issues", {
            "owner": owner, "repo": repo, "state": "open",
        }))
        listed_issue = next((i for i in listed["issues"] if i.get("number") == issue_no), None)
        assert listed_issue is not None, f"Issue missing from list_issues: {listed}"
        listed_comments = listed_issue.get("comments", [])
        listed_comment_bodies = [comment.get("body") for comment in listed_comments]
        assert sorted(listed_comment_bodies) == sorted(EXPECTED_ISSUE_COMMENT_BODIES), \
            f"list_issues did not return all comment bodies: {listed_issue}"
        assert listed_issue.get("body") == issue_body, f"Wrong issue body in list_issues: {listed_issue}"
        assert listed_issue.get("comment_count") == len(EXPECTED_ISSUE_COMMENT_BODIES), \
            f"Incorrect comment_count in list_issues: {listed_issue}"
        assert listed_issue.get("comment_count") == len(listed_comments), \
            f"Incorrect comment_count in list_issues: {listed_issue}"

    def test_close_and_reopen_issue():
        # Create a fresh issue to close/reopen
        resp = tool_call(mcp_url, auth, "create_issue", {
            "owner": owner, "repo": repo, "title": "To be closed",
        })
        data = assert_json(resp)
        n = data["number"]

        close_resp = tool_call(mcp_url, auth, "close_issue", {"owner": owner, "repo": repo, "number": n})
        assert_ok(close_resp)

        reopen_resp = tool_call(mcp_url, auth, "reopen_issue", {"owner": owner, "repo": repo, "number": n})
        assert_ok(reopen_resp)

    def test_issue_tools_reject_pull_request_number():
        def assert_pull_request_target_error(tool_name: str, arguments: dict):
            response = tool_call(mcp_url, auth, tool_name, arguments)
            assert "error" in response, f"{tool_name} accepted pull request #{pull_request_no}: {response}"
            message = response["error"].get("message", "")
            assert "is a pull request" in message, \
                f"{tool_name} returned the wrong target error: {message}"

        assert_pull_request_target_error("close_issue", {
            "owner": owner, "repo": repo, "number": pull_request_no,
        })
        assert_pull_request_target_error("reopen_issue", {
            "owner": owner, "repo": repo, "number": pull_request_no,
        })
        assert_pull_request_target_error("add_issue_comment", {
            "owner": owner, "repo": repo, "number": pull_request_no,
            "body": "This comment must not be added",
        })

    def test_milestone_lifecycle():
        created = assert_json(tool_call(mcp_url, auth, "create_milestone", {
            "owner": owner,
            "repo": repo,
            "title": "MCP milestone",
            "description": "Milestone lifecycle integration test",
            "due_date": "2026-12-01",
        }))
        number = created.get("number")
        assert isinstance(number, int) and number > 0, f"Missing milestone number: {created}"
        assert created.get("state") == "open", f"New milestone should be open: {created}"
        assert created.get("description") == "Milestone lifecycle integration test"
        assert created.get("due_date", "").startswith("2026-12-01"), f"Wrong due date: {created}"
        assert created.get("open_issues") == 0 and created.get("closed_issues") == 0, \
            f"New milestone should have no issues: {created}"

        code, linked_issue = api_post(base_url, f"/repos/{owner}/{repo}/issues", {
            "title": "Issue linked to MCP milestone",
            "body": "Used to verify milestone issue counts.",
            "milestone": number,
        }, auth)
        assert code in (200, 201), f"Failed to create milestone issue: HTTP {code}: {linked_issue}"
        linked_issue_number = linked_issue.get("number")
        assert isinstance(linked_issue_number, int), f"Missing linked issue number: {linked_issue}"

        fetched = assert_json(tool_call(mcp_url, auth, "get_milestone", {
            "owner": owner, "repo": repo, "number": number,
        }))
        assert fetched.get("open_issues") == 1 and fetched.get("closed_issues") == 0, \
            f"Incorrect counts for milestone with an open issue: {fetched}"

        updated = assert_json(tool_call(mcp_url, auth, "update_milestone", {
            "owner": owner,
            "repo": repo,
            "number": number,
            "title": "Updated MCP milestone",
            "description": "Updated description",
            "due_date": "2026-12-15",
            "state": "closed",
        }))
        assert updated.get("title") == "Updated MCP milestone", f"Milestone title was not updated: {updated}"
        assert updated.get("description") == "Updated description"
        assert updated.get("state") == "closed", f"Milestone was not closed: {updated}"

        listed_closed = assert_json(tool_call(mcp_url, auth, "list_milestones", {
            "owner": owner, "repo": repo, "state": "closed",
        }))
        assert any(item.get("number") == number for item in listed_closed.get("milestones", [])), \
            f"Closed milestone missing from list: {listed_closed}"

        assert_ok(tool_call(mcp_url, auth, "close_issue", {
            "owner": owner, "repo": repo, "number": linked_issue_number,
        }))
        closed_counts = assert_json(tool_call(mcp_url, auth, "get_milestone", {
            "owner": owner, "repo": repo, "number": number,
        }))
        assert closed_counts.get("open_issues") == 0 and closed_counts.get("closed_issues") == 1, \
            f"Milestone issue counts did not update after closing issue: {closed_counts}"

        reopened = assert_json(tool_call(mcp_url, auth, "update_milestone", {
            "owner": owner, "repo": repo, "number": number, "state": "open",
        }))
        assert reopened.get("state") == "open", f"Milestone was not reopened: {reopened}"
        missing = tool_call(mcp_url, auth, "get_milestone", {
            "owner": owner, "repo": repo, "number": 99999,
        })
        assert "error" in missing, f"Expected error for missing milestone: {missing}"

    # ── PR tools ──────────────────────────────────────────────────────────────

    def test_list_pull_requests():
        resp = tool_call(mcp_url, auth, "list_pull_requests", {"owner": owner, "repo": repo, "state": "all"})
        data = assert_json(resp)
        assert "pull_requests" in data, f"Missing pull_requests key: {data}"

    def test_get_pr_not_found():
        resp = tool_call(mcp_url, auth, "get_pull_request", {"owner": owner, "repo": repo, "number": 99999})
        assert "error" in resp, "Expected error for non-existent PR"

    def test_get_issue_not_found():
        resp = tool_call(mcp_url, auth, "get_issue", {"owner": owner, "repo": repo, "number": 99999})
        assert "error" in resp, "Expected error for non-existent issue"

    def test_boundary_values():
        at_one = assert_json(tool_call(mcp_url, auth, "list_issues", {
            "owner": owner, "repo": repo, "state": "all", "limit": 1,
        }))
        assert at_one["count"] <= 1, f"limit=1 returned too many issues: {at_one}"

        at_hundred = assert_json(tool_call(mcp_url, auth, "list_issues", {
            "owner": owner, "repo": repo, "state": "all", "limit": 100,
        }))
        assert at_hundred["count"] <= 100, f"limit=100 exceeded the limit: {at_hundred}"

        above_maximum = tool_call(mcp_url, auth, "list_issues", {
            "owner": owner, "repo": repo, "state": "all", "limit": 101,
        })
        assert "error" in above_maximum, f"limit=101 should be rejected: {above_maximum}"
        assert above_maximum["error"]["code"] == -32602, \
            f"limit=101 should return InvalidParams: {above_maximum}"

        below_minimum = tool_call(mcp_url, auth, "list_issues", {
            "owner": owner, "repo": repo, "state": "all", "limit": 0,
        })
        assert "error" in below_minimum, f"limit=0 should be rejected: {below_minimum}"

        maximum_value = "x" * 200
        accepted = assert_json(tool_call(mcp_url, auth, "update_issue_custom_fields", {
            "owner": owner,
            "repo": repo,
            "issue_number": issue_no,
            "custom_fields": {"agent": maximum_value},
        }))
        assert accepted["custom_fields"].get("agent") == maximum_value, \
            f"200-character custom-field value was not accepted: {accepted}"

        too_long = tool_call(mcp_url, auth, "update_issue_custom_fields", {
            "owner": owner,
            "repo": repo,
            "issue_number": issue_no,
            "custom_fields": {"agent": "x" * 201},
        })
        assert "error" in too_long, f"201-character custom-field value should be rejected: {too_long}"

        empty_value = assert_json(tool_call(mcp_url, auth, "update_issue_custom_fields", {
            "owner": owner,
            "repo": repo,
            "issue_number": issue_no,
            "custom_fields": {"agent": ""},
        }))
        assert empty_value["custom_fields"].get("agent") == "", \
            f"Empty custom-field value was not accepted: {empty_value}"

        invalid_issue_number = tool_call(mcp_url, auth, "get_issue", {
            "owner": owner, "repo": repo, "number": 0,
        })
        assert "error" in invalid_issue_number, \
            f"issue number 0 should be rejected: {invalid_issue_number}"

        invalid_milestone_title = tool_call(mcp_url, auth, "create_milestone", {
            "owner": owner, "repo": repo, "title": "   ",
        })
        assert "error" in invalid_milestone_title, \
            f"Whitespace-only milestone title should be rejected: {invalid_milestone_title}"

        invalid_due_date = tool_call(mcp_url, auth, "create_milestone", {
            "owner": owner,
            "repo": repo,
            "title": "Invalid boundary date",
            "due_date": "2026/12/26",
        })
        assert "error" in invalid_due_date, \
            f"Malformed milestone due_date should be rejected: {invalid_due_date}"

    def test_repository_authorization():
        initialized = mcp_call(mcp_url, guest_auth, "initialize", {
            "protocolVersion": "2025-03-26",
            "capabilities": {},
            "clientInfo": {"name": "integration-guest", "version": "0.0.1"},
        })
        assert_ok(initialized)
        code, _ = mcp_notify(mcp_url, guest_auth, "notifications/initialized", {})
        assert code == 202, f"Guest initialized notification failed: HTTP {code}"

        public_reads = [
            ("get_repository", {"owner": owner, "repo": repo}),
            ("list_issues", {"owner": owner, "repo": repo, "state": "all"}),
            ("get_issue", {"owner": owner, "repo": repo, "number": issue_no}),
            ("list_milestones", {"owner": owner, "repo": repo, "state": "all"}),
            ("get_milestone", {"owner": owner, "repo": repo, "number": 99999}),
            ("list_pull_requests", {"owner": owner, "repo": repo, "state": "all"}),
            ("get_pull_request", {"owner": owner, "repo": repo, "number": 99999}),
            ("get_pr_diff", {"owner": owner, "repo": repo, "number": 99999}),
        ]
        for name, arguments in public_reads:
            if name in ("get_milestone", "get_pull_request", "get_pr_diff"):
                response = tool_call(mcp_url, guest_auth, name, arguments)
                assert "read access denied" not in str(response), \
                    f"{name} unexpectedly denied read access: {response}"
            else:
                assert_json(tool_call(mcp_url, guest_auth, name, arguments))

        listed = assert_json(tool_call(mcp_url, guest_auth, "list_repositories", {"owner": owner}))
        listed_names = {item["name"] for item in listed["repositories"]}
        assert repo in listed_names, f"Public repository missing for guest: {listed}"
        assert fixtures["private_repo"] not in listed_names, \
            f"Private repository exposed to guest: {listed}"

        write_calls = [
            ("create_issue", {"owner": owner, "repo": repo, "title": "must be denied"}),
            ("update_issue_custom_fields", {
                "owner": owner, "repo": repo, "issue_number": issue_no,
                "custom_fields": {"status": "closed"},
            }),
            ("close_issue", {"owner": owner, "repo": repo, "number": issue_no}),
            ("reopen_issue", {"owner": owner, "repo": repo, "number": issue_no}),
            ("add_issue_comment", {
                "owner": owner, "repo": repo, "number": issue_no, "body": "must be denied",
            }),
            ("create_milestone", {"owner": owner, "repo": repo, "title": "must be denied"}),
            ("update_milestone", {
                "owner": owner, "repo": repo, "number": 99999, "title": "must be denied",
            }),
            ("add_pr_comment", {
                "owner": owner, "repo": repo, "number": 99999, "body": "must be denied",
            }),
            ("close_pull_request", {"owner": owner, "repo": repo, "number": 99999}),
            ("reopen_pull_request", {"owner": owner, "repo": repo, "number": 99999}),
        ]
        for name, arguments in write_calls:
            assert_authorization_error(
                tool_call(mcp_url, guest_auth, name, arguments),
                "write access denied",
            )

        private_reads = [
            ("get_repository", {"owner": owner, "repo": fixtures["private_repo"]}),
            ("list_issues", {"owner": owner, "repo": fixtures["private_repo"], "state": "all"}),
            ("get_issue", {"owner": owner, "repo": fixtures["private_repo"], "number": 1}),
            ("list_milestones", {"owner": owner, "repo": fixtures["private_repo"], "state": "all"}),
            ("get_milestone", {"owner": owner, "repo": fixtures["private_repo"], "number": 1}),
            ("list_pull_requests", {"owner": owner, "repo": fixtures["private_repo"], "state": "all"}),
            ("get_pull_request", {"owner": owner, "repo": fixtures["private_repo"], "number": 1}),
            ("get_pr_diff", {"owner": owner, "repo": fixtures["private_repo"], "number": 1}),
        ]
        for name, arguments in private_reads:
            assert_authorization_error(
                tool_call(mcp_url, guest_auth, name, arguments),
                "read access denied",
            )

        initialized = mcp_call(mcp_url, auth, "initialize", {
            "protocolVersion": "2025-03-26",
            "capabilities": {},
            "clientInfo": {"name": "integration-test", "version": "0.0.1"},
        })
        assert_ok(initialized)
        code, _ = mcp_notify(mcp_url, auth, "notifications/initialized", {})
        assert code == 202, f"Root initialized notification failed: HTTP {code}"

    # Run all
    print("\n[Protocol]")
    run_test("initialize",  test_initialize)
    run_test("tools/list",  test_tools_list)
    run_test("ping",        test_ping)
    run_test("health",      test_health)

    print("\n[Repository tools]")
    run_test("list_repositories",           test_list_repositories)
    run_test("get_repository",              test_get_repository)
    run_test("get_repository (not found)",  test_get_repository_not_found)

    print("\n[Issue tools]")
    run_test("list_issues",                test_list_issues)
    run_test("get_issue",                  test_get_issue)
    run_test("update_issue_custom_fields (persisted)", test_update_issue_custom_fields)
    run_test("create_issue",               test_create_issue)
    run_test("add_issue_comment",          test_add_issue_comment)
    run_test("close_issue / reopen_issue", test_close_and_reopen_issue)
    run_test("issue tools reject pull request numbers", test_issue_tools_reject_pull_request_number)
    run_test("get_issue (not found)",      test_get_issue_not_found)
    run_test("boundary values",             test_boundary_values)

    print("\n[Milestone tools]")
    run_test("milestone lifecycle", test_milestone_lifecycle)

    print("\n[Pull request tools]")
    run_test("list_pull_requests",      test_list_pull_requests)
    run_test("get_pull_request (not found)", test_get_pr_not_found)

    print("\n[Repository authorization]")
    run_test("read/write and private repository access", test_repository_authorization)

    # PR CRUD tools (close/reopen/diff/comment) require a real PR which needs
    # two branches. GitBucket's REST API can create branches and PRs.
    # We verify the tools are listed and callable; error handling is tested above.


# ── Entrypoint ────────────────────────────────────────────────────────────────


def main():
    parser = argparse.ArgumentParser(description="MCP plugin integration tests")
    parser.add_argument("--host", default=DEFAULT_HOST)
    parser.add_argument("--port", type=int, default=DEFAULT_PORT)
    parser.add_argument("--user", default=DEFAULT_USER)
    parser.add_argument("--password", default=DEFAULT_PASSWORD)
    args = parser.parse_args()

    base_url = f"http://{args.host}:{args.port}"
    mcp_url = f"{base_url}/plugin-mcp/"
    auth = basic_auth(args.user, args.password)

    print(f"=== GitBucket MCP Plugin Integration Tests ===")
    print(f"Target: {base_url}")

    if not wait_for_gitbucket(base_url, args.user, args.password):
        sys.exit(1)

    fixtures = None
    web_opener = None
    try:
        web_opener = gitbucket_web_session(base_url, args.user, args.password)
        fixtures = create_test_fixtures(base_url, args.user, args.password, web_opener)
        initialize = mcp_call(mcp_url, auth, "initialize", {
            "protocolVersion": "2025-03-26",
            "capabilities": {},
            "clientInfo": {"name": "integration-test", "version": "0.0.1"},
        })
        assert_ok(initialize)
        code, _ = mcp_notify(mcp_url, auth, "notifications/initialized", {})
        assert code == 202, f"Initialized notification failed: HTTP {code}"
        initial = assert_json(tool_call(mcp_url, auth, "update_issue_custom_fields", {
            "owner": fixtures["owner"],
            "repo": fixtures["repo"],
            "issue_number": fixtures["issue"],
            "custom_fields": INITIAL_CUSTOM_FIELDS,
        }))
        if initial.get("issue_number") != fixtures["issue"]:
            raise RuntimeError(f"Failed to initialize custom-field fixture: {initial}")
    except (AssertionError, RuntimeError) as e:
        print(f"ERROR: Failed to create test fixtures: {e}")
        if fixtures is not None:
            try:
                cleanup_test_repository(
                    base_url,
                    fixtures["owner"],
                    fixtures["repo"],
                    auth,
                    fixtures["custom_field_ids"],
                    web_opener,
                )
                print(f"  Removed temporary repository {fixtures['repo']}.")
            except RuntimeError as cleanup_error:
                print(f"ERROR: Failed to clean up test fixtures: {cleanup_error}")
            if fixtures.get("private_repo"):
                try:
                    cleanup_test_repository(
                        base_url,
                        fixtures["owner"],
                        fixtures["private_repo"],
                        auth,
                        [],
                        web_opener,
                    )
                except RuntimeError as cleanup_error:
                    print(f"ERROR: Failed to clean up private test fixture: {cleanup_error}")
        sys.exit(1)

    try:
        run_all_tests(base_url, mcp_url, auth, fixtures)
    finally:
        try:
            cleanup_test_repository(
                base_url,
                fixtures["owner"],
                fixtures["repo"],
                auth,
                fixtures["custom_field_ids"],
                web_opener,
            )
            print(f"  Removed temporary repository {fixtures['repo']}.")
        except RuntimeError as e:
            FAILED.append("fixture cleanup")
            print(f"  ERROR fixture cleanup: {e}")
        try:
            cleanup_test_repository(
                base_url,
                fixtures["owner"],
                fixtures["private_repo"],
                auth,
                [],
                web_opener,
            )
            print(f"  Removed temporary repository {fixtures['private_repo']}.")
        except RuntimeError as e:
            FAILED.append("private fixture cleanup")
            print(f"  ERROR private fixture cleanup: {e}")

    total = len(PASSED) + len(FAILED)
    print(f"\n=== Results: {len(PASSED)}/{total} passed ===")
    if FAILED:
        print("Failed:")
        for t in FAILED:
            print(f"  - {t}")
        sys.exit(1)
    else:
        print("All tests passed.")


if __name__ == "__main__":
    main()
