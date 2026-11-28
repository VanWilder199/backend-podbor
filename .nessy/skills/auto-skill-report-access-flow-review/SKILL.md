---
name: auto-skill-report-access-flow-review
description: Review checklist and common bugs for Block 12 report access by token implementation — DTO naming (camelCase), test patterns, regex token extraction, report_media fixtures
source: auto-skill
extracted_at: '2026-09-27T10:10:26.773Z'
---

## Block 12 — Report Access by Token: Review Checklist

When reviewing Block 12 implementation against `PLAN_REPORT_VIEW.md`, check these items:

### 1. DTO field naming (JSON contract)
**Bug found:** `ReportSectionViewDto` had `SectionKey` (capital S) instead of `sectionKey` (camelCase).
- Impact: Jackson serializes positional record args by name → JSON would contain `"SectionKey"` instead of `"sectionKey"`
- Tests asserting on `sectionKey` in response body will fail silently or with confusing assertion errors
- **Fix:** Rename to `sectionKey` in the record definition

### 2. Plan compliance checklist
Verify each plan item exists in code:
- [ ] `ErrorCode.ACCESS_TOKEN_INVALID` — 404, single error code for all invalid-token cases
- [ ] `AppProperties` — registered in `Application.java` via `@EnableConfigurationProperties`
- [ ] `ReportViewDto`, `ReportSectionViewDto`, `ReportMediaViewDto` — in `purchase/dto/`, exclude `inspectorId` and `status`
- [ ] `ReportAccessService` + `ReportAccessServiceImpl` — single JOIN query, 4 guard conditions
- [ ] `ReportAccessController` — `@RequestMapping("/reports")`, `GET /view`
- [ ] `SecurityConfig` — `/reports/view` → `permitAll()` in `defaultChain`
- [ ] `PurchaseServiceImpl.createAccessToken()` — returns `rawToken` (was `void`)
- [ ] `PurchaseServiceImpl.applySuccessfulPayment()` — builds `viewUrl` via `appProperties.baseUrl()`, replaces TODO stub

### 3. Implementation details to verify
- **Single query pattern:** `SELECT expires_at, revoked_at, report_id, deleted_at` from `report_access_tokens JOIN purchases JOIN reports` — all 4 conditions fold into `ACCESS_TOKEN_INVALID`
- **Token hash:** SHA-256 via `HexFormat.of().formatHex(sha256(rawToken))` — same pattern as `PurchaseServiceImpl`
- **Presigned GET:** `GetObjectPresignRequest` (not `PutObjectPresignRequest`) — uses `s3Presigner.presignGetObject()`
- **Deleted report handling:** `reports.deleted_at IS NOT NULL` → token invalid (even if not expired/revoked)
- **No `revoked_at` setter in this block** — check is present for schema contract, but nothing writes to it yet

### 4. Test preparation
- **Token extraction:** `rawToken` exists in plaintext only in notification text (`TestNotificationSender.getMessages()`). Tests must regex-extract `token=(\S+)$` from the notification message body — this is the only way to get the raw token for subsequent `GET /reports/view?token=...` calls.
- **Fixtures:** Reuse `insertInspector`/`insertReport`/`insertBuyer` from `PurchaseFlowTest` or extract to common `utils/ReportFixtures`
- **Media upload:** Use existing `ModerationFlowTest.uploadAndConfirmVideo()` fixture for presigned URL verification
- **6 test scenarios:**
  1. Full path: webhook → notification with URL → GET /reports/view → 200 + ReportViewDto
  2. `token=incorrect` → 404
  3. `expires_at` in past → 404
  4. `revoked_at != null` → 404
  5. `deleted_at` set after purchase → 404
  6. Regression: notification contains `/reports/view?token=` (not old stub)

### 5. Common pitfalls
- **`PURCHASES_ID` vs `PURCHASE_ID`:** Real migration uses `PURCHASES_ID` (plural) — jOOQ field is `REPORT_ACCESS_TOKENS.PURCHASES_ID`
- **`getReportForModeration` not `getReport`:** `getReport(reportId, inspectorId)` checks ownership — buyer has no `inspectorId`. Use `getReportForModeration(reportId)` which checks existence only.
- **`getReportForModeration` doesn't filter `deleted_at`:** This is intentional for admin use, but for buyer we guard at the token level (check `reports.deleted_at` in the single query).

