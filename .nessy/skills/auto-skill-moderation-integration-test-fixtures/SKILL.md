---
name: auto-skill-moderation-integration-test-fixtures
description: Shared fixtures for moderation integration tests — admin auth, report-to-pending_review, video upload
source: auto-skill
extracted_at: '2026-09-06T10:35:00.000Z'
---

## Pattern: Shared Fixtures for Moderation Integration Tests

When writing integration tests for the moderation module, share fixtures that span multiple services (admin auth, report content, media upload) so each test doesn't repeat the same setup boilerplate.

### 1. Admin Auth Fixture

Log in an admin via the real `/admin/auth/login` endpoint and return `HttpHeaders` with Bearer token:

```java
private HttpHeaders adminHeaders() throws CodeGenerationException {
    CodeGenerator codeGenerator = new DefaultCodeGenerator();
    String code = codeGenerator.generate(ADMIN_TOTP_SECRET, Instant.now().getEpochSecond() / 30);

    ResponseEntity<AdminAuthResponse> login = restTemplate.postForEntity(
            URI.create("/admin/auth/login"),
            new AdminLoginRequest(ADMIN_EMAIL, ADMIN_PASSWORD, code),
            AdminAuthResponse.class);

    assertThat(login.getStatusCode()).isEqualTo(HttpStatus.OK);

    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(login.getBody().accessToken());
    return headers;
}
```

**Why real login, not JwtService directly:** Verifies the full auth flow works end-to-end (password check → TOTP → JWT generation with `ADMIN` role). If the login endpoint changes, the test catches it.

### 2. Buyer JWT Fixture

For testing 403 (not admin) scenarios:

```java
private HttpHeaders buyerHeaders() {
    String token = jwtService.generateAccessToken(UUID.randomUUID(), "buyer@example.com", "BUYER");
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(token);
    return headers;
}
```

**Why JwtService directly here:** We don't need the full auth flow — just a valid token with the wrong role. Simpler and faster.

### 3. Report-to-PendingReview Fixture

Dovodit' otchet do statusa `pending_review` by chaining: register inspector → create report → fill sections → upload video → set conclusion → submit:

```java
private UUID createPendingReviewReport() throws Exception {
    HttpHeaders inspectorHeaders = inspectorHeaders();

    // 1. Register report
    var request = new RegisterCarReportRequest("https://www.av.by/auto/toyota/camry/12345678901234567");
    ResponseEntity<CreateReportResponse> created = restTemplate.exchange(
            "/inspector/reports", HttpMethod.POST,
            new HttpEntity<>(request, inspectorHeaders),
            CreateReportResponse.class);
    assertThat(created.getStatusCode()).isEqualTo(HttpStatus.OK);
    UUID reportId = created.getBody().reportId();

    // 2. Fill all 7 sections
    var sectionRequest = new UpdateSectionRequest(
            "test summary",
            List.of(new SectionItemInput("brakes", ItemStatus.BAD, "test"),
                    new SectionItemInput("engine", ItemStatus.OK, "test")));

    List<UUID> sectionIds = dsl.select(REPORT_SECTION.ID)
            .from(REPORT_SECTION).where(REPORT_SECTION.REPORT_ID.eq(reportId))
            .fetch(REPORT_SECTION.ID);

    for (UUID sectionId : sectionIds) {
        ResponseEntity<Void> section = restTemplate.exchange(
                "/inspector/reports/{reportId}/sections/{sectionId}", HttpMethod.PUT,
                new HttpEntity<>(sectionRequest, inspectorHeaders),
                Void.class, reportId, sectionId);
        assertThat(section.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
    }

    // 3. Upload video
    uploadAndConfirmVideo(reportId, inspectorHeaders);

    // 4. Set conclusion
    var conclusion = new UpdateConclusionRequest("Good condition overall", 150000L);
    ResponseEntity<Void> conclusionResponse = restTemplate.exchange(
            "/inspector/reports/{reportId}/conclusion", HttpMethod.PUT,
            new HttpEntity<>(conclusion, inspectorHeaders),
            Void.class, reportId);
    assertThat(conclusionResponse.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

    // 5. Submit for moderation
    ResponseEntity<Void> submit = restTemplate.exchange(
            "/inspector/reports/{reportId}/submit", HttpMethod.POST,
            new HttpEntity<>(inspectorHeaders), Void.class, reportId);
    assertThat(submit.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

    return reportId;
}
```

### 4. Video Upload Fixture

Presigned URL → PUT to S3 → confirm upload:

