---
name: auto-skill-macos-tcc-testcontainers-eperm
description: Diagnose "FileNotFoundException: ~/.docker/config.json (Operation not permitted)" when Testcontainers fails on macOS — JVM sandboxed by TCC, file readable from shell but not from Java
source: auto-skill
extracted_at: '2026-11-21T13:53:56.172Z'
---

## Problem
Testcontainers integration tests fail at class initialization with:
```
java.util.ServiceConfigurationError: ...DockerClientProviderStrategy... could not be instantiated
  Caused by: com.github.dockerjava.api.exception.DockerClientException: Failed to parse docker configuration file
    at ...DefaultDockerClientConfig$Builder.readDockerConfig
  Caused by: java.io.IOException: Failed to parse docker config.json
    at DockerConfigFile.loadCurrentConfig
  Caused by: java.io.FileNotFoundException: /Users/v.v.kublitskiy/.docker/config.json (Operation not permitted)
```
The file exists, is readable from shell (`ls`, `cat`, `head` all work), and the Docker daemon is healthy. The error is `Operation not permitted` (EPERM), not `No such file`.

## Root cause
macOS **TCC** (Transparency, Consent, and Control) sandbox. The Gradle daemon JVM does not have **Full Disk Access** permission in System Settings → Privacy & Security → Full Disk Access. Shell commands work because the terminal app (iTerm2/terminal.app) has the permission, but the JVM process does not.

## Diagnosis procedure

### Step 1 — Confirm the error is EPERM, not missing file
```bash
ls -la ~/.docker/config.json
head -c 100 ~/.docker/config.json
```
Both succeed → file exists and is readable from shell.

### Step 2 — Verify Docker daemon is healthy
```bash
docker ps
docker version
```
If daemon is up, the problem is in the client (Testcontainers/docker-java).

### Step 3 — Check if Gradle daemon JVM can read the file
```bash
# Run a tiny Java snippet from the project root
./gradlew -q --console=plain -Dexec.mainClass=Dummy -Dexec.args="" \
  -Dexec.classpathScope=compile \
  exec:java -x 2>&1 | head -5
# Or simpler: check the Gradle daemon PID and its permissions
jps -v | grep gradle
```
If the file is readable from shell but not from the Gradle JVM → TCC.

### Step 4 — Verify it's not the API version issue
The existing `auto-skill-docker-testcontainers-api-version-mismatch` covers HTTP 400 from Docker daemon rejecting old API version. If the error is **EPERM on config.json read** (not HTTP 400), this is the TCC issue, not the API version issue.

## Fix
Grant **Full Disk Access** to the terminal app and/or Java:

1. **System Settings → Privacy & Security → Full Disk Access**
2. Add the terminal app (iTerm2 / Terminal.app / VS Code)
3. Add `/Library/Java/JavaVirtualMachines/.../bin/java` (or the specific JDK used by Gradle)
4. **Restart the Gradle daemon** so it picks up the new permissions:
   ```bash
   ./gradlew --stop
   ```
5. Re-run tests: `./gradlew test`

## Important caveats
- **Not a code bug** — no source changes needed. The tests themselves are correct.
- **Not the same as the API version mismatch** — that issue produces `HTTP 400` from the Docker daemon. This produces `EPERM` on file read.
- **Gradle daemon caching** — after granting permissions, run `./gradlew --stop` to kill cached daemon processes. New daemon processes will inherit the new TCC permissions.
- **VS Code / IntelliJ** — if you run tests from an IDE, the IDE process also needs Full Disk Access.
- **`credsStore: desktop`** — the `~/.docker/config.json` typically contains `"credsStore": "desktop"`. Testcontainers uses this to find the Docker socket via Docker Desktop's internal config. Without read access, it cannot initialize any Docker strategy.

## When to escalate
If Full Disk Access doesn't help:
1. Check if there's a custom security tool (e.g., Little Snitch, HandsOff) blocking file access.
2. Try running with `DOCKER_HOST=unix:///var/run/docker.sock` and `DOCKER_CONFIG=/dev/null` to bypass config.json entirely (quick test only — not a permanent fix).
3. Check macOS system logs: `log show --predicate 'process == "tccd"' --last 5m | grep java`
