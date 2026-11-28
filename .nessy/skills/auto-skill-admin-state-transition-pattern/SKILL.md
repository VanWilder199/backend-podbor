---
name: admin-state-transition-pattern
description: Guard method cascade for state transitions + separate admin controllers from Telegram controllers (security chain mismatch) (project)
source: auto-skill
extracted_at: '2026-09-24T11:47:01.536Z'
---

## Guard method cascade for state transitions

When an entity has state transitions (e.g. `pending → verified`, `pending/verified → banned`), use **cascading guard methods** that check state BEFORE mutating. Pattern from `InspectorServiceImpl` and `ModerationServiceImpl`.

### Structure

```java
// 1. Base guard — existence check
private InspectorsRecord requireInspector(UUID id) {
    InspectorsRecord record = dsl.selectFrom(INSPECTORS)
            .where(INSPECTORS.ID.eq(id))
            .fetchOne();
    if (record == null) {
        throw new AppException(ErrorCode.INSPECTOR_NOT_FOUND); // 404
    }
    return record;
}

// 2. State-specific guards — cascade from base
private InspectorsRecord requirePendingInspector(UUID id) {
    InspectorsRecord record = requireInspector(id);
    if (!"pending".equals(record.getStatus())) {
        throw new AppException(ErrorCode.INSPECTOR_NOT_PENDING); // 409
    }
    return record;
}

private InspectorsRecord requireNotBanned(UUID id) {
    InspectorsRecord record = requireInspector(id);
    if ("banned".equals(record.getStatus())) {
        throw new AppException(ErrorCode.INSPECTOR_ALREADY_BANNED); // 409
    }
    return record;
}
```

### Service method using guards

```java
@Transactional
public InspectorDto verifyInspector(UUID inspectorId, UUID adminId) {
    InspectorsRecord inspector = requirePendingInspector(inspectorId); // guard

    dsl.update(INSPECTORS)
            .set(INSPECTORS.STATUS, "verified")
            .where(INSPECTORS.ID.eq(inspectorId))
            .execute();

    notificationSender.notify(Channel.EMAIL, inspector.getEmail(),
            "Ваш аккаунт подборщика подтверждён");

    return findByTelegramId(inspector.getTelegramUserId()); // re-read after UPDATE
}
```

### Key rules

- **Guard BEFORE mutation** — check state, then mutate. Never mutate then check.
- **Cascade from base** — `requirePendingInspector` calls `requireInspector`, not raw DB query. Keeps existence check in one place.
- **Work with `TableRecord`** (not DTO) — guards return generated JOOQ record with getters, DTOs are only for API boundaries.
- **`@Transactional`** — mark methods that write to DB. Even with single UPDATE, it's discipline: if a second write is added later, the transaction is already there.
- **Re-read after UPDATE** — `InspectorsRecord` in memory is a frozen snapshot. After `UPDATE`, re-read via `findByTelegramId()`. **Never use `RETURNING`** — it returns records with null fields in this project's jOOQ setup (see section below).

## ⚠️ `UPDATE ... RETURNING` returns incomplete records (jOOQ bug)

**Critical project-specific bug:** `dsl.update(...).returning(TABLE).fetchOne()` returns a record with **null fields** (e.g. `telegramUserId = null`). When `mapper.toDto()` auto-unboxes `Long` → `long`, it throws `NullPointerException` → HTTP **500**.

### Symptom

```
java.lang.NullPointerException: Cannot invoke "java.lang.Long.longValue()" 
because the return value of "InspectorsRecord.getTelegramUserId()" is null
```

### Wrong (triggers NPE → 500)

```java
InspectorsRecord updated = dsl.update(INSPECTORS)
        .set(INSPECTORS.STATUS, "verified")
        .where(INSPECTORS.ID.eq(id))
        .returning(INSPECTORS)        // ← returns record with null fields!
        .fetchOne();

return mapper.toDto(updated);      // ← NPE on auto-unboxing Long → long
```

### Correct (re-read via SELECT)

