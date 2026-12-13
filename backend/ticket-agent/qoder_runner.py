#!/usr/bin/env python3
"""Narrow root broker: launches Qoder as a dedicated UID in one task checkout."""
import json, os, pwd, selectors, socket, struct, subprocess, sys, uuid
from pathlib import Path

WORK_ROOT = Path("/var/lib/tv-ticket-agent/workspaces")
QODER_HOME = Path("/var/lib/tv-ticket-qoder")
QODER_USER = "tv-ticket-qoder"
AGENT_USER = "tv-ticket-agent"
QODER_BIN = "/usr/local/bin/qodercli-ticket"
MAX_REQUEST = 180_000
UNIT_PREFIX = "tv-ticket-qoder-"
INACCESSIBLE = [
    "/var/lib/tv-ticket-agent/tickets.sqlite3",
    "/var/lib/tv-ticket-agent/worker.lock",
    "/var/lib/tv-ticket-agent/worker.heartbeat",
    "/var/lib/tv-ticket-agent/qoder-home",
    "/etc/tv-ticket-agent",
    "/etc/letsencrypt",
    "/etc/ssl/private",
    "/var/log/tv-ticket-agent",
    "/root",
    "/home",
    "/var/backups",
    "/opt/tv-ticket-agent",
    "/opt/apk-signing",
    "/opt/ai-developer",
    "/opt/containerd",
    "/opt/microsoft",
    "/opt/servis-apk",
    "/var/www",
    "/var/lib/ai-developer",
    "/var/lib/apk-signing",
    "/var/lib/letsencrypt",
    "/var/lib/git",
    "/var/lib/docker",
    "/run/docker.sock",
]

def log(message):
    print("qoder-runner: " + message, flush=True)

def recv_exact(conn, n):
    data = bytearray()
    while len(data) < n:
        part = conn.recv(n - len(data))
        if not part:
            raise ConnectionError("client_disconnected")
        data.extend(part)
    return bytes(data)

def workspace_for(task_id):
    parsed = uuid.UUID(task_id)
    if str(parsed) != task_id.lower():
        raise ValueError("invalid_task_id")
    base = WORK_ROOT.resolve(strict=True)
    path = WORK_ROOT / task_id
    if path.is_symlink() or not path.is_dir():
        raise ValueError("workspace_not_found")
    resolved = path.resolve(strict=True)
    if resolved.parent != base:
        raise ValueError("workspace_path_invalid")
    if path.stat().st_uid != pwd.getpwnam(AGENT_USER).pw_uid:
        raise PermissionError("workspace_owner_invalid")
    return path

def make_command(task_id, workspace, tool_mode):
    qoder = pwd.getpwnam(QODER_USER)
    unit = UNIT_PREFIX + task_id
    props = [
        "NoNewPrivileges=yes",
        "PrivateTmp=yes",
        "PrivateDevices=yes",
        "ProtectSystem=strict",
        "ProtectHome=yes",
        "ProtectKernelTunables=yes",
        "ProtectKernelModules=yes",
        "ProtectControlGroups=yes",
        "ProtectClock=yes",
        "RestrictSUIDSGID=yes",
        "LockPersonality=yes",
        "ProtectProc=invisible",
        "ProcSubset=pid",
        "CapabilityBoundingSet=",
        "AmbientCapabilities=",
        "RestrictAddressFamilies=AF_UNIX AF_INET AF_INET6",
        "ReadWritePaths=" + str(workspace) + " " + str(QODER_HOME),
        "InaccessiblePaths=" + " ".join(INACCESSIBLE),
        "MemoryMax=380M",
        "MemorySwapMax=256M",
        "CPUQuota=100%",
        "RuntimeMaxSec=2700",
        "KillMode=control-group",
        "UMask=0077",
    ]
    cmd = [
        "/usr/bin/systemd-run", "--quiet", "--wait", "--pipe", "--collect",
        "--unit=" + unit,
        "--uid=" + QODER_USER,
        "--gid=" + QODER_USER,
        "--working-directory=" + str(workspace),
        "--setenv=HOME=" + str(QODER_HOME),
        "--setenv=PATH=/usr/local/bin:/usr/bin:/bin",
        "--setenv=LANG=C.UTF-8",
        "--setenv=LC_ALL=C.UTF-8",
        "--setenv=TMPDIR=/tmp",
        "--setenv=GIT_CONFIG_COUNT=1",
        "--setenv=GIT_CONFIG_KEY_0=safe.directory",
        "--setenv=GIT_CONFIG_VALUE_0=" + str(workspace.resolve()),
    ]
    cmd.extend("--property=" + p for p in props)
    cmd.extend([
        QODER_BIN, "--config-dir", str(QODER_HOME / ".qoder"),
        "--print", "--permission-mode", "bypass_permissions",
        "--cwd", str(workspace), "--max-output-tokens", "4500",
        "--no-session-persistence", "--input-format", "text", "--output-format", "stream-json",
        "--strict-mcp-config", "--mcp-config", '{"mcpServers":{}}',
    ])
    if tool_mode == "none":
        cmd.extend(["--tools", ""])
    return unit, cmd

