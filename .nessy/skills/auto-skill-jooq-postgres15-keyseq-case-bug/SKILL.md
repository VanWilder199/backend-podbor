---
name: jooq-postgres15-keyseq-case-bug
description: Fix JOOQ "Field key_seq is not contained in row type" error when generating tables on PostgreSQL 15+
source: auto-skill
extracted_at: '2026-08-06T15:26:00.000Z'
---

## Symptom

JOOQ code generation fails with:

```
SEVERE Error while generating table public.otp_codes
java.lang.RuntimeException: java.lang.IllegalArgumentException: Field "key_seq" is not contained in row type (
  "PKTABLE_CAT",
  "pg_namespace"."PKTABLE_SCHEM",
  "pg_class"."PKTABLE_NAME",
  "pg_attribute"."PKCOLUMN_NAME",
  "FKTABLE_CAT",
  "pg_namespace"."FKTABLE_SCHEM",
  "pg_class"."FKTABLE_NAME",
  "pg_attribute"."FKCOLUMN_NAME",
  "KEY_SEQ",
  ...
)
```

Generated files include `OtpCodesRecord.java` but NOT `OtpCodes.java`. `Tables.java` and `Public.java` import `OtpCodes` which doesn't exist, causing compilation failure.

## Root Cause

JOOQ 3.17.0–3.19.16 queries PostgreSQL system tables to resolve foreign key relationships. PostgreSQL 15 returns column aliases in **uppercase** (`KEY_SEQ`), but JOOQ expects **lowercase** (`key_seq`). This causes `IllegalArgumentException` and the table is silently skipped from generation — but references to it remain in generated `Tables.java` and `Public.java`.

## Diagnosis

```bash
./gradlew generateJooq --info 2>&1 | grep -i "otp_codes\|Error while"
# Look for: SEVERE Error while generating table public.otp_codes
```

Check generated files:
```bash
ls build/generated-sources/jooq/by/marketplace/jooq/tables/ | grep -i otp
# You'll see OtpRateLimits.java but NOT OtpCodes.java
# records/ will have OtpCodesRecord.java (references missing OtpCodes)
```

## Solutions

### Option A: Downgrade PostgreSQL to 14 (quickest)

Change `docker-compose.yml`:
```yaml
image: postgres:14-alpine
```
Then `docker compose down -v && docker compose up -d postgres && ./gradlew clean generateJooq compileJava`

### Option B: Upgrade JOOQ to 4.0.0+

```groovy
jooqVersion = '4.0.0'  # or latest
```
Then `./gradlew clean generateJooq compileJava`

### Option C: Disable relation fetching (workaround)

In `build.gradle`, inside `generator.database`:
```groovy
getRelations = false
```
This skips FK resolution entirely. Only needed if stuck on PG 15 + JOOQ < 4.0.

## Prevention

- Always run `./gradlew clean generateJooq compileJava` after any schema change
- Watch for `SEVERE Error while generating table` in JOOQ logs — it silently skips tables
- `build/` is non-reproducible; always start with `clean` when generation seems stale
