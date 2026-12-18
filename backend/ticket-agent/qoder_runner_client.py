#!/usr/bin/env python3
"""Unprivileged client for the narrow, task-scoped Qoder runner broker."""
import argparse
import json
import socket
import struct
import sys

SOCKET_PATH = "/run/tv-ticket-qoder-runner.sock"
MAX_PROMPT = 150_000
MAX_REQUEST = 180_000

def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--task-id", required=True)
    parser.add_argument("--tool-mode", choices=("default", "none"), default="default")
    args = parser.parse_args()

    prompt = sys.stdin.buffer.read(MAX_PROMPT + 1)
    if len(prompt) > MAX_PROMPT:
        print("[QODER_RUNNER_CLIENT_ERROR] prompt_too_large", file=sys.stderr)
        return 2

    try:
        prompt_text = prompt.decode("utf-8")
        body = json.dumps(
            {"task_id": args.task_id, "prompt": prompt_text, "tool_mode": args.tool_mode},
            ensure_ascii=False, separators=(",", ":"),
        ).encode("utf-8")
        if len(body) > MAX_REQUEST:
            raise ValueError("request_too_large")

        with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as connection:
            connection.connect(SOCKET_PATH)
            connection.sendall(struct.pack("!I", len(body)) + body)
            while True:
                chunk = connection.recv(32_768)
                if not chunk:
                    break
                sys.stdout.buffer.write(chunk)
                sys.stdout.buffer.flush()
        return 0
    except Exception as exc:
        print("[QODER_RUNNER_CLIENT_ERROR] " + type(exc).__name__, file=sys.stderr)
        return 1

if __name__ == "__main__":
    raise SystemExit(main())
