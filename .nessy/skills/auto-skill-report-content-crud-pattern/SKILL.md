---
name: report-content-crud-pattern
description: Implement report content CRUD (sections, paint measurements, conclusion, submitForModeration) with ownership checks, replace-all updates, and completeness validation
source: auto-skill
extracted_at: '2026-08-27T11:47:26.412Z'
---

## Pattern: Report Content CRUD with Ownership and Replace-All Updates

When implementing CRUD operations for report content (sections, paint measurements, conclusions) with ownership validation, replace-all semantics, and completeness checks.

### 1. Guard Methods: Two-Level Ownership Check

Use two separate private methods — never merge into one.

```java
private ReportsRecord requireOwnedReport(UUID reportId, UUID inspectorId) {
    ReportsRecord report = dsl.selectFrom(REPORTS)
        .where(REPORTS.ID.eq(reportId))
        .fetchOne();
    if (report == null) throw new AppException(ErrorCode.REPORT_NOT_FOUND);       // 404
    if (!report.getInspectorId().equals(inspectorId)) throw new AppException(ErrorCode.REPORT_ACCESS_DENIED); // 403
    return report;
}

private ReportsRecord requireEditableReport(UUID reportId, UUID inspectorId) {
    ReportsRecord report = requireOwnedReport(reportId, inspectorId);
    if (!"draft".equals(report.getStatus())) throw new AppException(ErrorCode.REPORT_NOT_EDITABLE); // 409
    return report;
}
```

**Why two methods, not one:**
- `getReport` only needs `requireOwnedReport` (read access, even non-draft).
- `updateSection`, `updatePaintMeasurements`, `updateConclusion`, `submitForModeration` need `requireEditableReport`.
- Separate 404 vs 403 codes let the client distinguish "report doesn't exist" from "you're looking at someone else's report".

**Order matters:** existence → ownership → editability. Never merge into a single `if (report == null || !owned)` → always 404.

### 2. Replace-All Pattern: DELETE + Bulk INSERT in @Transactional

When the client sends a **complete list** and you want to replace all existing items:

```java
@Transactional
public void updateSection(UUID reportId, UUID sectionId, UUID inspectorId, UpdateSectionRequest request) {
    requireEditableReport(reportId, inspectorId);
    
    // Validate section belongs to this report (BEFORE transaction)
    ReportSectionRecord section = dsl.selectFrom(REPORT_SECTION)
        .where(REPORT_SECTION.ID.eq(sectionId))
        .and(REPORT_SECTION.REPORT_ID.eq(reportId))
        .fetchOne();
    if (section == null) throw new AppException(ErrorCode.SECTION_NOT_FOUND);
    
    // Update summary
    dsl.update(REPORT_SECTION)
        .set(REPORT_SECTION.SUMMARY, request.summary())
        .where(REPORT_SECTION.ID.eq(sectionId))
        .execute();
    
    // Delete old items
    dsl.delete(REPORT_SECTION_ITEM)
        .where(REPORT_SECTION_ITEM.SECTION_ID.eq(sectionId))
        .execute();
    
    // Bulk insert new items
    InsertValuesStep4<ReportSectionItemRecord, UUID, String, String, String> insert = 
        dsl.insertInto(REPORT_SECTION_ITEM,
            REPORT_SECTION_ITEM.SECTION_ID,
            REPORT_SECTION_ITEM.ITEM_KEY,
            REPORT_SECTION_ITEM.STATUS,
            REPORT_SECTION_ITEM.COMMENT);
    
    for (SectionItemInput item : request.items()) {
        insert.values(sectionId, item.itemKey(), item.status().name(), item.comment());
    }
    insert.execute();
}
```

**Why replace-all, not upsert:**
- Upsert (`ON CONFLICT ... DO UPDATE`) never deletes items the user removed from the form.
- `DELETE + INSERT` in one `@Transactional` is atomic — if INSERT fails, DELETE rolls back.
- Simpler than `ON CONFLICT` when the client sends the full list.

**jOOQ INSERT pattern:** Use `InsertValuesStep4` (or N-step depending on columns) with a loop calling `.values(...)`, then `.execute()`. Same pattern as `createReport`.

### 3. Ownership Check for Child Entities

When updating a child entity (section, paint measurement), verify it belongs to the parent report:

```java
// Section belongs to report?
dsl.selectFrom(REPORT_SECTION)
    .where(REPORT_SECTION.ID.eq(sectionId))
    .and(REPORT_SECTION.REPORT_ID.eq(reportId))
    .fetchOne();

// Panel exists in paint_panel?
dsl.selectFrom(PAINT_PANEL)
    .where(PAINT_PANEL.ID.in(panelIds))
    .fetch();
// Compare result size with input size → PANEL_NOT_FOUND if mismatch
```

**Why before transaction:** No point starting a transaction for invalid IDs. Fail fast with clean error codes.

### 4. Completeness Check: LEFT JOIN + GROUP BY + HAVING

Check "all 7 sections have summary + at least one item" in one query:

```java
Result<Record2<UUID, Integer>> incomplete = dsl
    .select(REPORT_SECTION.ID, DSL.count(REPORT_SECTION_ITEM.ID))
    .from(REPORT_SECTION)
    .leftJoin(REPORT_SECTION_ITEM).on(REPORT_SECTION_ITEM.SECTION_ID.eq(REPORT_SECTION.ID))
    .where(REPORT_SECTION.REPORT_ID.eq(reportId))
    .groupBy(REPORT_SECTION.ID, REPORT_SECTION.SUMMARY)
    .having(DSL.count(REPORT_SECTION_ITEM.ID).eq(0).or(REPORT_SECTION.SUMMARY.eq("")))
    .fetch();

if (!incomplete.isEmpty()) {
    throw new AppException(ErrorCode.REPORT_INCOMPLETE);
}
```

