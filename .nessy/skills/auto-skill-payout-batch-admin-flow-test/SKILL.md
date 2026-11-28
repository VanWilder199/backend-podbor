---
name: auto-skill-payout-batch-admin-flow-test
description: Payout batch admin integration test patterns — scheduler invocation, markAsPaid idempotency guard, listBatches with status filter and JOIN verification (project)
source: auto-skill
extracted_at: '2026-09-26T10:54:08.234Z'
---

## Payout Batch Admin Integration Test Patterns

Integration tests for admin payout batch management endpoints (`/admin/payouts`). Pattern from `PayoutBatchAdminFlowTest`.

### 1. Test class structure

```java
public class PayoutBatchAdminFlowTest extends AbstractIntegrationTest {
    private static final String ADMIN_EMAIL = "admin@example.com";
    private static final String ADMIN_PASSWORD = "password";
    private static final String ADMIN_TOTP_SECRET = "secret";

    private final TestRestTemplate restTemplate;
    private final DSLContext dsl;
    private final PayoutBatchScheduler payoutBatchScheduler;
    private final TestNotificationSender testNotificationSender;
    private final PasswordEncoder passwordEncoder;

    @Autowired
    public PayoutBatchAdminFlowTest(DSLContext dsl, PayoutBatchScheduler payoutBatchScheduler,
                                    TestNotificationSender testNotificationSender,
                                    TestRestTemplate restTemplate, PasswordEncoder passwordEncoder) {
        // ...
    }
```

### 2. Admin fixture in setUp

**Must truncate ADMINS before inserting** — otherwise duplicate email hits unique constraint on second test run:

```java
@BeforeEach
public void setUp() {
    dsl.truncate(ADMINS).cascade().execute();
    dsl.truncate(INSPECTOR_PAYOUTS).cascade().execute();
    dsl.truncate(PAYOUT_BATCHES).cascade().execute();
    // ... other truncates

    testNotificationSender.clearMessages();

    dsl.insertInto(ADMINS)
            .set(ADMINS.EMAIL, ADMIN_EMAIL)
            .set(ADMINS.PASSWORD_HASH, passwordEncoder.encode(ADMIN_PASSWORD))
            .set(ADMINS.TOTP_SECRET, ADMIN_TOTP_SECRET)
            .execute();
}
```

### 3. Fixtures

**Insert inspector** — returns ID:
```java
private UUID insertInspector(long telegramUserId, String mobile, String email) {
    return dsl.insertInto(INSPECTORS)
            .set(INSPECTORS.TELEGRAM_USER_ID, telegramUserId)
            .set(INSPECTORS.FULL_NAME, InspectorUtils.FIRST_NAME)
            .set(INSPECTORS.PHONE, mobile)
            .set(INSPECTORS.EMAIL, email)
            .returning(INSPECTORS.ID)
            .fetchOne(INSPECTORS.ID);
}
```

**Insert payout** — creates full FK graph: `CARS → REPORTS (published) → PURCHASES (paid) → INSPECTOR_PAYOUTS`:
```java
private UUID insertPayout(UUID inspectorId, long amount) {
    UUID carId = dsl.insertInto(CARS)
            .set(CARS.MAKE, "Tesla").set(CARS.MODEL, "Model S").set(CARS.YEAR, 2022)
            .returning(CARS.ID).fetchOne(CARS.ID);

    UUID reportId = dsl.insertInto(REPORTS)
            .set(REPORTS.CAR_ID, carId)
            .set(REPORTS.INSPECTOR_ID, inspectorId)
            .set(REPORTS.PRICE_BYN, amount)
            .set(REPORTS.STATUS, ReportStatus.PUBLISHED.getCode())
            .returning(REPORTS.ID).fetchOne(REPORTS.ID);

    UUID buyerId = dsl.insertInto(USERS)
            .set(USERS.EMAIL, "buyer-" + UUID.randomUUID() + "@test.com")
            .returning(USERS.ID).fetchOne(USERS.ID);

    UUID purchaseId = dsl.insertInto(PURCHASES)
            .set(PURCHASES.REPORT_ID, reportId)
            .set(PURCHASES.BUYER_ID, buyerId)
            .set(PURCHASES.AMOUNT_BYN, amount)
            .set(PURCHASES.STATUS, "paid")
            .returning(PURCHASES.ID).fetchOne(PURCHASES.ID);

    return dsl.insertInto(INSPECTOR_PAYOUTS)
            .set(INSPECTOR_PAYOUTS.PURCHASE_ID, purchaseId)
            .set(INSPECTOR_PAYOUTS.INSPECTOR_ID, inspectorId)
            .set(INSPECTOR_PAYOUTS.AMOUNT_BYN, amount)
            .returning(INSPECTOR_PAYOUTS.ID).fetchOne(INSPECTOR_PAYOUTS.ID);
}
```

### 4. Direct scheduler invocation — no mocking needed

`createMonthlyBatches()` depends on `DSLContext` (real DB) and `NotificationSender` (interface, resolved to `TestNotificationSender` via `@Primary`). No `@MockitoBean` needed.