```java
dsl.update(INSPECTORS)
        .set(INSPECTORS.STATUS, "verified")
        .where(INSPECTORS.ID.eq(id))
        .execute();                    // ← no RETURNING

return findByTelegramId(inspector.getTelegramUserId()); // ← fresh SELECT, all fields populated
```

### Why this happens

jOOQ's `UPDATE ... RETURNING` in this project's setup does not populate all columns of the returned record — only the modified column is guaranteed. Other columns (like `telegram_user_id`) are null. This is NOT standard PostgreSQL behavior; it's a jOOQ version / dialect interaction quirk in this project.

### Debugging tip

If a test expects HTTP 200 but gets **500** (not 404/409), the error is likely an unhandled exception in the service layer (NPE, not AppException). Check for `UPDATE ... RETURNING` + `mapper.toDto()` — replace with `execute()` + re-read.

## Separate admin controllers from Telegram controllers

**Critical security issue:** Spring Security `SecurityFilterChain` matches by URL prefix, NOT by controller class. If you put admin endpoints in a Telegram-secured controller, they'll be protected by Telegram auth, not JWT admin auth.

### Wrong (security hole)

```java
// InspectorController has @RequestMapping("/inspector")
// SecurityConfig: inspectorChain.securityMatcher("/inspector/**")
@RestController
@RequestMapping("/inspector")
public class InspectorController {
    // This gets URL /inspector/admin/inspectors — protected by inspectorChain (Telegram)!
    @GetMapping("/admin/inspectors")
    public ResponseEntity<?> list(...) { ... }
}
```

### Correct

```java
// New class, new package path
@RestController
@RequestMapping("/admin/inspectors")
@RequiredArgsConstructor
public class AdminInspectorController {
    // URL /admin/inspectors matches adminChain.securityMatcher("/admin/**")
    // Protected by JWT + hasRole("ADMIN")
}
```

### Why this happens

- `@RequestMapping("/inspector")` on class + `@GetMapping("/admin/inspectors")` on method → Spring concatenates: **`/inspector/admin/inspectors`**
- `SecurityConfig` has two chains: `inspectorChain` matches `/inspector/**` (Telegram HMAC), `adminChain` matches `/admin/**` (JWT + ADMIN role)
- The URL `/inspector/admin/inspectors` matches `inspectorChain`, NOT `adminChain`
- `@AuthenticationPrincipal UUID adminId` in a Telegram-secured endpoint → `ClassCastException` (principal is `TelegramUser`, not `UUID`)

### Rule

**Every admin endpoint gets its own controller class** with `@RequestMapping("/admin/...")`. Never mix Telegram and JWT endpoints in the same controller.

## Error code semantics

| Status code | When | Example |
|---|---|---|
| `404` | Entity not found | `INSPECTOR_NOT_FOUND` |
| `409` | Invalid state transition | `INSPECTOR_NOT_PENDING`, `INSPECTOR_ALREADY_BANNED` |
| `403` | Forbidden (wrong identity/status) | `INSPECTOR_BANNED` (banned user tries to create report) |

## Re-read after UPDATE

`InspectorsRecord` is a **frozen snapshot** from the `SELECT` that fetched it. `UPDATE` changes the DB row but not the in-memory object.

```java
InspectorsRecord inspector = requirePendingInspector(id); // status = "pending" in memory

dsl.update(INSPECTORS).set(INSPECTORS.STATUS, "verified").where(...).execute();

// inspector.getStatus() STILL returns "pending" ❌
// Must re-read to get fresh state:
return findByTelegramId(inspector.getTelegramUserId()); // ✅ fresh SELECT

// ⚠️ NEVER use .returning(INSPECTORS).fetchOne() — it returns null fields in this project's jOOQ setup
```

## Bounded context placement for controllers

Controller placement follows bounded context, not entity name. `PayoutController` lives in `purchase/controller/` (package `by.marketplace.purchase.controller`), not in `inspector/controller/` — even though it deals with inspector payouts. The admin prefix (`/admin/payouts`) determines the security chain, but the package determines the bounded context and keeps related controllers together (`PurchaseController`, `BePaidWebhookController`, `PayoutController` — all in `purchase/controller/`).

Rule: place admin controllers in the same package as the domain they operate on, not the entity they reference.
