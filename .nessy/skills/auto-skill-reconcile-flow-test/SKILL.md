---
name: auto-skill-reconcile-flow-test
description: BePaidReconcileService integration test patterns — age filter, uid-claim, nested DTO mocking (project)
source: auto-skill
extracted_at: '2026-09-21T15:45:00.000Z'
---

## Pattern: Reconcile Flow Test for BePaidReconcileService

Reconcile checks for "stuck" pending purchases older than 1 hour and polls bePaid for their real status. Tests must **explicitly control `created_at`** and **mock the nested checkout-status DTO**.

### 1. The age filter — `created_at` must be set explicitly

```java
// Reconcile selects: WHERE status='pending' AND created_at < now()-1h AND token IS NOT NULL
// If you don't set created_at, it defaults to now() → reconcile skips it silently
```

**OLD purchases** (should be picked up):
```java
dsl.insertInto(PURCHASES)
    .set(PURCHASES.CREATED_AT, OffsetDateTime.now().minusHours(2))  // older than 1h
    ...
```

**FRESH purchase** (should be skipped):
```java
dsl.insertInto(PURCHASES)
    .set(PURCHASES.CREATED_AT, OffsetDateTime.now())  // now → excluded by filter
    ...
```

**Why:** Without explicit `created_at`, the default `now()` means reconcile's `created_at < now()-1h` filter excludes the row. The test "silently does nothing" — no assertion fails, no bug is caught.

### 2. Mocking nested wire-DTO responses

`reconcile()` reads deeply: `response.checkout().gatewayResponse().payment().status()`. Build the full nested structure:

```java
private BePaidCheckoutStatusResponse successfulResponse(String token, String uid) {
    return new BePaidCheckoutStatusResponse(
        new BePaidCheckoutStatusResponse.Checkout(token,
            new BePaidCheckoutStatusResponse.GatewayResponse(
                new BePaidCheckoutStatusResponse.Payment(uid, "successful", 100000L, "BYN"))));
}

private BePaidCheckoutStatusResponse failedResponse(String token, String uid) {
    return new BePaidCheckoutStatusResponse(
        new BePaidCheckoutStatusResponse.Checkout(token,
            new BePaidCheckoutStatusResponse.GatewayResponse(
                new BePaidCheckoutStatusResponse.Payment(uid, "failed", 100000L, "BYN"))));
}
```

Mock by any token:
```java
Mockito.when(bePaidClient.getCheckoutStatus(Mockito.any()))
    .thenReturn(successfulResponse("token-1", "uid-1"));
```

### 3. Idempotency via pre-inserted `idempotency_keys`

To test that reconcile doesn't double-pay when a `uid` was already processed:

```java
// Pre-insert the uid that the mock will return
dsl.insertInto(IDEMPOTENCY_KEYS)
    .set(IDEMPOTENCY_KEYS.IDEMPOTENCY_KEY, "uid-1")
    .execute();

// Mock returns the same uid
Mockito.when(bePaidClient.getCheckoutStatus(Mockito.any()))
    .thenReturn(successfulResponse("token-4", "uid-1"));

reconcileService.reconcile();

// Purchase stays pending — claim("uid-1") returns false
assertThat(purchase.getStatus()).isEqualTo("pending");
assertThat(payoutCount).isZero();
assertThat(tokenCount).isZero();
```

**Why:** `idempotencyService.claim(uid)` does `INSERT ... ON CONFLICT DO NOTHING`. If the key already exists, it returns `false`, and `applySuccessfulPayment` is never called.

### 4. Verify "nothing happened" with `never()`

For the "young purchase skipped" test, verify the mock was never called:

```java
reconcileService.reconcile();
Mockito.verify(bePaidClient, never()).getCheckoutStatus(Mockito.any());
```

This proves the age filter excluded the purchase before any external call was made.

### 5. Fixture chain for reconciliation

Reconcile needs a full purchase chain (purchase → report → car → inspector + buyer):

```java
private UUID insertPurchase(UUID buyerId, UUID reportId, String status, String token, OffsetDateTime createdAt) {
    return dsl.insertInto(PURCHASES)
        .set(PURCHASES.REPORT_ID, reportId)
        .set(PURCHASES.BUYER_ID, buyerId)
        .set(PURCHASES.STATUS, status)
        .set(PURCHASES.AMOUNT_BYN, 100000L)
        .set(PURCHASES.BEPAID_CHECKOUT_TOKEN, token)
        .set(PURCHASES.CREATED_AT, createdAt)
        .returning(PURCHASES.ID).fetchOne(PURCHASES.ID);
}
```

### 6. Test cases for reconcile

| Case | Setup | Mock | Assert |
|------|-------|------|--------|
| Successful | old purchase, status `pending` | `successful` + fresh uid | purchase `paid`, payout 80000, token, notification |
| Failed | old purchase, status `pending` | `failed` + fresh uid | purchase `failed`, no payout, no token |
| Young | fresh purchase (created_at = now) | any | purchase still `pending`, mock never called |
| Duplicate uid | old purchase, pre-insert uid in idempotency_keys | `successful` + same uid | purchase still `pending`, no payout, no token |

### 7. Truncate ordering for reconcile tests

Same FK graph as purchase tests, but add reconcile-specific tables:

```java
dsl.truncate(INSPECTOR_PAYOUTS).cascade().execute();
dsl.truncate(PAYOUT_BATCHES).cascade().execute();
dsl.truncate(REPORT_ACCESS_TOKENS).cascade().execute();
dsl.truncate(IDEMPOTENCY_KEYS).cascade().execute();
dsl.truncate(PURCHASES).cascade().execute();
dsl.truncate(REPORTS).cascade().execute();
dsl.truncate(CARS).cascade().execute();
dsl.truncate(INSPECTORS).cascade().execute();
dsl.truncate(USERS).cascade().execute();
```

### 8. Common pitfalls

| Bug | Symptom | Fix |
|-----|---------|---|
| No explicit `created_at` | Reconcile silently skips purchase | Set `now().minusHours(2)` for old, `now()` for fresh |
| Missing mock for `getCheckoutStatus` | Real HTTP call to bePaid | `@MockitoBean BePaidClient` + `when(...).thenReturn(...)` |
| Same uid across tests | Idempotency blocks unrelated tests | Use distinct uids per test |
| Pre-inserted uid in wrong test | Unrelated test blocked by idempotency | Only pre-insert uid in the idempotency test |
| `fetchOne()` returns null | Table wasn't truncated or FK broken | Verify truncate order and FK chain |