```java
@Test
void scheduler_aggregatesMultiplePayoutsPerInspector() {
    UUID inspector1 = insertInspector(InspectorUtils.USER_ID, "123456789", "test1@test.com");
    UUID inspector2 = insertInspector(InspectorUtils.SECOND_USER_ID, "987654321", "test2@test.com");

    insertPayout(inspector1, 100000);
    insertPayout(inspector1, 200000);
    insertPayout(inspector2, 300000);
    insertPayout(inspector2, 400000);

    payoutBatchScheduler.createMonthlyBatches();  // direct call, no @Scheduled trigger

    // inspector1 → 1 batch on 300000
    PayoutBatchesRecord b1 = dsl.selectFrom(PAYOUT_BATCHES)
            .where(PAYOUT_BATCHES.INSPECTOR_ID.eq(inspector1)).fetchOne();
    assertThat(b1.getAmountByn()).isEqualTo(300000L);
    assertThat(b1.getStatus()).isEqualTo("pending");

    // inspector2 → 1 batch on 700000
    PayoutBatchesRecord b2 = dsl.selectFrom(PAYOUT_BATCHES)
            .where(PAYOUT_BATCHES.INSPECTOR_ID.eq(inspector2)).fetchOne();
    assertThat(b2.getAmountByn()).isEqualTo(700000L);
    assertThat(b2.getStatus()).isEqualTo("pending");

    assertThat(testNotificationSender.getMessages()).hasSize(2);
}
```

**Key:** `@Scheduled` is only for auto-triggering. Direct method call on `@Component` bean works fine. `@Transactional` on the method means it auto-commits.

### 5. markAsPaid idempotency guard

The `markAsPaid` method has a guard: `WHERE id = ? AND status='pending'`. Second `pay` on already-paid batch returns 0 updated rows → `PAYOUT_NOT_FOUND` (404).

```java
@Test
void markAsPaid_onPending_thenSecondPay_returnsNotFound() throws CodeGenerationException {
    UUID inspectorId = insertInspector(InspectorUtils.USER_ID, "123456789", "test@example.com");
    insertPayout(inspectorId, 100000);
    payoutBatchScheduler.createMonthlyBatches();

    // Get batch ID AFTER scheduler creates it
    UUID batchId = dsl.select(PAYOUT_BATCHES.ID).from(PAYOUT_BATCHES)
            .where(PAYOUT_BATCHES.INSPECTOR_ID.eq(inspectorId))
            .fetchOne(PAYOUT_BATCHES.ID);

    HttpHeaders headers = AdminTestUtils.adminHeaders(restTemplate, ADMIN_EMAIL, ADMIN_PASSWORD, ADMIN_TOTP_SECRET);

    // First pay → 200
    ResponseEntity<Void> response1 = restTemplate.exchange(
            "/admin/payouts/{id}/pay", HttpMethod.POST,
            new HttpEntity<>(headers), Void.class, batchId);
    assertThat(response1.getStatusCode()).isEqualTo(HttpStatus.OK);

    // Verify DB state
    PayoutBatchesRecord b = dsl.selectFrom(PAYOUT_BATCHES)
            .where(PAYOUT_BATCHES.INSPECTOR_ID.eq(inspectorId)).fetchOne();
    assertThat(b.getStatus()).isEqualTo("paid");
    assertThat(b.getPaidAt()).isNotNull();

    // Second pay → 404 (guard: status must be 'pending')
    ResponseEntity<ProblemDetail> response2 = restTemplate.exchange(
            "/admin/payouts/{id}/pay", HttpMethod.POST,
            new HttpEntity<>(headers), ProblemDetail.class, batchId);
    assertErrorCode(response2, HttpStatus.NOT_FOUND, ErrorCode.PAYOUT_NOT_FOUND);
}
```

**Critical:** `{id}` is the `payout_batches.id`, NOT `inspector_id`. Passing wrong ID → 0 rows updated → 404.

### 6. listBatches with status filter + JOIN verification

Test that filter returns only matching rows AND JOIN fields are populated.

```java
@Test
void listBatches_withStatusFilter_returnsOnlyMatching_withInspectorInfo() throws CodeGenerationException {
    UUID inspectorId = insertInspector(InspectorUtils.USER_ID, "123456789", "test@example.com");

    // Create a "paid" batch directly (no HTTP call needed)
    dsl.insertInto(PAYOUT_BATCHES)
            .set(PAYOUT_BATCHES.INSPECTOR_ID, inspectorId)
            .set(PAYOUT_BATCHES.AMOUNT_BYN, 50000L)
            .set(PAYOUT_BATCHES.STATUS, "paid")
            .set(PAYOUT_BATCHES.PAID_AT, OffsetDateTime.now())
            .execute();

    // Create a "pending" batch via scheduler
    insertPayout(inspectorId, 100000);
    insertPayout(inspectorId, 100000);
    payoutBatchScheduler.createMonthlyBatches();

    HttpHeaders headers = AdminTestUtils.adminHeaders(restTemplate, ADMIN_EMAIL, ADMIN_PASSWORD, ADMIN_TOTP_SECRET);

    ResponseEntity<PayoutBatch[]> response = restTemplate.exchange(
            "/admin/payouts?status=pending", HttpMethod.GET,
            new HttpEntity<>(headers), PayoutBatch[].class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(response.getBody()).isNotNull();
    assertThat(response.getBody()).hasSize(1);  // only pending, paid excluded
    assertThat(response.getBody()[0].status()).isEqualTo("pending");

    // JOIN verification: inspector name/email populated
    assertThat(response.getBody()[0].inspectorEmail()).isEqualTo("test@example.com");
    assertThat(response.getBody()[0].inspectorName()).isEqualTo(InspectorUtils.FIRST_NAME);
}
```

