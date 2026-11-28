---
name: jooq-admins-not-found
description: Fix "cannot find symbol: class Admins" JOOQ generation errors caused by Flyway migration typos and stale generated code
source: auto-skill
extracted_at: '2026-08-06T11:58:58.341Z'
---

## Problem

JOOQ code generation fails with `cannot find symbol: class Admins` errors during `compileJava`, even though the `admins` table exists in the database.

## Root causes (usually combined)

1. **Typo in Flyway migration** — e.g., `totp_secrect` instead of `totp_secret`. PostgreSQL stores the column as-is (possibly truncated). JOOQ reads the real column name and generates code referencing it, but other generated files (like `Tables.java`) reference the expected name. Mismatch causes compile errors.

2. **Stale generated JOOQ files** — Old generated files referencing a table that no longer exists (or vice versa) remain in `build/generated-sources/jooq`. JOOQ's "Removing excess files" only removes files for tables that were scanned in the current run, but cross-references in remaining files still point to missing classes.

3. **Flyway checksum validation** — Changing a migration file after it's been applied causes `Validate failed: Migrations have failed validation` because the checksum stored in `flyway_schema_history` doesn't match the file.

## Fix procedure

### Step 1: Fix the migration file
Check for typos in column names, types, etc. in `src/main/resources/db/migration/`. Ensure the migration matches the intended schema.

### Step 2: Clean and regenerate
```bash
# Clean old generated sources
rm -rf build/generated-sources/jooq

# Regenerate (this also runs flywayMigrate)
./gradlew generateJooq
```

### Step 3: If Flyway checksum fails
If the migration was already applied and you changed it:
```bash
# Option A: Clean entire DB (local dev only)
./gradlew flywayClean
./gradlew flywayMigrate

# Option B: Undo last migration, then re-apply
./gradlew flywayUndo -Pflyway.undoCount=1
./gradlew flywayMigrate
```

### Step 4: Verify the DB schema
```bash
docker-compose exec postgres psql -U marketplace -d marketplace -c "\d admins"
```
Confirm column names match what the migration intends. If the DB has a truncated/misspelled column (e.g., `totp_secrec`), you must drop and recreate the table.

### Step 5: Compile
```bash
./gradlew compileJava
```

## Prevention

- Always double-check column names in migration files before applying.
- After changing a migration that's already been applied, either clean the DB or undo before re-applying.
- If JOOQ generation succeeds but compile fails, clean `build/generated-sources/jooq` first — stale files are the most common culprit.
