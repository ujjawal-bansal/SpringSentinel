"""Run against an isolated Compose project. Creates a test account, then restarts the stack."""
import json
import os
import secrets
import subprocess
import time
import urllib.request
import uuid

BASE = "http://127.0.0.1:8080"


def call(path, payload=None, token=None):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    data = None if payload is None else json.dumps(payload).encode()
    req = urllib.request.Request(BASE + path, data=data, headers=headers)
    with urllib.request.urlopen(req, timeout=5) as response:
        text = response.read().decode()
        return json.loads(text) if text.startswith(("{", "[")) else text


def wait_ready():
    for _ in range(60):
        try:
            if "paths" in call("/api-docs"):
                return
        except (OSError, ValueError):
            pass
        time.sleep(2)
    raise RuntimeError("API did not become ready")


def main():
    if os.environ.get("SENTINEL_INTEGRATION") != "true" or os.environ.get("POSTGRES_DB") != "sentinel_test":
        raise RuntimeError("Use the isolated sentinel_test Compose project only")
    wait_ready()
    account = {"username": str(uuid.uuid4()), "password": secrets.token_hex(16)}
    token = call("/api/auth/register", account)["token"]
    post = call("/api/posts", {"content": "Restart check"}, token)
    path = f"/api/posts/{post['id']}"
    call(path + "/like", {}, token)
    call(path + "/comments", {"content": "Persist this"}, token)
    # Normal container recreation should retain both named volumes.
    subprocess.run(["docker", "compose", "down"], check=True)
    subprocess.run(["docker", "compose", "up", "-d"], check=True)
    wait_ready()
    token = call("/api/auth/login", account)["token"]
    assert call(path + "/comments", token=token)[0]["content"] == "Persist this"
    call(path + "/like", {}, token)
    assert call(path + "/virality", token=token)["viralityScore"] == "70"
    print("Restart check passed: account, post, comment, score and like deduplication survived.")


if __name__ == "__main__":
    main()
