---
name: auto-skill-identify-active-plan-and-status
description: How to identify which development plan/TODO is currently active and provide a done/in-progress/remaining status summary by cross-referencing git state, MEMORY.md, and PLAN_*.md files
source: auto-skill
extracted_at: '2026-11-09T14:24:00.182Z'
---

When the user asks "what are we working on right now" or "refresh my memory", follow this procedure:

## Step 1: Read project memory
Read `~/.nessy/projects/<project>/memory/MEMORY.md` and `~/.nessy/projects/<project>/memory/*.md` files. These contain accumulated knowledge about the project's state, patterns, and decisions.

## Step 2: Check git state
```bash
git log --oneline -15          # recent commits to identify last completed work
git status --short             # staged vs unstaged changes
git branch -a                  # current branch vs main
git diff --stat                # unstaged changes scope
git diff --cached --stat       # staged changes scope
```
Key signals:
- Which branch is active (e.g., `improve-logic`, `feature-*`)
- Whether changes are staged or unstaged (not yet committed)
- Branch divergence from main (how many commits ahead/behind)

## Step 3: Read the roadmap/TODO
Read `BACKEND_TODO.md` — this is the master list of planned work organized by phases/stages. It has:
- Completed items (checked with ✅)
- In-progress items (partially checked)
- Remaining items (unchecked)
- Prioritization by effort/impact

## Step 4: Cross-reference with PLAN_*.md files
Check headings of `PLAN_*.md` files to understand what each plan covers:
```bash
grep -nE '^#{1,3} ' PLAN_*.md | head -60
```
Match git diff content against plan headings to determine which plan is active.

## Step 5: Verify against actual code diffs
```bash
git diff HEAD -- src/main/java/...   # what's changed in source
git diff HEAD -- src/main/resources/  # what's changed in resources/migrations
```
Cross-reference diffs with BACKEND_TODO items to confirm what's actually implemented in the working copy.

## Step 6: Check for new untracked files
```bash
git status --short | grep '^??'       # new files
```
New files often indicate work in progress that hasn't been committed yet.

## Step 7: Compile status summary
Structure the response as:
1. **Active document** — which PLAN/BACKEND_TODO item is being worked on
2. **What's done** — committed to main
3. **What's in progress** — in working copy (staged + unstaged), organized by TODO item
4. **What's remaining** — unchecked items from BACKEND_TODO
5. **Risks/blockers** — compilation issues, inconsistencies, missing pieces

## Key files to check (in order)
1. `~/.nessy/projects/<project>/memory/MEMORY.md`
2. `BACKEND_TODO.md`
3. `git log --oneline -15`
4. `git status --short`
5. `git diff --stat`
6. `PLAN_*.md` headings
7. New untracked files

## When user says "I write the implementation myself"
Do NOT run compilation, do NOT modify files. Only provide the status summary and let the user decide what to do next. Ask which specific item they want to start with.
