---
name: auto-skill-sub-agents
description: How to use Agent tool sub-agents (Explore, general-purpose), background execution, worktree isolation, and parallel execution patterns
source: auto-skill
extracted_at: '2026-09-06T08:26:14.137Z'
---

## Context

Nessy CLI provides an `Agent` tool that spawns autonomous sub-agents. Useful for parallelizing independent tasks, deep codebase exploration, and multi-step operations that would otherwise block the main conversation.

## Available Agents

| Agent | Purpose |
|---|---|
| `Explore` | Fast codebase search and investigation — find files, grep, understand structure |
| `general-purpose` | Autonomous multi-step tasks — research, search, execute, report back |
| `statusline-setup` | Configure status bar / prompt settings |

## 1. Basic invocation

```
Agent(agent="general-purpose", prompt="Find all usages of ReportStatus enum and list them")
```

- `prompt` is the only required parameter — describe the task clearly
- The agent runs asynchronously and returns a result

## 2. Background execution

For tasks that take time or when you don't need the result immediately:

```
Agent(agent="general-purpose", prompt="...", run_in_background=true)
```

- Returns immediately with a task ID
- Check status/results later via the agent tool
- Useful for: searching large codebases, running tests, building

## 3. Worktree isolation

For tasks that modify code — run in an isolated worktree to avoid polluting the main branch:

```
Agent(agent="general-purpose", prompt="...", isolation="worktree")
```

- Creates a temporary git worktree
- Agent can freely modify files without affecting your working directory
- Results are available after completion
- Use when: implementing features, refactoring, creating PRs

## 4. Parallel execution

Run multiple independent agents simultaneously:

```
Agent(agent="Explore", prompt="Find all controller files", run_in_background=true)
Agent(agent="Explore", prompt="Find all service files", run_in_background=true)
Agent(agent="Explore", prompt="Find all DTO files", run_in_background=true)
```

**When to parallelize:**
- Searching different directories or patterns
- Independent research tasks
- Reading multiple unrelated files

**When NOT to parallelize:**
- Tasks that depend on each other's results
- Tasks that modify the same files (conflicts)
- Tasks that write to the same database or config

## 5. Prompt writing patterns

**Good prompts are specific and actionable:**

```
✅ "Find all files that import ReportService and list the method names they call"
✅ "Search for all Flyway migration files and list their version numbers and descriptions"
✅ "Find the SecurityConfig class and list all the HTTP methods it protects"
```

```
❌ "Look at the code" — too vague
❌ "Tell me about the project" — too broad
❌ "Find something related to auth" — ambiguous scope
```

## 6. When to use which agent

| Scenario | Agent |
|---|---|
| Quick file search, grep, find usages | `Explore` — faster, lighter |
| Multi-step research with reasoning | `general-purpose` — can plan and iterate |
| Implementing changes in isolated env | `general-purpose` + `isolation: "worktree"` |
| Status bar / prompt config | `statusline-setup` |

## 7. Common patterns

### Pattern: Research before implementing
```
1. Agent(agent="Explore", prompt="Find all files related to OTP rate limiting")
2. Review results → understand current state
3. Agent(agent="general-purpose", prompt="Based on the OTP rate limiter files, summarize the current architecture and identify potential issues")
4. Plan implementation based on findings
```

### Pattern: Parallel file discovery
```
1. Agent(agent="Explore", prompt="List all files in the controller package")
2. Agent(agent="Explore", prompt="List all files in the service package")
3. Agent(agent="Explore", prompt="List all files in the dto package")
→ Review all three results together
```

### Pattern: Verify implementation
```
1. Make changes in main branch
2. Agent(agent="Explore", prompt="Verify that all references to oldMethodName have been replaced with newMethodName")
```

## 8. Limitations and gotchas

- **No inter-agent communication**: agents don't share context. Each gets only the prompt.
- **Worktree agents can't see your working directory changes**: if you've made uncommitted changes, the worktree won't include them.
- **Background agents still consume resources**: don't spawn dozens simultaneously.
- **Results are text-only**: agents can't show you images or run GUI tools.
- **Prompt length matters**: very long prompts may be truncated. Be concise but complete.

## 9. Integration with Nessy CLI commands

Sub-agents complement Nessy CLI built-in commands:
- `/review` — for code review (bundled skill)
- `/simplify` — for cleanup passes (bundled skill)
- `/batch` — for parallel file operations (bundled skill)
- `Agent` tool — for custom multi-step tasks not covered by built-in commands

Use the Agent tool when the task doesn't fit a built-in command pattern.
