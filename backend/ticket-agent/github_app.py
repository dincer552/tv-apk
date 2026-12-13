#!/usr/bin/env python3
"""Narrow GitHub App publisher: the ticket Worker may write only to main."""
import base64
import json
import os
import time
import urllib.request
import urllib.error
import subprocess
from pathlib import Path
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import padding

API = "https://api.github.com"
OWNER = "dincer552"
REPO = "tv-apk"
APP_ID = Path("/etc/tv-ticket-agent/app-id")
KEY = Path("/etc/tv-ticket-agent/private-key.pem")


def b64(value):
    return base64.urlsafe_b64encode(value).rstrip(b"=").decode()


def jwt():
    app = APP_ID.read_text().strip()
    key = serialization.load_pem_private_key(KEY.read_bytes(), None)
    now = int(time.time())
    header = b64(b'{"alg":"RS256","typ":"JWT"}')
    payload = b64(json.dumps({"iat": now - 30, "exp": now + 540, "iss": app}, separators=(",", ":")).encode())
    message = (header + "." + payload).encode()
    signature = key.sign(message, padding.PKCS1v15(), hashes.SHA256())
    return header + "." + payload + "." + b64(signature)


def api(method, path, token=None, data=None):
    body = None if data is None else json.dumps(data).encode()
    headers = {
        "Accept": "application/vnd.github+json",
        "X-GitHub-Api-Version": "2022-11-28",
        "User-Agent": "tv-ticket-agent",
    }
    if token:
        headers["Authorization"] = "Bearer " + token
    if body:
        headers["Content-Type"] = "application/json"
    request = urllib.request.Request(API + path, data=body, method=method, headers=headers)
    try:
        with urllib.request.urlopen(request, timeout=25) as response:
            return json.loads(response.read() or b"{}")
    except urllib.error.HTTPError as error:
        detail = error.read(1000).decode("utf-8", "replace")
        raise RuntimeError("GitHub API " + str(error.code) + ": " + detail)


def token():
    """Mint a short-lived token scoped to this single repository and contents:write only."""
    app_jwt = jwt()
    installation = api("GET", f"/repos/{OWNER}/{REPO}/installation", app_jwt)
    repository_id = api("GET", f"/repos/{OWNER}/{REPO}")["id"]
    result = api(
        "POST",
        f"/app/installations/{installation['id']}/access_tokens",
        app_jwt,
        {
            "repository_ids": [repository_id],
            "permissions": {"contents": "write"},
        },
    )
    permissions = result.get("permissions", {})
    if result.get("expires_at") is None or permissions.get("contents") != "write":
        raise RuntimeError("GitHub returned an unexpected scoped-token policy")
    return result["token"]


def push(workspace, branch, access_token):
    """Push the already-validated commit to main; refuse every other ref."""
    if branch != "main":
        raise ValueError("direct_main_only")
    auth = base64.b64encode(("x-access-token:" + access_token).encode()).decode()
    environment = os.environ.copy()
    environment.update(
        {
            "GIT_CONFIG_COUNT": "2",
            "GIT_CONFIG_KEY_0": "safe.directory",
            "GIT_CONFIG_VALUE_0": str(Path(workspace).resolve()),
            "GIT_CONFIG_KEY_1": "http.https://github.com/.extraheader",
            "GIT_CONFIG_VALUE_1": "AUTHORIZATION: basic " + auth,
        }
    )
    subprocess.run(
        ["git", "push", "origin", "HEAD:refs/heads/main"],
        cwd=workspace,
        env=environment,
        check=True,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        timeout=180,
    )


def configured():
    return APP_ID.is_file() and KEY.is_file()
