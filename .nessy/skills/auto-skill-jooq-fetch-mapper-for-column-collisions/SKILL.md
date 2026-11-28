---
name: jooq-fetch-mapper-for-column-collisions
description: Use explicit fetch(RecordMapper) instead of fetchInto when JOIN produces duplicate column names or when you need to drop columns from the result set
source: auto-skill
extracted_at: '2026-09-05T08:21:20.458Z'
---

## Problem

`fetchInto(Dto.class)` maps columns to DTO fields **by name** using reflection. When a query produces duplicate column names (e.g., `reports.id` and `cars.id` both named `id`), `fetchInto` cannot disambiguate which column goes where. It either silently picks the wrong one or throws.

Additionally, `fetchInto` will try to map **every** column in the result set — if your DTO doesn't have a field for a column, it's ignored (usually fine), but if there are collisions, it breaks.

## Solution: `fetch(RecordMapper<T, R>)`

Use explicit lambda mapping where you control exactly which column goes where:

```java
// ❌ Breaks when JOIN produces duplicate column names
dslContext.select(REPORTS.ID, CARS.ID, REPORTS.CAR_ID, CARS.VIN, ...)
        .from(REPORTS)
        .join(CARS).on(REPORTS.CAR_ID.eq(CARS.ID))
        .fetchInto(ModerationQueueItemDto.class);

// ✅ Explicit mapping — no ambiguity
dslContext.select(REPORTS.ID, REPORTS.CAR_ID, CARS.VIN, CARS.MAKE, CARS.MODEL,
                CARS.YEAR, REPORTS.INSPECTOR_ID, REPORTS.VERSION_NO, REPORTS.CREATED_AT)
        .from(REPORTS)
        .join(CARS).on(REPORTS.CAR_ID.eq(CARS.ID))
        .where(REPORTS.STATUS.eq("pending_review").and(REPORTS.DELETED_AT.isNull()))
        .orderBy(REPORTS.CREATED_AT.asc())
        .fetch(r -> new ModerationQueueItemDto(
                r.get(REPORTS.ID),
                r.get(REPORTS.CAR_ID),
                r.get(CARS.VIN),
                r.get(CARS.MAKE),
                r.get(CARS.MODEL),
                r.get(CARS.YEAR),
                r.get(REPORTS.INSPECTOR_ID),
                r.get(REPORTS.VERSION_NO),
                r.get(REPORTS.CREATED_AT)));
```

## When to use which

| Scenario | Approach |
|---|---|
| Single table, no name collisions | `fetchInto(Dto.class)` — shorter, idiomatic |
| JOIN with same column names (e.g., both tables have `id`) | `fetch(r -> new Dto(r.get(FIELD)))` |
| Need to drop columns from result set | `fetch(r -> new Dto(...))` — only select what you need |
| Column names match DTO fields exactly, no collisions | `fetchInto(Dto.class)` — snake_case → camelCase works automatically |

## Why `r.get(FIELD)` is type-safe

`r.get(REPORTS.ID)` returns `UUID`, `r.get(REPORTS.VERSION_NO)` returns `Integer`, etc. The jOOQ field object carries the type. If you pass the wrong type to the DTO constructor, the compiler catches it — no silent runtime bugs.

## Why not use `.as()` to rename columns

You could rename columns to avoid collisions:

```java
CARS.ID.as("carsDbId"), REPORTS.ID.as("reportsDbId")
```

Then `fetchInto` might work. But this requires adding fields to the DTO for the renamed columns — which is wasteful if you don't actually need those fields (e.g., `cars.id` is irrelevant for a moderation queue item). Explicit mapping avoids the detour entirely.

## Common mistake: `fetchOneInto` vs `fetchInto`

- `fetchOneInto(Dto.class)` — returns a **single** DTO, expects exactly one row. Use when the query returns one row (e.g., by primary key).
- `fetchInto(Dto.class)` — returns a **List**, expects zero or more rows. Use for queries that can return multiple rows.

```java
// ❌ Wrong: fetchOneInto returns one, but you declared List
List<ModerationHistoryEntryDto> history = dslContext.selectFrom(MODERATION_LOG)
        .where(MODERATION_LOG.REPORT_ID.eq(reportId))
        .fetchOneInto(ModerationHistoryEntryDto.class);  // compilation error

// ✅ Correct: fetchInto returns List
List<ModerationHistoryEntryDto> history = dslContext.selectFrom(MODERATION_LOG)
        .where(MODERATION_LOG.REPORT_ID.eq(reportId))
        .orderBy(MODERATION_LOG.CREATED_AT.desc())
        .fetchInto(ModerationHistoryEntryDto.class);
```

For single-table queries with no column name collisions (like `moderation_log`), `fetchInto` works fine because jOOQ maps `snake_case` columns to `camelCase` fields automatically.

## Trade-offs

**Pros:**
- Fully under your control — no ambiguity
- Type-safe at compile time
- No reflection overhead

**Cons:**
- More verbose — lambda with N `r.get(...)` calls
- Manual sync — if you add a field to DTO, you must update the mapper
- You must know the column types (jOOQ fields carry them, but the DTO constructor expects specific types)
