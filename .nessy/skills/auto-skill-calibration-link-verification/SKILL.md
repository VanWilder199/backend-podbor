---
name: calibration-link-verification
description: Verify all external links in a T-Bank "Огонь" calibration comment using parallel sub-agents with dpGitlab, dpJira, dpWiki MCP tools
source: auto-skill
extracted_at: '2026-10-06T12:57:05.608Z'
---

## T-Bank "Огонь" Calibration Comment — Link Verification Procedure

### When to use
When a calibration comment ("Огонь") contains external links (Jira tickets, GitLab MRs, Wiki pages) that must be verified as correct before submission. Calibrators check links in incognito mode — broken or wrong links cause rejection.

### Step 1: Extract all links and map to expected content

Parse the comment and extract every URL. Map each link to the claim it supports:

```
Link → Claim it should verify
https://jira3.tcsbank.ru/browse/TWSP-8329 → "Спецификация SDD для автоматизации миграции МФ"
https://gitlab.tcsbank.ru/tmsg/system-design/-/merge_requests/298 → "RFC по выбору системы отливки метрик"
https://wiki.tcsbank.ru/pages/viewpage.action?pageId=6741522663 → "Инструкция по деплою фронта в новые инсталляции"
```

### Step 2: Group links by tool type

Split links into three groups for parallel sub-agent verification:

**Group A — GitLab MRs** (`dpGitlab`):
- Use `mcp__dpGitlab__dp_gitlab_merge-request` with `project` and `iid` parameters
- Verify: exists (not 404), title, description/content matches claim

**Group B — Jira tickets** (`dpJira`):
- Use `mcp__dpJira__dp_jira_issue` with `issue-key` and `jira-instance`
- **Instance mapping:**
  - `jira3` (https://jira3.tcsbank.ru): TWSP, ETTO, HRPR, SCC prefixes
  - `jira` (https://jira.tcsbank.ru): some SCC tickets — verify per-ticket
- Verify: exists, summary matches claim

**Group C — Wiki pages** (`dpWiki`):
- Use `mcp__dpWiki__dp_wixie_get` with `page` parameter (pageId)
- Verify: exists, title and content match claim
- Watch for deprecated pages (check if page redirects to another)

### Step 3: Create parallel sub-agents

Launch 3 sub-agents simultaneously, each with:
- Its link group
- The expected content for each link
- Clear instructions to return MATCH/MISMATCH verdict
- Explicit instruction: "Это research-only задача, не редактируй файлы"

**Sub-agent prompt template:**
```
Ты проверяешь ссылки для калибровочного комментария сотрудника (Т-Банк, грейд N).
Нужно убедиться, что ссылки ведут на те артефакты, которые они должны описывать.

Вот маппинг ссылка → ожидаемое содержимое:
1. URL → описание ожидаемого содержимого
2. URL → описание ожидаемого содержимого

Используй MCP-инструмент [tool-name] (параметры: ...).

Для каждой ссылки верни:
1. Существует ли (или 404/не найден)
2. Название (title/summary)
3. Соответствует ли ожидаемому содержимому. Приведи цитату.
4. Вердикт: MATCH или MISMATCH

Если MCP-инструменты недоступны — так и напиши. Это research-only задача, не редактируй файлы.
```

### Step 4: Process results

After all sub-agents complete:

1. **MATCH links** — keep as-is
2. **MISMATCH links** — investigate why:
   - Wrong link? → Replace with correct one (ask user)
   - Link is for different claim? → Move to correct section or remove
   - Page is deprecated? → Replace with canonical version
   - Ticket summary is different but content matches? → Keep, note discrepancy
3. **404/not found** → Remove from comment (ask user for replacement)

### Step 5: Apply corrections

Update the comment file with:
- Removed mismatched links
- Replaced deprecated links
- Fixed instance mappings (jira vs jira3)
- Renumbered lists after removals

### Common pitfalls

- **Jira instance confusion:** TWSP/ETTO/HRPR are on `jira3`, but some SCC tickets may be on `jira`. Always verify per-ticket.
- **GitLab MR descriptions:** Often contain only `Closes JIRA-XXX` — the actual content is in the diff (new RFC files). Check the diff content, not just the description field.
- **Wiki deprecation:** Pages may redirect to newer versions. Check for "deprecated" markers.
- **HRPR tickets:** Often about UI work, not about the claim they're linked to. Verify summary carefully.
- **Incognito check:** Calibrators open links without your session. Corporate auth may hide content — verify in incognito mode.

### Example output format

```
## Отчёт по проверке ссылок

| # | Ссылка | Summary/Title | Вердикт |
|---|--------|---------------|---------|
| 1 | TWSP-8329 | "Миграция МФ на Taiga 4..." | MATCH |
| 2 | MR/298 | "ETTO-458: sla metrics cases" | MATCH |
| 3 | Wiki 7507380259 | "Гайд по созданию s3 на азии и рок" | MISMATCH |
```