```java
private void uploadAndConfirmVideo(UUID reportId, HttpHeaders inspectorHeaders) {
    var presignedRequest = new PresignedUrlRequest(null, "clip.mp4", "video/mp4");
    ResponseEntity<PresignedUrlResponse> presigned = restTemplate.exchange(
            "/inspector/media/presigned-url/{reportId}", HttpMethod.POST,
            new HttpEntity<>(presignedRequest, inspectorHeaders),
            PresignedUrlResponse.class, reportId);
    assertThat(presigned.getStatusCode()).isEqualTo(HttpStatus.OK);

    HttpHeaders putHeaders = new HttpHeaders();
    putHeaders.setContentType(MediaType.parseMediaType("video/mp4"));
    byte[] fileBody = "fake-video-content".getBytes(StandardCharsets.UTF_8);

    ResponseEntity<Void> putResponse = restTemplate.exchange(
            URI.create(presigned.getBody().uploadUrl()), HttpMethod.PUT,
            new HttpEntity<>(fileBody, putHeaders), Void.class);
    assertThat(putResponse.getStatusCode()).isEqualTo(HttpStatus.OK);

    var confirmRequest = new ConfirmUploadRequest(null, presigned.getBody().s3Key(), MediaKind.VIDEO);
    ResponseEntity<Void> confirm = restTemplate.exchange(
            "/inspector/media/confirm-upload/{reportId}", HttpMethod.POST,
            new HttpEntity<>(confirmRequest, inspectorHeaders),
            Void.class, reportId);
    assertThat(confirm.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
}
```

### 5. Inspector Auth Fixture

```java
private HttpHeaders inspectorHeaders() throws Exception {
    String data = InspectorUtils.buildValidInitData(System.currentTimeMillis() / 1000, InspectorUtils.USER_ID);
    HttpHeaders headers = new HttpHeaders();
    headers.set("X-Telegram-Data", data);
    return headers;
}
```

### 6. Test Class Structure

```java
public class ModerationFlowTest extends AbstractIntegrationTest {

    // Constants
    private static final String ADMIN_EMAIL = "admin@example.com";
    private static final String ADMIN_PASSWORD = "password";
    private static final String ADMIN_TOTP_SECRET = "secret";

    // Injected
    private final TestRestTemplate restTemplate;
    private final DSLContext dsl;
    private final JwtService jwtService;
    private final PasswordEncoder passwordEncoder;

    @MockitoBean private AvByParser avByParser;

    // Fixtures (private, shared)
    private HttpHeaders adminHeaders() { ... }
    private HttpHeaders buyerHeaders() { ... }
    private UUID createPendingReviewReport() { ... }
    private void uploadAndConfirmVideo(...) { ... }
    private HttpHeaders inspectorHeaders() { ... }

    // Basic tests (standard, straightforward)
    @Test void queue_withoutToken_shouldReturnUnauthorized() { ... }
    @Test void queue_withBuyerJwt_shouldReturnForbidden() { ... }
    @Test void queue_withAdminJwt_shouldReturnPendingReviewReport() { ... }
    @Test void getReportDetail_withAdminJwt_shouldReturnReportAndEmptyHistory() { ... }

    // Interesting tests (business logic — leave for the user)
    // approve: status=published, moderation_log, notifications
    // revise: status=revision_required, then edit + resubmit
    // delete: soft delete, inspector 404, admin audit visible
}
```

### 7. Common Pitfall: `Set.of().equals()` vs `.contains()`

**Bug caught by test:** `Set.of("draft", "revision_required").equals(report.getStatus())` always returns `false` because `Set.equals(Object)` compares the Set against another Set, not a String.

**Fix:** Use `.contains()`:
```java
// WRONG — always false, rejects every report with 409 REPORT_NOT_EDITABLE
if (!Set.of("draft", "revision_required").equals(report.getStatus())) { ... }

// CORRECT
if (!Set.of("draft", "revision_required").contains(report.getStatus())) { ... }
```

**Why the test caught it:** The fixture fills all sections and submits → expects 200 → gets 409. The 409 on a clearly valid report is the first signal something is wrong.

### 8. Testcontainers on macOS — `credsStore: "desktop"` Issue

If Testcontainers fails with `DockerClientException` or `IllegalStateException` on macOS with Docker Desktop:

```json
// ~/.docker/config.json — this breaks Testcontainers:
{
    "credsStore": "desktop"
}
```

**Fix options:**
1. Remove `"credsStore": "desktop"` from `~/.docker/config.json` (permanent)
2. Run with a clean temp config: `DOCKER_CONFIG=/tmp/clean-docker-config ./gradlew test`
3. Force Unix socket strategy: set `TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE`

See `project_docker_socket_fix.md` in project memory for details.
