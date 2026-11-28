---
name: auto-skill-spring-integration-test-setup-pattern
description: Integration test skeleton — truncate ordering, test config properties, enum .getCode() vs .toString(), @MockitoBean, direct DB fixtures
source: auto-skill
extracted_at: '2026-09-20T12:00:00.000Z'
---

## Pattern: Spring Integration Test Skeleton for This Project

When writing a new `*FlowTest` that extends `AbstractIntegrationTest`, follow these setup rules to avoid common failures.

### 1. Truncate ordering in `@BeforeEach`

FK constraints require truncating **leaf tables first**, then parent tables. Use `.cascade().execute()` on each:

```java
@BeforeEach
void setUp() {
    // Leaf tables (FK dependents) — truncate FIRST
    dsl.truncate(PURCHASES).cascade().execute();
    dsl.truncate(IDEMPOTENCY_KEYS).cascade().execute();
    dsl.truncate(REPORT_ACCESS_TOKENS).cascade().execute();
    dsl.truncate(PAYOUT_BATCHES).cascade().execute();
    dsl.truncate(INSPECTOR_PAYOUTS).cascade().execute();
    // Parent tables
    dsl.truncate(REPORTS).cascade().execute();
    dsl.truncate(CARS).cascade().execute();
    dsl.truncate(INSPECTORS).cascade().execute();
    dsl.truncate(ADMINS).cascade().execute();
    dsl.truncate(REPORT_REQUESTS).cascade().execute();
    dsl.truncate(USERS).cascade().execute();
}
```

**Why:** `IDEMPOTENCY_KEYS` has no FK but must be cleared explicitly — leftover keys break idempotency tests. `PURCHASES` references `REPORTS` and `USERS`, so it must come before them.

**Important:** Only truncate tables that tests actually touch. If a test doesn't need inspectors/reports, insert directly inside the test method (not in `@BeforeEach`) — this keeps tests independent and fast.

### 2. Test config properties for external services

External service credentials used in production (`application.yml`) often have empty defaults via `${VAR:}`. **Tests need real values.**

If `application.yml` has:
```yaml
bepaid:
  shop-id: ${BEPAID_SHOP_ID:}
  secret-key: ${BEPAID_SECRET_KEY:}
```

Add test values via `@DynamicPropertySource` in `AbstractIntegrationTest` (or the test class itself):

```java
@DynamicPropertySource
static void testProperties(DynamicPropertyRegistry registry) {
    registry.add("bepaid.shop-id", () -> "test");
    registry.add("bepaid.secret-key", () -> "test");
}
```

**Why:** `application-test.yml` is NOT loaded as an active profile — it's only read manually for S3 config. Properties in `@TestPropertySource(properties = ...)` only work for `@WebMvcTest`, not `@SpringBootTest(RANDOM_PORT)`.

### 3. Enum `.getCode()` vs `.toString()` for DB values

**Bug:** `ReportStatus.PUBLISHED.toString()` returns `"PUBLISHED"` (uppercase), but the DB stores `"published"` (lowercase code).

**Fix:** Always use `.getCode()`:
```java
.set(REPORTS.STATUS, ReportStatus.PUBLISHED.getCode())  // "published"
// NOT:
// .set(REPORTS.STATUS, ReportStatus.PUBLISHED.toString())  // "PUBLISHED" — won't match!
```

**Why:** `requirePublishedReport()` filters by `ReportStatus.PUBLISHED.getCode()`, so a report inserted with `"PUBLISHED"` will never be found.

### 4. `@MockitoBean` for external clients

Mock external HTTP clients to avoid real network calls:

```java
@MockitoBean
private BePaidClient bePaidClient;
```

Then mock specific methods in each test:
```java
lenient().when(bePaidClient.createCheckout(any(), anyLong(), anyString()))
    .thenReturn(new BePaidCheckoutResponse(new BePaidCheckoutResponse.Checkout("fake-token")));

lenient().when(bePaidClient.getCheckoutStatus(anyString()))
    .thenReturn(new BePaidCheckoutStatusResponse(
        new BePaidCheckoutStatusResponse.Checkout(
            "token",
            new BePaidCheckoutStatusResponse.GatewayResponse(
                new BePaidCheckoutStatusResponse.Payment("tx-uid-123", "successful", 100000L, "BYN")
            )
        )
    ));
```