def cleanup_workspace(workspace):
    # Return newly-created files to the trusted worker owner and revoke Qoder ACLs.
    subprocess.run(
        ["/usr/bin/chown", "-hR", AGENT_USER + ":" + AGENT_USER, "--", str(workspace)],
        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=30, check=True,
    )
    subprocess.run(
        ["/usr/bin/setfacl", "-R", "-x", "u:" + QODER_USER, str(workspace)],
        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=30, check=False,
    )
    for current, dirs, files in os.walk(workspace, followlinks=False):
        subprocess.run(
            ["/usr/bin/setfacl", "-x", "d:u:" + QODER_USER, current],
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=5, check=False,
        )

def stop_unit(unit):
    subprocess.run(
        ["/usr/bin/systemctl", "stop", "--no-block", unit + ".service"],
        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=8, check=False,
    )

def handle(conn):
    header = recv_exact(conn, 4)
    size = struct.unpack("!I", header)[0]
    if size < 2 or size > MAX_REQUEST:
        raise ValueError("request_size_invalid")
    request = json.loads(recv_exact(conn, size).decode("utf-8"))
    if not isinstance(request, dict) or set(request) != {"task_id", "prompt", "tool_mode"}:
        raise ValueError("request_shape_invalid")
    task_id, prompt, tool_mode = request["task_id"], request["prompt"], request["tool_mode"]
    if not isinstance(task_id, str) or not isinstance(prompt, str) or not prompt.strip():
        raise ValueError("request_fields_invalid")
    if tool_mode not in ("default", "none"):
        raise ValueError("tool_mode_invalid")
    if len(prompt.encode("utf-8")) > 150_000:
        raise ValueError("prompt_too_large")
    workspace = workspace_for(task_id)
    unit, cmd = make_command(task_id, workspace, tool_mode)
    proc = None
    output_eof = False
    disconnected = False
    try:
        proc = subprocess.Popen(
            cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
            env={"PATH": "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin", "LANG": "C.UTF-8"},
            bufsize=0,
        )
        try:
            proc.stdin.write(prompt.encode("utf-8"))
            proc.stdin.close()
        except (BrokenPipeError, OSError):
            try:
                proc.stdin.close()
            except OSError:
                pass
        selector = selectors.DefaultSelector()
        selector.register(conn, selectors.EVENT_READ, "client")
        selector.register(proc.stdout, selectors.EVENT_READ, "output")
        while True:
            for key, _ in selector.select(timeout=0.5):
                if key.data == "client":
                    try:
                        peek = conn.recv(1, socket.MSG_PEEK)
                    except OSError:
                        peek = b""
                    if not peek:
                        disconnected = True
                        break
                    # No client control messages are accepted after the request.
                    conn.recv(4096)
                    disconnected = True
                    break
                chunk = os.read(proc.stdout.fileno(), 32768)
                if chunk:
                    try:
                        conn.sendall(chunk)
                    except (BrokenPipeError, ConnectionError, OSError):
                        disconnected = True
                        break
                else:
                    selector.unregister(proc.stdout)
                    output_eof = True
            if disconnected:
                stop_unit(unit)
                try:
                    proc.terminate()
                except OSError:
                    pass
                break
            if proc.poll() is not None and output_eof:
                break
        try:
            rc = proc.wait(timeout=12)
        except subprocess.TimeoutExpired:
            stop_unit(unit)
            proc.kill()
            rc = proc.wait(timeout=5)
        log("task " + task_id[:8] + " finished rc=" + str(rc))
    finally:
        if proc is not None and proc.poll() is None:
            stop_unit(unit)
            try:
                proc.kill()
                proc.wait(timeout=5)
            except Exception:
                pass
        cleanup_workspace(workspace)

def main():
    if os.environ.get("LISTEN_FDS") != "1" or int(os.environ.get("LISTEN_PID", "0")) != os.getpid():
        raise SystemExit("socket_activation_required")
    listener = socket.socket(fileno=3)
    log("listening")
    while True:
        conn, _ = listener.accept()
        with conn:
            try:
                handle(conn)
            except Exception as exc:
                try:
                    conn.sendall(("[QODER_RUNNER_ERROR] " + type(exc).__name__ + "\n").encode("utf-8"))
                except OSError:
                    pass
                log("request rejected/failed: " + type(exc).__name__)

if __name__ == "__main__":
    main()