**Key details:**
- `LEFT JOIN` (not `INNER JOIN`): a section with zero items still appears in the result. Inner join would silently skip empty sections.
- `GROUP BY`: collapses N rows (section × items) into one row per section for counting.
- `HAVING` (not `WHERE`): filters on aggregates, which are only computed after `GROUP BY`.
- If `incomplete` is not empty → at least one section is missing items or has empty summary.

### 5. DTO Assembly in Java (Not jOOQ Multiset)

In this project, assemble nested DTOs in Java using `Map` grouping — never use jOOQ `multiset`/`fetchGroups`:

```java
// 1. Fetch flat lists
List<ReportSectionRecord> sections = dsl.selectFrom(REPORT_SECTION)
    .where(REPORT_SECTION.REPORT_ID.eq(reportId))
    .orderBy(REPORT_SECTION.ORDER_NO)
    .fetch();

List<ReportSectionItemRecord> items = dsl.selectFrom(REPORT_SECTION_ITEM)
    .where(REPORT_SECTION_ITEM.SECTION_ID.in(sectionIds))
    .fetch();

// 2. Group items by section_id
Map<UUID, List<ReportSectionItemRecord>> itemsBySectionId = 
    items.stream().collect(Collectors.groupingBy(ReportSectionItemRecord::getSectionId));

// 3. Build DTOs
List<ReportSectionDto> sectionDtos = sections.stream().map(s -> 
    new ReportSectionDto(
        s.getId(), s.getSectionKey(), s.getOrderNo(), s.getSummary(),
        itemsBySectionId.getOrDefault(s.getId(), List.of()).stream()
            .map(i -> new SectionItemDto(i.getItemKey(), ItemStatus.valueOf(i.getStatus()), i.getComment()))
            .toList(),
        List.of() // media populated separately
    )
).toList();
```

**Why Java grouping over jOOQ multiset:**
- No nested jOOQ queries exist in the project — consistency with existing style.
- Each SELECT is trivially readable and debuggable.
- Same pattern used in `CarServiceImpl` and `InspectorServiceImpl`.

### 6. @Valid on List of DTOs

When a request body contains a list of nested DTOs with validation annotations:

```java
public record UpdateSectionRequest(
    @NotBlank String summary,
    @NotNull @Valid List<SectionItemInput> items  // ← @Valid is REQUIRED
) {}
```

**Why `@Valid` is needed:** Spring Bean Validation only validates the top-level DTO by default. Without `@Valid` before `List<...>`, annotations on elements (`@NotBlank`, `@NotNull`) are silently skipped. The list items would pass validation and fail later with NPE in the service.

### 7. Error Codes for Report Content

| Code | HTTP | When |
|---|---|---|
| `REPORT_NOT_FOUND` | 404 | `reportId` doesn't exist |
| `SECTION_NOT_FOUND` | 404 | `sectionId` doesn't exist or doesn't belong to `reportId` |
| `PANEL_NOT_FOUND` | 404 | `panelId` in paint measurements not found in `paint_panel` |
| `REPORT_ACCESS_DENIED` | 403 | `reports.inspector_id` ≠ caller's inspectorId |
| `REPORT_NOT_EDITABLE` | 409 | Trying to modify/report a non-draft report |
| `REPORT_INCOMPLETE` | 409 | `submitForModeration` — sections not filled, no video, no conclusion |

### 8. submitForModeration Checklist

```
1. requireEditableReport → status must be "draft"
2. LEFT JOIN + GROUP BY check → all 7 sections have summary + items
3. Video check → report_media WHERE report_id=? AND section_id IS NULL AND kind='VIDEO' AND status IN ('pending','ready')
4. Conclusion check → conclusion_text not blank AND price_byn not null
5. UPDATE reports SET status='pending_review'
```

**Video status note:** `IN ('pending','ready')` — not just `'ready'` — because `VideoProcessingWorker` (ffmpeg) is not yet implemented. Add `// TODO: change to 'ready' when VideoProcessingWorker exists`.

### 9. Controller Pattern

New `ReportController` under `/inspector/**` — already protected by `inspectorChain` in `SecurityConfig`:

```
PUT  /inspector/reports/{reportId}/sections/{sectionId}   updateSection
PUT  /inspector/reports/{reportId}/paint                  updatePaintMeasurements
PUT  /inspector/reports/{reportId}/conclusion             updateConclusion
POST /inspector/reports/{reportId}/submit                 submitForModeration
GET  /inspector/reports/{reportId}                        getReport
```

Each method: `@AuthenticationPrincipal TelegramUser` → `inspectorService.findByTelegramId(user.id())` → `.id()` passed to `ReportService`.

### Implementation Order (compile at each step)

1. Migration `V007` → `./gradlew flywayMigrate generateJooq`
2. `ItemStatus` enum + new `ErrorCode` entries + DTOs
3. `ReportService`/`ReportServiceImpl` — one method at a time, compile after each
4. `ReportController`
5. Integration test `ReportContentFlowTest`
6. `./gradlew compileJava compileTestJava` — mandatory after each step
7. `./gradlew test` — but Testcontainers may not work in sandboxed environments
