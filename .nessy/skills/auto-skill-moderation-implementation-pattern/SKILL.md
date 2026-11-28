---
name: auto-skill-moderation-implementation-pattern
description: Block 8 moderation implementation — cascade guards, ReportStatus enum, POST-for-delete, notification patterns
source: auto-skill
extracted_at: '2026-09-06T07:27:32.746Z'
---

## Context

Block 8 adds moderation for reports: admin queue, approve/requestRevision/delete, notifications to inspectors and buyers.

## 1. ReportStatus enum with string codes

Create `car/enums/ReportStatus.java` wrapping DB string codes:

```java
public enum ReportStatus {
    DRAFT("draft"),
    PENDING_REVIEW("pending_review"),
    REVISION_REQUIRED("revision_required"),
    PUBLISHED("published");

    private final String code;
    ReportStatus(String code) { this.code = code; }
    public String getCode() { return code; }
}
```

Use `ReportStatus.*.getCode()` everywhere instead of string literals. The enum keeps status values in one place and prevents typos like `"publsihed"` vs `"published"`.

## 2. Cascade guard methods by increasing strictness

Guard methods chain by strictness — each adds one more check:

```java
private ReportsRecord requireExistingReport(UUID reportId) {
    ReportsRecord report = dslContext.selectFrom(REPORTS)
            .where(REPORTS.ID.eq(reportId)).fetchOne();
    if (report == null) throw new AppException(ErrorCode.REPORT_NOT_FOUND);
    return report;
}

private ReportsRecord requireNotDeleted(UUID reportId) {
    ReportsRecord report = requireExistingReport(reportId);
    if (report.getDeletedAt() != null) throw new AppException(ErrorCode.REPORT_ALREADY_DELETED);
    return report;
}

private ReportsRecord requirePendingReview(UUID reportId) {
    ReportsRecord report = requireNotDeleted(reportId);
    if (!ReportStatus.PENDING_REVIEW.getCode().equals(report.getStatus())) {
        throw new AppException(ErrorCode.REPORT_NOT_PENDING_REVIEW);
    }
    return report;
}
```

Usage:
- `approve`/`requestRevision` → `requirePendingReview` (strictest)
- `delete` → `requireNotDeleted` (exists + not deleted, any status)
- `getReportDetail` → `requireExistingReport` (existence only, deleted visible for audit)

## 3. Moderation log index pattern

```sql
CREATE INDEX moderation_log_report_id_idx ON moderation_log (report_id, created_at DESC);
```

- First column (`report_id`) = WHERE filter → B-tree finds all rows for a report instantly
- Second column (`created_at DESC`) = ORDER BY → served by the index itself, no filesort
- DESC matches the query order (newest first), avoiding backward scan

## 4. POST for delete with body

Avoid `DELETE` + `@RequestBody` — many HTTP clients/proxies strip or mishandle body on DELETE. Use `POST /{id}/delete` instead:

```java
@PostMapping("/{id}/delete")
public ResponseEntity<Void> deleteReport(
        @PathVariable UUID id,
        @AuthenticationPrincipal UUID adminId,
        @Valid @RequestBody DeleteReportRequest body
) {
    moderationService.delete(id, adminId, body.reasonText());
    return ResponseEntity.ok().build();
}
```

This is consistent with other action endpoints (`POST .../approve`, `POST .../revise`) and avoids body-passing issues.

## 5. NotificationSender.notify() for non-OTP messages

Add `notify(Channel, String, String)` to `NotificationSender` interface — separate from `send()` which is OTP-specific (log says "Sending OTP", parameter is `code`).

```java
// Interface
void notify(Channel channel, String destination, String message);

// Prod impl
@Override
public void notify(Channel channel, String destination, String message) {
    logger.info(">>> Notifying {} via {}: {}", destination, channel, message);
    // TODO: Real SMS/Email provider
}

// Test impl
private final List<String> messages = new ArrayList<>();
@Override
public void notify(Channel channel, String destination, String message) {
    messages.add(destination + ": " + message);
}
```

No `@Async` for moderation notifications — volume is single-digit recipients per action, unlike OTP spam.

## 6. Full ModerationServiceImpl pattern

```java
@Transactional
@Override
public void approve(UUID reportId, UUID adminId) {
    ReportsRecord report = requirePendingReview(reportId);

    dslContext.update(REPORTS)
            .set(REPORTS.STATUS, ReportStatus.PUBLISHED.getCode())
            .where(REPORTS.ID.eq(reportId)).execute();

    logDecision(reportId, adminId, "approve", null);

    String inspectorEmail = getInspectorEmail(report);
    notificationService.notify(Channel.EMAIL, inspectorEmail, "Ваш отчёт одобрен и опубликован");

    dslContext.selectFrom(REPORT_REQUESTS)
            .where(REPORT_REQUESTS.CAR_ID.eq(report.getCarId()))
            .fetch()
            .forEach(request ->
                    notificationService.notify(Channel.EMAIL, request.getEmail(),
                            "Ваш запрос на отчёт был одобрен"));
}
```

Key points:
- All three actions (`approve`, `requestRevision`, `delete`) are `@Transactional` — status change + log entry + notifications are atomic
- `logDecision` uses action names (`"approve"`, `"revise"`, `"delete"`) not status names
- Inspector email fetched via shared helper `getInspectorEmail(report)` — avoids duplication
- `requestRevision` action = `"revise"`, status = `ReportStatus.REVISION_REQUIRED.getCode()` (different concepts)

## 7. Common mistakes to avoid

- **`fetchOneInto(Dto.class)` on a single table** — only works if DTO fields match table columns exactly. For `moderation_log` → `ModerationHistoryEntryDto` it works because jOOQ handles snake_case → camelCase. But for cross-table JOINs with column name collisions, use `fetch(RecordMapper)`.
- **`requirePendingReviews` (plural)** — method names should be singular: `requirePendingReview`.
- **`REPORT_NOT_PENDING_REVIEW` vs `REPORT_ALREADY_DELETED`** — cascade guards ensure deleted reports get the more specific error first. Don't skip the cascade.
- **Action vs status in `logDecision`** — `action` column stores the *action* (`"approve"`, `"revise"`, `"delete"`), not the resulting *status* (`"published"`, `"revision_required"`).
- **`@Valid` on `@RequestBody`** — without it, bean validation is silently skipped. Every `@RequestBody` endpoint needs `@Valid`.