## Extracting rawToken from notification (regex pattern)

**Problem:** `rawToken` is generated in `createAccessToken()`, hashed with SHA-256, and stored in `report_access_tokens.token_hash`. The plaintext `rawToken` is never persisted — it exists only in the email notification text. Tests must extract it from `TestNotificationSender.getMessages()`.

**Notification format:** `"buyer@test.com: Оплата прошла успешно! Ссылка на отчет: http://localhost:8080/reports/view?token=XXXXX"`

**Pattern:** `token=(\S+)$` — matches `token=` followed by non-whitespace chars to end of line.

```java
String message = testNotificationSender.getMessages().getLast();
assertThat(message).contains("/reports/view?token=");  // regression check

Matcher matcher = Pattern.compile("token=(\\S+)$").matcher(message);
assertThat(matcher.find()).isTrue();  // fails if no token found
String rawToken = matcher.group(1);  // just the token value, no "token=" prefix
```

**Why `\S+` and not `[^ ]+`:** `token` from `randomToken()` is base64url (no padding) — characters `[A-Za-z0-9_-]`, zero spaces. `\S+` is simpler and equivalent. `$` anchors to end of line for safety.

**Why `matcher.find()` not `matcher.matches()`:** The message contains prefix text before `token=`, so `find()` is needed (not full-string match).

**Guard:** `assertThat(matcher.find()).isTrue()` — if regex doesn't match (e.g., notification text changed), test fails immediately rather than silently passing with `null` token.

## Inserting report_media fixture (correct fields)

**Table:** `report_media` columns from `V005__create_car_report_media_tables.sql`:
| Column | Type | Nullable | Default |
|---|---|---|---|
| id | UUID | PK | gen_random_uuid() |
| report_id | UUID | FK | — |
| section_id | UUID | FK (nullable) | — |
| kind | TEXT | NOT NULL | — |
| s3_key | TEXT | NOT NULL | — |
| status | TEXT | NOT NULL | — |
| order_no | INT | — | 0 |
| created_at | TIMESTAMPTZ | — | NOW() |

**Correct fixture:**
```java
private void insertReportMedia(UUID reportId, String s3Key) {
    dsl.insertInto(REPORT_MEDIA)
            .set(REPORT_MEDIA.REPORT_ID, reportId)
            .set(REPORT_MEDIA.S3_KEY, s3Key)
            .set(REPORT_MEDIA.KIND, "PHOTO")       // NOT NULL
            .set(REPORT_MEDIA.STATUS, "ready")     // NOT NULL
            .execute();
}
```

**NOT needed:** `section_id` (nullable — global media, not section-bound), `order_no` (default 0), `created_at` (default NOW()), `id` (auto-generated).

**Common bug:** `.set(REPORT_MEDIA, s3Key)` — sets the entire table to a String → compile error. Use column-specific `.set(COLUMN, value)` calls.

**For test assertions:** Store the `s3Key` you pass to the fixture — you'll need it to assert `globalMedia[0].url() != s3Key` (presigned URL replaces the raw key).

## Happy-path test structure (webhook → token → GET)

**Why webhook, not direct DB:** The test verifies the full flow — `rawToken` generation, notification delivery, and presigned URL creation. Direct DB insertion would skip the notification step and miss the regression bug fix.

**Steps:**
1. **DB fixtures:** `insertInspector()` → `insertReport(inspectorId, PUBLISHED)` → `insertReportMedia(reportId, s3Key)` → `insertBuyer(email)` → `insertPurchase(buyerId, reportId, "pending", "fake-token", now())`
2. **Webhook:** `POST /webhooks/bepaid` with `Authorization: Basic dGVzdDp0ZXN0` (test:test) and JSON body containing `tracking_id=purchaseId`, `status=successful`
3. **Extract token:** regex from `testNotificationSender.getMessages().getLast()`
4. **GET report:** `GET /reports/view?token=rawToken` — no Authorization header needed (permitAll)
5. **Assert:** 200, `ReportViewDto` fields match report, `globalMedia[0].url != s3Key`, URL contains `X-Amz-Signature`, response has NO `inspectorId`/`status`

**BePaid mock:** Not needed for this test — `bePaidClient.createCheckout()` is only called in `initiatePurchase`. The webhook path (`handleWebhook → applySuccessfulPayment → createAccessToken`) never touches `BePaidClient`.
