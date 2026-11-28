---
name: auto-skill-docker-testcontainers-api-version-mismatch
description: Diagnose "Could not find a valid Docker environment" when Docker daemon is healthy — caused by docker-java hardcoded API version (1.32) rejected by new Docker Desktop (min 1.40)
source: auto-skill
extracted_at: '2026-11-14T12:30:00.000Z'
---

## Problem
Testcontainers fails with `Could not find a valid Docker environment` even though Docker daemon is fully healthy. `docker version` and `curl` to the socket both return 200.

## Root cause
docker-java (shaded inside Testcontainers) hardcodes Docker API version **1.32** and does NOT negotiate up. New Docker Desktop (4.97+, engine 29.9.2) raises minimum API to **1.40** and rejects older versions with HTTP 400.

## Diagnosis procedure

### Step 1 — Verify daemon health
```bash
docker version
curl -s --unix-socket /var/run/docker.sock http://localhost/v1.43/version
```
Both should return 200. If they do, the daemon is healthy — the problem is in the client.

### Step 2 — Check daemon's minimum API
```bash
for v in 1.32 1.39 1.40 1.41; do
  echo -n "API $v -> "
  curl -s -o /dev/null -w "HTTP %{http_code}\n" \
    --unix-socket /var/run/docker.sock \
    "http://localhost/v$v/info"
done
```
If 1.32→400 but 1.40→200, the daemon rejects old API versions.

### Step 3 — Confirm docker-java sends old API
Check Testcontainers logs for `BadRequestException (Status 400: {... "SystemTime":"","ServerVersion":"", ...})`. The empty body confirms the daemon accepted the connection but rejected the API version.

### Step 4 — (Optional) Wire capture with Unix socket relay
If diagnosis is unclear, use a tee-proxy relay to capture actual HTTP traffic:
```python
# /tmp/docker_relay.py — tee-proxy between docker-java and real socket
import socket, os, threading
REAL = "/var/run/docker.sock"
RELAY = "/tmp/docker-relay.sock"
logf = open("/tmp/docker-relay.log", "w")
def log(dirn, data):
    logf.write(f"--- {dirn} ({len(data)} bytes) ---\n")
    try: logf.write(data.decode("utf-8", "replace"))
    except: logf.write(repr(data))
    logf.write("\n"); logf.flush()
def pump(src, dst, dirn):
    try:
        while True:
            chunk = src.recv(65536)
            if not chunk: break
            log(dirn, chunk); dst.sendall(chunk)
    except: pass
    finally:
        try: dst.shutdown(socket.SHUT_WR)
        except: pass
def handle(conn):
    up = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    up.connect(REAL)
    threading.Thread(target=pump, args=(conn, up, "C->D"), daemon=True).start()
    threading.Thread(target=pump, args=(up, conn, "D->C"), daemon=True).start()
server = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
server.bind(RELAY); server.listen(50)
os.chmod(RELAY, 0o777)
while True:
    conn, _ = server.accept()
    threading.Thread(target=handle, args=(conn,), daemon=True).start()
```
Run relay, set `DOCKER_HOST=unix:///tmp/docker-relay.sock`, run test, inspect `/tmp/docker-relay.log` for the `GET /v1.32/info` request.

## Fix
Pin an API version the daemon accepts via test JVM system property:

```gradle
tasks.withType(Test).configureEach {
    systemProperty 'api.version', '1.43'
}
```

## Important caveats
- **Forcing external `com.github.docker-java` dependency does NOT help** — Testcontainers shades its own copy under `org.testcontainers.shaded.com.github.dockerjava`. The `api.version` system property is the correct override.
- This is a **Docker Desktop upgrade issue**, not a Testcontainers bug per se. Docker Desktop 4.97+ raised min API from ≤1.32 to 1.40.
- The `testcontainers.properties` file's `docker.client.strategy` is unrelated to this issue (that's for the `credsStore: desktop` failure mode).
- The `api.version` property is read by `DefaultDockerClientConfig` in docker-java before constructing the HTTP client.

## When to escalate
If `api.version` doesn't help, check:
1. Is the daemon actually reachable? (socket permissions, Docker Desktop running)
2. Is there a corporate MITM proxy intercepting the socket? (Tinkoff root cert scenario)
3. Is the Testcontainers version extremely old (pre-1.17)? Consider upgrading.
