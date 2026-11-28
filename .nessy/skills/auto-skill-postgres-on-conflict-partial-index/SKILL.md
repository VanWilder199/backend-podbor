---
name: auto-skill-postgres-on-conflict-partial-index
description: PostgreSQL partial unique index (WHERE) breaks ON CONFLICT — use full UNIQUE CONSTRAINT instead
source: auto-skill
extracted_at: '2026-08-21T11:15:00.000Z'
---

## Problem

When using `ON CONFLICT` in PostgreSQL, the conflict target must match a **full** unique constraint or unique index. Partial indexes (with `WHERE` clause) do NOT work as conflict targets.

### Symptom

```
ERROR: there is no unique or exclusion constraint matching the ON CONFLICT specification
```

### Root cause

Using a partial unique index:
```sql
CREATE UNIQUE INDEX idx ON cars (avby_listing_url) WHERE avby_listing_url IS NOT NULL;
```

Then trying:
```java
dsl.insertInto(CARS)
    .set(...)
    .onConflict(CARS.AVBY_LISTING_URL)  // ❌ FAILS — no full unique constraint
    .doNothing()
    .execute();
```

### Fix

Replace the partial index with a full `UNIQUE CONSTRAINT`:

```sql
CREATE TABLE cars(
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    avby_listing_url TEXT,
    ...
    CONSTRAINT cars_avby_listing_url_unique UNIQUE (avby_listing_url)
);
```

Or if you need the partial uniqueness (skip nulls), add a partial unique **index separately** — the constraint provides the `ON CONFLICT` target, the partial index provides the performance:

```sql
CREATE TABLE cars(
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    avby_listing_url TEXT,
    CONSTRAINT cars_avby_listing_url_unique UNIQUE (avby_listing_url)
);

-- Optional: partial index for query performance (nulls excluded)
CREATE UNIQUE INDEX cars_avby_url_partial ON cars (avby_listing_url)
    WHERE avby_listing_url IS NOT NULL;
```

### How to apply

When you see `ON CONFLICT` in JOOQ code (`.onConflict(TABLE.COLUMN).doNothing()` or `.doUpdate().set(...)`):
1. Verify the column has a **full** `UNIQUE CONSTRAINT` in the migration
2. Check `psql -c "\d TABLE_NAME"` — look for `CONSTRAINT ... UNIQUE` in the output
3. Partial indexes (`WHERE ...`) alone are NOT sufficient for `ON CONFLICT`

### Flyway checksum after migration changes

If you modify an existing migration file that was already applied, Flyway will fail with:
```
Validate failed: Migration checksum mismatch for migration version XXX
```

Fix options:
1. Drop and recreate the DB (for local/dev)
2. Use `flyway repair` to update the schema history table
3. Never modify already-applied migrations in production — create a new migration instead