**Use `lenient()`** because the mock is only active for specific tests, not all.

### 5. Direct DB inserts for test fixtures

For tests that only need a row in a specific state (not full HTTP flow), insert directly:

```java
private UUID insertPublishedReport(UUID inspectorId, long priceByn) {
    UUID carId = dsl.insertInto(CARS)
            .set(CARS.MAKE, "Toyota").set(CARS.MODEL, "Camry").set(CARS.YEAR, 2020)
            .returning(CARS.ID).fetchOne(CARS.ID);

    return dsl.insertInto(REPORTS)
            .set(REPORTS.CAR_ID, carId)
            .set(REPORTS.INSPECTOR_ID, inspectorId)
            .set(REPORTS.STATUS, ReportStatus.PUBLISHED.getCode())
            .set(REPORTS.PRICE_BYN, priceByn)
            .returning(REPORTS.ID).fetchOne(REPORTS.ID);
}
```

**When to use:** When the test only needs a row with specific status — not the full creation flow.

**When NOT to use:** When you want to verify the HTTP flow itself (e.g., moderation tests that test submit→approve→publish chain).

### 6. TestNotificationSender assertions

`TestNotificationSender.notify()` stores messages as `destination + ": " + message`:

```java
// Buyer got notification
assertThat(testNotificationSender.getMessages()).hasSize(1);
assertThat(testNotificationSender.getMessages()).anyMatch(m -> m.contains("buyer@example.com"));

// Inspector did NOT get notification
assertThat(testNotificationSender.getMessages()).noneMatch(m -> m.contains("inspector@test.com"));
```

### 7. Wire-DTO `@JsonNaming(SnakeCaseStrategy)` — JSON in tests must match wire format

Classes annotated with `@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)` expect **snake_case** JSON keys. The test body must use the same format as the real external API, not your domain naming convention.

```java
// Wire-DTO:
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record Transaction(String uid, String status, long amount, String currency, String trackingId) {}

// ❌ WRONG — camelCase (your domain style)
"{\"transaction\":{\"uid\":\"1\",\"status\":\"successful\",\"trackingId\":\"abc\"}}"

// ✅ CORRECT — snake_case (bePaid wire format)
"{\"transaction\":{\"uid\":\"1\",\"status\":\"successful\",\"tracking_id\":\"abc\"}}"
```

**Why:** Jackson maps `trackingId` (Java field) → `tracking_id` (JSON key). If the test sends `trackingId`, Jackson doesn't find a matching field → stays `null` → NPE downstream when code calls `UUID.fromString(null)`.

### 8. `BEPAID_REQUEST_FAILED` → 502 BAD_GATEWAY (not 409)

In `ErrorCode`, `BEPAID_REQUEST_FAILED` maps to `HttpStatus.BAD_GATEWAY` (502), not `CONFLICT` (409). When testing failure paths:

```java
// ✅ CORRECT
assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
assertThat(response.getBody().getProperties().get("errorCode"))
        .isEqualTo(ErrorCode.BEPAID_REQUEST_FAILED.getCode());

// ❌ WRONG — this is for business conflicts (duplicate purchase, report not published)
assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
```

### 9. Common bugs to watch for

| Bug | Symptom | Fix |
|-----|---------|---|
| Copy-paste wrong response type | `InitiatePurchaseResponse` has no `getProperties()` | Match response type to endpoint |
| `toString()` vs `.getCode()` on enum | DB query finds nothing | Always use `.getCode()` |
| Empty config values in tests | 401 on webhook, NPE | Add `@DynamicPropertySource` |
| Missing truncate | Tests pass alone, fail in suite | Add all FK-dependent tables |
| `Set.equals(String)` | Always false | Use `.contains()` |
| `Optional.isPresent()` / `isEmpty()` inverted | Logic reversed | Double-check condition |
| `@PostMapping("/")` trailing slash | 404 on `/purchases` (Spring 6) | Use `@PostMapping("")` or `@PostMapping` |
| Wire-DTO snake_case mismatch | `null` field → NPE downstream | Test JSON must match external API format |
| Wrong HTTP status for error code | Assertion fails (e.g. CONFLICT vs BAD_GATEWAY) | Check `ErrorCode` enum for actual mapping |