**Why Option B (direct insert for paid batch):** Simpler than gong through HTTP `pay` endpoint. Focuses test on the filter behavior, not the pay flow (which is already tested separately).

### 7. Error code assertion helper

```java
private void assertErrorCode(ResponseEntity<ProblemDetail> response, HttpStatus status, ErrorCode code) {
    assertThat(response.getStatusCode()).isEqualTo(status);
    assertThat(response.getBody()).isNotNull();
    assertThat(response.getBody().getProperties().get("errorCode")).isEqualTo(code.toString());
}
```

### 8. Test naming convention

Project convention: `<action>_<condition>_<expectation>` (snake_case):

```java
@Test void scheduler_aggregatesMultiplePayoutsPerInspector() { ... }
@Test void markAsPaid_onPending_thenSecondPay_returnsNotFound() { ... }
@Test void listBatches_withStatusFilter_returnsOnlyMatching_withInspectorInfo() { ... }
```

## Common pitfalls discovered during implementation

### Generic erasure with `List.class`

```java
// ❌ Wrong: Jackson doesn't know element type at runtime
ResponseEntity<List<PayoutBatch>> response = restTemplate.exchange(
        "/admin/payouts", HttpMethod.GET, new HttpEntity<>(headers), List.class);
// → List<LinkedHashMap>, ClassCastException on body.get(0).status()

// ✅ Correct: array type preserves element type
ResponseEntity<PayoutBatch[]> response = restTemplate.exchange(
        "/admin/payouts", HttpMethod.GET, new HttpEntity<>(headers), PayoutBatch[].class);

// ✅ Alternative: ParameterizedTypeReference
ResponseEntity<List<PayoutBatch>> response = restTemplate.exchange(
        "/admin/payouts", HttpMethod.GET, new HttpEntity<>(headers),
        new ParameterizedTypeReference<List<PayoutBatch>>() {});
```

### `batchId` timing — must retrieve AFTER scheduler creates it

```java
// ❌ Wrong: batch doesn't exist yet
UUID batchId = dsl.select(PAYOUT_BATCHES.ID).from(PAYOUT_BATCHES)
        .where(PAYOUT_BATCHES.INSPECTOR_ID.eq(inspectorId)).fetchOne(PAYOUT_BATCHES.ID);
payoutBatchScheduler.createMonthlyBatches();  // creates batch AFTER fetch

// ✅ Correct: scheduler runs first
payoutBatchScheduler.createMonthlyBatches();
UUID batchId = dsl.select(PAYOUT_BATCHES.ID).from(PAYOUT_BATCHES)
        .where(PAYOUT_BATCHES.INSPECTOR_ID.eq(inspectorId)).fetchOne(PAYOUT_BATCHES.ID);
```

### Missing `@Test` annotation

A method with a descriptive name but no `@Test` compiles fine but **is never executed by JUnit**. Silent failure — test "exists" but checks nothing.

### Copy-paste errors

When writing similar tests (e.g., two inspector assertions), always verify the variable used in `.where()` matches the expected result. Copy-pasting `eq(inspectorId)` when you meant `eq(inspectorId2)` is a common source of silent bugs.

### `@Test` annotation required

Every test method must have `@Test`. Missing annotation = method compiles but JUnit skips it entirely.

### Fixture ordering matters

In `markAsPaid` test: `insertPayout` → `createMonthlyBatches` → `fetch batchId`. The batch must exist before you query for its ID.

### Truncate ADMINS before insert

Always `dsl.truncate(ADMINS).cascade().execute()` before `dsl.insertInto(ADMINS)` — otherwise duplicate email violates unique constraint on second test run.

### Verify "only matching" with size + status

When testing a filter, assert both:
- `hasSize(1)` — correct count
- `status().isEqualTo("pending")` — correct content

Without both, the test could pass even if the filter returns wrong data (e.g., all rows instead of filtered).

### `OffsetDateTime` for `paid_at`

`PAYOUT_BATCHES.PAID_AT` is `TIMESTAMPTZ` → jOOQ gives `OffsetDateTime`. Assert with `isNotNull()` after `markAsPaid`.

### `PayoutBatch` JSON field is `uuid`, not `id`

The DTO uses `UUID uuid` (not `id`) — this is the field name in JSON responses. The DTO constructor takes `r.get(PAYOUT_BATCHES.ID)` but exposes it as `.uuid()`.
